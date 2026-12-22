package com.andrerinas.openheadunit.connection.carplaynative.wireless

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import com.andrerinas.openheadunit.BuildConfig
import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaynative.BoxGate
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayIdentityFile
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayIdentityStore
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeInfo
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeManager
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeProduct
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeSession.Phase
import com.andrerinas.openheadunit.connection.carplaynative.CarPlaySigner
import com.andrerinas.openheadunit.connection.carplaynative.SignerException
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayServer
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayStorage
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayTouchReport
import com.example.CarPlayHandshakeLog
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Csm
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2FormatException
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Frame
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Link
import com.andrerinas.openheadunit.connection.carplaynative.iap2.Iap2Messages
import com.andrerinas.openheadunit.connection.carplaynative.usb.BlockingDuplexByteStream
import com.andrerinas.openheadunit.utils.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native Wireless CarPlay controller:
 * - Listens for Bluetooth RFCOMM iAP2 from a paired iPhone ([CarPlayBluetoothIap2])
 * - Runs iAP2 MFi auth, wireless identification, Wi-Fi info (0x5703), and wireless StartSession (0x4301)
 * - Advertises `_airplay._tcp.local` via [CarPlayMdnsResponder] on the active Wi-Fi/AP interface
 * - Serves AirPlay video/audio/touch over normal Android TCP/UDP sockets ([AirPlayServer]) on port 7000
 */
