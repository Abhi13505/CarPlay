package com.andrerinas.openheadunit.utils

/**
 * Minimal byte conversion helpers used by open-headunit aap/protocol/messages.
 */
object Utils {
    @JvmStatic
    fun intToBytes(value: Int, size: Int, target: ByteArray) {
        var v = value
        for (i in size - 1 downTo 0) {
            target[i] = (v and 0xFF).toByte()
            v = v ushr 8
        }
    }

    @JvmStatic
    fun intToBytes(value: Int, size: Int, offset: Int, target: ByteArray) {
        for (i in 0 until size) {
            target[offset + size - 1 - i] = ((value ushr (i * 8)) and 0xFF).toByte()
        }
    }

    @JvmStatic
    fun bytesToInt(bytes: ByteArray, offset: Int, size: Int): Int {
        var out = 0
        for (i in 0 until size) {
            out = (out shl 8) or (bytes[offset + i].toInt() and 0xFF)
        }
        return out
    }

    @JvmStatic
    fun bytesToHex(bytes: ByteArray): String {
        val hex = "0123456789ABCDEF"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }
}
