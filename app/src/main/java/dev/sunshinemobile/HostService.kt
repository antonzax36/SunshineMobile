package dev.sunshinemobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/*
 * Always-on standby host for Google TV.
 * - Standby mode: runs GameStreamServer + mDNS only (0% capture/encode overhead).
 * - On Moonlight /launch: transparently requests MediaProjection via CaptureActivity,
 *   starts H.264 + Opus streaming, and tears down capture 5s after Moonlight disconnects.
 */
class HostService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val captureLock = Any()

    private var projection: MediaProjection? = null
    private var encoder: ScreenEncoder? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var serversStarted = false

    @Volatile private var capturePendingAt = 0L
    @Volatile private var pendingW = 1920
    @Volatile private var pendingH = 1080
    @Volatile private var pendingFps = 60
    @Volatile private var pendingBitrate = 5_000_000

    @Volatile private var lastIdrAt = 0L
    @Volatile private var lastIdrRequestAt = 0L
    @Volatile private var idrBurstCount = 0
    @Volatile private var targetBitrate = 5_000_000
    @Volatile private var currentBitrate = 5_000_000

    private val nsd by lazy { NsdAdvertiser(this) }
    private val http by lazy { GameStreamServer(this) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdown()
                return START_NOT_STICKY
            }
            ACTION_CAPTURE_DENIED -> {
                capturePendingAt = 0L
                SessionLog.add("CAPTURE permission denied/cancelled")
                return START_STICKY
            }
            ACTION_START_CAPTURE -> {
                ensureStandbyStarted()
                val code = intent.getIntExtra(EXTRA_CODE, 0)
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)
                if (data != null) {
                    startCapture(code, data)
                }
                return START_STICKY
            }
            else -> {
                ensureStandbyStarted()
                return START_STICKY
            }
        }
    }

    private fun ensureStandbyStarted() {
        if (serversStarted) return
        startForegroundCompat(withProjection = false)

        pendingBitrate = AppSettings.int(this, AppSettings.BITRATE, 5) * 1_000_000
        pendingFps = AppSettings.int(this, AppSettings.FPS, 60)
        targetBitrate = pendingBitrate
        currentBitrate = pendingBitrate

        http.onSessionStart = { s ->
            if (s.width > 0 && s.height > 0) {
                pendingW = s.width
                pendingH = s.height
            }
            if (s.fps > 0) pendingFps = s.fps
            synchronized(captureLock) {
                if (encoder != null) {
                    applyStreamConfigLocked(pendingW, pendingH, pendingFps, targetBitrate)
                } else {
                    requestCaptureFromActivity()
                }
            }
        }
        http.onSessionAnnounce = { s ->
            val pktSize = s.announce["x-nv-video[0].packetSize"]?.trim()?.toIntOrNull()
            if (pktSize != null && pktSize in 512..1500) {
                http.video.packetSize = pktSize
            }
            val w = s.announce["x-nv-video[0].clientViewportWd"]?.trim()?.toIntOrNull() ?: s.width
            val h = s.announce["x-nv-video[0].clientViewportHt"]?.trim()?.toIntOrNull() ?: s.height
            val fps = s.announce["x-nv-video[0].maxFPS"]?.trim()?.toIntOrNull() ?: s.fps
            val clientKbps = s.announce["x-ml-video.configuredBitrateKbps"]?.trim()?.toIntOrNull()
                ?: s.announce["x-nv-video[0].initialBitrateKbps"]?.trim()?.toIntOrNull()
            // Cap TV encoder at 10 Mbps to keep MediaTek MT8696 real-time; 5 Mbps passes through as-is.
            val bitrateBps = if (clientKbps != null && clientKbps > 0) {
                (clientKbps * 1000).coerceIn(500_000, 10_000_000)
            } else {
                5_000_000
            }
            if (w > 0 && h > 0) { pendingW = w; pendingH = h }
            if (fps > 0) pendingFps = fps
            pendingBitrate = bitrateBps
            targetBitrate = bitrateBps
            currentBitrate = bitrateBps
            idrBurstCount = 0

            http.audio.onAnnounce(s)
            synchronized(captureLock) {
                if (encoder != null) {
                    applyStreamConfigLocked(pendingW, pendingH, pendingFps, bitrateBps)
                } else {
                    requestCaptureFromActivity()
                }
            }
        }
        http.onSessionStop = {
            stopCaptureToStandby()
        }
        http.video.onClientReady = {
            synchronized(captureLock) {
                if (encoder != null) encoder?.requestKeyFrame() else requestCaptureFromActivity()
            }
        }
        http.video.onClientTimeout = {
            stopCaptureToStandby()
        }
        http.control.onIdrRequest = {
            val now = SystemClock.elapsedRealtime()
            if (now - lastIdrRequestAt > 3000L) idrBurstCount = 0
            lastIdrRequestAt = now
            idrBurstCount++
            if (now - lastIdrAt >= 1000L) {
                lastIdrAt = now
                if (idrBurstCount >= 3 && currentBitrate > 1_500_000) {
                    val reduced = maxOf(1_500_000, (currentBitrate * 2) / 3)
                    currentBitrate = reduced
                    encoder?.setBitrate(reduced)
                    SessionLog.add("VIDEO packet loss: lowering bitrate to ${reduced / 1000} kbps")
                }
                encoder?.requestKeyFrame()
            }
        }

        try {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "sunshine-tv-lowlat").apply {
                setReferenceCounted(false); acquire()
            }
        } catch (e: Exception) { Log.w(TAG, "wifi lock failed", e) }

        http.start()
        nsd.start(GameStreamServer.HTTP_PORT)
        serversStarted = true
        running = true
        streaming = false
        stats = Stats(0, 0)
        SessionLog.add("TV HOST standby ready (waiting for Moonlight)")
    }

    private fun requestCaptureFromActivity() {
        val now = SystemClock.elapsedRealtime()
        if (now - capturePendingAt < 4000L) return
        capturePendingAt = now
        SessionLog.add("CAPTURE requesting screen projection...")
        main.post {
            try {
                startActivity(
                    Intent(this, CaptureActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                )
            } catch (e: Exception) {
                capturePendingAt = 0L
                SessionLog.add("CAPTURE activity start failed (grant SYSTEM_ALERT_WINDOW via ADB): $e")
            }
        }
    }

    private fun startCapture(resultCode: Int, data: Intent) = synchronized(captureLock) {
        capturePendingAt = 0L
        stopCaptureLocked(downgradeNotif = false)

        try {
            startForegroundCompat(withProjection = true)
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(resultCode, data)
            projection = mp

            val dm = resources.displayMetrics
            val w = if (pendingW > 0) pendingW else 1920
            val h = if (pendingH > 0) pendingH else 1080
            val fps = if (pendingFps > 0) pendingFps else 60
            val br = if (pendingBitrate > 0) pendingBitrate else 5_000_000
            targetBitrate = br
            currentBitrate = br

            val enc = ScreenEncoder(
                projection = mp,
                initialWidth = w,
                initialHeight = h,
                dpi = dm.densityDpi,
                initialFps = fps,
                initialBitrate = br,
                onStopped = { stopCaptureToStandby() }
            ) { bytes, key, ptsUs ->
                stats.frames++; stats.bytes += bytes.size; if (key) stats.keyFrames++
                http.video.sendFrame(bytes, key, ptsUs)

                if (currentBitrate < targetBitrate && stats.frames % 60L == 0L) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastIdrRequestAt >= 3000L) {
                        val next = minOf(targetBitrate, (currentBitrate * 5) / 4 + 250_000)
                        currentBitrate = next
                        encoder?.setBitrate(next)
                        if (next == targetBitrate) {
                            idrBurstCount = 0
                            SessionLog.add("VIDEO bitrate restored to ${next / 1000} kbps")
                        }
                    }
                }
            }
            enc.start()
            encoder = enc
            stats = Stats(enc.width, enc.height)
            streaming = true
            http.audio.attachProjection(mp)
            enc.requestKeyFrame()
            SessionLog.add("STREAM active ${enc.width}x${enc.height}@${enc.fps} ${enc.bitrate / 1000} kbps")
        } catch (e: Exception) {
            SessionLog.add("CAPTURE start failed: $e")
            stopCaptureLocked(downgradeNotif = true)
        }
    }

    private fun applyStreamConfigLocked(reqW: Int, reqH: Int, reqFps: Int, reqBitrate: Int) {
        val enc = encoder ?: return
        if (reqW <= 0 || reqH <= 0) return
        val changed = enc.reconfigure(reqW, reqH, reqFps, reqBitrate)
        stats.width = enc.width
        stats.height = enc.height
        lastIdrAt = 0L
        if (changed) {
            SessionLog.add("VIDEO stream resized to ${enc.width}x${enc.height}@${enc.fps} ${enc.bitrate / 1000} kbps")
        } else {
            SessionLog.add("VIDEO bitrate set to ${enc.bitrate / 1000} kbps")
        }
    }

    private fun stopCaptureToStandby() = synchronized(captureLock) {
        if (encoder == null && projection == null && !streaming) return@synchronized
        stopCaptureLocked(downgradeNotif = true)
        SessionLog.add("TV HOST back to standby")
    }

    private fun stopCaptureLocked(downgradeNotif: Boolean) {
        streaming = false
        http.audio.detachProjection()
        http.video.clearClient()
        try { encoder?.stop() } catch (_: Exception) {}
        encoder = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        StreamSession.current = null
        stats = Stats(0, 0)
        if (downgradeNotif && running) {
            try { startForegroundCompat(withProjection = false) } catch (_: Exception) {}
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        encoder?.requestKeyFrame()
    }

    private fun startForegroundCompat(withProjection: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("host", "Sunshine TV", NotificationManager.IMPORTANCE_LOW))
        val text = if (withProjection) "Streaming Google TV to Moonlight" else "Standby — ready for Moonlight"
        val n = Notification.Builder(this, "host")
            .setContentTitle("Sunshine TV")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        val fgType = if (withProjection) {
            if (Build.VERSION.SDK_INT >= 34)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        }
        if (fgType != 0) startForeground(1, n, fgType) else startForeground(1, n)
    }

    private fun shutdown() {
        synchronized(captureLock) { stopCaptureLocked(downgradeNotif = false) }
        try { wifiLock?.release() } catch (_: Exception) {}
        wifiLock = null
        if (serversStarted) {
            http.stop()
            nsd.stop()
            serversStarted = false
        }
        running = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (running) shutdown()
        super.onDestroy()
    }

    class Stats(@Volatile var width: Int, @Volatile var height: Int) {
        @Volatile var frames = 0L
        @Volatile var keyFrames = 0L
        @Volatile var bytes = 0L
    }

    companion object {
        const val ACTION_STANDBY = "dev.sunshinemobile.tv.STANDBY"
        const val ACTION_START_CAPTURE = "dev.sunshinemobile.tv.START_CAPTURE"
        const val ACTION_CAPTURE_DENIED = "dev.sunshinemobile.tv.CAPTURE_DENIED"
        const val ACTION_STOP = "dev.sunshinemobile.tv.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val TAG = "HostService"
        @Volatile var running = false
        @Volatile var streaming = false
        @Volatile var stats = Stats(0, 0)
    }
}
