package com.example

import android.app.Activity
import android.os.Bundle
import android.view.KeyEvent
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast

/**
 * Pure XML Settings screen for Topway TS7 tuning:
 * - Resolution (800x480 / 1024x600) + UI Density DPI (160/180/200) + Physical Panel (mm)
 * - Live logical dp safety badge (Coolwalk / CarPlay split-screen check)
 * - 3-Channel audio buffers, STREAM_MUSIC override, Music-via-Car-BT offload, Profile 11 control
 * - SoftAP SSID/password, Boot/ACC auto-launch, Wi-Fi scan pause, Priority Phone
 * - Steering Wheel KeyEvent live binder
 */
class SettingsActivity : Activity() {

    private lateinit var tvLogicalBadge: TextView
    private lateinit var btnRes: Button
    private lateinit var btnDpi: Button
    private lateinit var btnPanel: Button
    private lateinit var btnFps: Button
    private lateinit var btnDecoder: Button
    private lateinit var btnDayNight: Button

    private lateinit var btnMediaBuf: Button
    private lateinit var btnVoiceBuf: Button
    private lateinit var btnStreamMusic: Button
    private lateinit var btnBtOffload: Button
    private lateinit var btnP11Suppress: Button

    private lateinit var etSsid: EditText
    private lateinit var etPass: EditText
    private lateinit var btnBootAuto: Button
    private lateinit var btnScanPause: Button
    private lateinit var btnPriority: Button

    private lateinit var tvSwcHint: TextView
    private lateinit var btnSwcPlay: Button
    private lateinit var btnSwcNext: Button
    private lateinit var btnSwcPrev: Button
    private lateinit var btnSwcVoice: Button

    private var bindingSwcSlot: String? = null

    private val dpiOptions = intArrayOf(160, 180, 200)
    private val mediaBufOptions = intArrayOf(220, 260, 300, 400, 500)
    private val voiceBufOptions = intArrayOf(100, 110, 120)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CockpitPrefs.init(this)
        setContentView(R.layout.activity_settings)

        tvLogicalBadge = findViewById(R.id.tv_logical_dp_badge)
        btnRes = findViewById(R.id.btn_res_cycle)
        btnDpi = findViewById(R.id.btn_dpi_cycle)
        btnPanel = findViewById(R.id.btn_panel_cycle)
        btnFps = findViewById(R.id.btn_fps_cycle)
        btnDecoder = findViewById(R.id.btn_decoder_cycle)
        btnDayNight = findViewById(R.id.btn_daynight_cycle)

        btnMediaBuf = findViewById(R.id.btn_media_buf_cycle)
        btnVoiceBuf = findViewById(R.id.btn_voice_buf_cycle)
        btnStreamMusic = findViewById(R.id.btn_stream_music_toggle)
        btnBtOffload = findViewById(R.id.btn_bt_offload_toggle)
        btnP11Suppress = findViewById(R.id.btn_p11_toggle)

        etSsid = findViewById(R.id.et_hotspot_ssid)
        etPass = findViewById(R.id.et_hotspot_pass)
        btnBootAuto = findViewById(R.id.btn_boot_toggle)
        btnScanPause = findViewById(R.id.btn_scan_pause_toggle)
        btnPriority = findViewById(R.id.btn_priority_cycle)

        tvSwcHint = findViewById(R.id.tv_swc_hint)
        btnSwcPlay = findViewById(R.id.btn_swc_play)
        btnSwcNext = findViewById(R.id.btn_swc_next)
        btnSwcPrev = findViewById(R.id.btn_swc_prev)
        btnSwcVoice = findViewById(R.id.btn_swc_voice)

        findViewById<ImageButton>(R.id.btn_settings_back).setOnClickListener { finish() }

        btnRes.setOnClickListener {
            val next = if (CockpitPrefs.resolutionPreset == CockpitPrefs.RES_800x480) {
                CockpitPrefs.RES_1024x600
            } else {
                CockpitPrefs.RES_800x480
            }
            CockpitPrefs.resolutionPreset = next
            CockpitPrefs.saveInt("res_preset", next)
            refreshLabels()
        }

