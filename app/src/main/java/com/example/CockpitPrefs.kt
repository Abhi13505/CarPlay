package com.example

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import android.view.KeyEvent

/**
 * In-memory cached SharedPreferences store for zero-allocation hot-path reads.
 */
object CockpitPrefs {
    private const val PREF_NAME = "carplay_ts7_prefs"

    const val MODE_AUTO = 0
    const val MODE_HOTSPOT = 1
    const val MODE_USB = 2

    const val RES_800x480 = 0
    const val RES_1024x600 = 1

    const val PANEL_7_IN = 0   // 154 x 86 mm
    const val PANEL_9_IN = 1   // 200 x 113 mm
    const val PANEL_10_IN = 2  // 223 x 125 mm

    const val DECODER_HW_OMX = 0
    const val DECODER_SW_GOOGLE = 1

    const val THEME_AUTO_SOLAR_ILL = 0
    const val THEME_ALWAYS_DARK = 1
    const val THEME_ALWAYS_LIGHT = 2

    const val DEFAULT_AP_SSID = "SWIFT"
    const val DEFAULT_AP_PASS = "00000003"

    @JvmStatic
    fun hotLog(tag: String, msg: String) {
        if (BuildConfig.DEBUG && BuildConfig.ENABLE_HOT_LOGS) {
            Log.d(tag, msg)
        }
    }

    private var prefs: SharedPreferences? = null

    @Volatile var connectionMode: Int = MODE_AUTO
    @Volatile var resolutionPreset: Int = RES_1024x600
    @Volatile var densityDpi: Int = 160
    @Volatile var panelPreset: Int = PANEL_7_IN
    @Volatile var fpsCap: Int = 30
    @Volatile var decoderMode: Int = DECODER_HW_OMX
    @Volatile var dayNightMode: Int = THEME_AUTO_SOLAR_ILL
    @Volatile var rightHandDrive: Boolean = false

    @Volatile var mediaBufferMs: Int = 260
    @Volatile var voiceNavBufferMs: Int = 110
    @Volatile var streamMusicOverride: Boolean = true
    @Volatile var musicViaCarBt: Boolean = false
    @Volatile var profile11Suppress: Boolean = true

    @Volatile var hotspotSsid: String = DEFAULT_AP_SSID
    @Volatile var hotspotPassword: String = DEFAULT_AP_PASS
    @Volatile var bootAutoStart: Boolean = true
    @Volatile var pauseWifiScan: Boolean = true

    @Volatile var lastPhoneName: String = ""
    @Volatile var lastPhoneMac: String = ""
    @Volatile var priorityPhoneName: String = ""
    @Volatile var priorityPhoneMac: String = ""

    @Volatile var swcPlayPause: Int = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
    @Volatile var swcNext: Int = KeyEvent.KEYCODE_MEDIA_NEXT
    @Volatile var swcPrev: Int = KeyEvent.KEYCODE_MEDIA_PREVIOUS
    @Volatile var swcVoice: Int = KeyEvent.KEYCODE_VOICE_ASSIST

    @Volatile var suppressedP11Mac: String = ""
    @Volatile var setupCompleted: Boolean = false
        private set
    @Volatile var carplayKeySkipped: Boolean = false
        private set

