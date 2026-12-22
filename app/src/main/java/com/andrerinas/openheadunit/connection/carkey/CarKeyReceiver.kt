package com.andrerinas.openheadunit.connection.carkey

import android.content.Context

/**
 * Minimal interface for Topway TS7 steering wheel & panel key receiver.
 * All non-Topway vendor receivers (BYD, FYT, Dongfeng, Dynavin, Ola, QF, Roadrover)
 * are intentionally stripped for minimal APK & RAM footprint.
 */
interface CarKeyReceiver {
    val isSupported: Boolean
    val isSUNeeded: Boolean
    val isSessionScoped: Boolean
    fun register(context: Context)
    fun unregister(context: Context)
}
