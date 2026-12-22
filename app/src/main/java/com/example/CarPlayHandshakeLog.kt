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

    private const val MAX_ENTRIES = 250
    private val lock = Any()
    private val entries = ArrayDeque<String>(MAX_ENTRIES)
    private val stickyStatus = LinkedHashMap<String, String>()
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
            classifySticky(lower)?.let { key -> stickyStatus[key] = line }
            if (entries.size >= MAX_ENTRIES) {
                entries.removeFirst()
            }
            entries.addLast(line)
        }
    }

    private fun classifySticky(lower: String): String? = when {
        lower.startsWith("airplay bound ") || lower.startsWith("airplay rtsp listening ") -> "airplay"
        lower.startsWith("airplay bind ") && "failed" in lower -> "airplay_err"
        lower.startsWith("mdns ipv4 join") -> "mdns_v4"
        lower.startsWith("mdns ipv6 join") -> "mdns_v6"
        lower.startsWith("mdns ipv4 send") -> "mdns_v4_tx"
        lower.startsWith("mdns ipv6 send") -> "mdns_v6_tx"
        lower.startsWith("mdns rx ") -> "mdns_rx"
        lower.startsWith("nsdmanager ") -> "nsd"
        lower.startsWith("multicastlock ") -> "multicast"
        lower.startsWith("reusing existing wi-fi direct") || lower.startsWith("hotspot interface ready") -> "wifi"
        else -> null
    }

    fun clearAuthError() {
        lastAuthError = null
    }

    fun snapshot(): List<String> = synchronized(lock) { entries.toList() }

    fun dump(): String = synchronized(lock) {
        if (entries.isEmpty() && stickyStatus.isEmpty()) {
            "(no CarPlay handshake events recorded yet)"
        } else {
            buildString {
                if (stickyStatus.isNotEmpty()) {
                    appendLine("--- Startup State ---")
                    stickyStatus.values.forEach { appendLine(it) }
                    appendLine("--- Recent Events ---")
                }
                append(entries.joinToString("\n"))
            }
        }
    }
}
