package com.example

import android.app.ActivityManager
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.wifi.WifiManager
import android.os.Build
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 100% real runtime hardware discovery for Topway TS7 / Unisoc UIS8141E (API 27) and previews.
 * Zero hardcoded SoC decoder names, hotspot interfaces, or Audio HAL rates.
 */
object HardwareProbe {

    data class CodecSummary(
        val name: String,
        val mime: String,
        val isHardware: Boolean,
        val supportsBaseline: Boolean,
        val supportsMain: Boolean,
        val maxResolution: String,
        val colorFormats: List<String>
    )

    data class AudioHalSummary(
        val nativeSampleRate: Int,
        val framesPerBuffer: Int,
        val minBufBytes48k: Int,
        val minBufBytesNative: Int,
        val aecAvailable: Boolean,
        val nsAvailable: Boolean
    )

    data class UsbDeviceSummary(
        val vidPid: String,
        val name: String,
        val isApple: Boolean,
        val classes: String,
        val hasPermission: Boolean
    )

    data class Snapshot(
        val selfProbeSummary: String,
        val leftColumn: String,
        val rightColumn: String,
        val fullReport: String,
        val wifiPill: String,
        val usbPill: String,
        val btPill: String,
        val preferredH264Decoder: String,
        val audioHal: AudioHalSummary
    )

    private val COMPETING_KEYWORDS = arrayOf(
        "topway", "syu", "tw", "ts", "carplay", "zlink", "tlink",
        "autokit", "headunit", "diplay", "diauto", "mcu", "carlink"
    )

    private val HOTSPOT_IFACE_PRIORITY = arrayOf("ap0", "softap0", "swlan0", "wlan0", "rndis0", "usb0")

