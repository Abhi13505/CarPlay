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
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast

/**
 * Clean, driver-friendly two-column Home screen (pure XML/Views, zero Compose, zero jargon).
 * Starts the invisible background service automatically when Auto-Connect on Startup is ON.
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_BT_SELECT = 101
        private const val REQ_BT_CONNECT = 102
        private const val REQ_BT_SETTINGS = 103
        private const val REQ_HOTSPOT_PERM = 104
    }

    private lateinit var tvStatus: TextView
    private lateinit var tvFooter: TextView
    private lateinit var btnConnectNow: Button

    private val handler = Handler(Looper.getMainLooper())
    private val statusRefresh = object : Runnable {
        override fun run() {
            updateConnectionStatus()
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CockpitPrefs.init(this)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tv_connection_status)
        tvFooter = findViewById(R.id.tv_home_footer)
        btnConnectNow = findViewById(R.id.btn_connect_now)

        // Start background discovery silently (never holds audio focus while idle)
        if (CockpitPrefs.bootAutoStart && !ProjectionDaemonService.isRunning) {
            ProjectionDaemonService.start(this)
        }

        btnConnectNow.setOnClickListener {
            if (!ensureBtPermission(REQ_BT_CONNECT)) return@setOnClickListener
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
            if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION), REQ_HOTSPOT_PERM)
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
        when (ProjectionDaemonService.status) {
            ProjectionDaemonService.Status.CONNECTED -> {
                tvStatus.text = getString(R.string.status_connected)
                tvStatus.setTextColor(getColor(R.color.accent_aa))
                btnConnectNow.text = "Open Screen"
                btnConnectNow.setOnClickListener {
                    startActivity(Intent(this, ProjectionActivity::class.java))
                }
                val phone = ProjectionDaemonService.activePhoneName
                tvFooter.text = if (phone.isNotBlank()) "Connected to $phone" else "Connected"
            }
            ProjectionDaemonService.Status.CONNECTING -> {
                val phone = ProjectionDaemonService.activePhoneName.ifBlank { "phone" }
                tvStatus.text = "Connecting to $phone..."
                tvStatus.setTextColor(getColor(R.color.accent_carplay))
                btnConnectNow.text = getString(R.string.btn_connect_now)
                btnConnectNow.setOnClickListener {
                    if (ensureBtPermission(REQ_BT_CONNECT)) {
                        ProjectionDaemonService.connectNow(this)
                    }
                }
                tvFooter.text = "Please keep your phone unlocked"
            }
            ProjectionDaemonService.Status.IDLE -> {
                tvStatus.text = getString(R.string.status_not_connected)
                tvStatus.setTextColor(getColor(R.color.text_primary))
                btnConnectNow.text = getString(R.string.btn_connect_now)
                btnConnectNow.setOnClickListener {
                    if (ensureBtPermission(REQ_BT_CONNECT)) {
                        ProjectionDaemonService.connectNow(this)
                    }
                }
                tvFooter.text = if (CockpitPrefs.lastPhoneName.isNotBlank()) {
                    "Last phone: ${CockpitPrefs.lastPhoneName}"
                } else {
                    getString(R.string.home_footer_default)
                }
            }
        }
    }

    private fun handleUsbConnectTap() {
        val um = getSystemService(USB_SERVICE) as? UsbManager
        val devs = try { um?.deviceList?.values?.toList() ?: emptyList() } catch (_: Throwable) { emptyList() }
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
        val paired = try { adapter.bondedDevices?.toList() ?: emptyList() } catch (_: Throwable) { emptyList() }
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
