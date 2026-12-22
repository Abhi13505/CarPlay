package com.andrerinas.openheadunit.utils

/**
 * Minimal DisplaySizePreset holder referenced by open-headunit CarPlayNativeOptions & CarPlayDpiPolicy.
 */
object SystemOptimizer {
    enum class DisplaySizePreset(val diagonalInch: Float) {
        INCH_7(7.0f),
        INCH_8(8.0f),
        INCH_9(9.0f),
        INCH_10(10.1f)
    }
}
