package com.example

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Surgical hidden Bluetooth Profile 11 (A2DP_SINK) disconnect/restore helper.
 * Persists the suppressed MAC synchronously to disk so crash/ACC-kill recovery
 * ALWAYS restores Profile 11 on next boot or daemon start.
 */
object Profile11Controller {
    const val PROFILE_A2DP_SINK = 11

    data class ProbeStatus(
        val available: Boolean,
        val detail: String,
        val pendingRecoveryMac: String
    )

    fun hasBluetoothConnectPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun probe(context: Context): ProbeStatus {
        val pendingMac = CockpitPrefs.suppressedP11Mac
        return try {
            val sinkClass = Class.forName("android.bluetooth.BluetoothA2dpSink")
            val hasDisconnect = sinkClass.methods.any { it.name == "disconnect" }
            val hasConnect = sinkClass.methods.any { it.name == "connect" }
            val adapter = BluetoothAdapter.getDefaultAdapter()
            val adapterState = when {
                adapter == null -> "No BT adapter"
                !hasBluetoothConnectPermission(context) -> "Missing BLUETOOTH_CONNECT"
                !adapter.isEnabled -> "BT disabled"
                else -> "BT ON"
            }
            val ok = hasDisconnect && hasConnect
            val statusWord = if (ok) "SUPPORTED" else "BLOCKED"
            ProbeStatus(
                available = ok,
                detail = "$statusWord (disc=$hasDisconnect conn=$hasConnect · $adapterState)",
                pendingRecoveryMac = pendingMac
            )
        } catch (e: Throwable) {
            ProbeStatus(
                available = false,
                detail = "BLOCKED (${e.javaClass.simpleName})",
                pendingRecoveryMac = pendingMac
            )
        }
    }

    /**
     * Disconnects Profile 11 (A2DP-Sink) ONLY for the actively projecting phone.
     * Writes MAC synchronously BEFORE calling disconnect() so crashes cannot leave it stuck.
     */
    fun disconnectActivePhone(context: Context, deviceMac: String, onDone: (Boolean, String) -> Unit) {
        if (!CockpitPrefs.profile11Suppress || CockpitPrefs.musicViaCarBt) {
            onDone(false, "Skipped (suppression disabled or Music-via-BT active)")
            return
        }
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null || !adapter.isEnabled || !hasBluetoothConnectPermission(context)) {
            onDone(false, "BT adapter unavailable or permission missing")
            return
        }
        try {
            val device = adapter.getRemoteDevice(deviceMac)
            CockpitPrefs.saveSuppressedP11MacSync(deviceMac)
            val ok = adapter.getProfileProxy(context.applicationContext, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                    var result = false
                    var msg = "Proxy connected"
                    try {
                        if (proxy != null) {
                            val method = proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java)
                            result = (method.invoke(proxy, device) as? Boolean) ?: false
                            msg = if (result) "Profile 11 disconnected for $deviceMac" else "Profile 11 disconnect returned false"
                        }
                    } catch (t: Throwable) {
                        msg = "Profile 11 disconnect failed: ${t.javaClass.simpleName}"
                    } finally {
                        try { adapter.closeProfileProxy(PROFILE_A2DP_SINK, proxy) } catch (_: Throwable) {}
                        onDone(result, msg)
                    }
                }

                override fun onServiceDisconnected(profile: Int) {}
            }, PROFILE_A2DP_SINK)
            if (!ok) {
                onDone(false, "getProfileProxy(11) returned false")
            }
        } catch (t: Throwable) {
            onDone(false, "Profile 11 error: ${t.javaClass.simpleName}")
        }
    }

    /**
     * Restores Profile 11 for the persisted MAC (called on disconnect, destroy, or crash recovery).
     */
    fun restorePendingIfAny(context: Context, onDone: ((Boolean, String) -> Unit)? = null) {
        val mac = CockpitPrefs.suppressedP11Mac
        if (mac.isBlank()) {
            onDone?.invoke(true, "No pending Profile 11 recovery")
            return
        }
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null || !adapter.isEnabled || !hasBluetoothConnectPermission(context)) {
            onDone?.invoke(false, "Waiting for BT to restore $mac")
            return
        }
        try {
            val device = adapter.getRemoteDevice(mac)
            val ok = adapter.getProfileProxy(context.applicationContext, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                    var result = false
                    var msg = ""
                    try {
                        if (proxy != null) {
                            val method = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                            result = (method.invoke(proxy, device) as? Boolean) ?: false
                            msg = if (result) "Restored Profile 11 for $mac" else "Restore returned false for $mac"
                        }
                    } catch (t: Throwable) {
                        msg = "Restore error: ${t.javaClass.simpleName}"
                    } finally {
                        if (result) {
                            CockpitPrefs.saveSuppressedP11MacSync("")
                        }
                        try { adapter.closeProfileProxy(PROFILE_A2DP_SINK, proxy) } catch (_: Throwable) {}
                        onDone?.invoke(result, msg)
                    }
                }

                override fun onServiceDisconnected(profile: Int) {}
            }, PROFILE_A2DP_SINK)
            if (!ok) {
                onDone?.invoke(false, "getProfileProxy(11) returned false during restore")
            }
        } catch (t: Throwable) {
            onDone?.invoke(false, "Restore exception: ${t.javaClass.simpleName}")
        }
    }
}
