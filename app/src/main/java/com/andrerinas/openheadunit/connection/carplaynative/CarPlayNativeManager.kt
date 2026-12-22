package com.andrerinas.openheadunit.connection.carplaynative

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight session gate & exit reason constants replacing open-headunit's bloated
 * multi-mode CarPlayNativeManager/ConnectionArbiter.
 */
interface BoxGate {
    fun begin(what: String, aaSessionLive: Boolean): Boolean
    fun end()
}

object SingleSessionBoxGate : BoxGate {
    private val active = AtomicBoolean(false)

    override fun begin(what: String, aaSessionLive: Boolean): Boolean {
        if (aaSessionLive) return false
        return active.compareAndSet(false, true)
    }

    override fun end() {
        active.set(false)
    }
}

object CarPlayNativeManager {
    const val USER_EXIT = "user_exit"
}
