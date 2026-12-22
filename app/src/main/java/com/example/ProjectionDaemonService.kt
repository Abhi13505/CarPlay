package com.example

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Persistent OEM-style background projection daemon.
 *
 * Contract guarantees enforced in Milestone 1:
 * - Started via startForegroundService() and calls startForeground() within <5s (API 26-27 rule).
 * - Strict Idle Audio Focus discipline: NEVER requests AUDIOFOCUS_GAIN in IdleWatching/Handshaking.
 * - Crash-safe Profile 11 A2DP-Sink recovery executed immediately on daemon startup and destroy.
 * - Acquires PARTIAL_WAKE_LOCK + WIFI_MODE_FULL_HIGH_PERF ONLY during active Streaming.
 * - Registers runtime ACC/Screen-Wake/ILL broadcasts (Topway sleep killer mitigation).
 */
class ProjectionDaemonService : Service() {

    enum class DaemonState {
        STOPPED,
        IDLE_WATCHING,
        HANDSHAKING,
        STREAMING,
        SURFACE_DETACHED
    }

    companion object {
        const val ACTION_START = "com.custom.autolink.action.START_DAEMON"
        const val ACTION_STOP = "com.custom.autolink.action.STOP_DAEMON"
        const val ACTION_FORCE_RECONNECT = "com.custom.autolink.action.FORCE_RECONNECT"

        // Default heartbeat / dead-link watchdog constants for Milestones 2-4
        const val SOCKET_HEARTBEAT_MS = 3_000L
        const val PRIORITY_HOLD_MS = 3_000L

        private const val CHANNEL_ID = "carplay_daemon_channel"
        private const val NOTIF_ID = 1001

        @Volatile var isRunning: Boolean = false
            private set
        @Volatile var currentState: DaemonState = DaemonState.STOPPED
            private set
        @Volatile var lastEventNote: String = "Daemon stopped"
            private set

        fun start(context: Context) {
            val intent = Intent(context, ProjectionDaemonService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ProjectionDaemonService::class.java))
        }

        fun forceReconnect(context: Context) {
            val intent = Intent(context, ProjectionDaemonService::class.java).apply {
                action = ACTION_FORCE_RECONNECT
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeReceiverRegistered = false

    private val dynamicWakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            CockpitPrefs.hotLog("DaemonWake", "rx=$action")
            when (action) {
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT,
                "com.tw.action.ACC_ON",
                "com.syu.ms.ACC_ON" -> {
                    currentState = DaemonState.IDLE_WATCHING
                    lastEventNote = "Re-armed on $action (radio unmuted)"
                    Profile11Controller.restorePendingIfAny(this@ProjectionDaemonService)
                }
                Intent.ACTION_SCREEN_OFF,
                "com.tw.action.ACC_OFF",
                "com.syu.ms.ACC_OFF" -> {
                    releaseSessionLocks()
                    lastEventNote = "ACC sleep: locks released"
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        CockpitPrefs.init(this)
        ensureNotificationChannel()
        // MUST call startForeground() immediately (<5s on Android 8.0/8.1 Oreo).
        startForeground(NOTIF_ID, buildNotification(getString(R.string.daemon_notif_idle)))
        isRunning = true
        currentState = DaemonState.IDLE_WATCHING
        lastEventNote = "IdleWatching · Audio Focus: None (Radio Unmuted)"

        // Crash-safe Profile 11 A2DP-Sink recovery if previous run died mid-session
        Profile11Controller.restorePendingIfAny(this) { _, msg ->
            if (CockpitPrefs.suppressedP11Mac.isNotBlank()) {
                lastEventNote = msg
            }
        }

        registerDynamicReceivers()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_FORCE_RECONNECT -> {
                releaseSessionLocks()
                Profile11Controller.restorePendingIfAny(this)
                currentState = DaemonState.IDLE_WATCHING
                lastEventNote = "Force reconnect cycle triggered (M2/M3 transports pending)"
                updateNotification("IdleWatching — reconnect cycle triggered")
            }
            else -> {
                currentState = DaemonState.IDLE_WATCHING
                lastEventNote = "IdleWatching · SoftAP=${if (SoftApHelper.isSoftApActive(this)) "ON" else "Standby"} · No AudioFocus"
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        releaseSessionLocks()
        unregisterDynamicReceivers()
        Profile11Controller.restorePendingIfAny(this)
        isRunning = false
        currentState = DaemonState.STOPPED
        lastEventNote = "Daemon stopped"
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireSessionLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CarPlay:ProjectionSession")?.apply {
                setReferenceCounted(false)
            }
        }
        if (wakeLock?.isHeld == false) wakeLock?.acquire(4 * 60 * 60 * 1000L)

        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "CarPlay:WifiHighPerf")?.apply {
                setReferenceCounted(false)
            }
        }
        if (wifiLock?.isHeld == false) wifiLock?.acquire()
    }

    private fun releaseSessionLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Throwable) {}
    }

    private fun registerDynamicReceivers() {
        if (wakeReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            // Preliminary Topway ACC hooks; exact board actions will be locked after ts7_probe_report.txt
            addAction("com.tw.action.ACC_ON")
            addAction("com.tw.action.ACC_OFF")
            addAction("com.syu.ms.ACC_ON")
            addAction("com.syu.ms.ACC_OFF")
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(dynamicWakeReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(dynamicWakeReceiver, filter)
            }
            wakeReceiverRegistered = true
        } catch (_: Throwable) {}
    }

    private fun unregisterDynamicReceivers() {
        if (!wakeReceiverRegistered) return
        try { unregisterReceiver(dynamicWakeReceiver) } catch (_: Throwable) {}
        wakeReceiverRegistered = false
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
            .setSmallIcon(R.drawable.ic_carplay_tile)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}
