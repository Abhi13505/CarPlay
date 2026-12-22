package com.example

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.ParcelUuid
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Silent OEM-style background connection service.
 *
 * - Calls startForeground() immediately (<5s on Android 8.0/8.1 Oreo).
 * - NEVER requests AudioFocus while idle (car FM radio stays unmuted).
 * - Runs real AndroidAutoTransport (RFCOMM 4de17a00 + TCP 5277 + USB AOA) and
 *   CarPlayTransport (mDNS _airplay._tcp. + RTSP 7000 + USB 0x05AC) simultaneously.
 * - Auto-detects iPhone vs Android without asking the user.
 * - Honors 3-second Priority Phone window when multiple paired phones are present.
 * - Restores hidden Bluetooth Profile 11 (A2DP_SINK) safely on disconnect/crash/destroy.
 */
class ProjectionDaemonService : Service() {

    enum class Status {
        IDLE,
        CONNECTING,
        CONNECTED
    }

    companion object {
        const val ACTION_START = "com.custom.autolink.action.START_DAEMON"
        const val ACTION_STOP = "com.custom.autolink.action.STOP_DAEMON"
        const val ACTION_CONNECT_NOW = "com.custom.autolink.action.CONNECT_NOW"
        const val ACTION_CONNECT_DEVICE = "com.custom.autolink.action.CONNECT_DEVICE"
        const val ACTION_CONNECT_USB = "com.custom.autolink.action.CONNECT_USB"
        const val ACTION_SWITCH_PHONE = "com.custom.autolink.action.SWITCH_PHONE"
        const val ACTION_DISCONNECT = "com.custom.autolink.action.DISCONNECT"
        const val EXTRA_DEVICE_MAC = "extra_device_mac"
        const val EXTRA_DEVICE_NAME = "extra_device_name"

        private const val PRIORITY_WINDOW_MS = 3_000L
        private const val CHANNEL_ID = "carplay_daemon_channel"
        private const val NOTIF_ID = 1001

        @Volatile var isRunning: Boolean = false
            private set
        @Volatile var status: Status = Status.IDLE
            private set
        @Volatile var activePhoneName: String = ""
            private set
        @Volatile var activePhoneMac: String = ""
            private set

        @Volatile var sharedDecoder: HardwareVideoDecoder? = null

        fun start(context: Context) = sendAction(context, ACTION_START)
        fun stop(context: Context) {
            context.stopService(Intent(context, ProjectionDaemonService::class.java))
        }
        fun connectNow(context: Context) = sendAction(context, ACTION_CONNECT_NOW)
        fun connectUsb(context: Context) = sendAction(context, ACTION_CONNECT_USB)
        fun switchPhone(context: Context) = sendAction(context, ACTION_SWITCH_PHONE)
        fun disconnect(context: Context) = sendAction(context, ACTION_DISCONNECT)

        fun connectDevice(context: Context, mac: String, name: String) {
            val intent = Intent(context, ProjectionDaemonService::class.java).apply {
                action = ACTION_CONNECT_DEVICE
                putExtra(EXTRA_DEVICE_MAC, mac)
                putExtra(EXTRA_DEVICE_NAME, name)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        private fun sendAction(context: Context, action: String) {
            val intent = Intent(context, ProjectionDaemonService::class.java).apply {
                this.action = action
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var receiversRegistered = false

    private lateinit var aaTransport: AndroidAutoTransport
    private lateinit var cpTransport: CarPlayTransport
    private val voiceCapture by lazy { VoiceCaptureEngine(this) }

    private val pendingPriorityConnect = Runnable {
        if (status == Status.IDLE) {
            connectBestPairedPhone(skipMac = null)
        }
    }

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT,
                "com.tw.action.ACC_ON",
                "com.syu.ms.ACC_ON" -> {
                    Profile11Controller.restorePendingIfAny(this@ProjectionDaemonService)
                    if (CockpitPrefs.bootAutoStart) {
                        scheduleAutoDiscovery()
                    }
                }
                Intent.ACTION_SCREEN_OFF,
                "com.tw.action.ACC_OFF",
                "com.syu.ms.ACC_OFF" -> {
                    onDisconnected()
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    @Suppress("DEPRECATION")
                    val dev = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    if (dev != null) handleUsbDevice(dev)
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (status != Status.IDLE) onDisconnected()
                }
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    if (CockpitPrefs.bootAutoStart && status == Status.IDLE) {
                        scheduleAutoDiscovery()
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        CockpitPrefs.init(this)
        ensureNotificationChannel()
        startForeground(NOTIF_ID, buildNotification(getString(R.string.daemon_notif_idle)))
        isRunning = true

        aaTransport = AndroidAutoTransport(this) { ev, name ->
            handler.post { handleTransportEvent(ev, name, "ANDROID") }
        }
        cpTransport = CarPlayTransport(this) { ev, name ->
            handler.post { handleTransportEvent(ev, name, "IPHONE") }
        }
        sharedDecoder = HardwareVideoDecoder()

        // Crash-safe Profile 11 A2DP-Sink recovery
        Profile11Controller.restorePendingIfAny(this)

        registerReceivers()
        aaTransport.startListeners()
        cpTransport.startListeners()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_DISCONNECT -> {
                onDisconnected()
            }
            ACTION_CONNECT_NOW -> {
                connectBestPairedPhone(skipMac = null)
            }
            ACTION_CONNECT_DEVICE -> {
                val mac = intent.getStringExtra(EXTRA_DEVICE_MAC).orEmpty()
                val name = intent.getStringExtra(EXTRA_DEVICE_NAME).orEmpty()
                if (mac.isNotBlank()) connectByMac(mac, name)
            }
            ACTION_CONNECT_USB -> {
                probeAndConnectUsb()
            }
            ACTION_SWITCH_PHONE -> {
                val previous = activePhoneMac
                onDisconnected()
                connectBestPairedPhone(skipMac = previous)
            }
            else -> {
                if (CockpitPrefs.bootAutoStart && status == Status.IDLE) {
                    scheduleAutoDiscovery()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        onDisconnected()
        aaTransport.stopAll()
        cpTransport.stopAll()
        unregisterReceivers()
        sharedDecoder?.release()
        sharedDecoder = null
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun scheduleAutoDiscovery() {
        handler.removeCallbacks(pendingPriorityConnect)
        // 3-second priority window when multiple paired phones are present
        handler.postDelayed(pendingPriorityConnect, PRIORITY_WINDOW_MS)
    }

    private fun connectBestPairedPhone(skipMac: String?) {
        if (CockpitPrefs.connectionMode == CockpitPrefs.MODE_USB) {
            probeAndConnectUsb()
            return
        }
        if (!Profile11Controller.hasBluetoothConnectPermission(this)) return
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        if (!adapter.isEnabled) return

        val bonded = try { adapter.bondedDevices?.toList() ?: emptyList() } catch (_: Throwable) { emptyList() }
        if (bonded.isEmpty()) return

        val candidates = if (!skipMac.isNullOrBlank() && bonded.size > 1) {
            bonded.filterNot { it.address == skipMac }
        } else {
            bonded
        }

        val chosen = candidates.firstOrNull { it.address == CockpitPrefs.priorityPhoneMac }
            ?: candidates.firstOrNull { it.address == CockpitPrefs.lastPhoneMac }
            ?: candidates.firstOrNull()
            ?: return

        connectByMac(chosen.address, chosen.name ?: "Phone")
    }

    private fun connectByMac(mac: String, displayName: String) {
        if (!Profile11Controller.hasBluetoothConnectPermission(this)) return
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        val device = try { adapter.getRemoteDevice(mac) } catch (_: Throwable) { return }

        val label = displayName.ifBlank { device.name ?: "Phone" }
        activePhoneMac = mac
        activePhoneName = label
        CockpitPrefs.setLastPhone(label, mac)
        status = Status.CONNECTING
        updateNotification("Connecting to $label...")

        val isApple = looksLikeAppleDevice(device)
        if (isApple) {
            // Wireless CarPlay listens on RTSP 7000 + mDNS _airplay._tcp.
            cpTransport.startListeners()
        } else {
            val ip = findLocalHotspotIp() ?: "192.168.43.1"
            aaTransport.connectWirelessPhone(device, CockpitPrefs.hotspotSsid, CockpitPrefs.hotspotPassword, ip)
        }
    }

    private fun looksLikeAppleDevice(device: BluetoothDevice): Boolean {
        val name = try { device.name.orEmpty().lowercase() } catch (_: Throwable) { "" }
        if (name.contains("iphone") || name.contains("apple") || name.contains("ipad")) return true
        val uuids: Array<ParcelUuid>? = try { device.uuids } catch (_: Throwable) { null }
        if (uuids != null && uuids.any { it.uuid == AndroidAutoTransport.AA_WIRELESS_UUID }) {
            return false
        }
        return false
    }

    private fun probeAndConnectUsb() {
        val um = getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        val list = try { um.deviceList.values } catch (_: Throwable) { emptyList() }
        val dev = list.firstOrNull() ?: return
        handleUsbDevice(dev)
    }

    private fun handleUsbDevice(device: UsbDevice) {
        if (device.vendorId == 0x05AC) {
            activePhoneName = device.productName ?: "iPhone"
            status = Status.CONNECTING
            updateNotification("Connecting to $activePhoneName...")
            // Wired CarPlay uses local VpnService USB NCM networking
            cpTransport.startListeners()
        } else {
            activePhoneName = device.productName ?: "Android"
            status = Status.CONNECTING
            updateNotification("Connecting to $activePhoneName...")
            Thread {
                aaTransport.startUsbAoaHandshake(device)
            }.apply { isDaemon = true; start() }
        }
    }

    private fun handleTransportEvent(event: String, peer: String, osHint: String) {
        when (event) {
            "CONNECTING" -> {
                status = Status.CONNECTING
                if (peer.isNotBlank()) activePhoneName = peer
                updateNotification("Connecting to ${activePhoneName.ifBlank { peer }}...")
            }
            "TCP_CONNECTED", "RTSP_CONNECTED" -> {
                status = Status.CONNECTED
                if (activePhoneName.isBlank()) activePhoneName = if (osHint == "IPHONE") "iPhone" else "Android"
                acquireSessionLocks()
                if (activePhoneMac.isNotBlank() && !CockpitPrefs.musicViaCarBt) {
                    Profile11Controller.disconnectActivePhone(this, activePhoneMac) { _, _ -> }
                }
                updateNotification(getString(R.string.status_connected))
                bringProjectionToFront()
            }
            "DISCONNECTED" -> onDisconnected()
        }
    }

    private fun bringProjectionToFront() {
        val intent = Intent(this, ProjectionActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        startActivity(intent)
    }

    private fun onDisconnected() {
        releaseSessionLocks()
        voiceCapture.stop()
        if (activePhoneMac.isNotBlank()) {
            Profile11Controller.restorePendingIfAny(this)
        }
        status = Status.IDLE
        activePhoneName = ""
        activePhoneMac = ""
        updateNotification(getString(R.string.daemon_notif_idle))
    }

    private fun acquireSessionLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CarPlay:Session")?.apply {
                setReferenceCounted(false)
            }
        }
        if (wakeLock?.isHeld == false) wakeLock?.acquire(4 * 60 * 60 * 1000L)

        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "CarPlay:Wifi")?.apply {
                setReferenceCounted(false)
            }
        }
        if (wifiLock?.isHeld == false) wifiLock?.acquire()
    }

    private fun releaseSessionLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Throwable) {}
    }

    private fun findLocalHotspotIp(): String? {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val n = iface.name.lowercase()
                if (n.startsWith("ap") || n.startsWith("softap") || n.startsWith("swlan") || n.startsWith("wlan")) {
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val a = addrs.nextElement()
                        if (a is Inet4Address) return a.hostAddress
                    }
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun registerReceivers() {
        if (receiversRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction("com.tw.action.ACC_ON")
            addAction("com.tw.action.ACC_OFF")
            addAction("com.syu.ms.ACC_ON")
            addAction("com.syu.ms.ACC_OFF")
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(systemReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(systemReceiver, filter)
            }
            receiversRegistered = true
        } catch (_: Throwable) {}
    }

    private fun unregisterReceivers() {
        if (!receiversRegistered) return
        try { unregisterReceiver(systemReceiver) } catch (_: Throwable) {}
        receiversRegistered = false
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.daemon_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.daemon_channel_desc)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java)
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getActivity(this, 0, launchIntent, piFlags)
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.daemon_notif_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_phone)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}
