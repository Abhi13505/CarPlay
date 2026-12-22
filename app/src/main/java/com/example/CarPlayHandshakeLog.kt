package com.example

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Thread-safe rolling ring buffer recording the last 100 timestamped CarPlay
 * connection events (iAP2, P2P IP, mDNS interface, RTSP requests, and errors).
 * Appended to CarPlay_TS7_SelfProbe.txt from DiagnosticsActivity.
 */
object CarPlayHandshakeLog {

    private const val MAX_ENTRIES = 100
    private val lock = Any()
    private val entries = ArrayDeque<String>(MAX_ENTRIES)
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile var lastAuthError: String? = null
        private set

    fun record(event: String) {
        val clean = event.replace('\n', ' ').replace('\r', ' ').trim()
        if (clean.isEmpty()) return
        val lower = clean.lowercase(Locale.US)
        if (lower.contains("auth failed") || lower.contains("auth-setup failed") ||
            lower.contains("pair-verify failed") || lower.contains("signer failed")
        ) {
            lastAuthError = clean
        }
        val stamp = synchronized(lock) { timeFormat.format(Date()) }
        val line = "$stamp | $clean"
        synchronized(lock) {
            if (entries.size >= MAX_ENTRIES) {
                entries.removeFirst()
            }
            entries.addLast(line)
        }
    }

    fun clearAuthError() {
        lastAuthError = null
    }

    fun snapshot(): List<String> = synchronized(lock) { entries.toList() }

    fun dump(): String = synchronized(lock) {
        if (entries.isEmpty()) {
            "(no CarPlay handshake events recorded yet)"
        } else {
            entries.joinToString("\n")
        }
    }
}
