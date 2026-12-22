package com.andrerinas.openheadunit.utils

import android.bluetooth.BluetoothAdapter
import android.content.Context

/**
 * Lightweight Bluetooth MAC helper referenced by CarPlayWirelessManager.
 */
object BluetoothHelper {
    @Suppress("HardwareIds", "MissingPermission")
    fun getBluetoothMacAddress(context: Context): String? {
        return try {
            val adapter = BluetoothAdapter.getDefaultAdapter() ?: return null
            val addr = adapter.address
            if (addr.isNullOrBlank() || addr == "02:00:00:00:00:00") null else addr
        } catch (_: Throwable) {
            null
        }
    }
}
