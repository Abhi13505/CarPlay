package com.example

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor

/**
 * Declared local VpnService hook for Milestone 2 (DiPlay wired Apple CarPlay USB NCM networking).
 * Intentionally does not fabricate/mock tunnel traffic in Milestone 1.
 */
class CarPlayVpnService : VpnService() {

    private var tunnelInterface: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Real USB NCM TUN bridging is wired in Milestone 2 alongside shihabal3amri/DiPlay.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try { tunnelInterface?.close() } catch (_: Throwable) {}
        tunnelInterface = null
        super.onDestroy()
    }
}
