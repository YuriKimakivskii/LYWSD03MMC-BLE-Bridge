package com.example.lywsdbridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val supportedAction = intent?.action in setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
        )
        if (!supportedAction) return

        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val autoStart = preferences.getBoolean(KEY_AUTO_START, true)
        if (!autoStart || !PermissionUtils.hasBlePermissions(context)) return

        val serviceIntent = Intent(context, BleBridgeService::class.java).apply {
            action = BleBridgeService.ACTION_START
        }

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
        }
    }

    companion object {
        const val PREFERENCES = "lywsd_bridge_settings"
        const val KEY_AUTO_START = "auto_start"
    }
}
