package com.andrerinas.openheadunit.connection.carplaynative.wireless

import com.andrerinas.openheadunit.utils.AppLog
import com.example.CarPlayHandshakeLog
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

/**
 * Real Bonjour / mDNS responder backed by JmDNS 3.5.1 for Wireless CarPlay.
 *
 * - Explicitly binds to the active hotspot / Wi-Fi Direct IPv4 interface
 *   (`p2p0`, `ap0`, `wlan1`, `softap0` — NEVER `wlan0` when a P2P/hotspot interface exists).
 * - Advertises BOTH `_airplay._tcp.local.` AND `_carplay-ctrl._tcp.local.` on the AirPlay RTSP port (7000)
 *   with exact CarPlay TXT records matching Bluetooth iAP2 identity and Ed25519 pairing keys.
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

    private val running = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val jmDnsLock = Any()

    private var jmDns: JmDNS? = null
    private var airPlayInfo: ServiceInfo? = null
    private var ctrlInfo: ServiceInfo? = null
    private var ctrlListener: ServiceListener? = null

    init {
        val cleanName = config.displayName.replace('.', ' ').trim().take(60).ifEmpty { "CarPlay" }
        instanceName = cleanName
        ctrlInstanceName = cleanName
        val cleanMac = config.deviceIdMac.replace(":", "").replace("-", "").uppercase(Locale.ROOT)
        hostName = "CarPlay-$cleanMac"
    }

    @Throws(IOException::class)
    fun start() {
        check(!closed.get() && running.compareAndSet(false, true)) { "CarPlayMdnsResponder is single use" }
        val iface = resolveTargetInterface()
        val chosenIpv4 = selectIpv4OnInterface(iface) ?: bindAddress
        boundInterfaceName = iface?.name ?: (interfaceName ?: "unknown")
        boundIpv4Address = chosenIpv4.hostAddress.orEmpty()
        if (advertisedIpv6 == null && iface != null) {
            advertisedIpv6 = findLinkLocalIpv6(iface)
        }

        val txtProps = buildTxtRecords()
        try {
            val dns = JmDNS.create(chosenIpv4, hostName)
            val listener = object : ServiceListener {
                override fun serviceAdded(event: ServiceEvent) {
                    if (!event.name.equals(ctrlInstanceName, ignoreCase = true)) {
                        runCatching { dns.requestServiceInfo(event.type, event.name, true) }
                    }
                }

                override fun serviceRemoved(event: ServiceEvent) = Unit

                override fun serviceResolved(event: ServiceEvent) {
                    val info = event.info ?: return
                    if (info.name.equals(ctrlInstanceName, ignoreCase = true)) return
                    val addr = info.inet4Addresses.firstOrNull()
                        ?: info.inetAddresses.firstOrNull()
                        ?: return
                    if (discoveredPhone == null && info.port > 0) {
                        val found = PhoneService(info.name, info.server ?: "", info.port, addr)
                        discoveredPhone = found
                        val msg = "JmDNS discovered ${found.instanceName} at ${addr.hostAddress}:${found.port}"
                        AppLog.i("CarPlayWireless: $msg")
                        CarPlayHandshakeLog.record(msg)
                        onPhoneService(found)
                    }
                }
            }

            val apService = ServiceInfo.create(
                SERVICE_TYPE,
                instanceName,
                config.airPlayPort,
                0,
                0,
                txtProps,
            )
            val ctrlService = ServiceInfo.create(
                CARPLAY_CTRL_TYPE,
                ctrlInstanceName,
                config.airPlayPort,
                0,
                0,
                txtProps,
            )

            synchronized(jmDnsLock) {
                if (closed.get()) {
                    runCatching { dns.close() }
                    return
                }
                jmDns = dns
                ctrlListener = listener
                airPlayInfo = apService
                ctrlInfo = ctrlService
            }

            dns.addServiceListener(CARPLAY_CTRL_TYPE, listener)
            dns.registerService(apService)
            dns.registerService(ctrlService)

            val summary = "JmDNS registered _airplay._tcp & _carplay-ctrl._tcp on $boundInterfaceName " +
                "($boundIpv4Address:${config.airPlayPort}, host=$hostName.local, id=${config.deviceIdMac.uppercase(Locale.ROOT)}, model=${config.model})"
            AppLog.i("CarPlayWireless: $summary")
            CarPlayHandshakeLog.record(summary)
        } catch (e: Throwable) {
            val msg = "JmDNS start failed on $boundInterfaceName ($boundIpv4Address:${config.airPlayPort}): ${e.javaClass.simpleName}: ${e.message}"
            AppLog.e("CarPlayWireless: $msg", e)
            CarPlayHandshakeLog.record(msg)
            running.set(false)
            throw if (e is IOException) e else IOException(msg, e)
        }
    }

    /** Clears cached phone discovery state so subsequent reconnects can rediscover cleanly. */
    fun resetDiscovery() {
        discoveredPhone = null
    }

    /** Re-registers the services on JmDNS to nudge an idle iPhone without tearing down the responder. */
    fun reannounceNow() {
        if (!running.get() || closed.get()) return
        Thread({
            synchronized(jmDnsLock) {
                val dns = jmDns ?: return@synchronized
                if (closed.get()) return@synchronized
                try {
                    val txtProps = buildTxtRecords()
                    airPlayInfo?.let { runCatching { dns.unregisterService(it) } }
                    ctrlInfo?.let { runCatching { dns.unregisterService(it) } }
                    val apService = ServiceInfo.create(SERVICE_TYPE, instanceName, config.airPlayPort, 0, 0, txtProps)
                    val ctrlService = ServiceInfo.create(CARPLAY_CTRL_TYPE, ctrlInstanceName, config.airPlayPort, 0, 0, txtProps)
                    airPlayInfo = apService
                    ctrlInfo = ctrlService
                    dns.registerService(apService)
                    dns.registerService(ctrlService)
                    CarPlayHandshakeLog.record(
                        "JmDNS re-registered _airplay._tcp & _carplay-ctrl._tcp on $boundInterfaceName ($boundIpv4Address:${config.airPlayPort})"
                    )
                } catch (e: Throwable) {
                    CarPlayHandshakeLog.record("JmDNS re-register failed: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }, "carplay-jmdns-reannounce").apply { isDaemon = true; start() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        running.set(false)
        val dns: JmDNS?
        val listener: ServiceListener?
        synchronized(jmDnsLock) {
            dns = jmDns
            listener = ctrlListener
            jmDns = null
            ctrlListener = null
            airPlayInfo = null
            ctrlInfo = null
        }
        if (dns != null) {
            runCatching { listener?.let { dns.removeServiceListener(CARPLAY_CTRL_TYPE, it) } }
            runCatching { dns.unregisterAllServices() }
            runCatching { dns.close() }
        }
        CarPlayHandshakeLog.record("JmDNS stopped ($boundInterfaceName)")
    }

    private fun buildTxtRecords(): Map<String, String> {
        val macUpper = config.deviceIdMac.trim().uppercase(Locale.ROOT)
        return linkedMapOf<String, String>(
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
        // 4. Refuse wlan0 unless no other interface exists and it actually owns bindAddress
        return byAddr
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
        const val SERVICE_TYPE = "_airplay._tcp.local."
        const val CARPLAY_CTRL_TYPE = "_carplay-ctrl._tcp.local."
        private val PREFERRED_IFACE_PREFIXES = listOf("p2p", "ap", "softap", "swlan", "wlan1", "eth0.3")

        fun findLinkLocalIpv6(iface: NetworkInterface?): Inet6Address? {
            iface ?: return null
            return runCatching {
                iface.inetAddresses.toList()
                    .filterIsInstance<Inet6Address>()
                    .firstOrNull { it.isLinkLocalAddress && !it.isLoopbackAddress }
            }.getOrNull()
        }
    }
}
