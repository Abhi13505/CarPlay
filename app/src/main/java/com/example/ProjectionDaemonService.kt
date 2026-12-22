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
import android.os.ParcelUuid
import android.os.PowerManager
import android.os.SystemClock
import com.andrerinas.openheadunit.connection.carkey.topway.CarTopwayReceiver
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayTouchReport

/**
 * Persistent OEM-style background service for Topway TS7.
 *
 * - Calls startForeground() immediately (<5s on Android 8.1 Oreo).
 * - Initializes early MediaSession without stealing FM radio AudioFocus while idle.
 * - Runs real open-headunit CarPlayTransport + AndroidAutoTransport together.
 * - Uses DiPlay HotspotInterfaceSelector (ap0/wlan1/softap0/swlan0/eth0.3; never misbinds wlan0).
 * - Auto-starts wireless Android Auto even if the phone was already connected to car BT before launch.
 * - Surfaces plain-English live step feedback and actionable FixKind for the Home screen.
 * - Keeps session & audio alive across reverse camera surfaceDestroyed/onPause.
 */
class ProjectionDaemonService : Service() {

    enum class Status {
        IDLE,
        CONNECTING,
        CONNECTED
    }

    enum class FixKind {
        NONE,
        GRANT_PERMISSION,
        ENABLE_BT,
        PAIR_PHONE,
        ENABLE_HOTSPOT,
        IMPORT_KEY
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
        private const val CONNECT_NOW_DEBOUNCE_MS = 3_000L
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
        @Volatile var activeOs: String = ""
            private set
        @Volatile var statusDetail: String = "Ready"
            private set
        @Volatile var lastFixKind: FixKind = FixKind.NONE
            private set

        @Volatile var sharedDecoder: HardwareVideoDecoder? = null
        @Volatile private var activeInstance: ProjectionDaemonService? = null
        @Volatile private var lastConnectNowMs: Long = 0L

        fun notifySurfaceReady(width: Int, height: Int) {
            activeInstance?.cpTransport?.onSurfaceReady(width, height)
        }

        fun sendTouch(contacts: List<AirPlayTouchReport.Contact>): Boolean =
            activeInstance?.cpTransport?.sendTouch(contacts) == true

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
    private lateinit var mediaSession: CarPlayMediaSession
    private val topwayKeys by lazy { CarTopwayReceiver() }
    private val voiceCapture by lazy { VoiceCaptureEngine(this) }

