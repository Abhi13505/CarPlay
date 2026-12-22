package com.example

import android.content.Context
import com.shilapi.xcertplay.network.CarHotspotStatus
import com.shilapi.xcertplay.network.ManualHotspotInterfaces
import com.shilapi.xcertplay.network.selectHotspotInterface
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Car Hotspot interface scanner built directly on DiPlay's real
 * [ManualHotspotInterfaces], [CarHotspotStatus], and [selectHotspotInterface].
 *
 * - Supports both 2.4 GHz and 5 GHz head unit hotspots (never requires 5 GHz Wi-Fi Direct).
 * - Scans real AP/tether interfaces (ap0, wlan1, softap0, swlan0, eth0.3).
 * - NEVER binds ordinary station Wi-Fi (wlan0) unless the platform itself reports wlan0 as AP.
 */
object HotspotInterfaceSelector {

    data class SelectedInterface(
        val name: String,
        val index: Int,
        val ipv4: Inet4Address?,
        val ipv6: Inet6Address?,
        val apEnabled: Boolean?
    ) {
        val primaryIp: String? get() = ipv4?.hostAddress ?: ipv6?.hostAddress?.substringBefore('%')
    }

    private val KNOWN_AP_PREFIXES = listOf("ap0", "ap1", "softap", "swlan", "wlan1", "wlan2", "eth0.3", "rndis", "bt-pan")

    fun isHotspotEnabled(context: Context): Boolean? = try {
        CarHotspotStatus.isEnabled(context)
    } catch (_: Throwable) {
        null
    }

    /**
     * Resolves the active head unit hotspot interface without misbinding station wlan0.
     */
    fun findHotspotInterface(context: Context): SelectedInterface? {
        val apEnabled = isHotspotEnabled(context)
        // 1. Primary path: DiPlay's real snapshot + platform tether evidence selector
        try {
            val snapshot = ManualHotspotInterfaces(context.applicationContext).use { it.sample() }
            val chosen = selectHotspotInterface(snapshot) { msg ->
                CockpitPrefs.hotLog("HotspotSelect", msg)
            }
            if (chosen != null) {
                val ni = NetworkInterface.getByName(chosen.name)
                val addrs = ni?.inetAddresses?.toList().orEmpty()
                val v4 = addrs.filterIsInstance<Inet4Address>().firstOrNull { !it.isLoopbackAddress }
                val v6 = addrs.filterIsInstance<Inet6Address>().firstOrNull { it.isLinkLocalAddress }
                return SelectedInterface(
                    name = chosen.name,
                    index = chosen.index,
                    ipv4 = v4,
                    ipv6 = v6,
                    apEnabled = snapshot.apEnabled
                )
            }
        } catch (_: Throwable) {
            // Fall through to safe prefix scan below (still strictly excluding station wlan0)
        }

        // 2. Fallback path: scan ONLY known AP/tethering interface names (never bare wlan0 unless AP state is confirmed)
        return try {
            val list = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            var candidate: SelectedInterface? = null
            for (iface in list) {
                if (iface.isLoopback || !iface.isUp) continue
                val n = iface.name.lowercase()
                val isKnownAp = KNOWN_AP_PREFIXES.any { n == it || n.startsWith(it) }
                if (!isKnownAp) continue
                val addrs = iface.inetAddresses?.toList().orEmpty()
                val v4 = addrs.filterIsInstance<Inet4Address>().firstOrNull { !it.isLoopbackAddress && !it.isMulticastAddress }
                val v6 = addrs.filterIsInstance<Inet6Address>().firstOrNull { it.isLinkLocalAddress }
                if (v4 != null || v6 != null) {
                    candidate = SelectedInterface(iface.name, iface.index, v4, v6, apEnabled)
                    if (v4 != null) return candidate
                }
            }
            candidate
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Convenience helper returning all usable non-loopback IPv4/IPv6 addresses for CarPlay mDNS/AirPlay.
     */
    fun getAllHotspotAddresses(context: Context): List<InetAddress> {
        val sel = findHotspotInterface(context) ?: return emptyList()
        return listOfNotNull(sel.ipv4, sel.ipv6)
    }
}
