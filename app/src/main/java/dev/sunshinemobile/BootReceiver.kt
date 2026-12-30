package dev.sunshinemobile

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/* Starts Sunshine TV in low-power standby mode automatically when Google TV boots. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON"
        ) {
            try {
                context.startForegroundService(
                    Intent(context, HostService::class.java).setAction(HostService.ACTION_STANDBY)
                )
            } catch (e: Exception) {
                Log.e("BootReceiver", "Failed to start standby host on boot", e)
            }
        }
    }
}
