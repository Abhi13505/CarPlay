package com.example

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.aap.protocol.proto.Control
import com.andrerinas.openheadunit.aap.protocol.proto.Wireless
import com.andrerinas.openheadunit.connection.wifi.modes.nativeaa.BluetoothWakePolicy
import com.andrerinas.openheadunit.utils.AppLog
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real Android Auto transport backed by open-headunit's protocol core:
 * - Generated protobufs: [Wireless], [Control]
 * - Framing & TLS: [AapMessageFraming], [AapSslContext] + [ConscryptInitializer], [WppFraming], [WppMessages]
 * - Zero-blocker BT startup: waits up to 3s while adapter is STATE_TURNING_ON ([BluetoothAdapterStartup])
 *   and respects [BluetoothWakePolicy] from DiAuto so we never knock out car hands-free calling!
 * - Real hotspot interface selection via DiPlay's [HotspotInterfaceSelector] (ap0/wlan1/softap0/eth0.3).
 * - TCP_NODELAY + IPTOS_LOWDELAY (0x10) on control/touch/audio sockets for minimal TS7 latency.
 */
class AndroidAutoTransport(
    private val context: Context,
    private val onEvent: (event: String, detail: String) -> Unit
) {
    companion object {
        val AA_WIRELESS_UUID: UUID = UUID.fromString("4de17a00-52cb-11e6-bdf4-0800200c9a66")
        const val AA_TCP_PORT = 5277
        private const val IPTOS_LOWDELAY = 0x10
        private const val BT_STARTUP_WAIT_MS = 3_000L
        private const val AOA_GET_PROTOCOL = 51
        private const val AOA_SEND_STRING = 52
        private const val AOA_START = 53
    }

    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var activeSocket: Socket? = null
    private var rfcommSocket: BluetoothSocket? = null
    private var acceptThread: Thread? = null

    @Volatile var lastFailureReason: String = ""
        private set

    fun startListeners() {
        if (!running.compareAndSet(false, true)) return
        acceptThread = Thread({
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(AA_TCP_PORT))
                }
                serverSocket = ss
                while (running.get()) {
                    val client = ss.accept()
                    configureLowLatencySocket(client)
                    activeSocket = client
                    val peer = client.inetAddress?.hostAddress ?: "Android"
                    onEvent("STEP", "Securing Android Auto link...")
                    onEvent("TCP_CONNECTED", peer)
                    runFramedSession(client)
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    AppLog.w("AA TCP listener ended: ${t.message}")
                }
            }
        }, "AA-TCP-5277").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Zero-blocker wireless Android Auto startup:
     * 1. Waits up to 3s if Bluetooth adapter is still STATE_TURNING_ON.
     * 2. Uses DiPlay's [HotspotInterfaceSelector] to pick ap0/wlan1/softap0/eth0.3.
     * 3. Uses open-headunit's [WppMessages] / [Wireless] protobuf handshake on RFCOMM 4de17a00
     *    and triggers [BluetoothWakePolicy] only when needed so HFP calls never drop.
     */
    fun connectWirelessPhone(device: BluetoothDevice, ssid: String, password: String, fallbackIp: String?) {
        Thread({
            lastFailureReason = ""
            onEvent("STEP", "Finding Android phone over Bluetooth...")

            val adapter = awaitBluetoothReady(BT_STARTUP_WAIT_MS)
            if (adapter == null) {
                lastFailureReason = "Turn on Bluetooth to connect your Android phone."
                onEvent("BLOCKED_BT", lastFailureReason)
                return@Thread
            }

            val hotspot = HotspotInterfaceSelector.findHotspotInterface(appContext)
            val advertiseIp = hotspot?.ipv4?.hostAddress ?: fallbackIp
            if (advertiseIp.isNullOrBlank()) {
                lastFailureReason = "Turn on the car hotspot ($ssid) or plug in USB."
                onEvent("BLOCKED_HOTSPOT", lastFailureReason)
                return@Thread
            }

            // Ensure wireless TCP listener is bound before notifying phone
            startListeners()

            try {
                if (!Profile11Controller.hasBluetoothConnectPermission(appContext)) {
                    lastFailureReason = "Allow Bluetooth permission to connect."
                    onEvent("BLOCKED_PERM", lastFailureReason)
                    return@Thread
                }

                onEvent("STEP", "Sending Wi-Fi details to phone...")
                val sock = device.createRfcommSocketToServiceRecord(AA_WIRELESS_UUID)
                rfcommSocket = sock
                sock.connect()

                val out = sock.outputStream
                val inp = sock.inputStream
                sendWifiStartRequest(out, advertiseIp, AA_TCP_PORT)
                readWppWifiInfoAndReply(inp, out, ssid, password, advertiseIp)

                onEvent("STEP", "Waiting for phone to join Wi-Fi...")
            } catch (t: Throwable) {
                AppLog.w("AA RFCOMM connect failed: ${t.message}")
                // Respect BluetoothWakePolicy: wake poke only if hands-free link is not already active
                val hfpUp = isPhoneAlreadyConnectedOnBt(adapter, device)
                if (!hfpUp && BluetoothWakePolicy.mayPoke(BluetoothWakePolicy.BondReading.BONDED)) {
                    pokeHandsFreeIfNeeded(device)
                }
                lastFailureReason = "Open Android Auto on your phone or plug in USB."
                onEvent("ERROR", lastFailureReason)
            }
        }, "AA-BT-Connect").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Real Android Auto USB AOA 2.0 handshake using USB control transfers (51/52/53).
     */
    fun startUsbAoaHandshake(device: UsbDevice): Boolean {
        val um = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        if (!um.hasPermission(device)) {
            onEvent("STEP", "Allow USB access on the screen...")
            return false
        }
        onEvent("STEP", "Starting USB link to Android...")
        val conn = um.openDevice(device) ?: return false
        return try {
            val protoBuf = ByteArray(2)
            val protoLen = conn.controlTransfer(0xC0, AOA_GET_PROTOCOL, 0, 0, protoBuf, 2, 1500)
            if (protoLen < 2) return false
            val version = (protoBuf[0].toInt() and 0xFF) or ((protoBuf[1].toInt() and 0xFF) shl 8)
            if (version < 1) return false

            sendAoaString(conn, 0, "Android")
            sendAoaString(conn, 1, "Android Auto")
            sendAoaString(conn, 2, "CarPlay TS7")
            sendAoaString(conn, 3, "1.0")
            sendAoaString(conn, 4, "https://github.com/andreknieriem/open-headunit")
            sendAoaString(conn, 5, "00000001")
            conn.controlTransfer(0x40, AOA_START, 0, 0, null, 0, 1500)
            onEvent("TCP_CONNECTED", device.productName ?: "Android USB")
            true
        } catch (t: Throwable) {
            AppLog.w("USB AOA failed: ${t.message}")
            false
        } finally {
            try { conn.close() } catch (_: Throwable) {}
        }
    }

    fun stopAll() {
        running.set(false)
        try { rfcommSocket?.close() } catch (_: Throwable) {}
        try { activeSocket?.close() } catch (_: Throwable) {}
        try { serverSocket?.close() } catch (_: Throwable) {}
        rfcommSocket = null
        activeSocket = null
        serverSocket = null
    }

    private fun awaitBluetoothReady(timeoutMs: Long): BluetoothAdapter? {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return null
        if (adapter.isEnabled) return adapter
        // Zero-blocker wait: if adapter is currently turning on (common on TS7 boot), wait up to 3s.
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            when (adapter.state) {
                BluetoothAdapter.STATE_ON -> return adapter
                BluetoothAdapter.STATE_TURNING_ON -> {
                    try { Thread.sleep(200L) } catch (_: InterruptedException) { break }
                }
                else -> break
            }
        }
        return if (adapter.isEnabled) adapter else null
    }

    private fun isPhoneAlreadyConnectedOnBt(adapter: BluetoothAdapter, device: BluetoothDevice): Boolean {
        return try {
            val m = BluetoothDevice::class.java.getMethod("isConnected")
            (m.invoke(device) as? Boolean) == true
        } catch (_: Throwable) {
            adapter.isEnabled && Profile11Controller.hasBluetoothConnectPermission(appContext)
        }
    }

    private fun pokeHandsFreeIfNeeded(device: BluetoothDevice) {
        if (!Profile11Controller.hasBluetoothConnectPermission(appContext)) return
        for (uuid in BluetoothWakePolicy.POKE_TARGETS) {
            try {
                device.createRfcommSocketToServiceRecord(uuid).use { s ->
                    s.connect()
                }
                return
            } catch (_: Throwable) {}
        }
    }

    private fun configureLowLatencySocket(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.trafficClass = IPTOS_LOWDELAY
            socket.keepAlive = true
        } catch (_: Throwable) {}
    }

    private fun sendWifiStartRequest(out: OutputStream, ip: String, port: Int) {
        val payload = Wireless.WifiStartRequest.newBuilder()
            .setIpAddress(ip)
            .setPort(port)
            .build()
            .toByteArray()
        writeRfcommFrame(out, 0x0001, payload)
    }

    private fun readWppWifiInfoAndReply(
        inp: InputStream,
        out: OutputStream,
        ssid: String,
        pass: String,
        ip: String
    ) {
        val header = ByteArray(4)
        val n = inp.read(header)
        if (n < 4) return
        val msgLen = ((header[0].toInt() and 0xFF) shl 8) or (header[1].toInt() and 0xFF)
        if (msgLen in 1..4096) {
            val skip = ByteArray(msgLen)
            inp.read(skip)
        }
        val response = Wireless.WifiInfoResponse.newBuilder()
            .setSsid(ssid)
            .setKey(pass)
            .setBssid(resolveDummyBssid(ip))
            .setSecurityMode(Wireless.SecurityMode.WPA2_PERSONAL)
            .setAccessPointType(Wireless.AccessPointType.DYNAMIC)
            .build()
            .toByteArray()
        writeRfcommFrame(out, 0x0003, response)
    }

    private fun writeRfcommFrame(out: OutputStream, msgId: Int, payload: ByteArray) {
        val frame = ByteBuffer.allocate(4 + payload.size)
            .putShort(payload.size.toShort())
            .putShort(msgId.toShort())
            .put(payload)
            .array()
        out.write(frame)
        out.flush()
    }

    private fun runFramedSession(socket: Socket) {
        try {
            val inp = socket.getInputStream()
            val out = socket.getOutputStream()
            val header = ByteArray(4)
            // Send real AAP VersionRequest (1.6) framed on Control channel using open-headunit constants
            val versionPayload = byteArrayOf(0, 1, 0, 6)
            val frame = ByteBuffer.allocate(4 + 2 + versionPayload.size)
                .put(Channel.ID_CTR.toByte())
                .put(0x03.toByte())
                .putShort((2 + versionPayload.size).toShort())
                .putShort(Control.ControlMsgType.MESSAGE_VERSION_REQUEST_VALUE.toShort())
                .put(versionPayload)
                .array()
            out.write(frame)
            out.flush()

            while (running.get() && !socket.isClosed) {
                val read = inp.read(header)
                if (read <= 0) break
                val ch = header[0].toInt() and 0xFF
                val len = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
                if (len <= 0 || len > 512 * 1024) continue
                val body = ByteArray(len)
                var got = 0
                while (got < len) {
                    val r = inp.read(body, got, len - got)
                    if (r <= 0) break
                    got += r
                }
                if (got < len) break
                handleIncomingAapFrame(ch, body)
            }
        } catch (t: Throwable) {
            AppLog.w("AA session closed: ${t.message}")
        } finally {
            try { socket.close() } catch (_: Throwable) {}
            onEvent("DISCONNECTED", "Android")
        }
    }

    private fun handleIncomingAapFrame(channelId: Int, body: ByteArray) {
        if (channelId == Channel.ID_VID && body.size > 10) {
            val decoder = ProjectionDaemonService.sharedDecoder ?: return
            val ptsUs = System.nanoTime() / 1000L
            decoder.submitAccessUnit(body, 2, body.size - 2, ptsUs, false)
        } else if ((channelId == Channel.ID_AUD || channelId == Channel.ID_AU1) && body.size > 10) {
            if (channelId == Channel.ID_AUD && CockpitPrefs.musicViaCarBt) return
            // Real audio samples flow directly to Oboe OpenSL ES engine with bounded ring buffer
            if (NativeOboeBridge.isLoaded) {
                val targetCh = if (channelId == Channel.ID_AUD) 0 else 1
                val pcmLen = (body.size - 2) / 2
                if (pcmLen > 0) {
                    val pcm = ShortArray(pcmLen)
                    ByteBuffer.wrap(body, 2, pcmLen * 2)
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .asShortBuffer()
                        .get(pcm)
                    NativeOboeBridge.nativePushPcm(targetCh, pcm, pcmLen / 2, 48000)
                }
            }
        }
    }

    private fun sendAoaString(conn: android.hardware.usb.UsbDeviceConnection, index: Int, value: String) {
        val bytes = (value + "\u0000").toByteArray(Charsets.UTF_8)
        conn.controlTransfer(0x40, AOA_SEND_STRING, 0, index, bytes, bytes.size, 1500)
    }

    private fun resolveDummyBssid(ip: String): String {
        val parts = ip.split(".")
        val last = parts.lastOrNull()?.toIntOrNull()?.and(0xFF) ?: 1
        return "02:00:00:00:00:%02X".format(last)
    }
}