class CarPlayWirelessManager(
    private val context: Context,
    private val video: BoxVideoSink,
    private val audio: BoxAudioSink,
    private val gate: BoxGate,
    private val aaSessionLive: () -> Boolean,
    private val displaySize: () -> Pair<Int, Int>,
    private val densityDpi: () -> Int,
    private val onRaiseScreen: () -> Unit,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val options: () -> com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeOptions = {
        com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeOptions()
    },
    private val link: () -> LinkConfig = { LinkConfig(CarPlayWirelessLink.DEFAULT, "", "") },
    private val nativeWifiDirectActive: () -> Boolean = { false },
    private val onStage: (stage: String, detail: String) -> Unit = { _, _ -> },
    private val onFlush: () -> Unit = {},
) : Closeable {

    /** The link the user chose, read at each [start]. */
    class LinkConfig(val link: CarPlayWirelessLink, val ssid: String, val password: String)

    private val appContext = context.applicationContext
    private val storage = AirPlayStorage(
        File(CarPlayIdentityFile.privateDir(appContext), "carplay/airplay"),
    )
    private val product = CarPlayNativeProduct("CarPlay", "CarPlay,1", "CarPlay", BuildConfig.VERSION_NAME, "1.0")
    private val base64: (String) -> ByteArray = { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }

    private val running = AtomicBoolean(false)

    /** Advanced by [stopAll]. A [start] that a stop overtook during its waits builds nothing, so no listener is orphaned. */
    private val generation = java.util.concurrent.atomic.AtomicInteger()
    private val sessionLock = Any()

    private val phaseFlow = MutableStateFlow<Phase>(Phase.Idle)
    val phase: StateFlow<Phase> = phaseFlow.asStateFlow()

    private val endsFlow = MutableStateFlow(0)
    val ends: StateFlow<Int> = endsFlow.asStateFlow()

    private val hostUiRequestsFlow = MutableStateFlow(0)
    /** Incremented when the user taps the OEM "Return to Car" icon inside CarPlay (`requestUI`). */
    val hostUiRequests: StateFlow<Int> = hostUiRequestsFlow.asStateFlow()

    private val videoSizeFlow = MutableStateFlow<Pair<Int, Int>?>(null)
    val videoSize: StateFlow<Pair<Int, Int>?> = videoSizeFlow.asStateFlow()

    @Volatile var isLive: Boolean = false
        private set

    val isListening: Boolean get() = running.get()

    @Volatile var hasRealBluetoothMac: Boolean = true
        private set

    private var server: AirPlayServer? = null
    private var mdns: CarPlayMdnsResponder? = null
    private var bluetooth: CarPlayBluetoothIap2? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    @Volatile private var ownsP2pGroup: Boolean = false
    @Volatile private var hotspotSsid: String? = null
    @Volatile private var hotspotPassphrase: String? = null
    @Volatile private var hotspotChannel: Int = 36
    private val connectNowInFlight = AtomicBoolean(false)
    private var activeIap2Runner: WirelessIap2Runner? = null
    private var airPlayPort: Int = 7000
    private var sessionActive = false
    @Volatile private var promptHeld: Boolean = false
    @Volatile private var holdUntilMs: Long = 0L
    @Volatile private var targetPhoneMac: String? = null
    @Volatile private var targetPhoneUntilMs: Long = 0L
    @Volatile private var activeConfig: LinkConfig = LinkConfig(CarPlayWirelessLink.DEFAULT, "", "")
    @Volatile private var activeWifiInfo: WifiNetworkInfo? = null
    @Volatile private var cachedMacText: String = ""
    @Volatile private var cachedBtMacBytes: ByteArray = ByteArray(6)
    @Volatile private var cachedPublicKeyHex: String = ""

    /** Set by a user exit, cleared by the next [start]: a WiFi join must not bring back what the user closed. */
    @Volatile var stoppedByUser: Boolean = false
        private set

    private fun isDeferred(): Boolean =
        com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.DriverPlatformPolicy.shouldDeferCarPlay(
            promptHeld = promptHeld,
            nowMs = clock(),
            holdUntilMs = holdUntilMs,
        )

    /** Pauses background CarPlay probing while the driver selection dialog is on screen. */
    fun setPromptHold(held: Boolean) {
        promptHeld = held
        if (held) {
            AppLog.i("CarPlayWireless: background probe held (driver selection prompt visible)")
        }
    }

    /** Defers background CarPlay probing/AirPlay for [durationMs] (e.g. after AA pick or Cancel). */
    fun deferBackground(durationMs: Long) {
        val until = clock() + durationMs.coerceAtLeast(0L)
        if (until > holdUntilMs) holdUntilMs = until
        activeIap2Runner?.stop()
        activeIap2Runner = null
        AppLog.i("CarPlayWireless: background probe deferred for ${durationMs}ms")
    }

    /**
     * Explicitly connects to a chosen iPhone [mac] from the driver selector: clears any hold,
     * ensures the wireless listener is started, and immediately dials the phone over BT iAP2.
     */
    @SuppressLint("MissingPermission")
    fun connectToPhone(mac: String): Boolean {
        promptHeld = false
        holdUntilMs = 0L
        targetPhoneMac = mac
        targetPhoneUntilMs = clock() + com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.NativeDriverSelectionPolicy.CHOSEN_EXCLUSIVE_MS
        if (!running.get()) {
            if (!start()) return false
        } else {
            if (activeConfig.link == CarPlayWirelessLink.WIFI_DIRECT) ensureWifiDirectApReady()
            nudgeReconnect()
        }
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return true
        val bt = bluetooth ?: return true
        Thread({
            val dev = runCatching {
                adapter.bondedDevices.orEmpty().firstOrNull { it.address.equals(mac, ignoreCase = true) }
            }.getOrNull()
            if (dev != null && running.get() && !isLive && !aaSessionLive() && !isDeferred()) {
                AppLog.i("CarPlayWireless: explicit BT iAP2 dial to ${dev.name ?: dev.address}")
                if (bt.connectTo(dev)) {
                    recordKnownPhone(appContext, dev.address)
                }
            }
        }, "carplay-bt-explicit").apply { isDaemon = true; start() }
        return true
    }

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) {
            if (!isLive && !aaSessionLive()) nudgeReconnect()
            return true
        }
        val signer = CarPlayIdentityStore.signer(appContext, base64)
        if (signer == null) {
            AppLog.i("CarPlayWireless: not started (no MFi identity configured)")
            CarPlayHandshakeLog.record("Start skipped: ${CarPlayIdentityStore.statusLine(appContext)}")
            running.set(false)
            return false
        }
        CarPlayHandshakeLog.clearAuthError()
        stoppedByUser = false
        val startedAt = generation.get()
        val config = link()
        activeConfig = config
        val wifi = if (config.link == CarPlayWirelessLink.WIFI_DIRECT) {
            // Reuse an existing Wi-Fi Direct group whenever p2p0 is already up so Connect Now never rotates SSID/passphrase.
            refreshExistingP2pGroup()
            val existing = resolveWifiNetwork()
            if (existing != null && !existing.ssid.isNullOrBlank() && existing.passphrase != null) {
                CarPlayHandshakeLog.record("Reusing existing Wi-Fi Direct group '${existing.ssid}' (${existing.interfaceName} ${existing.ipv4.hostAddress})")
                existing
            } else {
                startLocalHotspotIfSupported()
                waitForWifiNetwork()
            }
        } else {
            waitForNamedNetwork(config)
        }
        if (generation.get() != startedAt) {
            AppLog.i("CarPlayWireless: start overtaken by a stop; this one builds nothing")
            return false
        }
        if (wifi == null) {
            AppLog.w("CarPlayWireless: not started (no active Wi-Fi/AP IPv4 address, link ${config.link})")
            CarPlayHandshakeLog.record("Start failed: no active Wi-Fi/P2P interface (link=${config.link})")
            running.set(false)
            return false
        }
        activeWifiInfo = wifi
        val (btMacBytes, hasRealBtMac) = resolveBluetoothMac()
        hasRealBluetoothMac = hasRealBtMac
        val macText = formatMac(btMacBytes)
        val identity = storage.identity()
        val publicKeyHex = hex(identity.publicKey)
        cachedBtMacBytes = btMacBytes
        cachedMacText = macText
        cachedPublicKeyHex = publicKeyHex
        val (width, height) = displaySize()

        return try {
            // Start AirPlay RTSP server on dual-stack :: (fallback 0.0.0.0) port 7000 BEFORE BT iAP2.
            val airPlay = startAirPlayServer(macText, identity, signer, width, height)
            server = airPlay
            CarPlayHandshakeLog.record(
                "AirPlay RTSP listening on port $airPlayPort (iface=${wifi.interfaceName}, v4=${wifi.ipv4.hostAddress}, v6=${wifi.ipv6LinkLocal?.hostAddress?.substringBefore('%') ?: "none"}, ssid='${wifi.ssid}', id=$macText)"
            )
            AppLog.i("CarPlayWireless: AirPlay listening on port $airPlayPort (iface=${wifi.interfaceName}, wifi=${wifi.ipv4.hostAddress}, ssid='${wifi.ssid}', wpa=${wifi.passphrase != null}, ch=${wifi.channel}, id=$macText, realBtMac=$hasRealBtMac)")

            // Hold MulticastLock while wireless CarPlay discovery is active.
            acquireMulticastLock()
            val responder = runCatching { startMdnsResponder(wifi, macText, identity.pairingId, publicKeyHex) }
                .onFailure {
                    CarPlayHandshakeLog.record("mDNS responder warning (${it.javaClass.simpleName}: ${it.message}) — keeping AirPlay RTSP running")
                }
                .getOrNull()
            mdns = responder
            onStage("WIFI_READY", wifi.ipv4.hostAddress ?: "")

            val adapter = BluetoothAdapter.getDefaultAdapter()
            if (adapter != null) {
                val bt = CarPlayBluetoothIap2(
                    adapter = adapter,
                    isBusy = { isLive || aaSessionLive() || isDeferred() },
                    onIap2Connected = { device, stream ->
                        onBluetoothIap2Connected(device, stream, signer, btMacBytes, hasRealBtMac, macText, identity.pairingId, publicKeyHex)
                    },
                )
                if (bt.start()) {
                    bluetooth = bt
                    startBondedProbe(adapter, bt)
                }
            } else {
                AppLog.w("CarPlayWireless: no Bluetooth adapter available; mDNS/AirPlay only")
                CarPlayHandshakeLog.record("No Bluetooth adapter available; mDNS/AirPlay only")
            }
            true
        } catch (e: Exception) {
            val msg = "CarPlayWireless start failed (${e.javaClass.simpleName}: ${e.message})"
            AppLog.e(msg, e)
            CarPlayHandshakeLog.record(msg)
            stopAll()
            false
        }
    }

    private fun startAirPlayServer(
        macText: String,
        identity: com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayIdentity,
        signer: CarPlaySigner,
        width: Int,
        height: Int,
    ): AirPlayServer {
        val info = CarPlayNativeInfo.config(product, macText, width, height, densityDpi(), options(), wireless = true)
        val candidates = listOfNotNull(
            runCatching { InetAddress.getByName("::") }.getOrNull(),
            runCatching { InetAddress.getByName("0.0.0.0") }.getOrNull(),
        )
        // Pass 1: strictly try port 7000 on :: and 0.0.0.0 before ever falling back to ephemeral port 0.
        var lastError: Exception? = null
        for (strictPort in listOf(true, false)) {
            for (bind in candidates) {
                val airPlay = AirPlayServer(
                    bindAddress = bind,
                    info = info,
                    identity = identity,
                    pairings = storage.pairings(),
                    signer = signer,
                    video = video,
                    audio = audio,
                    listener = WirelessAirPlayEvents(),
                    elapsed = clock,
                    acceptsPeer = { peer -> !peer.isLoopbackAddress },
                )
                try {
                    airPlayPort = airPlay.start(strictPort = strictPort)
                    CarPlayHandshakeLog.record("AirPlay bound ${bind.hostAddress}:$airPlayPort (SO_REUSEADDR, TCP_NODELAY)")
                    return airPlay
                } catch (e: Exception) {
                    lastError = e
                    runCatching { airPlay.close() }
                    val targetPort = if (strictPort) "7000" else "ephemeral"
                    CarPlayHandshakeLog.record("AirPlay bind ${bind.hostAddress}:$targetPort failed (${e.javaClass.simpleName}: ${e.message})")
                }
            }
        }
        throw lastError ?: IOException("Unable to bind AirPlay RTSP server")
    }

    private fun startMdnsResponder(
        wifi: WifiNetworkInfo,
        macText: String,
        pairingId: String,
        publicKeyHex: String,
    ): CarPlayMdnsResponder {
        val responder = CarPlayMdnsResponder(
            context = appContext,
            config = CarPlayMdnsResponder.Config(
                displayName = product.name,
                deviceIdMac = macText,
                model = "CarPlay,1",
                pairingId = pairingId,
                publicKeyHex = publicKeyHex,
                airPlayPort = airPlayPort,
                sourceVersion = "220.68",
                features = "0x5A7FFFF7,0x1E",
                flags = "0x4",
            ),
            bindAddress = wifi.ipv4,
            interfaceName = wifi.interfaceName,
            ipv6LinkLocal = wifi.ipv6LinkLocal,
            onPhoneService = { svc ->
                AppLog.i("CarPlayWireless: discovered iPhone mDNS service ${svc.instanceName} at ${svc.address.hostAddress}:${svc.port}")
            },
        )
        responder.start()
        return responder
    }

    fun onSurfaceReady(width: Int, height: Int) {
        AppLog.i("CarPlayWireless: surface ready ${width}x$height")
        server?.requestKeyframe("new surface")
    }

    fun sendTouch(contacts: List<AirPlayTouchReport.Contact>): Boolean {
        val size = videoSizeFlow.value ?: return false
        return server?.sendTouch(contacts, size.first, size.second) == true
    }

    fun sendHidReport(uid: Long, report: ByteArray): Boolean =
        server?.sendHidReport(uid, report) == true

    /** Ends the current active wireless CarPlay projection session without stopping the background listener. */
    fun stopSession(reason: String) {
        val wasActive: Boolean
        synchronized(sessionLock) {
            wasActive = sessionActive
            sessionActive = false
            isLive = false
        }
        if (wasActive) {
            AppLog.i("CarPlayWireless: session ended ($reason)")
            runCatching { server?.disconnectCurrent(reason) }
            activeIap2Runner?.stop()
            activeIap2Runner = null
            runCatching { video.unhookKeyframeRequests() }
            runCatching { video.stop("CarPlay wireless ended") }
            runCatching { audio.close() }
            runCatching { gate.end() }
            videoSizeFlow.value = null
            phaseFlow.value = Phase.Idle
            endsFlow.value = endsFlow.value + 1
            mdns?.resetDiscovery()
        }
        if (reason == CarPlayNativeManager.USER_EXIT) {
            // Fully disconnect on explicit user exit: tear down the P2P AP too so the iPhone
            // does not auto-reconnect 2 seconds later and can rejoin normal Wi-Fi.
            stoppedByUser = true
            stopAll(removeP2pGroup = true)
        }
    }

    fun stopAll(removeP2pGroup: Boolean = false) {
        generation.incrementAndGet()
        running.set(false)
        stopSession("wireless manager stopped")
        activeIap2Runner?.stop()
        activeIap2Runner = null
        runCatching { bluetooth?.close() }
        bluetooth = null
        runCatching { mdns?.close() }
        mdns = null
        runCatching { server?.close() }
        server = null
        if (removeP2pGroup) {
            stopLocalHotspot()
        }
        releaseMulticastLock()
    }

    /** Clears any stale BT iAP2 handoff and refreshes mDNS discovery so an idle iPhone reconnects. */
    fun nudgeReconnect() {
        val existingRunner = activeIap2Runner
        if (existingRunner != null && existingRunner.isWaitingForAirPlay(clock())) {
            AppLog.i("CarPlayWireless: nudge skipped while waiting for iPhone on Wi-Fi; re-announcing mDNS")
            mdns?.reannounceNow()
            return
        }
        AppLog.i("CarPlayWireless: nudging idle reconnect")
        CarPlayHandshakeLog.record("Reconnect nudge: resetting stale iAP2 & re-announcing mDNS")
        activeIap2Runner?.stop()
        activeIap2Runner = null
        mdns?.resetDiscovery()
        mdns?.reannounceNow()
    }

    /**
     * Used by the Home screen "Connect Now" button when idle OR stuck in a half-open state:
     * cleanly resets any hung AirPlay client / mDNS socket, re-verifies the active p2p0/hotspot
     * interface, restarts AirPlay/mDNS if needed, re-announces mDNS immediately, and dials the iPhone.
     */
    @SuppressLint("MissingPermission")
    fun forceReconnect(): Boolean {
        promptHeld = false
        holdUntilMs = 0L
        CarPlayHandshakeLog.clearAuthError()
        CarPlayHandshakeLog.record("Connect Now tapped: resetting hung sockets & verifying Wi-Fi link")

        if (!running.get()) {
            return start()
        }

        // NEVER tear down an active TCP/RTSP handshake or live session when Connect Now is tapped.
        val handshakeActive = synchronized(sessionLock) { sessionActive || isLive }
        if (handshakeActive) {
            CarPlayHandshakeLog.record("Connect Now ignored: active AirPlay TCP/RTSP handshake or live session in progress")
            if (isLive) onRaiseScreen()
            return true
        }

        // If iAP2 just sent StartWirelessSession recently, let the iPhone finish joining Wi-Fi instead of killing it.
        val existingRunner = activeIap2Runner
        if (existingRunner != null && existingRunner.isWaitingForAirPlay(clock())) {
            CarPlayHandshakeLog.record("Connect Now: iAP2 already waiting for iPhone on Wi-Fi — re-announcing mDNS without resetting")
            mdns?.reannounceNow()
            return true
        }

        activeIap2Runner?.stop()
        activeIap2Runner = null

        val config = activeConfig
        if (config.link == CarPlayWirelessLink.WIFI_DIRECT) {
            refreshExistingP2pGroup()
        }
        var wifi = CarPlayWirelessLinkPolicy.networkFor(config.link, ::resolveWifiNetwork) { currentNamedNetwork(config) }
        if (wifi == null && config.link == CarPlayWirelessLink.WIFI_DIRECT) {
            ensureWifiDirectApReady()
            wifi = resolveWifiNetwork()
        }
        if (wifi == null) {
            CarPlayHandshakeLog.record("Connect Now: no active p2p0/hotspot interface; performing full restart")
            stopAll()
            return start()
        }
        activeWifiInfo = wifi
        acquireMulticastLock()

        val signer = CarPlayIdentityStore.signer(appContext, base64)
        if (signer == null) {
            CarPlayHandshakeLog.record("Connect Now failed: ${CarPlayIdentityStore.statusLine(appContext)}")
            return false
        }
        val identity = storage.identity()
        val (width, height) = displaySize()
        val macText = cachedMacText.ifBlank { formatMac(resolveBluetoothMac().first) }
        val pubHex = cachedPublicKeyHex.ifBlank { hex(identity.publicKey) }

        if (server == null) {
            runCatching {
                server = startAirPlayServer(macText, identity, signer, width, height)
            }.onFailure {
                CarPlayHandshakeLog.record("Connect Now: AirPlay restart failed (${it.message})")
                return false
            }
        }

        // Rebuild mDNS if interface changed or socket closed; otherwise blast an immediate re-announce.
        val currentMdns = mdns
        if (currentMdns == null ||
            !currentMdns.boundInterfaceName.equals(wifi.interfaceName, ignoreCase = true) ||
            (!currentMdns.ipv4Joined && !currentMdns.ipv6Joined && !currentMdns.nsdRegistered)
        ) {
            runCatching { currentMdns?.close() }
            mdns = runCatching { startMdnsResponder(wifi, macText, identity.pairingId, pubHex) }
                .onFailure { CarPlayHandshakeLog.record("Connect Now: mDNS restart warning (${it.message})") }
                .getOrNull()
        } else {
            currentMdns.resetDiscovery()
            currentMdns.reannounceNow()
        }

        onStage("WIFI_READY", wifi.ipv4.hostAddress ?: "")

        // Trigger immediate single-flight BT iAP2 dial to likely iPhones only (skip earbuds/speakers).
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val bt = bluetooth
        if (adapter != null && bt != null && runCatching { adapter.isEnabled }.getOrDefault(false) &&
            connectNowInFlight.compareAndSet(false, true)
        ) {
            Thread({
                try {
                    val lastMac = lastPhoneMac(appContext)
                    val known = knownPhoneMacs(appContext)
                    val candidates = selectApplePhoneCandidates(adapter, known, lastMac, exclusiveTarget = null)
                    if (candidates.isEmpty()) {
                        CarPlayHandshakeLog.record("Connect Now: no paired iPhone found — waiting for incoming BT iAP2")
                    }
                    for (dev in candidates) {
                        if (!running.get() || isLive || aaSessionLive() || bt.isIap2Connected) break
                        val label = runCatching { dev.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: dev.address
                        CarPlayHandshakeLog.record("Connect Now: dialing BT iAP2 to $label (${dev.address})")
                        if (bt.connectTo(dev)) {
                            recordKnownPhone(appContext, dev.address)
                            break
                        }
                    }
                } finally {
                    connectNowInFlight.set(false)
                }
            }, "carplay-connect-now").apply { isDaemon = true; start() }
        }
        return true
    }

    override fun close() = stopAll()

    @SuppressLint("MissingPermission")
    private fun onBluetoothIap2Connected(
        device: BluetoothDevice,
        stream: BlockingDuplexByteStream,
        signer: CarPlaySigner,
        btMacBytes: ByteArray,
        hasRealBtMac: Boolean,
        macText: String,
        pairingId: String,
        publicKeyHex: String,
    ) {
        activeIap2Runner?.stop()
        if (aaSessionLive() || isDeferred()) {
            AppLog.i("CarPlayWireless: BT iAP2 from ${device.address} ignored (AA active or CarPlay deferred)")
            runCatching { stream.close() }
            return
        }
        recordKnownPhone(appContext, device.address)
        CarPlayHandshakeLog.record("BT iAP2 connected from ${device.name ?: device.address} (${device.address})")
        onStage("BT_CONNECTED", device.name ?: device.address)

        val config = activeConfig
        var wifi = CarPlayWirelessLinkPolicy.networkFor(config.link, ::resolveWifiNetwork) { currentNamedNetwork(config) }
        if (wifi == null && config.link == CarPlayWirelessLink.WIFI_DIRECT) {
            ensureWifiDirectApReady()
            wifi = resolveWifiNetwork()
        }
        if (wifi == null) {
            AppLog.w("CarPlayWireless: BT iAP2 from ${device.address} dropped (no active Wi-Fi)")
            CarPlayHandshakeLog.record("BT iAP2 dropped: no active Wi-Fi/P2P interface")
            runCatching { stream.close() }
            return
        }
        activeWifiInfo = wifi
        // Guarantee MulticastLock + AirPlay RTSP port 7000 + fresh mDNS BEFORE sending Wi-Fi creds over BT iAP2.
        acquireMulticastLock()
        if (server == null) {
            val identity = storage.identity()
            val (width, height) = displaySize()
            runCatching { server = startAirPlayServer(macText, identity, signer, width, height) }
                .onFailure { CarPlayHandshakeLog.record("AirPlay ensure failed before iAP2: ${it.message}") }
        }
        val activeMdns = mdns
        if (activeMdns == null || !activeMdns.boundInterfaceName.equals(wifi.interfaceName, ignoreCase = true)) {
            runCatching { activeMdns?.close() }
            mdns = runCatching { startMdnsResponder(wifi, macText, pairingId, publicKeyHex) }.getOrNull()
        } else {
            activeMdns.reannounceNow()
        }
        onStage("WIFI_READY", wifi.ipv4.hostAddress ?: "")

        val peerLabel = "${device.name ?: device.address} (${device.address})"
        val runner = WirelessIap2Runner(
            stream = stream,
            signer = signer,
            product = product,
            serialNumber = pairingId,
            btMacBytes = btMacBytes,
            includeBluetoothComponent = true,
            deviceIdMac = macText,
            publicKeyHex = publicKeyHex,
            airPlayPort = airPlayPort,
            wifi = wifi,
            peerLabel = peerLabel,
            serverStatus = {
                val m = mdns
                "srv=${server != null} v4=${m?.ipv4Joined == true} v6=${m?.ipv6Joined == true} nsd=${m?.nsdRegistered == true}"
            },
            clock = clock,
            onStage = onStage,
        )
        activeIap2Runner = runner
        runner.start()
    }

    private inner class WirelessAirPlayEvents : AirPlayServer.Listener {
        override fun onControlConnectionAccepted(peer: String): Boolean {
            synchronized(sessionLock) {
                if (sessionActive) return true
                if (aaSessionLive() || isDeferred() || !gate.begin("wireless $peer", aaSessionLive())) {
                    AppLog.w("CarPlayWireless: AirPlay connection from $peer refused (AA active or deferred)")
                    activeIap2Runner?.stop()
                    activeIap2Runner = null
                    return false
                }
                sessionActive = true
                video.hookKeyframeRequests { reason -> server?.requestKeyframe(reason) }
                audio.open()
                isLive = true
                phaseFlow.value = Phase.AirPlay
            }
            return true
        }

        override fun onControlConnection(peer: String) {
            AppLog.i("CarPlayWireless: AirPlay control connection from $peer")
            CarPlayHandshakeLog.record("AirPlay control open from $peer -> launching ProjectionActivity")
            onStage("AIRPLAY_CONNECTED", peer)
            onRaiseScreen()
        }

        override fun onSetupComplete(peer: String) {
            CarPlayHandshakeLog.record("AirPlay /setup complete for $peer -> ensuring ProjectionActivity visible")
            onStage("AIRPLAY_SETUP", peer)
            onRaiseScreen()
        }

        override fun onFlush() {
            this@CarPlayWirelessManager.onFlush()
        }

        override fun onAuthFailed(reason: String) {
            CarPlayHandshakeLog.record("AirPlay auth failed callback: $reason")
            onStage("AIRPLAY_AUTH_FAILED", reason)
        }

        override fun onVideoSize(width: Int, height: Int) {
            CarPlayHandshakeLog.record("AirPlay video stream size ${width}x$height")
            videoSizeFlow.value = width to height
        }

        override fun onStreaming() {
            AppLog.i("CarPlayWireless: streaming live!")
            CarPlayHandshakeLog.record("CarPlay streaming LIVE (first frame decoded)")
            phaseFlow.value = Phase.Streaming
            onStage("STREAMING", "")
        }

        override fun onRequestUi() {
            hostUiRequestsFlow.value = hostUiRequestsFlow.value + 1
        }

        override fun onEnded(reason: String) {
            CarPlayHandshakeLog.record("AirPlay session ended: $reason")
            stopSession(reason)
        }

        override fun onEndedBeforeSetup(reason: String) {
            CarPlayHandshakeLog.record("AirPlay ended before SETUP: $reason")
            stopSession(reason)
        }
    }

    private data class WifiNetworkInfo(
        val ipv4: Inet4Address,
        val ipv6LinkLocal: Inet6Address?,
        val interfaceName: String,
        val addresses: List<String>,
        val ssid: String,
        val passphrase: String?,
        val channel: Int,
    )

    /**
     * Re-creates (or re-reads) the Wi-Fi Direct AP if the P2P group was torn down or recreated
     * externally (for example by Native AA or when the Settings screen stopped the wireless stack)
     * while [CarPlayWirelessManager] stayed armed.
     */
    private fun ensureWifiDirectApReady() {
        if (resolveWifiNetwork() != null) return
        if (refreshExistingP2pGroup() && resolveWifiNetwork() != null) return
        AppLog.i("CarPlayWireless: Wi-Fi Direct AP missing (ssid='${hotspotSsid ?: "none"}', wpa=${!hotspotPassphrase.isNullOrEmpty()}); ensuring P2P group before dialing")
        hotspotSsid = null
        hotspotPassphrase = null
        startLocalHotspotIfSupported()
        waitForWifiNetwork()
    }

    @SuppressLint("MissingPermission")
    private fun ensureP2pHandle(): Pair<WifiP2pManager, WifiP2pManager.Channel>? {
        val existingMgr = p2pManager
        val existingCh = p2pChannel
        if (existingMgr != null && existingCh != null) return existingMgr to existingCh
        val mgr = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: return null
        val ch = mgr.initialize(appContext, Looper.getMainLooper(), null) ?: return null
        p2pManager = mgr
        p2pChannel = ch
        return mgr to ch
    }

    @SuppressLint("MissingPermission")
    private fun refreshExistingP2pGroup(): Boolean {
        val (mgr, ch) = ensureP2pHandle() ?: return false
        val latch = java.util.concurrent.CountDownLatch(1)
        var found = false
        try {
            mgr.requestGroupInfo(ch) { group ->
                if (group != null && !group.networkName.isNullOrEmpty() && !group.passphrase.isNullOrEmpty()) {
                    hotspotSsid = group.networkName
                    hotspotPassphrase = group.passphrase
                    hotspotChannel = readP2pGroupChannel(group)
                    found = true
                    AppLog.i("CarPlayWireless: refreshed Wi-Fi Direct AP (ssid='${hotspotSsid}', ch=$hotspotChannel, hasPass=true)")
                }
                latch.countDown()
            }
            latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            return false
        }
        return found
    }

    @SuppressLint("MissingPermission")
    private fun startLocalHotspotIfSupported() {
        hotspotSsid = null
        hotspotPassphrase = null
        val (mgr, ch) = ensureP2pHandle() ?: return

        // When Native AA is already managing Wi-Fi Direct, wait for its group instead of calling
        // createGroup() concurrently (which causes BUSY + removeGroup() thrashing between the two).
        if (nativeWifiDirectActive()) {
            AppLog.i("CarPlayWireless: Native AA manages Wi-Fi Direct; waiting for shared P2P group")
            repeat(20) {
                if (!running.get()) return
                if (refreshExistingP2pGroup()) {
                    ownsP2pGroup = false
                    return
                }
                try { Thread.sleep(300) } catch (_: InterruptedException) { return }
            }
            AppLog.i("CarPlayWireless: shared Wi-Fi Direct group not ready after wait; creating group directly")
        }

        val latch = java.util.concurrent.CountDownLatch(1)
        fun readGroup() {
            mgr.requestGroupInfo(ch) { group ->
                if (group != null && !group.networkName.isNullOrEmpty()) {
                    hotspotSsid = group.networkName
                    hotspotPassphrase = group.passphrase
                    hotspotChannel = readP2pGroupChannel(group)
                    AppLog.i("CarPlayWireless: Wi-Fi Direct AP ready (ssid='${hotspotSsid}', ch=$hotspotChannel, hasPass=${!hotspotPassphrase.isNullOrEmpty()})")
                }
                latch.countDown()
            }
        }
        try {
            // Check if a P2P group already exists, otherwise create a fresh Group Owner AP.
            mgr.requestGroupInfo(ch) { existing ->
                if (existing != null && !existing.networkName.isNullOrEmpty() && !existing.passphrase.isNullOrEmpty()) {
                    hotspotSsid = existing.networkName
                    hotspotPassphrase = existing.passphrase
                    hotspotChannel = readP2pGroupChannel(existing)
                    ownsP2pGroup = false
                    AppLog.i("CarPlayWireless: reusing Wi-Fi Direct AP (ssid='${hotspotSsid}', ch=$hotspotChannel)")
                    latch.countDown()
                } else {
                    ownsP2pGroup = true
                    mgr.createGroup(
                        ch,
                        object : WifiP2pManager.ActionListener {
                            override fun onSuccess() {
                                Thread({
                                    repeat(12) {
                                        if (!hotspotSsid.isNullOrEmpty()) return@Thread
                                        try { Thread.sleep(250) } catch (_: InterruptedException) { return@Thread }
                                        mgr.requestGroupInfo(ch) { g ->
                                            if (g != null && !g.networkName.isNullOrEmpty()) {
                                                hotspotSsid = g.networkName
                                                hotspotPassphrase = g.passphrase
                                                hotspotChannel = readP2pGroupChannel(g)
                                                AppLog.i("CarPlayWireless: Wi-Fi Direct AP created (ssid='${hotspotSsid}', ch=$hotspotChannel, hasPass=${!hotspotPassphrase.isNullOrEmpty()})")
                                                latch.countDown()
                                            }
                                        }
                                    }
                                    latch.countDown()
                                }, "carplay-p2p-wait").apply { isDaemon = true; start() }
                            }

                            override fun onFailure(reason: Int) {
                                ownsP2pGroup = false
                                AppLog.w("CarPlayWireless: Wi-Fi Direct createGroup failed (reason=$reason); checking existing group")
                                readGroup()
                            }
                        },
                    )
                }
            }
            latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: Exception) {
            ownsP2pGroup = false
            AppLog.w("CarPlayWireless: Wi-Fi Direct unavailable (${e.javaClass.simpleName}: ${e.message})")
        }
    }

    private fun stopLocalHotspot() {
        val mgr = p2pManager
        val ch = p2pChannel
        val owned = ownsP2pGroup
        p2pManager = null
        p2pChannel = null
        ownsP2pGroup = false
        if (mgr != null && ch != null && CarPlayWirelessLinkPolicy.shouldRemoveP2pGroupOnStop(owned, nativeWifiDirectActive())) {
            runCatching { mgr.removeGroup(ch, null) }
        }
        hotspotSsid = null
        hotspotPassphrase = null
    }

    private fun waitForWifiNetwork(): WifiNetworkInfo? {
        repeat(15) {
            resolveWifiNetwork()?.let { return it }
            try { Thread.sleep(300) } catch (_: InterruptedException) { return null }
        }
        return null
    }

    /** Waits for the named network as [waitForWifiNetwork] does; any refusal but a missing address ends it at once. */
    private fun waitForNamedNetwork(config: LinkConfig): WifiNetworkInfo? {
        var refusal = CarPlayWirelessLinkPolicy.Refusal.NO_ADDRESS
        repeat(15) {
            when (val pick = resolveNamedNetwork(config)) {
                is CarPlayWirelessLinkPolicy.Pick.Use -> return namedNetworkInfo(pick)
                is CarPlayWirelessLinkPolicy.Pick.Refuse -> {
                    refusal = pick.refusal
                    if (refusal != CarPlayWirelessLinkPolicy.Refusal.NO_ADDRESS) {
                        AppLog.w(refusal.line)
                        return null
                    }
                }
            }
            try { Thread.sleep(300) } catch (_: InterruptedException) { return null }
        }
        AppLog.w(refusal.line)
        return null
    }

    /** The named network as it is now, for an iAP2 connect after start; a refusal is logged and drops the connect. */
    private fun currentNamedNetwork(config: LinkConfig): WifiNetworkInfo? =
        when (val pick = resolveNamedNetwork(config)) {
            is CarPlayWirelessLinkPolicy.Pick.Use -> namedNetworkInfo(pick)
            is CarPlayWirelessLinkPolicy.Pick.Refuse -> { AppLog.w(pick.refusal.line); null }
        }

    @Suppress("DEPRECATION")
    private fun resolveNamedNetwork(config: LinkConfig): CarPlayWirelessLinkPolicy.Pick {
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull().orEmpty()
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .mapNotNull { iface ->
                iface.inetAddresses.toList().filterIsInstance<Inet4Address>().firstOrNull { !it.isLoopbackAddress }?.hostAddress
                    ?.let { CarPlayWirelessLinkPolicy.Interface(iface.name, it) }
            }
        val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val info = runCatching { wifiManager?.connectionInfo }.getOrNull()
        val stationSsid = CarPlayWirelessLinkPolicy.stationSsid(info?.ssid)
        val stationIpv4 = info?.let { CarPlayWirelessLinkPolicy.ipv4Text(it.ipAddress) }
        return CarPlayWirelessLinkPolicy.pick(config.ssid, config.password, stationSsid, stationIpv4, interfaces)
    }

    /** Only the IPv4 address goes out in iAP2: the iPhone uses mDNS for both A and AAAA link-local records. */
    @Suppress("DEPRECATION")
    private fun namedNetworkInfo(pick: CarPlayWirelessLinkPolicy.Pick.Use): WifiNetworkInfo {
        val ipv4 = InetAddress.getByName(pick.ipv4) as Inet4Address
        val iface = runCatching { NetworkInterface.getByName(pick.interfaceName) }.getOrNull()
        val ipv6 = CarPlayMdnsResponder.findLinkLocalIpv6(iface)
        val channel = if (pick.station) {
            val info = runCatching { (appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo }.getOrNull()
            channelOf(Build.VERSION.SDK_INT) { info?.frequency }
        } else 0
        AppLog.i("CarPlayWireless: named network '${pick.ssid}' on ${pick.interfaceName} (${pick.ipv4}, ch=$channel)")
        CarPlayHandshakeLog.record("Hotspot interface ready: ${pick.interfaceName} v4=${pick.ipv4} v6=${ipv6?.hostAddress?.substringBefore('%') ?: "none"} ssid='${pick.ssid}'")
        return WifiNetworkInfo(ipv4, ipv6, pick.interfaceName, listOf(pick.ipv4), pick.ssid, pick.passphrase, channel)
    }

    private fun resolveWifiNetwork(): WifiNetworkInfo? {
        val ifaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull() ?: return null
        val upIfaces = ifaces.filter { runCatching { it.isUp && !it.isLoopback && !it.isVirtual }.getOrDefault(false) }
        val interfaces = upIfaces.mapNotNull { iface ->
            iface.inetAddresses.toList()
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress }
                ?.hostAddress
                ?.let { CarPlayWirelessLinkPolicy.Interface(iface.name, it) }
        }
        val pick = CarPlayWirelessLinkPolicy.pickWifiDirect(hotspotSsid, hotspotPassphrase, interfaces) ?: return null
        val ipv4 = InetAddress.getByName(pick.ipv4) as Inet4Address
        val matchedIface = upIfaces.firstOrNull { it.name.equals(pick.interfaceName, ignoreCase = true) }
        val ipv6 = CarPlayMdnsResponder.findLinkLocalIpv6(matchedIface)
        return WifiNetworkInfo(ipv4, ipv6, pick.interfaceName, listOf(pick.ipv4), pick.ssid, passphrase = pick.passphrase, channel = hotspotChannel)
    }

    private fun readP2pGroupChannel(group: android.net.wifi.p2p.WifiP2pGroup): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val freq = runCatching { group.frequency }.getOrDefault(0)
            if (freq > 0) return frequencyToChannel(freq)
        }
        return 36
    }

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun resolveBluetoothMac(): Pair<ByteArray, Boolean> {
        val configured = runCatching { com.andrerinas.openheadunit.App.provide(appContext).settings.bluetoothAddress }.getOrNull()
        parseMac(configured)?.takeIf { !it.contentEquals(FAKE_BT_MAC) }?.let { return it to true }

        val helperMac = runCatching {
            com.andrerinas.openheadunit.utils.BluetoothHelper.getBluetoothMacAddress(appContext)
        }.getOrNull()
        parseMac(helperMac)?.takeIf { !it.contentEquals(FAKE_BT_MAC) }?.let { return it to true }

        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_BT_MAC, null)
        parseMac(saved)?.let { return it to false }

        val generated = ByteArray(6)
        SecureRandom().nextBytes(generated)
        generated[0] = ((generated[0].toInt() and 0xFC) or 0x02).toByte()
        prefs.edit().putString(KEY_BT_MAC, formatMac(generated)).apply()
        return generated to false
    }

    @SuppressLint("MissingPermission")
    private fun startBondedProbe(adapter: BluetoothAdapter, bt: CarPlayBluetoothIap2) {
        Thread({
            while (running.get()) {
                val runnerActive = activeIap2Runner?.isStopped == false
                if (!isLive && !aaSessionLive() && !isDeferred() && !bt.isIap2Connected && !bt.isDialing && !runnerActive &&
                    runCatching { adapter.isEnabled }.getOrDefault(false)
                ) {
                    val exclusiveTarget = targetPhoneMac?.takeIf { clock() < targetPhoneUntilMs }
                    val lastPhone = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_LAST_PHONE_BT, null)
                    val known = knownPhoneMacs(appContext)
                    val candidates = selectApplePhoneCandidates(adapter, known, lastPhone, exclusiveTarget)
                    for (dev in candidates) {
                        if (!running.get() || isLive || aaSessionLive() || isDeferred() || bt.isIap2Connected || activeIap2Runner?.isStopped == false) break
                        if (bt.connectTo(dev)) {
                            recordKnownPhone(appContext, dev.address)
                            break
                        }
                    }
                }
                try {
                    Thread.sleep(6_000L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "carplay-bt-probe").apply { isDaemon = true; start() }
    }

    @SuppressLint("MissingPermission")
    private fun selectApplePhoneCandidates(
        adapter: BluetoothAdapter,
        knownMacs: Set<String>,
        lastPhoneMac: String?,
        exclusiveTarget: String?,
    ): List<BluetoothDevice> {
        val all = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        val scoped = if (exclusiveTarget != null) {
            all.filter { it.address.equals(exclusiveTarget, ignoreCase = true) }
        } else {
            all.filter { isLikelyApplePhone(it, knownMacs, lastPhoneMac) }
        }
        return scoped.sortedByDescending { dev ->
            val name = runCatching { dev.name }.getOrNull().orEmpty().lowercase(Locale.ROOT)
            when {
                dev.address.equals(lastPhoneMac, ignoreCase = true) -> 4
                knownMacs.any { it.equals(dev.address, ignoreCase = true) } -> 3
                "iphone" in name || "ipad" in name -> 2
                else -> 1
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun isLikelyApplePhone(
        device: BluetoothDevice,
        knownMacs: Set<String>,
        lastPhoneMac: String?,
    ): Boolean {
        val uuids = runCatching { device.uuids?.map { it.uuid }.orEmpty() }.getOrDefault(emptyList())
        if (CarPlayBluetoothIap2.UUID_IAP2_DEVICE in uuids || CarPlayBluetoothIap2.UUID_CARPLAY_SERVICE in uuids) {
            return true
        }
        val name = runCatching { device.name }.getOrNull().orEmpty().lowercase(Locale.ROOT)
        if ("iphone" in name || "ipad" in name || "apple" in name) return true
        val majorClass = runCatching { device.bluetoothClass?.majorDeviceClass }.getOrNull()
        if (majorClass == BluetoothClass.Device.Major.AUDIO_VIDEO ||
            majorClass == BluetoothClass.Device.Major.PERIPHERAL ||
            majorClass == BluetoothClass.Device.Major.WEARABLE ||
            majorClass == BluetoothClass.Device.Major.HEALTH
        ) {
            return false
        }
        val mac = device.address.orEmpty()
        if (mac.equals(lastPhoneMac, ignoreCase = true)) return true
        if (knownMacs.any { it.equals(mac, ignoreCase = true) }) return true
        return majorClass == BluetoothClass.Device.Major.PHONE
    }

    private fun acquireMulticastLock() {
        if (multicastLock?.isHeld == true) return
        runCatching {
            val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val lock = wifiManager.createMulticastLock("carplay-mdns-lock")
            lock.setReferenceCounted(false)
            lock.acquire()
            multicastLock = lock
            CarPlayHandshakeLog.record("MulticastLock acquired")
        }.onFailure {
            CarPlayHandshakeLog.record("MulticastLock acquire failed (${it.message})")
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            multicastLock?.takeIf { it.isHeld }?.release()
            CarPlayHandshakeLog.record("MulticastLock released")
        }
        multicastLock = null
    }

    /**
     * Drives iAP2 over a Bluetooth RFCOMM stream for Wireless CarPlay:
     * MFi Auth + Identification (Bluetooth + VehicleInfo + CarPlay components) + WiFiInformation (0x5703) + StartSession (0x4301).
     */
    private class WirelessIap2Runner(
        private val stream: BlockingDuplexByteStream,
        private val signer: CarPlaySigner,
        private val product: CarPlayNativeProduct,
        private val serialNumber: String,
        private val btMacBytes: ByteArray,
        private val includeBluetoothComponent: Boolean,
        private val deviceIdMac: String,
        private val publicKeyHex: String,
        private val airPlayPort: Int,
        private val wifi: WifiNetworkInfo,
        private val peerLabel: String,
        private val serverStatus: () -> String,
        private val clock: () -> Long,
        private val onStage: (stage: String, detail: String) -> Unit = { _, _ -> },
    ) {
        private val link = Iap2Link()
        private val framer = Iap2Csm.Framer()
        private val stopped = AtomicBoolean(false)
        private var thread: Thread? = null
        private var omitted: Set<Int> = emptySet()
        private var retriedIdentify = false
        private var wifiInfoSent = 0
        private var lastWifiInfoSentMs = 0L
        @Volatile private var startSent = false
        @Volatile private var lastStartSentMs = 0L

        val isStopped: Boolean get() = stopped.get()

        fun isWaitingForAirPlay(nowMs: Long): Boolean =
            !stopped.get() && startSent && (nowMs - lastStartSentMs) < 12_000L

        fun start() {
            thread = Thread({ run() }, "carplay-bt-iap2-ctrl").apply { isDaemon = true; start() }
        }

        fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            runCatching { stream.close() }
            thread?.interrupt()
        }

        private fun run() {
            try {
                // On Bluetooth RFCOMM, send the detect marker and negotiate as accessory.
                link.start(initiateNegotiate = true, clock())
                flush()
                while (!stopped.get()) {
                    val chunk = stream.recv(4096, 250L)
                    if (stopped.get()) break
                    val now = clock()
                    when {
                        chunk == null -> Unit
                        chunk.isEmpty() -> { link.feedEof(); break }
                        else -> link.feed(chunk, now)
                    }
                    link.advanceTime(now)
                    drain()
                    flush()
                }
            } catch (e: IOException) {
                if (!stopped.get()) AppLog.w("CarPlayWireless: BT iAP2 ended (${e.message})")
            } catch (e: RuntimeException) {
                if (!stopped.get()) AppLog.w("CarPlayWireless: BT iAP2 failed (${e.javaClass.simpleName}: ${e.message})")
            } finally {
                runCatching { stream.close() }
            }
        }

        private fun drain() {
            while (true) {
                val event = link.pollEvent() ?: return
                when (event) {
                    is Iap2Link.Event.Control -> {
                        val frames = try { framer.offer(event.bytes) } catch (e: Iap2FormatException) {
                            AppLog.w("CarPlayWireless: iAP2 framing error (${e.message})")
                            stop()
                            return
                        }
                        for (frame in frames) onFrame(frame)
                    }
                    is Iap2Link.Event.FileTransfer -> Unit
                    is Iap2Link.Event.Dead -> {
                        AppLog.i("CarPlayWireless: BT iAP2 link closed (${event.error?.text ?: "eof"})")
                        stop()
                        return
                    }
                }
            }
        }

        private fun onFrame(frame: Iap2Frame) {
            when (frame.messageId) {
                Iap2Messages.REQUEST_CERTIFICATE -> {
                    val cert = try { signer.certificate() } catch (e: SignerException) {
                        AppLog.w("CarPlayWireless: MFi cert failed (${e.message})")
                        stop()
                        return
                    }
                    sendFrame(Iap2Messages.certificate(cert))
                }
                Iap2Messages.REQUEST_CHALLENGE -> {
                    val challenge = Iap2Messages.challenge(frame) ?: return
                    val sig = try { signer.sign(challenge) } catch (e: SignerException) {
                        AppLog.w("CarPlayWireless: MFi sign failed (${e.message})")
                        stop()
                        return
                    }
                    sendFrame(Iap2Messages.response(sig))
                }
                Iap2Messages.AUTHENTICATION_SUCCEEDED -> {
                    AppLog.i("CarPlayWireless: BT iAP2 authentication succeeded ($peerLabel)")
                    CarPlayHandshakeLog.record("BT iAP2 authentication succeeded ($peerLabel)")
                }
                Iap2Messages.AUTHENTICATION_FAILED -> {
                    AppLog.w("CarPlayWireless: BT iAP2 authentication failed ($peerLabel)")
                    CarPlayHandshakeLog.record("BT iAP2 authentication failed ($peerLabel)")
                    onStage("AIRPLAY_AUTH_FAILED", "CarPlay auth failed over Bluetooth")
                    stop()
                }
                Iap2Messages.START_IDENTIFICATION -> sendFrame(buildWirelessIdentification())
                Iap2Messages.IDENTIFICATION_ACCEPTED -> AppLog.i("CarPlayWireless: BT iAP2 identification accepted ($peerLabel)")
                Iap2Messages.IDENTIFICATION_REJECTED -> {
                    val rej = runCatching { Iap2Messages.rejection(frame) }.getOrNull()
                    if (!retriedIdentify && rej != null && rej.messageIds.isNotEmpty() && rej.otherParams.isEmpty()) {
                        retriedIdentify = true
                        omitted = rej.messageIds
                        AppLog.i("CarPlayWireless: retrying BT identification without ${omitted.joinToString(",") { Iap2Messages.hexId(it) }}")
                        sendFrame(buildWirelessIdentification())
                    } else {
                        AppLog.w("CarPlayWireless: BT iAP2 identification rejected ($peerLabel)")
                    }
                }
                Iap2Messages.REQUEST_WIFI_INFORMATION -> sendWifiInformation(explicit = true)
                Iap2Messages.PHONE_TRANSPORT_INFO -> {
                    val phoneBt = Iap2Messages.phoneBluetoothAddress(frame)
                    AppLog.i("CarPlayWireless: phone BT transport info ($phoneBt)")
                    sendWifiInformation(explicit = false)
                }
                Iap2Messages.CARPLAY_AVAILABILITY -> {
                    val wireless = runCatching { Iap2Messages.wirelessAvailable(frame) }.getOrNull()
                    AppLog.i("CarPlayWireless: CarPlay availability (wireless=$wireless)")
                    sendStartWirelessSession()
                }
                Iap2Messages.WIRELESS_CARPLAY_UPDATE -> {
                    val avail = runCatching { Iap2Messages.wirelessUpdateAvailable(frame) }.getOrNull()
                    AppLog.i("CarPlayWireless: WirelessCarPlayUpdate available=$avail")
                    if (avail == true) sendStartWirelessSession()
                }
            }
        }

        private fun buildWirelessIdentification(): Iap2Frame = Iap2Csm.build(Iap2Messages.IDENTIFICATION_INFORMATION) {
            string(0, product.name)
            string(1, product.modelIdentifier)
            string(2, product.manufacturer)
            string(3, serialNumber)
            string(4, product.firmwareVersion)
            string(5, product.hardwareVersion)
            u16List(6, WIRELESS_SENT.filter { it !in omitted })
            u16List(7, WIRELESS_RECEIVED.filter { it !in omitted })
            u8(8, 0)
            u16(9, 0)
            string(12, "en")
            string(13, "en")
            if (includeBluetoothComponent) {
                group(17) {
                    u16(0, 0xF0F1)
                    string(1, "Bluetooth")
                    void(2)
                    bytes(3, btMacBytes)
                }
            }
            group(20) {
                u16(0, 0xF0F2)
                string(1, "VehicleInfo")
                u8(2, 0)
                bytes(3, btMacBytes)
                string(6, product.name)
            }
            group(24) {
                u16(0, 0xF0F0)
                string(1, "CarPlay")
                void(2)
                void(4)
            }
        }

        private fun sendWifiInformation(explicit: Boolean) {
            val now = clock()
            val cooldown = if (explicit) 1_500L else 3_000L
            if (wifiInfoSent > 0 && now - lastWifiInfoSentMs < cooldown) return
            if (!explicit && wifiInfoSent >= 1) return
            wifiInfoSent++
            lastWifiInfoSentMs = now
            AppLog.i("CarPlayWireless: sending WiFiInformation to $peerLabel (ssid='${wifi.ssid}', ch=${wifi.channel})")
            CarPlayHandshakeLog.record("iAP2 sending WiFiInformation ssid='${wifi.ssid}' iface=${wifi.interfaceName} ip=${wifi.ipv4.hostAddress} ch=${wifi.channel}")
            sendFrame(Iap2Messages.wifiInformation(wifi.ssid, wifi.passphrase, wifi.channel))
        }

        private fun sendStartWirelessSession() {
            val now = clock()
            if (startSent && now - lastStartSentMs < 3_500L) return
            startSent = true
            lastStartSentMs = now
            val msg = Iap2Messages.StartWirelessSession(
                addresses = wifi.addresses,
                port = airPlayPort,
                ssid = wifi.ssid,
                passphrase = wifi.passphrase,
                deviceIdentifier = deviceIdMac,
                publicKey = publicKeyHex,
                sourceVersion = "220.68",
                channel = wifi.channel,
            )
            val status = serverStatus()
            AppLog.i("CarPlayWireless: sending wireless StartSession to $peerLabel (${wifi.addresses.joinToString(",")}:$airPlayPort, ssid='${wifi.ssid}', ch=${wifi.channel}, srcvers=220.68, $status)")
            CarPlayHandshakeLog.record("iAP2 StartWirelessSession -> ${wifi.addresses.joinToString(",")}:$airPlayPort (ssid='${wifi.ssid}', ch=${wifi.channel}, srcvers=220.68, $status)")
            onStage("WAITING_AIRPLAY", wifi.ipv4.hostAddress ?: "")
            sendFrame(msg.frame())
        }

        private fun sendFrame(frame: Iap2Frame) {
            link.send(Iap2Link.CONTROL_SESSION_ID, frame.encode(), clock())
        }

        private fun flush() {
            val out = link.takeOutput()
            if (out.isNotEmpty()) stream.send(out)
        }
    }

    companion object {
        const val PREFS_NAME = "carplay_wireless"
        const val KEY_BT_MAC = "generated_bt_mac"
        const val KEY_LAST_PHONE_BT = "last_phone_bt"
        const val KEY_PROVEN_PHONES = "proven_carplay_phones"
        val FAKE_BT_MAC = byteArrayOf(0x02, 0x00, 0x00, 0x00, 0x00, 0x00)

        fun lastPhoneMac(context: Context): String? =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_PHONE_BT, null)

        fun knownPhoneMacs(context: Context): Set<String> {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val set = prefs.getStringSet(KEY_PROVEN_PHONES, emptySet()).orEmpty().toMutableSet()
            prefs.getString(KEY_LAST_PHONE_BT, null)?.takeIf { it.isNotBlank() }?.let { set.add(it) }
            return set
        }

        fun recordKnownPhone(context: Context, mac: String) {
            if (mac.isBlank()) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val updated = prefs.getStringSet(KEY_PROVEN_PHONES, emptySet()).orEmpty().toMutableSet()
            updated.add(mac)
            prefs.edit()
                .putString(KEY_LAST_PHONE_BT, mac)
                .putStringSet(KEY_PROVEN_PHONES, updated)
                .apply()
        }

        val WIRELESS_SENT = listOf(
            Iap2Messages.START_NOW_PLAYING, Iap2Messages.STOP_NOW_PLAYING,
            Iap2Messages.START_COMMUNICATIONS, Iap2Messages.STOP_COMMUNICATIONS,
            Iap2Messages.START_CALL_STATE, Iap2Messages.STOP_CALL_STATE,
            Iap2Messages.START_HID, Iap2Messages.ACCESSORY_HID_REPORT, Iap2Messages.STOP_HID,
            Iap2Messages.CARPLAY_START_SESSION,
            Iap2Messages.WIFI_INFORMATION,
        )

        val WIRELESS_RECEIVED = listOf(
            Iap2Messages.NOW_PLAYING_UPDATE,
            Iap2Messages.COMMUNICATIONS_UPDATE,
            Iap2Messages.CALL_STATE_UPDATE,
            Iap2Messages.DEVICE_HID_REPORT,
            Iap2Messages.CARPLAY_AVAILABILITY,
            Iap2Messages.WIRELESS_CARPLAY_UPDATE,
            Iap2Messages.PHONE_TRANSPORT_INFO,
            Iap2Messages.REQUEST_WIFI_INFORMATION,
        )

        fun formatMac(mac: ByteArray): String =
            mac.joinToString(":") { "%02X".format(Locale.US, it.toInt() and 0xff) }

        fun parseMac(text: String?): ByteArray? {
            if (text.isNullOrBlank()) return null
            val parts = text.trim().split(':', '-')
            if (parts.size != 6) return null
            return try {
                ByteArray(6) { parts[it].toInt(16).toByte() }
            } catch (_: NumberFormatException) {
                null
            }
        }

        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }

        /** `WifiInfo.getFrequency` is API 21; below it the channel is unknown and goes out as 0. */
        fun channelOf(sdk: Int, frequencyMhz: () -> Int?): Int =
            if (sdk >= Build.VERSION_CODES.LOLLIPOP) frequencyToChannel(frequencyMhz() ?: 5180) else 0

        fun frequencyToChannel(freqMhz: Int): Int = when {
            freqMhz in 2412..2472 -> (freqMhz - 2407) / 5
            freqMhz == 2484 -> 14
            freqMhz in 5170..5825 -> (freqMhz - 5000) / 5
            else -> 36
        }
    }
}
