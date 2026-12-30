package dev.sunshinemobile

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle

/*
 * Transparent trampoline activity launched on demand when Moonlight connects.
 * With ADB `appops set dev.sunshinemobile.tv PROJECT_MEDIA allow`, resolves immediately
 * without showing the confirmation dialog.
 */
class CaptureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val req = if (Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(req, REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                startForegroundService(
                    Intent(this, HostService::class.java)
                        .setAction(HostService.ACTION_START_CAPTURE)
                        .putExtra(HostService.EXTRA_CODE, resultCode)
                        .putExtra(HostService.EXTRA_DATA, data)
                )
            } else {
                startService(
                    Intent(this, HostService::class.java).setAction(HostService.ACTION_CAPTURE_DENIED)
                )
            }
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        private const val REQ_CAPTURE = 101
    }
}
