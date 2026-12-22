package com.example

import android.content.Context
import android.net.wifi.WifiManager
import android.provider.Settings

/**
 * 2-tier Android 8.1 (API 27) SoftAP capability probe and interface inspector.
 * Never launches Android Settings UI.
 * Tier 1: hidden setWifiApEnabled / startTethering (keeps fixed SSID SWIFT where allowed).
 * Tier 2: startLocalOnlyHotspot() fallback (pushes dynamic SSID/pass over BT iAP2/RFCOMM).
 */
object SoftApHelper {

    data class SoftApProbe(
        val tier1SetWifiApMethod: Boolean,
        val tier1StartTetheringMethod: Boolean,
        val tier2LocalOnlyAvailable: Boolean,
        val hasWriteSettings: Boolean,
        val is5GhzSupported: Boolean,
        val isP2pSupported: Boolean,
        val isWifiEnabled: Boolean,
        val summary: String
    )

    fun probe(context: Context): SoftApProbe {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val hasSetWifiAp = try {
            WifiManager::class.java.methods.any { it.name == "setWifiApEnabled" }
        } catch (_: Throwable) { false }

        val hasStartTethering = try {
            val cm = Class.forName("android.net.ConnectivityManager")
            cm.methods.any { it.name == "startTethering" }
        } catch (_: Throwable) { false }

        val hasLocalOnly = try {
            WifiManager::class.java.methods.any { it.name == "startLocalOnlyHotspot" }
        } catch (_: Throwable) { false }

        val writeSettings = try {
            Settings.System.canWrite(context)
        } catch (_: Throwable) { false }

        val fiveGhz = try { wm?.is5GHzBandSupported == true } catch (_: Throwable) { false }
        val p2p = try { wm?.isP2pSupported == true } catch (_: Throwable) { false }
        val wifiOn = try { wm?.isWifiEnabled == true } catch (_: Throwable) { false }

        val tierLabel = when {
            hasSetWifiAp && writeSettings -> "Tier 1 SUPPORTED (Fixed ${CockpitPrefs.hotspotSsid})"
            hasSetWifiAp && !writeSettings -> "Tier 1 BLOCKED (no WRITE_SETTINGS) · Tier 2 ${if (hasLocalOnly) "SUPPORTED" else "BLOCKED"}"
            hasStartTethering -> "Tier 1 startTethering (perm req) · Tier 2 ${if (hasLocalOnly) "SUPPORTED" else "BLOCKED"}"
            hasLocalOnly -> "Tier 1 BLOCKED · Tier 2 LocalOnlyHotspot SUPPORTED"
            else -> "BLOCKED (No SoftAP API)"
        }

        return SoftApProbe(
            tier1SetWifiApMethod = hasSetWifiAp,
            tier1StartTetheringMethod = hasStartTethering,
            tier2LocalOnlyAvailable = hasLocalOnly,
            hasWriteSettings = writeSettings,
            is5GhzSupported = fiveGhz,
            isP2pSupported = p2p,
            isWifiEnabled = wifiOn,
            summary = tierLabel
        )
    }

    /**
     * Checks whether the device SoftAP is currently active via hidden getWifiApState().
     */
    fun isSoftApActive(context: Context): Boolean {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
        return try {
            val m = wm.javaClass.getMethod("isWifiApEnabled")
            (m.invoke(wm) as? Boolean) ?: false
        } catch (_: Throwable) {
            false
        }
    }
}