        btnDpi.setOnClickListener {
            val idx = dpiOptions.indexOf(CockpitPrefs.densityDpi).let { if (it < 0) 0 else it }
            val next = dpiOptions[(idx + 1) % dpiOptions.size]
            CockpitPrefs.densityDpi = next
            CockpitPrefs.saveInt("density_dpi", next)
            refreshLabels()
        }

        btnPanel.setOnClickListener {
            val next = (CockpitPrefs.panelPreset + 1) % 3
            CockpitPrefs.panelPreset = next
            CockpitPrefs.saveInt("panel_preset", next)
            refreshLabels()
        }

        btnFps.setOnClickListener {
            val next = if (CockpitPrefs.fpsCap == 30) 60 else 30
            CockpitPrefs.fpsCap = next
            CockpitPrefs.saveInt("fps_cap", next)
            refreshLabels()
        }

        btnDecoder.setOnClickListener {
            val next = if (CockpitPrefs.decoderMode == CockpitPrefs.DECODER_HW_OMX) {
                CockpitPrefs.DECODER_SW_GOOGLE
            } else {
                CockpitPrefs.DECODER_HW_OMX
            }
            CockpitPrefs.decoderMode = next
            CockpitPrefs.saveInt("decoder_mode", next)
            refreshLabels()
        }

        btnDayNight.setOnClickListener {
            val next = (CockpitPrefs.dayNightMode + 1) % 3
            CockpitPrefs.dayNightMode = next
            CockpitPrefs.saveInt("day_night_mode", next)
            refreshLabels()
        }

        btnMediaBuf.setOnClickListener {
            val idx = mediaBufOptions.indexOf(CockpitPrefs.mediaBufferMs).let { if (it < 0) 1 else it }
            val next = mediaBufOptions[(idx + 1) % mediaBufOptions.size]
            CockpitPrefs.mediaBufferMs = next
            CockpitPrefs.saveInt("media_buf_ms", next)
            refreshLabels()
        }

        btnVoiceBuf.setOnClickListener {
            val idx = voiceBufOptions.indexOf(CockpitPrefs.voiceNavBufferMs).let { if (it < 0) 1 else it }
            val next = voiceBufOptions[(idx + 1) % voiceBufOptions.size]
            CockpitPrefs.voiceNavBufferMs = next
            CockpitPrefs.saveInt("voice_buf_ms", next)
            refreshLabels()
        }

        btnStreamMusic.setOnClickListener {
            val next = !CockpitPrefs.streamMusicOverride
            CockpitPrefs.streamMusicOverride = next
            CockpitPrefs.saveBool("stream_music_override", next)
            refreshLabels()
        }

        btnBtOffload.setOnClickListener {
            val next = !CockpitPrefs.musicViaCarBt
            CockpitPrefs.musicViaCarBt = next
            CockpitPrefs.saveBool("music_via_car_bt", next)
            refreshLabels()
        }

        btnP11Suppress.setOnClickListener {
            val next = !CockpitPrefs.profile11Suppress
            CockpitPrefs.profile11Suppress = next
            CockpitPrefs.saveBool("p11_suppress", next)
            refreshLabels()
        }

