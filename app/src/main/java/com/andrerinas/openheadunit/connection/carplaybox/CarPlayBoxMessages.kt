package com.andrerinas.openheadunit.connection.carplaybox

/**
 * Minimal constants & canvas sizing helper extracted from open-headunit CarPlayBoxMessages
 * (all USB CarPlay Box/Dongle protocol code intentionally stripped for TS7).
 */
object CarPlayBoxMessages {
    const val AUDIO_TYPE_MIC = 3

    /**
     * Rounds display dimensions to even H.264 macroblock-friendly bounds.
     */
    fun openSize(displayWidth: Int, displayHeight: Int): Pair<Int, Int> {
        val w = (displayWidth.coerceAtLeast(320) / 2) * 2
        val h = (displayHeight.coerceAtLeast(240) / 2) * 2
        return w to h
    }
}
