package dev.sunshinemobile

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface

/*
 * Captures the screen via MediaProjection and encodes it to H.264 with the
 * hardware MediaCodec. Supports dynamic resolution/FPS reconfiguration to match
 * the connected Moonlight client without stretching.
 */
class ScreenEncoder(
    private val projection: MediaProjection,
    initialWidth: Int,
    initialHeight: Int,
    private val dpi: Int,
    initialFps: Int,
    private val bitrate: Int,
    private val onFrame: (data: ByteArray, keyFrame: Boolean, ptsUs: Long) -> Unit
) {
    @Volatile var width: Int = initialWidth
        private set
    @Volatile var height: Int = initialHeight
        private set
    @Volatile var fps: Int = initialFps
        private set

    private val lock = Any()
    private var codec: MediaCodec? = null
    private var display: VirtualDisplay? = null
    private var thread: Thread? = null
    private var callbackRegistered = false
    @Volatile private var running = false

    fun start() = synchronized(lock) {
        if (codec != null) return@synchronized
        val (w, h) = alignSize(width, height)
        val f = fps.coerceIn(15, 120)
        width = w
        height = h
        fps = f

        val (c, surface) = createAndStartCodec(w, h, f)
        codec = c

        if (!callbackRegistered) {
            callbackRegistered = true
            // Android 14+ requires a callback to be registered before capturing.
            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stop() }
                override fun onCapturedContentResize(width: Int, height: Int) {
                    SessionLog.add("CAPTURE content resized ${width}x${height}")
                    requestKeyFrame()
                }
                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    if (isVisible) requestKeyFrame()
                }
            }, Handler(Looper.getMainLooper()))
        }

        display = projection.createVirtualDisplay(
            "SunshineMobile", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface, null, null
        )

        running = true
        thread = Thread({ drainLoop(c) }, "encoder-drain").also { it.start() }
        Log.i(TAG, "Encoder started ${w}x$h@$f ${bitrate / 1000}kbps")
    }

    /* Resize VirtualDisplay and recreate MediaCodec to match Moonlight's negotiated stream mode. */
    fun reconfigure(reqWidth: Int, reqHeight: Int, reqFps: Int): Boolean = synchronized(lock) {
        val vd = display ?: return@synchronized false
        val (w, h) = alignSize(reqWidth, reqHeight)
        val f = reqFps.coerceIn(15, 120)
        if (w == width && h == height && f == fps && codec != null) {
            requestKeyFrame()
            return@synchronized false
        }

        stopCodecLocked()

        val (c, surface) = createAndStartCodec(w, h, f)
        codec = c
        width = w
        height = h
        fps = f

        vd.resize(w, h, dpi)
        vd.setSurface(surface)

        running = true
        thread = Thread({ drainLoop(c) }, "encoder-drain").also { it.start() }
        Log.i(TAG, "Encoder reconfigured ${w}x$h@$f ${bitrate / 1000}kbps")
        true
    }

    private fun alignSize(reqW: Int, reqH: Int): Pair<Int, Int> {
        var wAlign = 2
        var hAlign = 2
        var maxW = 4096
        var maxH = 4096
        try {
            val probe = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                val vc = probe.codecInfo
                    .getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    .videoCapabilities
                wAlign = vc.widthAlignment.coerceAtLeast(2)
                hAlign = vc.heightAlignment.coerceAtLeast(2)
                maxW = vc.supportedWidths.upper
                maxH = vc.supportedHeights.upper
            } finally {
                probe.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "alignSize fallback", e)
        }

        var scale = 1.0
        if (reqW > maxW) scale = minOf(scale, maxW.toDouble() / reqW)
        if (reqH > maxH) scale = minOf(scale, maxH.toDouble() / reqH)
        val sw = (reqW * scale).toInt()
        val sh = (reqH * scale).toInt()
        val w = (((sw + wAlign / 2) / wAlign) * wAlign).coerceIn(64, maxW)
        val h = (((sh + hAlign / 2) / hAlign) * hAlign).coerceIn(64, maxH)
        return w to h
    }

    private fun createAndStartCodec(w: Int, h: Int, f: Int): Pair<MediaCodec, Surface> {
        val primary = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, f)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_LATENCY, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // real-time
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_OPERATING_RATE, f)
            setInteger("low-latency", 1)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
        }

        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            c.configure(primary, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            Log.w(TAG, "Primary encoder config failed for ${w}x$h@$f, retrying minimal format", e)
            val fallback = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, f)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            }
            c.configure(fallback, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        val surface = c.createInputSurface()
        c.start()
        return c to surface
    }

    /* Ask the encoder for an IDR frame (needed when a client joins or loses packets). */
    fun requestKeyFrame() {
        val c = codec ?: return
        val b = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
        try { c.setParameters(b) } catch (e: Exception) { Log.w(TAG, "sync frame failed", e) }
    }

    private fun drainLoop(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var config: ByteArray? = null // SPS/PPS
        while (running) {
            val idx = try { c.dequeueOutputBuffer(info, 10_000) } catch (e: Exception) { break }
            if (idx < 0) continue
            val buf = c.getOutputBuffer(idx)
            if (buf != null && info.size > 0) {
                val bytes = ByteArray(info.size)
                buf.position(info.offset)
                buf.get(bytes)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    config = bytes
                } else {
                    val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    // Prepend SPS/PPS to keyframes so a client can start decoding anywhere.
                    val out = if (key && config != null) config + bytes else bytes
                    onFrame(out, key, info.presentationTimeUs)
                }
            }
            c.releaseOutputBuffer(idx, false)
        }
    }

    private fun stopCodecLocked() {
        running = false
        try { thread?.join(500) } catch (_: Exception) {}
        thread = null
        try { display?.setSurface(null) } catch (_: Exception) {}
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
    }

    fun stop() = synchronized(lock) {
        if (!running && codec == null && display == null) return@synchronized
        stopCodecLocked()
        try { display?.release() } catch (_: Exception) {}
        display = null
        Log.i(TAG, "Encoder stopped")
    }

    companion object { private const val TAG = "ScreenEncoder" }
}