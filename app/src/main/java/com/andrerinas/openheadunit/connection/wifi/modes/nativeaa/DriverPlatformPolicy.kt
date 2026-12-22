package com.andrerinas.openheadunit.connection.wifi.modes.nativeaa

/**
 * Minimal policies referenced by CarPlayWirelessManager (stripped from bloat).
 */
object DriverPlatformPolicy {
    fun shouldDeferCarPlay(promptHeld: Boolean, nowMs: Long, holdUntilMs: Long): Boolean =
        promptHeld && nowMs < holdUntilMs
}

object NativeDriverSelectionPolicy {
    const val CHOSEN_EXCLUSIVE_MS = 15_000L
}
