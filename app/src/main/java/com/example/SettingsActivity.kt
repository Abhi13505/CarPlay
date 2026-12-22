package com.example

import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast

/**
 * Clean plain-English Settings screen.
 * All hardware/codec/Audio-HAL details live strictly inside About -> Advanced Diagnostics.
 */
class SettingsActivity : Activity() {

    private lateinit var btnMode: Button
    private lateinit var btnPriorityPhone: Button
    private lateinit var btnBootAuto: Button
    private lateinit var etSsid: EditText
    private lateinit var etPass: EditText
    private lateinit var btnDisplaySize: Button
    private lateinit var btnDayNight: Button
    private lateinit var btnBtAudio: Button
    private lateinit var btnRhd: Button
    private lateinit var tvSwcHint: TextView
    private lateinit var btnSwcPlay: Button
    private lateinit var btnSwcNext: Button
    private lateinit var btnSwcPrev: Button
    private lateinit var btnSwcVoice: Button

    private var bindingSwcSlot: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CockpitPrefs.init(this)
        setContentView(R.layout.activity_settings)

        btnMode = findViewById(R.id.btn_mode_cycle)
        btnPriorityPhone = findViewById(R.id.btn_priority_phone)
        btnBootAuto = findViewById(R.id.btn_boot_toggle)
        etSsid = findViewById(R.id.et_hotspot_ssid)
        etPass = findViewById(R.id.et_hotspot_pass)
        btnDisplaySize = findViewById(R.id.btn_display_size_cycle)
        btnDayNight = findViewById(R.id.btn_daynight_cycle)
        btnBtAudio = findViewById(R.id.btn_bt_audio_toggle)
        btnRhd = findViewById(R.id.btn_rhd_toggle)
        tvSwcHint = findViewById(R.id.tv_swc_hint)
        btnSwcPlay = findViewById(R.id.btn_swc_play)
        btnSwcNext = findViewById(R.id.btn_swc_next)
        btnSwcPrev = findViewById(R.id.btn_swc_prev)
        btnSwcVoice = findViewById(R.id.btn_swc_voice)

        findViewById<ImageButton>(R.id.btn_settings_back).setOnClickListener { finish() }

        btnMode.setOnClickListener {
            val next = (CockpitPrefs.connectionMode + 1) % 3
            CockpitPrefs.connectionMode = next
            CockpitPrefs.saveInt("connection_mode", next)
            refreshLabels()
        }

        btnPriorityPhone.setOnClickListener {
            pickPriorityPhone()
        }

        btnBootAuto.setOnClickListener {
            val next = !CockpitPrefs.bootAutoStart
            CockpitPrefs.bootAutoStart = next
            CockpitPrefs.saveBool("boot_auto", next)
            if (next && !ProjectionDaemonService.isRunning) {
                ProjectionDaemonService.start(this)
            }
            refreshLabels()
        }

        findViewById<Button>(R.id.btn_save_ap).setOnClickListener {
            val ssid = etSsid.text.toString().trim().ifEmpty { CockpitPrefs.DEFAULT_AP_SSID }
            val pass = etPass.text.toString().ifEmpty { CockpitPrefs.DEFAULT_AP_PASS }
            CockpitPrefs.hotspotSsid = ssid
            CockpitPrefs.hotspotPassword = pass
            CockpitPrefs.saveString("ap_ssid", ssid)
            CockpitPrefs.saveString("ap_pass", pass)
            Toast.makeText(this, "Hotspot saved: $ssid", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btn_open_system_ap).setOnClickListener {
            openHotspotSettings()
        }

        btnDisplaySize.setOnClickListener {
            val next = if (CockpitPrefs.resolutionPreset == CockpitPrefs.RES_800x480) {
                CockpitPrefs.RES_1024x600
            } else {
                CockpitPrefs.RES_800x480
            }
            CockpitPrefs.resolutionPreset = next
            CockpitPrefs.saveInt("res_preset", next)
            refreshLabels()
        }

        btnDayNight.setOnClickListener {
            val next = (CockpitPrefs.dayNightMode + 1) % 3
            CockpitPrefs.dayNightMode = next
            CockpitPrefs.saveInt("day_night_mode", next)
            refreshLabels()
        }

        btnBtAudio.setOnClickListener {
            val next = !CockpitPrefs.musicViaCarBt
            CockpitPrefs.musicViaCarBt = next
            CockpitPrefs.saveBool("music_via_car_bt", next)
            refreshLabels()
        }

        btnRhd.setOnClickListener {
            val next = !CockpitPrefs.rightHandDrive
            CockpitPrefs.rightHandDrive = next
            CockpitPrefs.saveBool("right_hand_drive", next)
            refreshLabels()
        }

        btnSwcPlay.setOnClickListener { beginSwcBind("play", "Play / Pause") }
        btnSwcNext.setOnClickListener { beginSwcBind("next", "Next Track") }
        btnSwcPrev.setOnClickListener { beginSwcBind("prev", "Previous Track") }
        btnSwcVoice.setOnClickListener { beginSwcBind("voice", "Voice Assistant") }

        findViewById<Button>(R.id.btn_rerun_setup).setOnClickListener {
            startActivity(Intent(this, SetupWizardActivity::class.java))
        }

        findViewById<Button>(R.id.btn_open_advanced_diag).setOnClickListener {
            startActivity(Intent(this, DiagnosticsActivity::class.java))
        }

        findViewById<TextView>(R.id.tv_about_version).text = "CarPlay · Version ${BuildConfig.VERSION_NAME}"
        etSsid.setText(CockpitPrefs.hotspotSsid)
        etPass.setText(CockpitPrefs.hotspotPassword)
        refreshLabels()
    }

