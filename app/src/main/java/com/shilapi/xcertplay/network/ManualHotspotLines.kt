package com.shilapi.xcertplay.network

/**
 * Minimal diagnostic lines copied from DiPlay ManualHotspotManager.kt.
 */
object ManualHotspotLines {
    fun noWifiService(interfaceEntered: Boolean): String =
        "Manual hotspot wifiService=absent interfaceOverride=${if (interfaceEntered) "set" else "none"}"

    fun interfaceRequired(): String =
        "No hotspot interface found on this head unit. Turn on your car hotspot and retry."
}
