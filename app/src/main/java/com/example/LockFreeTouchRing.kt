package com.example

import java.util.concurrent.atomic.AtomicInteger

/**
 * Zero-allocation single-producer / single-consumer primitive ring buffer for touch events.
 * Scales SurfaceView touch coordinates directly to negotiated CarPlay/AA resolution
 * without allocating objects on the UI thread.
 */
class LockFreeTouchRing(capacityPow2: Int = 64) {
    init {
        require(capacityPow2 > 0 && (capacityPow2 and (capacityPow2 - 1)) == 0) {
            "Capacity must be a power of 2"
        }
    }

    private val mask = capacityPow2 - 1
    private val head = AtomicInteger(0)
    private val tail = AtomicInteger(0)

    private val actions = IntArray(capacityPow2)
    private val pointerIds = IntArray(capacityPow2)
    private val xs = FloatArray(capacityPow2)
    private val ys = FloatArray(capacityPow2)
    private val timestampsNs = LongArray(capacityPow2)

    @Volatile var lastScaledX: Int = -1
    @Volatile var lastScaledY: Int = -1
    @Volatile var droppedEvents: Int = 0
    @Volatile var totalEvents: Int = 0

    fun enqueue(
        action: Int,
        pointerId: Int,
        rawX: Float,
        rawY: Float,
        surfaceW: Int,
        surfaceH: Int,
        targetW: Int,
        targetH: Int,
        timestampNs: Long
    ): Boolean {
        if (surfaceW <= 0 || surfaceH <= 0) return false
        val sx = (rawX * targetW / surfaceW).coerceIn(0f, (targetW - 1).toFloat())
        val sy = (rawY * targetH / surfaceH).coerceIn(0f, (targetH - 1).toFloat())

        val h = head.get()
        val t = tail.get()
        if (h - t > mask) {
            droppedEvents++
            return false
        }
        val idx = h and mask
        actions[idx] = action
        pointerIds[idx] = pointerId
        xs[idx] = sx
        ys[idx] = sy
        timestampsNs[idx] = timestampNs
        head.lazySet(h + 1)

        lastScaledX = sx.toInt()
        lastScaledY = sy.toInt()
        totalEvents++
        return true
    }

    fun drain(onEvent: (action: Int, pointerId: Int, x: Float, y: Float, tsNs: Long) -> Unit): Int {
        var count = 0
        while (true) {
            val t = tail.get()
            if (t == head.get()) break
            val idx = t and mask
            onEvent(actions[idx], pointerIds[idx], xs[idx], ys[idx], timestampsNs[idx])
            tail.lazySet(t + 1)
            count++
        }
        return count
    }
}