    private fun pickPriorityPhone() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val paired = if (adapter != null && adapter.isEnabled && Profile11Controller.hasBluetoothConnectPermission(this)) {
            try { adapter.bondedDevices?.toList() ?: emptyList() } catch (_: Throwable) { emptyList() }
        } else {
            emptyList()
        }
        val items = mutableListOf("Automatic")
        paired.forEach { items.add(it.name?.ifBlank { it.address } ?: it.address) }

        AlertDialog.Builder(this)
            .setTitle("Priority Phone")
            .setItems(items.toTypedArray()) { _, idx ->
                if (idx == 0) {
                    CockpitPrefs.setPriorityPhone("", "")
                } else {
                    val dev = paired[idx - 1]
                    CockpitPrefs.setPriorityPhone(dev.name ?: dev.address, dev.address)
                }
                refreshLabels()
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

    private fun beginSwcBind(slot: String, label: String) {
        bindingSwcSlot = slot
        tvSwcHint.text = "Press steering wheel button for: $label"
        tvSwcHint.setTextColor(getColor(R.color.accent_amber))
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val slot = bindingSwcSlot
        if (slot != null && event.action == KeyEvent.ACTION_DOWN) {
            val code = event.keyCode
            if (code != KeyEvent.KEYCODE_BACK) {
                when (slot) {
                    "play" -> { CockpitPrefs.swcPlayPause = code; CockpitPrefs.saveInt("swc_play", code) }
                    "next" -> { CockpitPrefs.swcNext = code; CockpitPrefs.saveInt("swc_next", code) }
                    "prev" -> { CockpitPrefs.swcPrev = code; CockpitPrefs.saveInt("swc_prev", code) }
                    "voice" -> { CockpitPrefs.swcVoice = code; CockpitPrefs.saveInt("swc_voice", code) }
                }
                bindingSwcSlot = null
                tvSwcHint.text = "Button saved"
                tvSwcHint.setTextColor(getColor(R.color.accent_aa))
                refreshLabels()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun refreshLabels() {
        btnMode.text = "Connection Mode: ${CockpitPrefs.modeLabel()}"
        btnPriorityPhone.text = "Priority Phone: ${CockpitPrefs.priorityPhoneName.ifBlank { "Automatic" }}"
        btnBootAuto.text = "Auto-Connect on Startup: ${if (CockpitPrefs.bootAutoStart) "ON" else "OFF"}"
        btnDisplaySize.text = "Resolution: ${CockpitPrefs.displaySizeLabel()}"
        btnDayNight.text = "Day / Night: ${CockpitPrefs.dayNightLabel()}"
        btnBtAudio.text = "Music via Car Bluetooth: ${if (CockpitPrefs.musicViaCarBt) "ON" else "OFF"}"
        btnRhd.text = "Driver Side: ${if (CockpitPrefs.rightHandDrive) "Right-Hand Drive" else "Left-Hand Drive"}"
        btnSwcPlay.text = "Play / Pause: ${CockpitPrefs.swcPlayPause}"
        btnSwcNext.text = "Next: ${CockpitPrefs.swcNext}"
        btnSwcPrev.text = "Previous: ${CockpitPrefs.swcPrev}"
        btnSwcVoice.text = "Voice: ${CockpitPrefs.swcVoice}"
    }
}