    fun init(context: Context) {
        if (prefs != null) return
        val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs = sp
        connectionMode = sp.getInt("connection_mode", MODE_AUTO)
        resolutionPreset = sp.getInt("res_preset", RES_1024x600)
        densityDpi = sp.getInt("density_dpi", 160)
        panelPreset = sp.getInt("panel_preset", PANEL_7_IN)
        fpsCap = sp.getInt("fps_cap", 30)
        decoderMode = sp.getInt("decoder_mode", DECODER_HW_OMX)
        dayNightMode = sp.getInt("day_night_mode", THEME_AUTO_SOLAR_ILL)
        rightHandDrive = sp.getBoolean("right_hand_drive", false)
        mediaBufferMs = sp.getInt("media_buf_ms", 260).coerceIn(220, 300)
        voiceNavBufferMs = sp.getInt("voice_buf_ms", 110).coerceIn(100, 120)
        streamMusicOverride = sp.getBoolean("stream_music_override", true)
        musicViaCarBt = sp.getBoolean("music_via_car_bt", false)
        profile11Suppress = sp.getBoolean("p11_suppress", true)
        hotspotSsid = sp.getString("ap_ssid", DEFAULT_AP_SSID) ?: DEFAULT_AP_SSID
        hotspotPassword = sp.getString("ap_pass", DEFAULT_AP_PASS) ?: DEFAULT_AP_PASS
        bootAutoStart = sp.getBoolean("boot_auto", true)
        pauseWifiScan = sp.getBoolean("pause_wifi_scan", true)
        lastPhoneName = sp.getString("last_phone_name", "") ?: ""
        lastPhoneMac = sp.getString("last_phone_mac", "") ?: ""
        priorityPhoneName = sp.getString("priority_phone_name", "") ?: ""
        priorityPhoneMac = sp.getString("priority_phone_mac", "") ?: ""
        swcPlayPause = sp.getInt("swc_play", KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        swcNext = sp.getInt("swc_next", KeyEvent.KEYCODE_MEDIA_NEXT)
        swcPrev = sp.getInt("swc_prev", KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        swcVoice = sp.getInt("swc_voice", KeyEvent.KEYCODE_VOICE_ASSIST)
        suppressedP11Mac = sp.getString("suppressed_p11_mac", "") ?: ""
        setupCompleted = sp.getBoolean("setup_completed", false)
        carplayKeySkipped = sp.getBoolean("carplay_key_skipped", false)
    }

    fun videoWidth(): Int = if (resolutionPreset == RES_1024x600) 1024 else 800
    fun videoHeight(): Int = if (resolutionPreset == RES_1024x600) 600 else 480

    fun physicalWidthMm(): Int = when (panelPreset) {
        PANEL_9_IN -> 200
        PANEL_10_IN -> 223
        else -> 154
    }

    fun physicalHeightMm(): Int = when (panelPreset) {
        PANEL_9_IN -> 113
        PANEL_10_IN -> 125
        else -> 86
    }

    fun panelLabel(): String = when (panelPreset) {
        PANEL_9_IN -> "9\" (200×113mm)"
        PANEL_10_IN -> "10.1\" (223×125mm)"
        else -> "7\" (154×86mm)"
    }

    fun logicalWidthDp(): Int = (videoWidth() * 160f / densityDpi).toInt()
    fun logicalHeightDp(): Int = (videoHeight() * 160f / densityDpi).toInt()

    fun splitLayoutStatus(): String {
        val wDp = logicalWidthDp()
        val hDp = logicalHeightDp()
        return if (wDp >= 720 && hDp >= 440) {
            "${wDp}×${hDp} dp · Split OK"
        } else {
            "${wDp}×${hDp} dp · Compact"
        }
    }

    fun modeLabel(): String = when (connectionMode) {
        MODE_HOTSPOT -> "Hotspot"
        MODE_USB -> "USB"
        else -> "Auto"
    }

    fun displaySizeLabel(): String = if (resolutionPreset == RES_1024x600) "Sharp 1024×600" else "Ultra-Smooth 800×480"

    fun dayNightLabel(): String = when (dayNightMode) {
        THEME_ALWAYS_DARK -> "Dark"
        THEME_ALWAYS_LIGHT -> "Light"
        else -> "Auto"
    }

    fun setLastPhone(name: String, mac: String) {
        lastPhoneName = name
        lastPhoneMac = mac
        prefs?.edit()
            ?.putString("last_phone_name", name)
            ?.putString("last_phone_mac", mac)
            ?.apply()
    }

    fun setPriorityPhone(name: String, mac: String) {
        priorityPhoneName = name
        priorityPhoneMac = mac
        prefs?.edit()
            ?.putString("priority_phone_name", name)
            ?.putString("priority_phone_mac", mac)
            ?.apply()
    }

    fun saveInt(key: String, value: Int) {
        prefs?.edit()?.putInt(key, value)?.apply()
    }

    fun saveBool(key: String, value: Boolean) {
        prefs?.edit()?.putBoolean(key, value)?.apply()
    }

    fun saveString(key: String, value: String) {
        prefs?.edit()?.putString(key, value)?.apply()
    }

    /**
     * Synchronous commit required for crash-safe Profile 11 A2DP-Sink recovery.
     */
    fun saveSuppressedP11MacSync(mac: String) {
        suppressedP11Mac = mac
        prefs?.edit()?.putString("suppressed_p11_mac", mac)?.commit()
    }

    fun setSetupCompleted(done: Boolean) {
        setupCompleted = done
        prefs?.edit()?.putBoolean("setup_completed", done)?.apply()
    }

    fun setCarPlayKeySkipped(skipped: Boolean) {
        carplayKeySkipped = skipped
        prefs?.edit()?.putBoolean("carplay_key_skipped", skipped)?.apply()
    }
}
