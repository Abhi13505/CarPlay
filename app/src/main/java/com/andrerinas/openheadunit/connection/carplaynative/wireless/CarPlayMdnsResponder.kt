package com.andrerinas.openheadunit.connection.carplaynative.wireless

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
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
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Android-safe dual-stack RFC-6762 mDNS / Bonjour responder for Wireless CarPlay.
 *
 * Avoids JmDNS's deprecated 1-arg `joinGroup(InetAddress)` (which throws `ENODEV` on P2P/hotspot
 * interfaces that have no default route) by:
 * 1. Dynamically finding the live `NetworkInterface` owning the active P2P/hotspot IP (`p2p0`,
 *    `p2p-wlan0-0`, `ap0`, `wlan1`, `softap0`).
 * 2. Opening independent IPv4 (`224.0.0.251:5353`) and IPv6 (`ff02::fb:5353`) `MulticastSocket`s
 *    bound via `socket.networkInterface = targetNif` AND 2-arg `joinGroup(InetSocketAddress, targetNif)`.
 * 3. Registering a non-fatal `NsdManager` backup service on `_airplay._tcp.` via system `mdnsd`.
 *
 * Each path runs in its own try/catch so a failure on one path NEVER kills CarPlay or releases
 * the `MulticastLock`.
 */