        findViewById<Button>(R.id.btn_clear_p11).setOnClickListener {
            Profile11Controller.restorePendingIfAny(this) { _, msg ->
                CockpitPrefs.saveSuppressedP11MacSync("")
                runOnUiThread {
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }

        findViewById<Button>(R.id.btn_save_ap).setOnClickListener {
            val ssid = etSsid.text.toString().trim().ifEmpty { "SWIFT" }
            val pass = etPass.text.toString()
            CockpitPrefs.hotspotSsid = ssid
            CockpitPrefs.hotspotPassword = pass
            CockpitPrefs.saveString("ap_ssid", ssid)
            CockpitPrefs.saveString("ap_pass", pass)
            Toast.makeText(this, "Saved SoftAP config: $ssid", Toast.LENGTH_SHORT).show()
        }

        btnBootAuto.setOnClickListener {
            val next = !CockpitPrefs.bootAutoStart
            CockpitPrefs.bootAutoStart = next
            CockpitPrefs.saveBool("boot_auto", next)
            refreshLabels()
        }

        btnScanPause.setOnClickListener {
            val next = !CockpitPrefs.pauseWifiScan
            CockpitPrefs.pauseWifiScan = next
            CockpitPrefs.saveBool("pause_wifi_scan", next)
            refreshLabels()
        }

        btnPriority.setOnClickListener {
            val next = (CockpitPrefs.priorityMode + 1) % 3
            CockpitPrefs.priorityMode = next
            CockpitPrefs.saveInt("priority_mode", next)
            refreshLabels()
        }

        findViewById<Button>(R.id.btn_settings_force_reconnect).setOnClickListener {
            ProjectionDaemonService.forceReconnect(this)
            Toast.makeText(this, "Reconnect triggered on ProjectionDaemonService", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btn_settings_stop_daemon).setOnClickListener {
            ProjectionDaemonService.stop(this)
            Toast.makeText(this, "Daemon stopped (AudioFocus clean)", Toast.LENGTH_SHORT).show()
        }

        btnSwcPlay.setOnClickListener { beginSwcBind("play", "Play/Pause") }
        btnSwcNext.setOnClickListener { beginSwcBind("next", "Next Track") }
        btnSwcPrev.setOnClickListener { beginSwcBind("prev", "Previous Track") }
        btnSwcVoice.setOnClickListener { beginSwcBind("voice", "Voice Assistant") }

        etSsid.setText(CockpitPrefs.hotspotSsid)
        etPass.setText(CockpitPrefs.hotspotPassword)
        refreshLabels()
    }

    private fun beginSwcBind(slot: String, label: String) {
        bindingSwcSlot = slot
        tvSwcHint.text = "PRESS STEERING WHEEL BUTTON FOR: $label…"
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
                tvSwcHint.text = "Bound $slot -> keyCode $code"
                tvSwcHint.setTextColor(getColor(R.color.accent_aa))
                refreshLabels()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun refreshLabels() {
        val resLabel = if (CockpitPrefs.resolutionPreset == CockpitPrefs.RES_1024x600) {
            "Res: 1024×600 (Native)"
        } else {
            "Res: 800×480 (Scaled)"
        }
        btnRes.text = resLabel
        btnDpi.text = "DPI: ${CockpitPrefs.densityDpi}"
        btnPanel.text = "Panel: ${CockpitPrefs.panelLabel()}"
        btnFps.text = "FPS Cap: ${CockpitPrefs.fpsCap} FPS"
        btnDecoder.text = if (CockpitPrefs.decoderMode == CockpitPrefs.DECODER_HW_OMX) {
            "Decoder: Hardware OMX"
        } else {
            "Decoder: OMX.google (SW)"
        }
        btnDayNight.text = CockpitPrefs.dayNightLabel()

        val splitOk = CockpitPrefs.logicalWidthDp() >= 720 && CockpitPrefs.logicalHeightDp() >= 440
        tvLogicalBadge.text = CockpitPrefs.splitLayoutStatus()
        tvLogicalBadge.setTextColor(getColor(if (splitOk) R.color.accent_aa else R.color.accent_amber))

        btnMediaBuf.text = "Ch1 Media: ${CockpitPrefs.mediaBufferMs} ms"
        btnVoiceBuf.text = "Ch2/3 Nav/Voice: ${CockpitPrefs.voiceNavBufferMs} ms"
        btnStreamMusic.text = "STREAM_MUSIC: ${if (CockpitPrefs.streamMusicOverride) "ON" else "OFF"}"
        btnBtOffload.text = "Music via Car BT: ${if (CockpitPrefs.musicViaCarBt) "ON" else "OFF"}"
        btnP11Suppress.text = "Profile 11 Suppress: ${if (CockpitPrefs.profile11Suppress) "ON" else "OFF"}"

        btnBootAuto.text = "Boot / ACC Auto: ${if (CockpitPrefs.bootAutoStart) "ON" else "OFF"}"
        btnScanPause.text = "Pause Wi-Fi Scan: ${if (CockpitPrefs.pauseWifiScan) "ON" else "OFF"}"
        btnPriority.text = CockpitPrefs.priorityLabel()

        btnSwcPlay.text = "Play/Pause: ${CockpitPrefs.swcPlayPause}"
        btnSwcNext.text = "Next: ${CockpitPrefs.swcNext}"
        btnSwcPrev.text = "Prev: ${CockpitPrefs.swcPrev}"
        btnSwcVoice.text = "Voice: ${CockpitPrefs.swcVoice}"
    }
}
