package com.example

import java.util.Calendar
import java.util.TimeZone

/**
 * Zero-GPS solar day/night estimator using local timezone meridian approximation.
 * Avoids waking weak TS7 GPS hardware just to toggle CarPlay/AA dark mode.
 */
object SolarDayNightCalculator {

    fun isNightNow(nowMillis: Long = System.currentTimeMillis()): Boolean {
        val cal = Calendar.getInstance(TimeZone.getDefault())
        cal.timeInMillis = nowMillis
        val hour = cal.get(Calendar.HOUR_OF_DAY) + cal.get(Calendar.MINUTE) / 60f
        val dayOfYear = cal.get(Calendar.DAY_OF_YEAR)

        // Seasonal sunrise/sunset shift (approximate mid-latitude curve without GPS)
        val winterOffset = kotlin.math.cos((dayOfYear - 172) * 2.0 * Math.PI / 365.0).toFloat()
        val sunrise = (6.3f - 0.7f * winterOffset).coerceIn(5.2f, 7.5f)
        val sunset = (18.4f + 0.9f * winterOffset).coerceIn(17.0f, 20.0f)

        return hour < sunrise || hour >= sunset
    }

    fun resolveDarkMode(mode: Int): Boolean = when (mode) {
        CockpitPrefs.THEME_ALWAYS_DARK -> true
        CockpitPrefs.THEME_ALWAYS_LIGHT -> false
        else -> isNightNow()
    }

    fun statusText(mode: Int): String = when (mode) {
        CockpitPrefs.THEME_ALWAYS_DARK -> "Dark (Forced)"
        CockpitPrefs.THEME_ALWAYS_LIGHT -> "Light (Forced)"
        else -> if (isNightNow()) "Dark (Solar)" else "Light (Solar)"
    }
}