    private val pendingPriorityConnect = Runnable {
        if (status == Status.IDLE) {
            connectBestPairedPhone(skipMac = null, userInitiated = false)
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
        activeInstance = this
        isRunning = true
        statusDetail = "Ready"
        lastFixKind = FixKind.NONE

        // Early MediaSession initialization (never grabs AudioFocus while idle)
        mediaSession = CarPlayMediaSession(this) { action ->
            CockpitPrefs.hotLog("MediaKey", "action=$action")
        }
        mediaSession.initEarly()

        aaTransport = AndroidAutoTransport(this) { ev, detail ->
            handler.post { handleTransportEvent(ev, detail, "ANDROID") }
        }
        cpTransport = CarPlayTransport(this) { ev, detail ->
            handler.post { handleTransportEvent(ev, detail, "IPHONE") }
        }
        sharedDecoder = HardwareVideoDecoder().apply {
            onRequestKeyframe = {
                // Immediate IDR refresh hook after reverse camera exit
                CockpitPrefs.hotLog("Video", "IDR keyframe requested")
            }
        }

        // Crash-safe Profile 11 A2DP-Sink recovery
        Profile11Controller.restorePendingIfAny(this)

        registerReceivers()
        if (topwayKeys.isSupported) {
            try { topwayKeys.register(this) } catch (_: Throwable) {}
        }

        aaTransport.startListeners()
        if (cpTransport.hasBundledOrImportedIdentity()) {
            cpTransport.startListeners()
        }
        // Check if a phone is ALREADY connected via Bluetooth when the app launches
        if (CockpitPrefs.bootAutoStart) {
            handler.postDelayed({
                if (status == Status.IDLE) checkAlreadyConnectedBtPhone()
            }, 800L)
        }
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
                val now = SystemClock.elapsedRealtime()
                if (now - lastConnectNowMs < CONNECT_NOW_DEBOUNCE_MS) {
                    CarPlayHandshakeLog.record("Connect Now ignored (3s debounce)")
                    return START_STICKY
                }
                lastConnectNowMs = now
                connectBestPairedPhone(skipMac = null, userInitiated = true)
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
                connectBestPairedPhone(skipMac = previous, userInitiated = true)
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
        try { topwayKeys.unregister(this) } catch (_: Throwable) {}
        aaTransport.stopAll()
        cpTransport.close()
        mediaSession.release()
        unregisterReceivers()
        sharedDecoder?.release()
        sharedDecoder = null
        if (activeInstance === this) activeInstance = null
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun scheduleAutoDiscovery() {
        handler.removeCallbacks(pendingPriorityConnect)
        handler.postDelayed(pendingPriorityConnect, PRIORITY_WINDOW_MS)
    }

    private fun checkAlreadyConnectedBtPhone() {
        if (!Profile11Controller.hasBluetoothConnectPermission(this)) return
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        if (!adapter.isEnabled) return
        val bonded = try { adapter.bondedDevices?.toList().orEmpty() } catch (_: Throwable) { return }
        val connected = bonded.firstOrNull { dev ->
            try {
                (BluetoothDevice::class.java.getMethod("isConnected").invoke(dev) as? Boolean) == true
            } catch (_: Throwable) {
                false
            }
        }
        if (connected != null && status == Status.IDLE) {
            connectByMac(connected.address, connected.name ?: "Phone")
        }
    }

    private fun connectBestPairedPhone(skipMac: String?, userInitiated: Boolean) {
        if (CockpitPrefs.connectionMode == CockpitPrefs.MODE_USB) {
            probeAndConnectUsb()
            return
        }
        if (!Profile11Controller.hasBluetoothConnectPermission(this)) {
            if (userInitiated) {
                status = Status.IDLE
                statusDetail = "Allow Bluetooth permission to connect."
                lastFixKind = FixKind.GRANT_PERMISSION
            }
            return
        }
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) {
            if (userInitiated) {
                status = Status.IDLE
                statusDetail = "Bluetooth is unavailable — plug in USB instead."
                lastFixKind = FixKind.NONE
            }
            return
        }
        if (!adapter.isEnabled) {
            if (adapter.state == BluetoothAdapter.STATE_TURNING_ON) {
                // Zero-blocker wait: retry shortly while BT finishes turning on
                status = Status.CONNECTING
                statusDetail = "Waiting for Bluetooth to turn on..."
                lastFixKind = FixKind.NONE
                handler.postDelayed({ connectBestPairedPhone(skipMac, userInitiated) }, 1000L)
                return
            }
            if (userInitiated) {
                status = Status.IDLE
                statusDetail = "Turn on Bluetooth to connect wirelessly."
                lastFixKind = FixKind.ENABLE_BT
            }
            return
        }

        val bonded = try { adapter.bondedDevices?.toList().orEmpty() } catch (_: Throwable) { emptyList() }
        if (bonded.isEmpty()) {
            if (userInitiated) {
                status = Status.IDLE
                statusDetail = "Pair your iPhone or Android in Bluetooth first."
                lastFixKind = FixKind.PAIR_PHONE
            }
            return
        }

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
        if (!Profile11Controller.hasBluetoothConnectPermission(this)) {
            status = Status.IDLE
            statusDetail = "Allow Bluetooth permission to connect."
            lastFixKind = FixKind.GRANT_PERMISSION
            return
        }
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        val device = try { adapter.getRemoteDevice(mac) } catch (_: Throwable) { return }

        val label = displayName.ifBlank { device.name ?: "Phone" }
        activePhoneMac = mac
        activePhoneName = label
        CockpitPrefs.setLastPhone(label, mac)
        status = Status.CONNECTING
        lastFixKind = FixKind.NONE

        val isApple = looksLikeAppleDevice(device)
        val hasAaUuid = try {
            device.uuids?.any { it.uuid == AndroidAutoTransport.AA_WIRELESS_UUID } == true
        } catch (_: Throwable) { false }
        activeOs = if (isApple) "IPHONE" else if (hasAaUuid) "ANDROID" else "IPHONE"
        if (isApple || !hasAaUuid) {
            statusDetail = "1/4 Connecting to iPhone..."
            updateNotification(statusDetail)
            cpTransport.connectNow()
        }
        if (!isApple) {
            if (hasAaUuid) {
                statusDetail = "Finding Android phone over Bluetooth..."
                updateNotification(statusDetail)
            }
            val hotspot = HotspotInterfaceSelector.findHotspotInterface(this)
            val ip = hotspot?.ipv4?.hostAddress
            aaTransport.connectWirelessPhone(device, CockpitPrefs.hotspotSsid, CockpitPrefs.hotspotPassword, ip)
        }
    }

    private fun looksLikeAppleDevice(device: BluetoothDevice): Boolean {
        val proven = com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessManager.knownPhoneMacs(this)
        if (proven.any { it.equals(device.address, ignoreCase = true) }) return true
        val name = try { device.name.orEmpty().lowercase() } catch (_: Throwable) { "" }
        if (name.contains("iphone") || name.contains("apple") || name.contains("ipad")) return true
        val uuids: Array<ParcelUuid>? = try { device.uuids } catch (_: Throwable) { null }
        if (uuids != null) {
            if (uuids.any {
                    it.uuid == com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayBluetoothIap2.UUID_IAP2_DEVICE ||
                    it.uuid == com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayBluetoothIap2.UUID_CARPLAY_SERVICE
                }) {
                return true
            }
            if (uuids.any { it.uuid == AndroidAutoTransport.AA_WIRELESS_UUID }) {
                return false
            }
        }
        return false
    }

    private fun probeAndConnectUsb() {
        val um = getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        val list = try { um.deviceList.values } catch (_: Throwable) { emptyList() }
        val dev = list.firstOrNull()
        if (dev == null) {
            status = Status.IDLE
            statusDetail = "Plug your iPhone or Android into the USB port."
            lastFixKind = FixKind.NONE
            return
        }
        handleUsbDevice(dev)
    }

    private fun handleUsbDevice(device: UsbDevice) {
        if (device.vendorId == 0x05AC) {
            activePhoneName = device.productName ?: "iPhone"
            activeOs = "IPHONE"
            status = Status.CONNECTING
            statusDetail = "Starting USB link to iPhone..."
            lastFixKind = FixKind.NONE
            updateNotification(statusDetail)
            cpTransport.startWiredUsb(device)
        } else {
            activePhoneName = device.productName ?: "Android"
            activeOs = "ANDROID"
            status = Status.CONNECTING
            statusDetail = "Starting USB link to Android..."
            lastFixKind = FixKind.NONE
            updateNotification(statusDetail)
            Thread {
                aaTransport.startUsbAoaHandshake(device)
            }.apply { isDaemon = true; start() }
        }
    }

    private fun handleTransportEvent(event: String, detail: String, osHint: String) {
        when (event) {
            "STEP" -> {
                if (status != Status.CONNECTED) status = Status.CONNECTING
                statusDetail = detail
                lastFixKind = FixKind.NONE
                updateNotification(detail)
            }
            "LISTENING" -> {
                if (status == Status.CONNECTING && activeOs == "IPHONE" &&
                    !statusDetail.startsWith("1/") && !statusDetail.startsWith("2/") &&
                    !statusDetail.startsWith("3/") && !statusDetail.startsWith("4/")
                ) {
                    statusDetail = "2/4 Wi-Fi link active ($detail)"
                }
            }
            "BLOCKED_KEY" -> {
                status = Status.IDLE
                statusDetail = detail
                lastFixKind = FixKind.IMPORT_KEY
                updateNotification("CarPlay key needed")
            }
            "BLOCKED_HOTSPOT" -> {
                status = Status.IDLE
                statusDetail = detail
                lastFixKind = FixKind.ENABLE_HOTSPOT
                updateNotification("Turn on car hotspot")
            }
            "BLOCKED_BT" -> {
                status = Status.IDLE
                statusDetail = detail
                lastFixKind = FixKind.ENABLE_BT
                updateNotification("Turn on Bluetooth")
            }
            "BLOCKED_PERM" -> {
                status = Status.IDLE
                statusDetail = detail
                lastFixKind = FixKind.GRANT_PERMISSION
            }
            "ERROR" -> {
                status = Status.IDLE
                statusDetail = detail
                lastFixKind = FixKind.NONE
                updateNotification("Ready")
            }
            "RAISE_SCREEN" -> {
                bringProjectionToFront()
            }
            "TCP_CONNECTED", "RTSP_CONNECTED" -> {
                status = Status.CONNECTED
                activeOs = osHint
                lastFixKind = FixKind.NONE
                if (activePhoneName.isBlank()) activePhoneName = if (osHint == "IPHONE") "iPhone" else "Android"
                statusDetail = "Connected"
                acquireSessionLocks()
                mediaSession.onSessionConnected()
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
        mediaSession.onSessionDisconnected()
        if (activePhoneMac.isNotBlank()) {
            Profile11Controller.restorePendingIfAny(this)
        }
        status = Status.IDLE
        activePhoneName = ""
        activePhoneMac = ""
        activeOs = ""
        statusDetail = "Ready"
        lastFixKind = FixKind.NONE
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
