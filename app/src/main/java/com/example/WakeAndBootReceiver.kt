package com.example

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Re-arms ProjectionDaemonService on boot or package update when Boot/ACC Auto is enabled.
 * Always delegates via ProjectionDaemonService.start() -> startForegroundService().
 */
class WakeAndBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        CockpitPrefs.init(context)
        if (!CockpitPrefs.bootAutoStart) return
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            ProjectionDaemonService.start(context)
        }
    }
}
