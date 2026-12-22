package com.example

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast

/**
 * Clean English DiPlay-style two-column Home screen (pure XML/Views, zero Compose, zero jargon).
 *
 * - First launch automatically opens [SetupWizardActivity] until Steps 1-2 are complete.
 * - Shows live step feedback while connecting ("Finding iPhone over Bluetooth..." etc.)
 *   and a plain-English 1-line reason + Fix button whenever something blocks connection.
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_BT_SELECT = 101
        private const val REQ_BT_CONNECT = 102
        private const val REQ_BT_SETTINGS = 103
        private const val REQ_HOTSPOT_PERM = 104
        private const val CONNECT_DEBOUNCE_MS = 3_000L
    }

    private var lastConnectTapMs: Long = 0L

    private lateinit var tvStatus: TextView
    private lateinit var tvDetail: TextView
    private lateinit var btnFix: Button
    private lateinit var tvFooter: TextView
    private lateinit var btnConnectNow: Button

    private val handler = Handler(Looper.getMainLooper())
    private val statusRefresh = object : Runnable {
        override fun run() {
            updateConnectionStatus()
            val delayMs = if (ProjectionDaemonService.status == ProjectionDaemonService.Status.CONNECTING) 400L else 800L
            handler.postDelayed(this, delayMs)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CockpitPrefs.init(this)

        // Show Guided 1 -> 2 -> 3 Setup Wizard until completed once (auto-hides forever after)
        if (!CockpitPrefs.setupCompleted) {
            startActivity(Intent(this, SetupWizardActivity::class.java))
            finish()
            return
        }

        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tv_connection_status)
        tvDetail = findViewById(R.id.tv_status_detail)
        btnFix = findViewById(R.id.btn_fix_blocker)
        tvFooter = findViewById(R.id.tv_home_footer)
        btnConnectNow = findViewById(R.id.btn_connect_now)

        // Start silent background auto-connect service (never holds audio focus while idle)
        if (CockpitPrefs.bootAutoStart && !ProjectionDaemonService.isRunning) {
            ProjectionDaemonService.start(this)
        }

        btnConnectNow.setOnClickListener {
            if (ProjectionDaemonService.status == ProjectionDaemonService.Status.CONNECTED) {
                startActivity(Intent(this, ProjectionActivity::class.java))
                return@setOnClickListener
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastConnectTapMs < CONNECT_DEBOUNCE_MS) {
                Toast.makeText(this, "Connecting — please wait...", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!ensureBtPermission(REQ_BT_CONNECT)) return@setOnClickListener
            lastConnectTapMs = now
            ProjectionDaemonService.connectNow(this)
            updateConnectionStatus()
        }

        findViewById<Button>(R.id.btn_select_phone).setOnClickListener {
            if (!ensureBtPermission(REQ_BT_SELECT)) return@setOnClickListener
            showSelectPhoneDialog()
        }

        findViewById<View>(R.id.btn_usb_connect).setOnClickListener {
            handleUsbConnectTap()
        }

        findViewById<View>(R.id.btn_quick_wifi).setOnClickListener {
            openSystemScreen(Settings.ACTION_WIFI_SETTINGS)
        }

        findViewById<View>(R.id.btn_quick_bt).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasBtPermissions()) {
                requestPermissions(
                    arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN),
                    REQ_BT_SETTINGS
                )
                return@setOnClickListener
            }
            openSystemScreen(Settings.ACTION_BLUETOOTH_SETTINGS)
        }

        findViewById<View>(R.id.btn_quick_hotspot).setOnClickListener {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), REQ_HOTSPOT_PERM)
                return@setOnClickListener
            }
            openHotspotSettings()
        }

        findViewById<View>(R.id.btn_settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        if (!CockpitPrefs.setupCompleted) return
        updateConnectionStatus()
        handler.post(statusRefresh)
    }

    override fun onPause() {
        handler.removeCallbacks(statusRefresh)
        super.onPause()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                CockpitPrefs.swcPlayPause,
                CockpitPrefs.swcNext,
                CockpitPrefs.swcPrev,
                CockpitPrefs.swcVoice -> return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun updateConnectionStatus() {
        val detail = ProjectionDaemonService.statusDetail
        val fixKind = ProjectionDaemonService.lastFixKind

        when (ProjectionDaemonService.status) {
            ProjectionDaemonService.Status.CONNECTED -> {
                tvStatus.text = getString(R.string.status_connected)
                tvStatus.setTextColor(getColor(R.color.accent_aa))
                tvDetail.visibility = View.GONE
                btnFix.visibility = View.GONE
                btnConnectNow.text = "Open Screen"
                val phone = ProjectionDaemonService.activePhoneName
                tvFooter.text = if (phone.isNotBlank()) "Connected to $phone" else "Connected"
            }
            ProjectionDaemonService.Status.CONNECTING -> {
                val phone = ProjectionDaemonService.activePhoneName.ifBlank { "phone" }
                tvStatus.text = "Connecting to $phone..."
                tvStatus.setTextColor(getColor(R.color.accent_carplay))
                tvDetail.text = detail
                tvDetail.visibility = if (detail.isNotBlank() && detail != "Ready") View.VISIBLE else View.GONE
                btnFix.visibility = View.GONE
                btnConnectNow.text = getString(R.string.btn_connect_now)
                tvFooter.text = "Please keep your phone unlocked"
            }
            ProjectionDaemonService.Status.IDLE -> {
                tvStatus.text = "Ready"
                tvStatus.setTextColor(getColor(R.color.text_primary))
                val showDetail = detail.isNotBlank() && detail != "Ready"
                tvDetail.text = detail
                tvDetail.visibility = if (showDetail) View.VISIBLE else View.GONE
                bindFixButton(fixKind)
                btnConnectNow.text = getString(R.string.btn_connect_now)
                val autoTxt = if (CockpitPrefs.bootAutoStart) "Auto-connect is ON" else "Auto-connect is OFF"
                tvFooter.text = if (CockpitPrefs.lastPhoneName.isNotBlank()) {
                    "${CockpitPrefs.lastPhoneName} · $autoTxt"
                } else {
                    autoTxt
                }
            }
        }
    }

    private fun bindFixButton(fixKind: ProjectionDaemonService.FixKind) {
        if (fixKind == ProjectionDaemonService.FixKind.NONE) {
            btnFix.visibility = View.GONE
            return
        }
        btnFix.visibility = View.VISIBLE
        when (fixKind) {
            ProjectionDaemonService.FixKind.GRANT_PERMISSION -> {
                btnFix.text = "Grant Permission"
                btnFix.setOnClickListener { ensureBtPermission(REQ_BT_CONNECT) }
            }
            ProjectionDaemonService.FixKind.ENABLE_BT -> {
                btnFix.text = "Turn On Bluetooth"
                btnFix.setOnClickListener { openSystemScreen(Settings.ACTION_BLUETOOTH_SETTINGS) }
            }
            ProjectionDaemonService.FixKind.PAIR_PHONE -> {
                btnFix.text = "Pair Phone"
                btnFix.setOnClickListener { openSystemScreen(Settings.ACTION_BLUETOOTH_SETTINGS) }
            }
            ProjectionDaemonService.FixKind.ENABLE_HOTSPOT -> {
                btnFix.text = "Open Hotspot"
                btnFix.setOnClickListener { openHotspotSettings() }
            }
            ProjectionDaemonService.FixKind.IMPORT_KEY -> {
                btnFix.text = "Add CarPlay Key"
                btnFix.setOnClickListener {
                    startActivity(Intent(this, SetupWizardActivity::class.java))
                }
            }
            ProjectionDaemonService.FixKind.NONE -> Unit
        }
    }

    private fun handleUsbConnectTap() {
        val um = getSystemService(USB_SERVICE) as? UsbManager
        val devs = try { um?.deviceList?.values?.toList().orEmpty() } catch (_: Throwable) { emptyList() }
        if (devs.isEmpty()) {
            Toast.makeText(this, "Plug your iPhone or Android into the USB port", Toast.LENGTH_SHORT).show()
            return
        }
        ProjectionDaemonService.connectUsb(this)
        updateConnectionStatus()
    }

    private fun showSelectPhoneDialog() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) {
            Toast.makeText(this, "Bluetooth is not available on this device", Toast.LENGTH_SHORT).show()
            return
        }
        if (!adapter.isEnabled) {
            Toast.makeText(this, "Turn on Bluetooth to see paired phones", Toast.LENGTH_SHORT).show()
            openSystemScreen(Settings.ACTION_BLUETOOTH_SETTINGS)
            return
        }
        val paired = try { adapter.bondedDevices?.toList().orEmpty() } catch (_: Throwable) { emptyList() }
        if (paired.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("No Paired Phones")
                .setMessage("Pair your iPhone or Android phone in Bluetooth settings first.")
                .setPositiveButton("Open Bluetooth") { _, _ -> openSystemScreen(Settings.ACTION_BLUETOOTH_SETTINGS) }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        val names = paired.map { it.name?.ifBlank { it.address } ?: it.address }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Select Phone")
            .setItems(names) { _, idx ->
                val dev = paired[idx]
                val name = dev.name ?: dev.address
                ProjectionDaemonService.connectDevice(this, dev.address, name)
                updateConnectionStatus()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openHotspotSettings() {
        val candidates = listOf(
            Intent("android.settings.TETHER_SETTINGS"),
            Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_WIFI_SETTINGS)
        )
        for (i in candidates) {
            try {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
                return
            } catch (_: Throwable) {}
        }
        Toast.makeText(this, "Unable to open hotspot settings", Toast.LENGTH_SHORT).show()
    }

    private fun openSystemScreen(action: String) {
        try {
            startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Throwable) {
                Toast.makeText(this, "Unable to open system settings", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun hasBtPermissions(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureBtPermission(requestCode: Int): Boolean {
        if (hasBtPermissions()) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            requestPermissions(
                arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN),
                requestCode
            )
            return false
        }
        return true
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        when (requestCode) {
            REQ_BT_SELECT -> if (granted) showSelectPhoneDialog() else Toast.makeText(this, "Bluetooth permission is required to list phones", Toast.LENGTH_SHORT).show()
            REQ_BT_CONNECT -> if (granted) { ProjectionDaemonService.connectNow(this); updateConnectionStatus() }
            REQ_BT_SETTINGS -> openSystemScreen(Settings.ACTION_BLUETOOTH_SETTINGS)
            REQ_HOTSPOT_PERM -> openHotspotSettings()
        }
    }
}