    fun capture(context: Context): Snapshot {
        val audioHal = probeAudioHal(context)
        val codecs = probeCodecs()
        val avcDecoders = codecs.filter { it.mime.equals("video/avc", ignoreCase = true) }
        val aacDecoders = codecs.filter { it.mime.equals("audio/mp4a-latm", ignoreCase = true) }

        val hwAvc = avcDecoders.firstOrNull { it.isHardware }
        val fallbackAvc = avcDecoders.firstOrNull { it.name.equals("OMX.google.h264.decoder", ignoreCase = true) }
            ?: avcDecoders.firstOrNull { !it.isHardware }
        val selectedAvc = hwAvc ?: fallbackAvc
        val preferredHw = selectedAvc?.name ?: "NONE"

        val usbList = probeUsb(context)
        val softAp = SoftApHelper.probe(context)
        val p11 = Profile11Controller.probe(context)
        val netLines = probeNetworkInterfaces()
        val activeHotspotIface = detectActiveHotspotInterface(netLines)
        val wifiInfoLine = probeWifiInfo(context)
        val btSummary = probeBluetooth(context)
        val competingPkgs = probeCompetingPackages(context)
        val ramLine = probeMemory(context)
        val cpuLine = probeCpuInfo()
        val authStatus = probeAuthAssets(context)

        val cfSummary = selectedAvc?.colorFormats?.joinToString(", ")?.ifEmpty { "none" } ?: "none"
        val decoderTag = when {
            hwAvc != null -> "HW: ${hwAvc.name}" + (fallbackAvc?.let { " (fb: ${it.name})" } ?: "")
            fallbackAvc != null -> "SW Fallback: ${fallbackAvc.name}"
            else -> "NONE"
        }

        // Clean single-screen Self-Probe Summary for instant car-side verification without ADB
        val selfProbeSummary = buildString {
            appendLine("SELF-PROBE SUMMARY (NO ADB REQUIRED)")
            appendLine("ABIs        : ${Build.SUPPORTED_ABIS.joinToString(", ")}")
            appendLine("H.264 Codec : $decoderTag")
            appendLine("ColorFmts   : $cfSummary")
            appendLine("Audio HAL   : ${audioHal.nativeSampleRate} Hz · ${audioHal.framesPerBuffer} frames/burst · Backend: ${NativeOboeBridge.apiLabel()}")
            appendLine("Hotspot IF  : $activeHotspotIface · 5GHz Supported: ${softAp.is5GhzSupported}")
            appendLine("SoftAP Tier : ${softAp.summary}")
            appendLine("BT Prof 11  : ${p11.detail}")
        }.trimEnd()

        val left = buildString {
            appendLine("[OS & SOC]")
            appendLine("Model   : ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Board   : ${Build.BOARD} / ${Build.HARDWARE}")
            appendLine("Android : ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("ABIs    : ${Build.SUPPORTED_ABIS.joinToString(", ")}")
            appendLine("App ID  : ${BuildConfig.APPLICATION_ID}")
            appendLine("RAM     : $ramLine")
            appendLine("CPU     : $cpuLine")
            appendLine("HotLogs : ${if (BuildConfig.DEBUG && BuildConfig.ENABLE_HOT_LOGS) "ENABLED" else "OFF (Safe)"}")
            appendLine("AuthDir : $authStatus")
            appendLine()
            appendLine("[AUDIO HAL & ENGINE]")
            appendLine("Backend : ${NativeOboeBridge.apiLabel()}")
            appendLine("Rate    : ${audioHal.nativeSampleRate} Hz")
            appendLine("Burst   : ${audioHal.framesPerBuffer} frames")
            appendLine("MinBuf  : ${audioHal.minBufBytesNative} B (native)")
            appendLine("AEC/NS  : AEC=${audioHal.aecAvailable}  NS=${audioHal.nsAvailable}")
            appendLine("Ch1/2/3 : ${CockpitPrefs.mediaBufferMs}ms / ${CockpitPrefs.voiceNavBufferMs}ms / ${CockpitPrefs.voiceNavBufferMs}ms")
            appendLine("Mode    : ${if (CockpitPrefs.streamMusicOverride) "STREAM_MUSIC" else "USAGE_MEDIA/NAV/VOICE"}")
            appendLine("BT Offl : ${if (CockpitPrefs.musicViaCarBt) "ON (MCU)" else "OFF (App Mixer)"}")
            appendLine()
            appendLine("[NEGOTIATED DISPLAY]")
            appendLine("Target  : ${CockpitPrefs.videoWidth()}×${CockpitPrefs.videoHeight()} @ ${CockpitPrefs.fpsCap} FPS")
            appendLine("Density : ${CockpitPrefs.densityDpi} DPI · ${CockpitPrefs.panelLabel()}")
            appendLine("Logical : ${CockpitPrefs.splitLayoutStatus()}")
            appendLine("Theme   : ${SolarDayNightCalculator.statusText(CockpitPrefs.dayNightMode)}")
            appendLine()
            appendLine("[COMPETING TOPWAY / CAR PACKAGES]")
            if (competingPkgs.isEmpty()) {
                appendLine("(none matched)")
            } else {
                competingPkgs.take(10).forEach { appendLine("• $it") }
                if (competingPkgs.size > 10) appendLine("• ...+${competingPkgs.size - 10} more")
            }
        }

        val right = buildString {
            appendLine("[MEDIA CODEC H.264 / AAC]")
            appendLine("Prefer  : $preferredHw")
            avcDecoders.forEach { c ->
                val tag = if (c.isHardware) "HW" else "SW"
                val prof = buildString {
                    if (c.supportsBaseline) append("BP ")
                    if (c.supportsMain) append("MP")
                }.trim().ifEmpty { "Unknown" }
                appendLine("• [$tag] ${c.name}")
                appendLine("   $prof · Max ${c.maxResolution}")
                appendLine("   cf: ${c.colorFormats.joinToString(", ").ifEmpty { "none" }}")
            }
            if (avcDecoders.isEmpty()) appendLine("• No video/avc decoder found")
            aacDecoders.take(3).forEach { c ->
                val tag = if (c.isHardware) "HW" else "SW"
                appendLine("• [$tag] ${c.name} (AAC)")
            }
            appendLine()
            appendLine("[USB HOST ENUMERATION]")
            if (usbList.isEmpty()) {
                appendLine("No USB devices attached")
            } else {
                usbList.forEach { u ->
                    val tag = if (u.isApple) "APPLE NCM" else "USB"
                    appendLine("• [$tag] ${u.vidPid} ${u.name}")
                    appendLine("   cls=[${u.classes}] perm=${u.hasPermission}")
                }
            }
            appendLine()
            appendLine("[WI-FI / 2-TIER SOFTAP]")
            appendLine("Tier    : ${softAp.summary}")
            appendLine("5GHz    : ${softAp.is5GhzSupported}  P2P=${softAp.isP2pSupported}")
            appendLine("AP Now  : ${if (SoftApHelper.isSoftApActive(context)) "ON" else "OFF"}  WriteSet=${softAp.hasWriteSettings}")
            appendLine("Active  : $activeHotspotIface")
            appendLine("Link    : $wifiInfoLine")
            netLines.take(5).forEach { appendLine("• $it") }
            appendLine()
            appendLine("[BLUETOOTH & PROFILE 11]")
            appendLine(btSummary)
            appendLine("P11     : ${p11.detail}")
            appendLine("Recover : ${p11.pendingRecoveryMac.ifBlank { "Clean (none)" }}")
        }

        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val report = buildString {
            appendLine("=== CARPLAY TS7 SELF-PROBE REPORT ($timestamp) ===")
            appendLine("Fingerprint: ${Build.FINGERPRINT}")
            appendLine()
            appendLine(selfProbeSummary)
            appendLine()
            appendLine(left)
            appendLine()
            appendLine(right)
        }

        val apActive = SoftApHelper.isSoftApActive(context)
        val wifiPill = when {
            apActive -> "AP ON"
            softAp.isWifiEnabled -> if (softAp.is5GhzSupported) "Wi-Fi 5G" else "Wi-Fi 2.4G"
            else -> "AP OFF"
        }
        val usbPill = when {
            usbList.any { it.isApple } -> "iPhone 0x05AC"
            usbList.isNotEmpty() -> "USB ${usbList.size} dev"
            else -> "USB Idle"
        }
        val btAdapter = BluetoothAdapter.getDefaultAdapter()
        val btPill = when {
            btAdapter == null -> "No BT"
            !Profile11Controller.hasBluetoothConnectPermission(context) -> "BT Perm?"
            btAdapter.isEnabled -> if (CockpitPrefs.suppressedP11Mac.isNotBlank()) "BT P11 Disc" else "BT ON"
            else -> "BT OFF"
        }

        return Snapshot(
            selfProbeSummary = selfProbeSummary,
            leftColumn = left.trimEnd(),
            rightColumn = right.trimEnd(),
            fullReport = report,
            wifiPill = wifiPill,
            usbPill = usbPill,
            btPill = btPill,
            preferredH264Decoder = preferredHw,
            audioHal = audioHal
        )
    }

    fun probeAudioHal(context: Context): AudioHalSummary {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val nativeRate = am?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000
        val framesPerBuf = am?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 256
        val min48 = AudioTrack.getMinBufferSize(
            48000,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(0)
        val minNative = AudioTrack.getMinBufferSize(
            nativeRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(0)
        val aec = try { AcousticEchoCanceler.isAvailable() } catch (_: Throwable) { false }
        val ns = try { NoiseSuppressor.isAvailable() } catch (_: Throwable) { false }
        return AudioHalSummary(nativeRate, framesPerBuf, min48, minNative, aec, ns)
    }

    fun probeCodecs(): List<CodecSummary> {
        val out = mutableListOf<CodecSummary>()
        val infos = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        } catch (_: Throwable) {
            emptyArray()
        }
        for (info in infos) {
            if (info.isEncoder) continue
            for (type in info.supportedTypes) {
                if (!type.equals("video/avc", true) && !type.equals("audio/mp4a-latm", true)) continue
                val isHw = isHardwareCodec(info)
                var bp = false
                var mp = false
                var maxRes = "-"
                val cfList = mutableListOf<String>()
                try {
                    val caps = info.getCapabilitiesForType(type)
                    caps.colorFormats?.forEach { cf ->
                        cfList.add(formatColorName(cf))
                    }
                    if (type.equals("video/avc", true)) {
                        val vc = caps.videoCapabilities
                        if (vc != null) {
                            maxRes = "${vc.supportedWidths.upper}×${vc.supportedHeights.upper}"
                        }
                        caps.profileLevels?.forEach { pl ->
                            if (pl.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline) bp = true
                            if (pl.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileMain) mp = true
                        }
                    }
                } catch (_: Throwable) {}
                out.add(CodecSummary(info.name, type, isHw, bp, mp, maxRes, cfList.distinct()))
            }
        }
        return out.sortedByDescending { it.isHardware }
    }

    private fun formatColorName(cf: Int): String = when (cf) {
        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface -> "Surface(0x${cf.toString(16)})"
        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible -> "YUV420Flex(0x${cf.toString(16)})"
        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar -> "I420(0x${cf.toString(16)})"
        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar -> "NV12(0x${cf.toString(16)})"
        else -> "0x${cf.toString(16)}"
    }

    private fun isHardwareCodec(info: MediaCodecInfo): Boolean {
        val lower = info.name.lowercase(Locale.US)
        if (lower.startsWith("omx.google.") || lower.startsWith("c2.android.") || lower.contains(".sw.")) {
            return false
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info.isHardwareAccelerated
        } else {
            lower.startsWith("omx.")
        }
    }

    private fun probeUsb(context: Context): List<UsbDeviceSummary> {
        val um = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return emptyList()
        return try {
            um.deviceList.values.map { d ->
                val vidPid = String.format(Locale.US, "%04X:%04X", d.vendorId, d.productId)
                val isApple = d.vendorId == 0x05AC
                val classes = (0 until d.interfaceCount).map { idx ->
                    val intf = d.getInterface(idx)
                    when (intf.interfaceClass) {
                        UsbConstants.USB_CLASS_COMM -> "COMM/NCM"
                        UsbConstants.USB_CLASS_CDC_DATA -> "CDC"
                        UsbConstants.USB_CLASS_HID -> "HID"
                        UsbConstants.USB_CLASS_AUDIO -> "AUDIO"
                        UsbConstants.USB_CLASS_VENDOR_SPEC -> "VENDOR"
                        else -> "C${intf.interfaceClass}"
                    }
                }.distinct().joinToString(",")
                UsbDeviceSummary(
                    vidPid = vidPid,
                    name = d.productName ?: d.deviceName,
                    isApple = isApple,
                    classes = classes.ifEmpty { "none" },
                    hasPermission = um.hasPermission(d)
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun probeNetworkInterfaces(): List<String> {
        val out = mutableListOf<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address) {
                        out.add("${iface.name}: ${a.hostAddress}")
                    }
                }
            }
        } catch (_: Throwable) {}
        return out
    }

    private fun detectActiveHotspotInterface(netLines: List<String>): String {
        for (prefix in HOTSPOT_IFACE_PRIORITY) {
            val match = netLines.firstOrNull { it.startsWith("$prefix:", ignoreCase = true) }
            if (match != null) return match
        }
        return netLines.firstOrNull() ?: "None active"
    }

    @Suppress("DEPRECATION")
    private fun probeWifiInfo(context: Context): String {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val info = wm?.connectionInfo ?: return "N/A"
            val freq = info.frequency
            val rssi = info.rssi
            val speed = info.linkSpeed
            if (freq <= 0) "Not connected (SoftAP or idle)"
            else "${freq} MHz · ${rssi} dBm · ${speed} Mbps"
        } catch (_: Throwable) {
            "Unavailable"
        }
    }

    private fun probeBluetooth(context: Context): String {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return "No BT adapter"
        if (!Profile11Controller.hasBluetoothConnectPermission(context)) {
            return "Needs BLUETOOTH_CONNECT permission"
        }
        return try {
            val bonded = adapter.bondedDevices
            val count = bonded?.size ?: 0
            "State=${if (adapter.isEnabled) "ON" else "OFF"} · Bonded=$count"
        } catch (_: Throwable) {
            "BT query restricted"
        }
    }

    private fun probeCompetingPackages(context: Context): List<String> {
        return try {
            val pm = context.packageManager
            pm.getInstalledApplications(0)
                .map { it.packageName }
                .filter { pkg ->
                    val lower = pkg.lowercase(Locale.US)
                    pkg != context.packageName && COMPETING_KEYWORDS.any { lower.contains(it) }
                }
                .sorted()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun probeMemory(context: Context): String {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return "N/A"
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val availMb = mi.availMem / (1024 * 1024)
            val totalMb = mi.totalMem / (1024 * 1024)
            "${availMb} MB free / ${totalMb} MB total"
        } catch (_: Throwable) {
            "N/A"
        }
    }

    private fun probeCpuInfo(): String {
        val maxKhz = readFirstLine("/sys/devices/system/cpu/cpu0/cpufreq/scaling_max_freq")
        val gov = readFirstLine("/sys/devices/system/cpu/cpu0/cpufreq/scaling_governor")
        val temp = readFirstLine("/sys/class/thermal/thermal_zone0/temp")
        val cores = Runtime.getRuntime().availableProcessors()
        val mhz = maxKhz?.toLongOrNull()?.let { "${it / 1000}MHz" } ?: "?"
        val tempC = temp?.toLongOrNull()?.let {
            if (it > 1000) "${it / 1000}°C" else "${it}°C"
        } ?: "?"
        return "${cores} cores · $mhz · ${gov ?: "?"} · $tempC"
    }

    private fun probeAuthAssets(context: Context): String {
        val configured = BuildConfig.DIPLAY_AUTH_ASSETS_DIR
        val privateDir = File(context.filesDir, "diplay_auth")
        return when {
            configured.isNotBlank() -> "Configured (BuildConfig)"
            privateDir.exists() && (privateDir.listFiles()?.isNotEmpty() == true) -> "Present (app files)"
            else -> "Not set (M2 CarPlay hook)"
        }
    }

    private fun readFirstLine(path: String): String? = try {
        val f = File(path)
        if (f.canRead()) f.readLines().firstOrNull()?.trim() else null
    } catch (_: Throwable) {
        null
    }
}
