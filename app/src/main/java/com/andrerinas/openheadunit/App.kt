package com.andrerinas.openheadunit

import android.content.Context

/**
 * Minimal App shim so open-headunit CarPlayWirelessManager compiles without importing
 * open-headunit's giant Application class.
 */
object App {
    data class MinimalSettings(val bluetoothAddress: String = "")
    data class Container(val settings: MinimalSettings = MinimalSettings())
    fun provide(context: Context): Container = Container()
}