class CarPlayMdnsResponder(
    private val context: Context?,
    private val config: Config,
    private val bindAddress: Inet4Address,
    private val interfaceName: String? = null,
    private val ipv6LinkLocal: Inet6Address? = null,
    private val onPhoneService: (PhoneService) -> Unit = {},
) : Closeable {

    data class Config(
        val displayName: String,
        val deviceIdMac: String,
        val model: String = "CarPlay,1",
        val pairingId: String,
        val publicKeyHex: String,
        val airPlayPort: Int = 7000,
        val sourceVersion: String = "220.68",
        val features: String = "0x5A7FFFF7,0x1E",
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
    @Volatile var boundIpv4Address: String = bindAddress.hostAddress.orEmpty()
        private set
    @Volatile var advertisedIpv6: Inet6Address? = ipv6LinkLocal
        private set
    @Volatile var discoveredPhone: PhoneService? = null
        private set
    @Volatile var ipv4Joined: Boolean = false
        private set
    @Volatile var ipv6Joined: Boolean = false
        private set
    @Volatile var nsdRegistered: Boolean = false
        private set

    private val running = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val burstRemaining = AtomicInteger(0)
    private val seenQueries = ConcurrentHashMap.newKeySet<String>()
    private val seenPeers = ConcurrentHashMap.newKeySet<String>()
    private val v4SendOkLogged = AtomicBoolean(false)
    private val v6SendOkLogged = AtomicBoolean(false)
    private val v4SendErrLogged = AtomicBoolean(false)
    private val v6SendErrLogged = AtomicBoolean(false)
    private val v4FirstRxLogged = AtomicBoolean(false)
    private val v6FirstRxLogged = AtomicBoolean(false)
    private val setIfaceErrLogged = AtomicBoolean(false)

    private var targetIface: NetworkInterface? = null
    private var ipv4Socket: MulticastSocket? = null
    private var ipv6Socket: MulticastSocket? = null
    private var ipv4Thread: Thread? = null
    private var ipv6Thread: Thread? = null
    private var announceThread: Thread? = null
    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null

    private var seenInstance: String? = null
    private var seenHost: String? = null
    private var seenPort: Int = 0
    private var seenAddress: InetAddress? = null

    init {
        val cleanName = config.displayName.replace('.', ' ').trim().take(60).ifEmpty { "CarPlay" }
        instanceName = "$cleanName.$SERVICE_TYPE"
        ctrlInstanceName = "$cleanName.$CARPLAY_CTRL_TYPE"
        val cleanMac = config.deviceIdMac.replace(":", "").replace("-", "").uppercase(Locale.ROOT)
        hostName = "CarPlay-$cleanMac.local"
    }

    /**
     * Starts IPv4 mDNS, IPv6 mDNS, and `NsdManager` backup independently.
     * Never throws for multicast or NSD errors so CarPlay RTSP always stays alive.
     */
    fun start() {
        check(!closed.get() && running.compareAndSet(false, true)) { "CarPlayMdnsResponder is single use" }
        val iface = resolveTargetInterface()
        targetIface = iface
        val chosenIpv4 = selectIpv4OnInterface(iface) ?: bindAddress
        boundInterfaceName = iface?.name ?: (interfaceName ?: "unknown")
        boundIpv4Address = chosenIpv4.hostAddress.orEmpty()
        if (advertisedIpv6 == null && iface != null) {
            advertisedIpv6 = findLinkLocalIpv6(iface)
        }
        val announceBytes = buildAnnouncement(chosenIpv4, advertisedIpv6, DEFAULT_TTL)

        // 1. Independent IPv4 MulticastSocket with explicit 2-arg joinGroup(group, targetNif).
        try {
            val sock4 = MulticastSocket(null).apply {
                reuseAddress = true
                runCatching { broadcast = true }
                bind(InetSocketAddress(MDNS_PORT))
                soTimeout = RECV_TIMEOUT_MS
                timeToLive = 255
                if (iface != null) {
                    networkInterface = iface
                    joinGroup(InetSocketAddress(MDNS_GROUP_V4, MDNS_PORT), iface)
                } else {
                    throw IOException("no matching P2P/hotspot NetworkInterface for $boundIpv4Address")
                }
            }
            ipv4Socket = sock4
            ipv4Joined = true
            val mcSupport = runCatching { iface?.supportsMulticast() }.getOrNull()
            val msg = "mDNS IPv4 joined on $boundInterfaceName ($boundIpv4Address:${config.airPlayPort}, v6=${shortIpv6(advertisedIpv6)}, mc=$mcSupport)"
            AppLog.i("CarPlayWireless: $msg")
            CarPlayHandshakeLog.record(msg)
            ipv4Thread = Thread({ receiveLoop(sock4, isIpv6 = false, chosenIpv4) }, "carplay-mdns-v4")
                .apply { isDaemon = true; start() }
        } catch (e: Throwable) {
            val msg = "mDNS IPv4 join failed on $boundInterfaceName (${e.javaClass.simpleName}: ${e.message})"
            AppLog.w("CarPlayWireless: $msg")
            CarPlayHandshakeLog.record(msg)
        }

        // 2. Independent IPv6 MulticastSocket on targetNif joining ff02::fb:5353.
        try {
            if (iface == null) {
                throw IOException("no matching P2P/hotspot NetworkInterface for IPv6")
            }
            val sock6 = MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(MDNS_PORT))
                soTimeout = RECV_TIMEOUT_MS
                timeToLive = 255
                networkInterface = iface
                joinGroup(InetSocketAddress(MDNS_GROUP_V6, MDNS_PORT), iface)
            }
            ipv6Socket = sock6
            ipv6Joined = true
            val msg = "mDNS IPv6 joined on $boundInterfaceName (ff02::fb:5353, linkLocal=${shortIpv6(advertisedIpv6)})"
            AppLog.i("CarPlayWireless: $msg")
            CarPlayHandshakeLog.record(msg)
            ipv6Thread = Thread({ receiveLoop(sock6, isIpv6 = true, chosenIpv4) }, "carplay-mdns-v6")
                .apply { isDaemon = true; start() }
        } catch (e: Throwable) {
            val msg = "mDNS IPv6 join failed on $boundInterfaceName (${e.javaClass.simpleName}: ${e.message})"
            AppLog.w("CarPlayWireless: $msg")
            CarPlayHandshakeLog.record(msg)
        }

        // 3. Unsolicited announcement burst: every 1 second for 10 seconds, then steady 5 s heartbeat.
        if (ipv4Socket != null || ipv6Socket != null) {
            burstRemaining.set(BURST_COUNT)
            announceThread = Thread({ announceLoop(announceBytes) }, "carplay-mdns-tx")
                .apply { isDaemon = true; start() }
        }

        // 4. Non-fatal NsdManager backup via system mdnsd (bypasses app-level ENODEV).
        registerNsdBackup()
    }

    /** Clears cached phone discovery state so reconnects can rediscover cleanly. */
    fun resetDiscovery() {
        discoveredPhone = null
        seenInstance = null
        seenHost = null
        seenPort = 0
        seenAddress = null
    }

    /** Triggers a fresh 10-second announcement burst (1s interval) without closing sockets. */
    fun reannounceNow() {
        if (!running.get() || closed.get()) return
        burstRemaining.set(BURST_COUNT)
        val iface = targetIface
        val chosenIpv4 = selectIpv4OnInterface(iface) ?: bindAddress
        val v6 = advertisedIpv6 ?: findLinkLocalIpv6(iface)
        advertisedIpv6 = v6
        Thread({
            val packet = buildAnnouncement(chosenIpv4, v6, DEFAULT_TTL)
            sendMulticastAll(packet)
            CarPlayHandshakeLog.record(
                "mDNS burst triggered on $boundInterfaceName (v4=${chosenIpv4.hostAddress}, v6=${shortIpv6(v6)}, port=${config.airPlayPort})"
            )
        }, "carplay-mdns-reannounce").apply { isDaemon = true; start() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        running.set(false)
        unregisterNsdBackup()

        val sock4 = ipv4Socket
        val sock6 = ipv6Socket
        ipv4Socket = null
        ipv6Socket = null
        val chosenIpv4 = selectIpv4OnInterface(targetIface) ?: bindAddress
        val goodbye = buildAnnouncement(chosenIpv4, advertisedIpv6, ttlSeconds = 0)
        if (sock4 != null) {
            runCatching { sendDatagram(sock4, goodbye, MDNS_GROUP_V4, MDNS_PORT) }
            runCatching { sock4.close() }
        }
        if (sock6 != null) {
            runCatching { sendDatagram(sock6, goodbye, MDNS_GROUP_V6, MDNS_PORT) }
            runCatching { sock6.close() }
        }
        announceThread?.interrupt()
        ipv4Thread?.let { if (it !== Thread.currentThread()) runCatching { it.join(800) } }
        ipv6Thread?.let { if (it !== Thread.currentThread()) runCatching { it.join(800) } }
        announceThread?.let { if (it !== Thread.currentThread()) runCatching { it.join(800) } }
        ipv4Thread = null
        ipv6Thread = null
        announceThread = null
        CarPlayHandshakeLog.record("mDNS stopped ($boundInterfaceName)")
    }

    private fun registerNsdBackup() {
        val ctx = context?.applicationContext ?: return
        try {
            val mgr = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: run {
                CarPlayHandshakeLog.record("NsdManager unavailable on this device")
                return
            }
            val cleanName = config.displayName.replace('.', ' ').trim().take(60).ifEmpty { "CarPlay" }
            val info = NsdServiceInfo().apply {
                serviceName = cleanName
                serviceType = NSD_AIRPLAY_TYPE
                port = config.airPlayPort
                txtRecordMap().forEach { (k, v) ->
                    runCatching { setAttribute(k, v) }
                }
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                    nsdRegistered = true
                    val msg = "NsdManager registered ${serviceInfo.serviceName} on port ${config.airPlayPort}"
                    AppLog.i("CarPlayWireless: $msg")
                    CarPlayHandshakeLog.record(msg)
                }

                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    nsdRegistered = false
                    val msg = "NsdManager register failed (code=$errorCode) — continuing with direct mDNS"
                    AppLog.w("CarPlayWireless: $msg")
                    CarPlayHandshakeLog.record(msg)
                }

                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                    nsdRegistered = false
                }

                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            }
            nsdManager = mgr
            nsdListener = listener
            CarPlayHandshakeLog.record("NsdManager registering $cleanName ($NSD_AIRPLAY_TYPE) port=${config.airPlayPort}")
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Throwable) {
            val msg = "NsdManager backup failed (${e.javaClass.simpleName}: ${e.message}) — continuing"
            AppLog.w("CarPlayWireless: $msg")
            CarPlayHandshakeLog.record(msg)
        }
    }

    private fun unregisterNsdBackup() {
        val mgr = nsdManager
        val listener = nsdListener
        nsdManager = null
        nsdListener = null
        nsdRegistered = false
        if (mgr != null && listener != null) {
            runCatching { mgr.unregisterService(listener) }
        }
    }

    private fun announceLoop(initialPacket: ByteArray) {
        val queryBytes = buildPtrQuery(CARPLAY_CTRL_TYPE)
        var lastQueryMs = 0L
        while (running.get() && !closed.get()) {
            val iface = targetIface
            val v4 = selectIpv4OnInterface(iface) ?: bindAddress
            val v6 = advertisedIpv6 ?: findLinkLocalIpv6(iface)
            advertisedIpv6 = v6
            val packet = if (v4 == bindAddress && v6 == ipv6LinkLocal) initialPacket else buildAnnouncement(v4, v6, DEFAULT_TTL)

            sendMulticastAll(packet)
            val now = System.currentTimeMillis()
            if (discoveredPhone == null && now - lastQueryMs >= 3_000L) {
                sendMulticastAll(queryBytes)
                lastQueryMs = now
            }

            val remaining = burstRemaining.getAndUpdate { if (it > 0) it - 1 else 0 }
            val sleepMs = if (remaining > 0) BURST_INTERVAL_MS else STEADY_INTERVAL_MS
            try {
                Thread.sleep(sleepMs)
            } catch (_: InterruptedException) {
                if (!running.get() || closed.get()) return
            }
        }
    }

    private fun receiveLoop(sock: MulticastSocket, isIpv6: Boolean, chosenIpv4: Inet4Address) {
        val buf = ByteArray(4096)
        val packet = DatagramPacket(buf, buf.size)
        while (running.get() && !closed.get()) {
            packet.length = buf.size
            try {
                sock.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: IOException) {
                if (running.get()) {
                    CarPlayHandshakeLog.record("mDNS ${if (isIpv6) "IPv6" else "IPv4"} receive ended on $boundInterfaceName")
                }
                return
            }
            if (packet.length < 12) continue
            val sender = packet.address ?: continue
            val senderPort = packet.port
            val data = buf.copyOf(packet.length)

            val flags = readU16(data, 2)
            val isResponse = (flags and 0x8000) != 0
            if (isResponse) {
                parsePhoneRecords(data)
                continue
            }

            val senderIp = sender.hostAddress?.substringBefore('%') ?: continue
            // Skip our own echoed packets on the local interface.
            if (isSelfAddress(sender, chosenIpv4)) continue

            val firstRxFlag = if (isIpv6) v6FirstRxLogged else v4FirstRxLogged
            if (firstRxFlag.compareAndSet(false, true)) {
                val firstQ = runCatching {
                    if (readU16(data, 4) > 0) decodeName(data, 12).first else "(no-q)"
                }.getOrDefault("?")
                CarPlayHandshakeLog.record(
                    "mDNS RX ${if (isIpv6) "v6" else "v4"} first peer packet from $senderIp:$senderPort (${packet.length}B, q=$firstQ)"
                )
            }

            val queryMatch = inspectQuery(data)
            if (queryMatch != null) {
                val (matchedName, wantsUnicast) = queryMatch
                val logKey = "$senderIp|$matchedName"
                if (seenQueries.size < 40 && seenQueries.add(logKey)) {
                    CarPlayHandshakeLog.record("mDNS query from $senderIp for $matchedName (unicast=$wantsUnicast, ${if (isIpv6) "v6" else "v4"})")
                }
                if (seenPeers.add(senderIp)) {
                    burstRemaining.set(BURST_COUNT)
                    announceThread?.interrupt()
                }
                val v6 = advertisedIpv6 ?: findLinkLocalIpv6(targetIface)
                advertisedIpv6 = v6
                val reply = buildAnnouncement(chosenIpv4, v6, DEFAULT_TTL)
                if (wantsUnicast && senderPort > 0) {
                    sendDatagram(sock, reply, sender, senderPort)
                } else {
                    sendMulticastAll(reply)
                }
            }
        }
    }

    private fun isSelfAddress(addr: InetAddress, localV4: Inet4Address): Boolean {
        if (addr.isLoopbackAddress) return true
        if (addr is Inet4Address && addr == localV4) return true
        val localV6 = advertisedIpv6
        if (addr is Inet6Address && localV6 != null && addr.address.contentEquals(localV6.address)) return true
        return false
    }

    /** Returns `(matchedName, wantsUnicast)` if a question targets our AirPlay / CarPlay services or host. */
    private fun inspectQuery(data: ByteArray): Pair<String, Boolean>? {
        val qdCount = readU16(data, 4)
        var pos = 12
        var matched: Pair<String, Boolean>? = null
        repeat(qdCount) {
            if (pos >= data.size) return matched
            val (name, nextPos) = decodeName(data, pos)
            if (nextPos < 0 || nextPos + 4 > data.size) return matched
            val qClass = readU16(data, nextPos + 2)
            val wantsUnicast = (qClass and 0x8000) != 0
            pos = nextPos + 4
            if (name.equals(SERVICE_TYPE, ignoreCase = true) ||
                name.equals(CARPLAY_CTRL_TYPE, ignoreCase = true) ||
                name.equals(instanceName, ignoreCase = true) ||
                name.equals(ctrlInstanceName, ignoreCase = true) ||
                name.equals(hostName, ignoreCase = true) ||
                name.equals(DNS_SD_SERVICES, ignoreCase = true) ||
                name.endsWith(".$SERVICE_TYPE", ignoreCase = true) ||
                name.endsWith(".$CARPLAY_CTRL_TYPE", ignoreCase = true)
            ) {
                matched = name to wantsUnicast
                return matched
            }
        }
        return matched
    }

    private fun parsePhoneRecords(data: ByteArray) {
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
            if (rrType == TYPE_SRV && rdLen >= 6 &&
                rrName.endsWith(CARPLAY_CTRL_SUFFIX, ignoreCase = true) &&
                !rrName.equals(ctrlInstanceName, ignoreCase = true)
            ) {
                val port = readU16(data, rdataStart + 4)
                val (targetHost, _) = decodeName(data, rdataStart + 6)
                seenInstance = rrName
                seenHost = targetHost
                seenPort = port
            } else if (rrType == TYPE_A && rdLen == 4) {
                aRecords[rrName.lowercase(Locale.ROOT)] =
                    InetAddress.getByAddress(data.copyOfRange(rdataStart, rdataStart + 4))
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

    private fun sendMulticastAll(bytes: ByteArray) {
        ipv4Socket?.let { sendDatagram(it, bytes, MDNS_GROUP_V4, MDNS_PORT) }
        ipv6Socket?.let { sendDatagram(it, bytes, MDNS_GROUP_V6, MDNS_PORT) }
    }

    private fun sendDatagram(sock: MulticastSocket, bytes: ByteArray, dest: InetAddress, port: Int) {
        val isV6Dest = dest is Inet6Address
        val tag = if (isV6Dest) "IPv6" else "IPv4"
        try {
            targetIface?.let { iface ->
                try {
                    sock.networkInterface = iface
                } catch (e: Throwable) {
                    if (setIfaceErrLogged.compareAndSet(false, true)) {
                        CarPlayHandshakeLog.record("mDNS $tag setNetworkInterface($boundInterfaceName) failed (${e.javaClass.simpleName}: ${e.message})")
                    }
                }
            }
            sock.send(DatagramPacket(bytes, bytes.size, InetSocketAddress(dest, port)))
            val okFlag = if (isV6Dest) v6SendOkLogged else v4SendOkLogged
            if (okFlag.compareAndSet(false, true)) {
                val destText = dest.hostAddress?.substringBefore('%') ?: dest.toString()
                CarPlayHandshakeLog.record("mDNS $tag send OK on $boundInterfaceName -> $destText:$port (${bytes.size}B)")
            }
        } catch (e: Throwable) {
            val errFlag = if (isV6Dest) v6SendErrLogged else v4SendErrLogged
            if (errFlag.compareAndSet(false, true)) {
                val destText = dest.hostAddress?.substringBefore('%') ?: dest.toString()
                val msg = "mDNS $tag send failed on $boundInterfaceName -> $destText:$port (${e.javaClass.simpleName}: ${e.message})"
                AppLog.w("CarPlayWireless: $msg")
                CarPlayHandshakeLog.record(msg)
            }
        }
    }

    private fun buildAnnouncement(ipv4: Inet4Address, ipv6: Inet6Address?, ttlSeconds: Int): ByteArray {
        val v6Bytes = ipv6?.address?.takeIf { it.size == 16 }
        val additionalCount = 5 + if (v6Bytes != null) 1 else 0

        val out = ByteArrayOutputStream(1024)
        // RFC 6762 header: QR=1, AA=1, QDCOUNT=0, ANCOUNT=2, NSCOUNT=0, ARCOUNT=additionalCount
        writeU16(out, 0)
        writeU16(out, 0x8400)
        writeU16(out, 0)
        writeU16(out, 2)
        writeU16(out, 0)
        writeU16(out, additionalCount)

        // Answers: PTR records for _airplay._tcp.local and _carplay-ctrl._tcp.local
        writeRecord(out, SERVICE_TYPE, TYPE_PTR, cacheFlush = false, ttlSeconds = ttlSeconds, rdata = encodeName(instanceName))
        writeRecord(out, CARPLAY_CTRL_TYPE, TYPE_PTR, cacheFlush = false, ttlSeconds = ttlSeconds, rdata = encodeName(ctrlInstanceName))

        // SRV pointing to hostName + exact bound AirPlay port
        val srvData = ByteArrayOutputStream().apply {
            writeU16(this, 0) // priority
            writeU16(this, 0) // weight
            writeU16(this, config.airPlayPort)
            write(encodeName(hostName))
        }.toByteArray()

        val txtData = ByteArrayOutputStream().apply {
            for ((k, v) in txtRecordMap()) {
                val entry = "$k=$v".toByteArray(Charsets.UTF_8)
                val len = entry.size.coerceAtMost(255)
                write(len)
                write(entry, 0, len)
            }
        }.toByteArray()

        // Additional records: SRV + TXT for both services, A (IPv4), and AAAA (IPv6 link-local raw bytes)
        writeRecord(out, instanceName, TYPE_SRV, cacheFlush = true, ttlSeconds = ttlSeconds, rdata = srvData)
        writeRecord(out, instanceName, TYPE_TXT, cacheFlush = true, ttlSeconds = ttlSeconds, rdata = txtData)
        writeRecord(out, ctrlInstanceName, TYPE_SRV, cacheFlush = true, ttlSeconds = ttlSeconds, rdata = srvData)
        writeRecord(out, ctrlInstanceName, TYPE_TXT, cacheFlush = true, ttlSeconds = ttlSeconds, rdata = txtData)
        writeRecord(out, hostName, TYPE_A, cacheFlush = true, ttlSeconds = ttlSeconds, rdata = ipv4.address)
        if (v6Bytes != null) {
            writeRecord(out, hostName, TYPE_AAAA, cacheFlush = true, ttlSeconds = ttlSeconds, rdata = v6Bytes)
        }
        return out.toByteArray()
    }

    private fun txtRecordMap(): Map<String, String> {
        val macUpper = config.deviceIdMac.trim().uppercase(Locale.ROOT)
        return linkedMapOf(
            "deviceid" to macUpper,
            "features" to config.features,
            "flags" to config.flags,
            "model" to config.model,
            "srcvers" to config.sourceVersion,
            "vv" to "2",
            "pi" to config.pairingId,
            "pk" to config.publicKeyHex,
        ).filterValues { it.isNotEmpty() }
    }

    private fun buildPtrQuery(service: String): ByteArray {
        val out = ByteArrayOutputStream(64)
        writeU16(out, 0)
        writeU16(out, 0)
        writeU16(out, 1)
        writeU16(out, 0)
        writeU16(out, 0)
        writeU16(out, 0)
        out.write(encodeName(service))
        writeU16(out, TYPE_PTR)
        writeU16(out, CLASS_IN)
        return out.toByteArray()
    }

    private fun resolveTargetInterface(): NetworkInterface? {
        val all = runCatching {
            NetworkInterface.getNetworkInterfaces()?.let { Collections.list(it) }
        }.getOrNull().orEmpty()

        // 1. Live interface owning bindAddress (exact match for 192.168.49.1 on p2p0/p2p-wlan0-0 or TS7 hotspot)
        val owningAddr = all.firstOrNull { nif ->
            isUsable(nif) && !nif.name.equals("wlan0", ignoreCase = true) &&
                runCatching {
                    nif.inetAddresses.toList().any { it is Inet4Address && it.address.contentEquals(bindAddress.address) }
                }.getOrDefault(false)
        }
        if (owningAddr != null) return owningAddr

        // 2. Explicit interface name if requested and NOT wlan0
        val req = interfaceName?.trim().orEmpty()
        if (req.isNotEmpty() && !req.equals("wlan0", ignoreCase = true)) {
            all.firstOrNull { it.name.equals(req, ignoreCase = true) && isUsable(it) }?.let { return it }
        }

        // 3. Priority P2P / Hotspot interfaces (NEVER wlan0)
        for (prefix in PREFERRED_IFACE_PREFIXES) {
            val match = all.firstOrNull {
                val n = it.name.lowercase(Locale.ROOT)
                n != "wlan0" && isUsable(it) && (n == prefix || n.startsWith(prefix))
            }
            if (match != null) return match
        }

        // 4. Last resort: whichever interface actually owns bindAddress
        return all.firstOrNull { nif ->
            runCatching {
                nif.inetAddresses.toList().any { it is Inet4Address && it.address.contentEquals(bindAddress.address) }
            }.getOrDefault(false)
        }
    }

    private fun selectIpv4OnInterface(iface: NetworkInterface?): Inet4Address? {
        iface ?: return null
        return runCatching {
            iface.inetAddresses.toList()
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress }
        }.getOrNull()
    }

    private fun isUsable(iface: NetworkInterface): Boolean =
        runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)

    companion object {
        const val SERVICE_TYPE = "_airplay._tcp.local"
        const val CARPLAY_CTRL_TYPE = "_carplay-ctrl._tcp.local"
        private const val NSD_AIRPLAY_TYPE = "_airplay._tcp."
        private const val DNS_SD_SERVICES = "_services._dns-sd._udp.local"
        private const val CARPLAY_CTRL_SUFFIX = "._carplay-ctrl._tcp.local"
        private const val MDNS_PORT = 5353
        private const val DEFAULT_TTL = 120
        private const val RECV_TIMEOUT_MS = 500
        private const val BURST_COUNT = 10
        private const val BURST_INTERVAL_MS = 1_000L
        private const val STEADY_INTERVAL_MS = 5_000L

        private const val TYPE_A = 1
        private const val TYPE_PTR = 12
        private const val TYPE_TXT = 16
        private const val TYPE_AAAA = 28
        private const val TYPE_SRV = 33
        private const val CLASS_IN = 1
        private const val CLASS_CACHE_FLUSH = 0x8001

        private val PREFERRED_IFACE_PREFIXES = listOf("p2p", "ap", "softap", "swlan", "wlan1", "eth0.3")
        private val MDNS_GROUP_V4: InetAddress = InetAddress.getByName("224.0.0.251")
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
            for (label in name.trimEnd('.').split('.')) {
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
