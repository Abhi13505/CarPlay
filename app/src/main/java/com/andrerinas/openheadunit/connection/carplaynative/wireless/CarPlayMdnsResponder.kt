package com.andrerinas.openheadunit.connection.carplaynative.wireless

import com.andrerinas.openheadunit.utils.AppLog
import com.example.CarPlayHandshakeLog
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-Kotlin mDNS / Bonjour responder for Wireless CarPlay (UDP 5353, 224.0.0.251 / ff02::fb).
 *
 * - Explicitly binds multicast join & egress to the active hotspot / Wi-Fi Direct interface
 *   (`p2p0`, `ap0`, `wlan1`, `softap0` — NEVER `wlan0` when a P2P/hotspot interface is active).
 * - Advertises BOTH `_airplay._tcp.local` AND `_carplay-ctrl._tcp.local` with PTR + SRV + TXT,
 *   including BOTH IPv4 `A` AND IPv6 link-local `AAAA` (`fe80::...`) records matching the RTSP port
 *   and device ID / MAC used in Bluetooth iAP2.
 */
class CarPlayMdnsResponder(
    private val config: Config,
    private val bindAddress: Inet4Address,
    private val interfaceName: String? = null,
    private val ipv6LinkLocal: Inet6Address? = null,
    private val onPhoneService: (PhoneService) -> Unit = {},
) : Closeable {

    data class Config(
        val displayName: String,
        val deviceIdMac: String,
        val model: String,
        val pairingId: String,
        val publicKeyHex: String,
        val airPlayPort: Int = 7000,
        val sourceVersion: String = "320.17",
        val features: String = "0x4c140380,0x61",
        val flags: String = "0x4",
    )

    data class PhoneService(
        val instanceName: String,
        val hostName: String,
        val port: Int,
        val address: InetAddress,
    )

    val serviceType: String = SERVICE_TYPE
    val instanceName: String
    val ctrlInstanceName: String
    val hostName: String

    @Volatile var boundInterfaceName: String = interfaceName.orEmpty()
        private set
    @Volatile var advertisedIpv6: Inet6Address? = ipv6LinkLocal
        private set

    private val running = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private var socket: MulticastSocket? = null
    private var thread: Thread? = null
    private var targetIface: NetworkInterface? = null
    private val reannounceFlag = AtomicBoolean(false)

    private var seenInstance: String? = null
    private var seenHost: String? = null
    private var seenPort: Int = 0
    private var seenAddress: InetAddress? = null
    @Volatile var discoveredPhone: PhoneService? = null
        private set

    init {
        val cleanName = config.displayName.replace('.', ' ').trim().take(60).ifEmpty { "CarPlay" }
        instanceName = "$cleanName.$SERVICE_TYPE"
        ctrlInstanceName = "$cleanName.$CARPLAY_CTRL_TYPE"
        val cleanMac = config.deviceIdMac.replace(":", "").replace("-", "").uppercase(Locale.ROOT)
        hostName = "OHU-$cleanMac.local"
    }

    @Throws(IOException::class)
    fun start() {
        check(!closed.get() && running.compareAndSet(false, true)) { "CarPlayMdnsResponder is single use" }
        val iface = resolveTargetInterface()
        targetIface = iface
        boundInterfaceName = iface?.name ?: (interfaceName ?: "unknown")
        if (advertisedIpv6 == null && iface != null) {
            advertisedIpv6 = findLinkLocalIpv6(iface)
        }

        val sock = MulticastSocket(null).apply {
            reuseAddress = true
            runCatching { broadcast = true }
            bind(InetSocketAddress(MDNS_PORT))
            soTimeout = RECV_TIMEOUT_MS
            timeToLive = 255
        }
        try {
            if (iface != null) {
                sock.networkInterface = iface
                sock.joinGroup(InetSocketAddress(MDNS_GROUP, MDNS_PORT), iface)
                CarPlayHandshakeLog.record(
                    "mDNS joined 224.0.0.251:5353 on ${iface.name} (IPv4=${bindAddress.hostAddress}, IPv6=${shortIpv6(advertisedIpv6)}, port=${config.airPlayPort}, id=${config.deviceIdMac})"
                )
            } else {
                sock.joinGroup(MDNS_GROUP)
                CarPlayHandshakeLog.record(
                    "mDNS joined default interface (WARN: no matching hotspot/p2p iface for ${bindAddress.hostAddress})"
                )
            }
            // Best-effort IPv6 multicast group join on dual-stack sockets (never fatal on API 27).
            if (iface != null && advertisedIpv6 != null) {
                runCatching {
                    sock.joinGroup(InetSocketAddress(MDNS_GROUP_V6, MDNS_PORT), iface)
                    CarPlayHandshakeLog.record("mDNS also joined ff02::fb:5353 on ${iface.name}")
                }
            }
        } catch (e: Exception) {
            val msg = "mDNS joinGroup failed on ${iface?.name ?: "default"} (${e.javaClass.simpleName}: ${e.message})"
            AppLog.w("CarPlayWireless: $msg")
            CarPlayHandshakeLog.record(msg)
        }
        socket = sock
        thread = Thread({ runLoop(sock) }, "carplay-mdns").apply { isDaemon = true; start() }
    }

    /** Resets cached phone discovery state (e.g. after a session ends so reconnects can rediscover). */
    fun resetDiscovery() {
        discoveredPhone = null
        seenInstance = null
        seenHost = null
        seenPort = 0
        seenAddress = null
    }

    /** Immediately blasts a fresh mDNS announcement burst on the bound interface. */
    fun reannounceNow() {
        reannounceFlag.set(true)
        val sock = socket ?: return
        if (!running.get() || closed.get()) return
        Thread({
            val announce = buildAnnouncement(ttlSeconds = DEFAULT_TTL)
            sendPacket(sock, announce)
            CarPlayHandshakeLog.record(
                "mDNS re-announced _airplay & _carplay-ctrl on ${boundInterfaceName.ifBlank { "iface" }} (v4=${bindAddress.hostAddress}, v6=${shortIpv6(advertisedIpv6)}, port=${config.airPlayPort})"
            )
        }, "carplay-mdns-reannounce").apply { isDaemon = true; start() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        running.set(false)
        val sock = socket
        socket = null
        if (sock != null) {
            runCatching { sendPacket(sock, buildAnnouncement(ttlSeconds = 0)) }
            runCatching { sock.close() }
        }
        thread?.let { if (it !== Thread.currentThread()) runCatching { it.join(1000) } }
        thread = null
        CarPlayHandshakeLog.record("mDNS stopped ($boundInterfaceName)")
    }

    private fun resolveTargetInterface(): NetworkInterface? {
        val all = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull().orEmpty()
        // 1. Explicit interface name if requested and NOT wlan0
        val req = interfaceName?.trim().orEmpty()
        if (req.isNotEmpty() && !req.equals("wlan0", ignoreCase = true)) {
            all.firstOrNull { it.name.equals(req, ignoreCase = true) && isUsable(it) }?.let { return it }
        }
        // 2. Interface owning bindAddress (preferring p2p0/ap0/wlan1/softap0, never wlan0 if alternative exists)
        val byAddr = runCatching { NetworkInterface.getByInetAddress(bindAddress) }.getOrNull()
        if (byAddr != null && !byAddr.name.equals("wlan0", ignoreCase = true)) {
            return byAddr
        }
        // 3. Scan priority hotspot / P2P interfaces explicitly (NEVER wlan0)
        for (prefix in PREFERRED_IFACE_PREFIXES) {
            val match = all.firstOrNull {
                val n = it.name.lowercase(Locale.ROOT)
                n != "wlan0" && isUsable(it) && (n == prefix || n.startsWith(prefix))
            }
            if (match != null) return match
        }
        // 4. Last resort if nothing else matched
        return byAddr
    }

    private fun isUsable(iface: NetworkInterface): Boolean =
        runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)

    private fun runLoop(sock: MulticastSocket) {
        val announce = buildAnnouncement(ttlSeconds = DEFAULT_TTL)
        val phoneQuery = buildPtrQuery(CARPLAY_CTRL_TYPE)
        sendPacket(sock, announce)
        sendPacket(sock, phoneQuery)
        var lastAnnounceMs = System.currentTimeMillis()
        var lastQueryMs = lastAnnounceMs
        var initialBurst = 4
        val buf = ByteArray(4096)
        val packet = DatagramPacket(buf, buf.size)
        while (running.get()) {
            val now = System.currentTimeMillis()
            val forced = reannounceFlag.compareAndSet(true, false)
            val interval = if (initialBurst > 0) 1000L else ANNOUNCE_INTERVAL_MS
            if (forced || now - lastAnnounceMs >= interval) {
                sendPacket(sock, announce)
                lastAnnounceMs = now
                if (!forced && initialBurst > 0) initialBurst--
            }
            if (discoveredPhone == null && now - lastQueryMs >= 3_000L) {
                sendPacket(sock, phoneQuery)
                lastQueryMs = now
            }
            packet.length = buf.size
            try {
                sock.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: IOException) {
                break
            }
            if (packet.length < 12) continue
            val data = buf.copyOf(packet.length)
            handleDatagram(data, sock, announce)
        }
    }

    /** Exposed internally for JVM unit testing without opening a multicast socket. */
    internal fun handleDatagram(data: ByteArray, sock: MulticastSocket? = null, cachedAnnouncement: ByteArray? = null): Boolean {
        if (data.size < 12) return false
        val flags = readU16(data, 2)
        val isResponse = (flags and 0x8000) != 0
        if (isResponse) {
            parsePhoneRecords(data)
            return false
        }
        val matched = matchesOurQuery(data)
        if (matched) {
            if (sock != null) {
                sendPacket(sock, cachedAnnouncement ?: buildAnnouncement(ttlSeconds = DEFAULT_TTL))
            }
            return true
        }
        return false
    }

    /**
     * Builds the mDNS response packet advertising:
     * - PTR _airplay._tcp.local -> <instance>._airplay._tcp.local
     * - PTR _carplay-ctrl._tcp.local -> <ctrlInstance>._carplay-ctrl._tcp.local
     * - SRV + TXT for both services (exact RTSP port + deviceid/MAC + pk + pi)
     * - A <hostName> -> IPv4 (e.g. 192.168.49.1)
     * - AAAA <hostName> -> IPv6 link-local (fe80::..., 16 bytes) when available
     */
    internal fun buildAnnouncement(ttlSeconds: Int = DEFAULT_TTL): ByteArray {
        val v6 = advertisedIpv6
        val v6Bytes = v6?.address?.takeIf { it.size == 16 }
        val additionalCount = 5 + if (v6Bytes != null) 1 else 0

        val out = ByteArrayOutputStream(1024)
        // Header: ID=0, Flags=0x8400 (QR=1, AA=1), QDCOUNT=0, ANCOUNT=2, NSCOUNT=0, ARCOUNT=additionalCount
        writeU16(out, 0)
        writeU16(out, 0x8400)
        writeU16(out, 0)
        writeU16(out, 2)
        writeU16(out, 0)
        writeU16(out, additionalCount)

        // Answer 1: PTR _airplay._tcp.local -> <instance>._airplay._tcp.local
        val instanceWire = encodeName(instanceName)
        writeRecord(out, SERVICE_TYPE, TYPE_PTR, cacheFlush = false, ttlSeconds = ttlSeconds, rdata = instanceWire)

        // Answer 2: PTR _carplay-ctrl._tcp.local -> <ctrlInstance>._carplay-ctrl._tcp.local
        val ctrlInstanceWire = encodeName(ctrlInstanceName)
        writeRecord(out, CARPLAY_CTRL_TYPE, TYPE_PTR, cacheFlush = false, ttlSeconds = ttlSeconds, rdata = ctrlInstanceWire)

        val srvData = ByteArrayOutputStream().apply {
            writeU16(this, 0) // priority
            writeU16(this, 0) // weight
            writeU16(this, config.airPlayPort)
            write(encodeName(hostName))
        }.toByteArray()

        val txtEntries = buildList {
            add("deviceid=${config.deviceIdMac}")
            add("features=${config.features}")
            add("model=${config.model}")
            add("protovers=1.0")
            add("flags=${config.flags}")
            add("pi=${config.pairingId}")
            add("srcvers=${config.sourceVersion}")
            if (config.publicKeyHex.isNotEmpty()) add("pk=${config.publicKeyHex}")
        }
        val txtData = ByteArrayOutputStream().apply {
            for (entry in txtEntries) {
                val bytes = entry.toByteArray(Charsets.UTF_8)
                val len = bytes.size.coerceAtMost(255)
                write(len)
                write(bytes, 0, len)
            }
        }.toByteArray()

        // Additional 1 & 2: SRV + TXT for _airplay._tcp.local
        writeRecord(out, instanceName, TYPE_SRV, cacheFlush = true, ttlSeconds = ttlSeconds, rdata = srvData)
        writeRecord(out, instanceName, TYPE_TXT, cacheFlush = true, ttlSeconds = ttlSeconds, rdata = txtData)

        // Additional 3 & 4: SRV + TXT for _carplay-ctrl._tcp.local
        writeRecord(out, ctrlInstanceName, TYPE_SRV, cacheFlush = true, ttlSeconds = ttlSeconds, rdata = srvData)
        writeRecord(out, ctrlInstanceName, TYPE_TXT, cacheFlush = true, ttlSeconds = ttlSeconds, rdata = txtData)

        // Additional 5: A <hostName> -> IPv4 bindAddress
        writeRecord(out, hostName, TYPE_A, cacheFlush = true, ttlSeconds = ttlSeconds, rdata = bindAddress.address)

        // Additional 6: AAAA <hostName> -> IPv6 link-local (fe80::...)
        if (v6Bytes != null) {
            writeRecord(out, hostName, TYPE_AAAA, cacheFlush = true, ttlSeconds = ttlSeconds, rdata = v6Bytes)
        }

        return out.toByteArray()
    }

    internal fun matchesOurQuery(data: ByteArray): Boolean {
        val qdCount = readU16(data, 4)
        var pos = 12
        repeat(qdCount) {
            if (pos >= data.size) return false
            val (name, nextPos) = decodeName(data, pos)
            if (nextPos < 0 || nextPos + 4 > data.size) return false
            pos = nextPos + 4
            if (name.equals(SERVICE_TYPE, ignoreCase = true) ||
                name.equals(CARPLAY_CTRL_TYPE, ignoreCase = true) ||
                name.equals(instanceName, ignoreCase = true) ||
                name.equals(ctrlInstanceName, ignoreCase = true) ||
                name.equals(hostName, ignoreCase = true) ||
                name.equals(DNS_SD_SERVICES, ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    internal fun parsePhoneRecords(data: ByteArray) {
        val qdCount = readU16(data, 4)
        val anCount = readU16(data, 6)
        val nsCount = readU16(data, 8)
        val arCount = readU16(data, 10)
        var pos = 12
        repeat(qdCount) {
            if (pos >= data.size) return
            val (_, next) = decodeName(data, pos)
            if (next < 0 || next + 4 > data.size) return
            pos = next + 4
        }
        val totalRr = anCount + nsCount + arCount
        val aRecords = HashMap<String, InetAddress>()
        repeat(totalRr) {
            if (pos >= data.size) return
            val (rrName, afterName) = decodeName(data, pos)
            if (afterName < 0 || afterName + 10 > data.size) return
            val rrType = readU16(data, afterName)
            val rdLen = readU16(data, afterName + 8)
            val rdataStart = afterName + 10
            if (rdataStart + rdLen > data.size) return
            if (rrType == TYPE_SRV && rdLen >= 6 && rrName.endsWith(CARPLAY_CTRL_SUFFIX, ignoreCase = true) &&
                !rrName.equals(ctrlInstanceName, ignoreCase = true)
            ) {
                val port = readU16(data, rdataStart + 4)
                val (targetHost, _) = decodeName(data, rdataStart + 6)
                seenInstance = rrName
                seenHost = targetHost
                seenPort = port
            } else if (rrType == TYPE_A && rdLen == 4) {
                aRecords[rrName.lowercase(Locale.ROOT)] = InetAddress.getByAddress(data.copyOfRange(rdataStart, rdataStart + 4))
            } else if (rrType == TYPE_AAAA && rdLen == 16) {
                val key = rrName.lowercase(Locale.ROOT)
                if (!aRecords.containsKey(key)) {
                    aRecords[key] = InetAddress.getByAddress(data.copyOfRange(rdataStart, rdataStart + 16))
                }
            }
            pos = rdataStart + rdLen
        }
        val host = seenHost ?: return
        aRecords[host.lowercase(Locale.ROOT)]?.let { seenAddress = it }
        val addr = seenAddress ?: return
        if (discoveredPhone == null && seenPort > 0) {
            val found = PhoneService(seenInstance ?: "", host, seenPort, addr)
            discoveredPhone = found
            val msg = "mDNS discovered ${found.instanceName} at ${addr.hostAddress}:${found.port}"
            AppLog.i("CarPlayWireless: $msg")
            CarPlayHandshakeLog.record(msg)
            onPhoneService(found)
        }
    }

    private fun buildPtrQuery(service: String): ByteArray {
        val out = ByteArrayOutputStream(64)
        writeU16(out, 0)
        writeU16(out, 0) // standard query
        writeU16(out, 1) // QDCOUNT = 1
        writeU16(out, 0)
        writeU16(out, 0)
        writeU16(out, 0)
        out.write(encodeName(service))
        writeU16(out, TYPE_PTR)
        writeU16(out, CLASS_IN)
        return out.toByteArray()
    }

    private fun sendPacket(sock: MulticastSocket, bytes: ByteArray) {
        try {
            targetIface?.let { runCatching { sock.networkInterface = it } }
            sock.send(DatagramPacket(bytes, bytes.size, InetSocketAddress(MDNS_GROUP, MDNS_PORT)))
        } catch (e: Exception) {
            if (running.get()) {
                val msg = "mDNS send failed on $boundInterfaceName (${e.message})"
                AppLog.w("CarPlayWireless: $msg")
                CarPlayHandshakeLog.record(msg)
            }
        }
    }

    companion object {
        const val SERVICE_TYPE = "_airplay._tcp.local"
        const val CARPLAY_CTRL_TYPE = "_carplay-ctrl._tcp.local"
        private const val DNS_SD_SERVICES = "_services._dns-sd._udp.local"
        private const val CARPLAY_CTRL_SUFFIX = "._carplay-ctrl._tcp.local"
        private const val MDNS_PORT = 5353
        private const val DEFAULT_TTL = 120
        private const val RECV_TIMEOUT_MS = 500
        private const val ANNOUNCE_INTERVAL_MS = 5_000L

        private const val TYPE_A = 1
        private const val TYPE_PTR = 12
        private const val TYPE_TXT = 16
        private const val TYPE_AAAA = 28
        private const val TYPE_SRV = 33
        private const val CLASS_IN = 1
        private const val CLASS_CACHE_FLUSH = 0x8001

        private val PREFERRED_IFACE_PREFIXES = listOf("p2p", "ap", "softap", "swlan", "wlan1", "eth0.3")
        private val MDNS_GROUP: InetAddress = InetAddress.getByName("224.0.0.251")
        private val MDNS_GROUP_V6: InetAddress = InetAddress.getByName("ff02::fb")

        fun findLinkLocalIpv6(iface: NetworkInterface?): Inet6Address? {
            iface ?: return null
            return runCatching {
                iface.inetAddresses.toList()
                    .filterIsInstance<Inet6Address>()
                    .firstOrNull { it.isLinkLocalAddress && !it.isLoopbackAddress }
            }.getOrNull()
        }

        private fun shortIpv6(addr: Inet6Address?): String =
            addr?.hostAddress?.substringBefore('%') ?: "none"

        internal fun encodeName(name: String): ByteArray {
            val out = ByteArrayOutputStream()
            for (label in name.split('.')) {
                if (label.isEmpty()) continue
                val bytes = label.toByteArray(Charsets.UTF_8)
                val len = bytes.size.coerceAtMost(63)
                out.write(len)
                out.write(bytes, 0, len)
            }
            out.write(0)
            return out.toByteArray()
        }

        internal fun decodeName(data: ByteArray, start: Int): Pair<String, Int> {
            val sb = StringBuilder()
            var pos = start
            var resumePos = -1
            var jumps = 0
            while (pos < data.size && jumps < 16) {
                val len = data[pos].toInt() and 0xff
                if (len == 0) {
                    if (resumePos < 0) resumePos = pos + 1
                    break
                }
                if ((len and 0xc0) == 0xc0) {
                    if (pos + 1 >= data.size) return "" to -1
                    if (resumePos < 0) resumePos = pos + 2
                    pos = ((len and 0x3f) shl 8) or (data[pos + 1].toInt() and 0xff)
                    jumps++
                } else {
                    if (pos + 1 + len > data.size) return "" to -1
                    if (sb.isNotEmpty()) sb.append('.')
                    sb.append(String(data, pos + 1, len, Charsets.UTF_8))
                    pos += 1 + len
                }
            }
            return sb.toString() to resumePos
        }

        private fun writeRecord(
            out: ByteArrayOutputStream,
            name: String,
            type: Int,
            cacheFlush: Boolean,
            ttlSeconds: Int,
            rdata: ByteArray,
        ) {
            out.write(encodeName(name))
            writeU16(out, type)
            writeU16(out, if (cacheFlush) CLASS_CACHE_FLUSH else CLASS_IN)
            writeU32(out, ttlSeconds)
            writeU16(out, rdata.size)
            out.write(rdata)
        }

        private fun writeU16(out: ByteArrayOutputStream, v: Int) {
            out.write((v ushr 8) and 0xff)
            out.write(v and 0xff)
        }

        private fun writeU32(out: ByteArrayOutputStream, v: Int) {
            out.write((v ushr 24) and 0xff)
            out.write((v ushr 16) and 0xff)
            out.write((v ushr 8) and 0xff)
            out.write(v and 0xff)
        }

        private fun readU16(data: ByteArray, off: Int): Int =
            ((data[off].toInt() and 0xff) shl 8) or (data[off + 1].toInt() and 0xff)
    }
}
