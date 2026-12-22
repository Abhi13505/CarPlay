package com.shilapi.xcertplay.orchestration

/**
 * Minimal failure cause enum matching DiPlay ManualHotspotReadiness contract.
 */
enum class ConnectionFailureCause(val userMessage: String) {
    HOTSPOT_NOT_READY("Car hotspot is not turned on yet"),
    HOTSPOT_INTERFACE_MISSING("Could not find the car hotspot network interface"),
    HOTSPOT_INTERFACE_REQUIRED("Turn on your car hotspot and try again"),
    HOTSPOT_INTERFACE_NOT_FOUND("Could not find the car hotspot network interface"),
    CAR_HOTSPOT_DETAILS_DIFFER("Hotspot name or password does not match"),
    CANCELLED("Connection cancelled"),
    WIFI_UNAVAILABLE("Wi-Fi is unavailable on this head unit"),
    TIMEOUT("Timed out waiting for the hotspot network")
}

class ConnectionFailure(val causeType: ConnectionFailureCause, message: String) : Exception(message)
