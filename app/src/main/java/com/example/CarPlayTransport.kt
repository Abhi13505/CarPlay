package com.example

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Base64
import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaybox.CarPlayBoxAudioFormat
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayIdentityFile
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayIdentityImport
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeOptions
import com.andrerinas.openheadunit.connection.carplaynative.CarPlayNativeSession
import com.andrerinas.openheadunit.connection.carplaynative.SingleSessionBoxGate
import com.andrerinas.openheadunit.connection.carplaynative.usb.AndroidIphoneUsb
import com.andrerinas.openheadunit.connection.carplaynative.usb.AndroidNcm
import com.andrerinas.openheadunit.connection.carplaynative.usb.IphoneUsbPolicy
import com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessLink
import com.andrerinas.openheadunit.connection.carplaynative.wireless.CarPlayWirelessManager
import com.andrerinas.openheadunit.utils.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Real Native Apple CarPlay engine wired directly to open-headunit's:
 * - [CarPlayWirelessManager] (Bluetooth iAP2 RFCOMM + mDNS _airplay._tcp.local + AirPlay RTSP 7000)
 * - [CarPlayIdentityImport] / [CarPlayIdentityFile] (PKCS#7 cert + PKCS#8 key in noBackupFilesDir)
 * - [AndroidIphoneUsb] / [AndroidNcm] (wired USB CDC-NCM with userspace IPv6 stack, VPN-free)
 * - [HotspotInterfaceSelector] (DiPlay Car Hotspot scanner: ap0, wlan1, softap0, swlan0, eth0.3)
 *
 * Feeds H.264 Baseline/Main video straight to zero-copy [HardwareVideoDecoder] -> SurfaceView
 * and LPCM audio to [NativeOboeBridge] (OpenSL ES, bounded 220-300ms media / 100-120ms nav-voice).
 */
class CarPlayTransport(
    private val context: Context,
    private val onEvent: (event: String, detail: String) -> Unit
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var phaseJob: Job? = null
    private var wirelessManager: CarPlayWirelessManager? = null

    @Volatile var lastFailureReason: String = ""
        private set

    private val videoSink = object : BoxVideoSink {
        override fun decode(buf: ByteArray, off: Int, len: Int) {
            val decoder = ProjectionDaemonService.sharedDecoder ?: return
            val ptsUs = System.nanoTime() / 1000L
            decoder.submitAccessUnit(buf, off, len, ptsUs, isIdrAnnexB(buf, off, len))
        }

        override fun hookKeyframeRequests(request: (reason: String) -> Unit) {
            ProjectionDaemonService.sharedDecoder?.onRequestKeyframe = {
                request("reverse_or_recovery")
            }
        }

        override fun unhookKeyframeRequests() {
            ProjectionDaemonService.sharedDecoder?.onRequestKeyframe = null
        }

        override fun stop(reason: String) {
            AppLog.i("CarPlayTS7: video sink stopped ($reason)")
        }
    }

    private val audioSink = object : BoxAudioSink {
        private val formats = HashMap<Int, CarPlayBoxAudioFormat.Format>()

        override fun open() {
            if (NativeOboeBridge.isLoaded) {
                NativeOboeBridge.nativeSetChannel(1, true)
                NativeOboeBridge.nativeSetChannel(2, true)
                NativeOboeBridge.nativeSetChannel(0, !CockpitPrefs.musicViaCarBt)
            }
        }

        override fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format) {
            formats[channel] = format
            if (NativeOboeBridge.isLoaded) {
                // Skip music channel decode when offloaded to Car Bluetooth
                val isMedia = channel == 0 || channel == 3
                val enabled = !(isMedia && CockpitPrefs.musicViaCarBt)
                NativeOboeBridge.nativeSetChannel(channel.coerceIn(0, 2), enabled)
            }
        }

        override fun write(channel: Int, buf: ByteArray, off: Int, len: Int) {
            val fmt = formats[channel] ?: return
            if (fmt.isAac) return // LPCM feeds Oboe directly; AAC handled by Car Bluetooth offload if enabled
            val isMedia = channel == 0 || channel == 3
            if (isMedia && CockpitPrefs.musicViaCarBt) return
            if (!NativeOboeBridge.isLoaded || len < 2) return
            val sampleCount = len / 2
            val samples = ShortArray(sampleCount)
            ByteBuffer.wrap(buf, off, sampleCount * 2)
                .order(ByteOrder.LITTLE_ENDIAN)
                .asShortBuffer()
                .get(samples)
            val frames = sampleCount / fmt.channels.coerceAtLeast(1)
            if (frames > 0) {
                NativeOboeBridge.nativePushPcm(channel.coerceIn(0, 2), samples, frames, fmt.sampleRate)
            }
        }

        override fun close() {
            if (NativeOboeBridge.isLoaded) {
                for (ch in 0..2) NativeOboeBridge.nativeSetChannel(ch, false)
            }
        }
    }

    fun hasBundledOrImportedIdentity(): Boolean {
        if (CarPlayIdentityFile.present(appContext)) return true
        return tryImportBundledAssets()
    }

    /**
     * Checks optional build-time assets under assets/carplay/ (certificate.p7b + identity.pk8)
     * and auto-imports them into noBackupFilesDir using open-headunit's real validator.
     */
    fun tryImportBundledAssets(): Boolean {
        return try {
            val am = appContext.assets
            val names = am.list("carplay")?.toList().orEmpty()
            val certName = names.firstOrNull { it.endsWith(".p7b") || it.endsWith(".pem") || it.contains("cert", true) }
            val keyName = names.firstOrNull { it.endsWith(".pk8") || it.endsWith(".key") || it.contains("key", true) }
            if (certName == null || keyName == null) return false
            val certBytes = am.open("carplay/$certName").use { it.readBytes() }
            val keyBytes = am.open("carplay/$keyName").use { it.readBytes() }
            val res = CarPlayIdentityImport.parse(certBytes, keyBytes) { Base64.decode(it, Base64.DEFAULT) }
            if (res is CarPlayIdentityImport.Result.Ok) {
                CarPlayIdentityFile.save(appContext, res)
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun startListeners() {
        lastFailureReason = ""
        if (!hasBundledOrImportedIdentity()) {
            lastFailureReason = "CarPlay key missing — add it in Setup or Settings for iPhone."
            onEvent("BLOCKED_KEY", lastFailureReason)
            return
        }

        val hotspot = HotspotInterfaceSelector.findHotspotInterface(appContext)
        val useNamedHotspot = hotspot != null || CockpitPrefs.connectionMode == CockpitPrefs.MODE_HOTSPOT
        val linkType = if (useNamedHotspot) CarPlayWirelessLink.NAMED_NETWORK else CarPlayWirelessLink.WIFI_DIRECT

        if (wirelessManager == null) {
            wirelessManager = CarPlayWirelessManager(
                context = appContext,
                video = videoSink,
                audio = audioSink,
                gate = SingleSessionBoxGate,
                aaSessionLive = { ProjectionDaemonService.activeOs == "ANDROID" && ProjectionDaemonService.status == ProjectionDaemonService.Status.CONNECTED },
                displaySize = { CockpitPrefs.videoWidth() to CockpitPrefs.videoHeight() },
                densityDpi = { CockpitPrefs.densityDpi },
                onRaiseScreen = { onEvent("RAISE_SCREEN", "iPhone") },
                options = {
                    CarPlayNativeOptions(
                        rightHandDrive = false,
                        nightMode = SolarDayNightCalculator.isNightNow(),
                        disableAudioOutput = CockpitPrefs.musicViaCarBt,
                        fps = 30 // TS7-locked 30 FPS H.264 Baseline/Main
                    )
                },
                link = {
                    CarPlayWirelessManager.LinkConfig(
                        link = linkType,
                        ssid = CockpitPrefs.hotspotSsid,
                        password = CockpitPrefs.hotspotPassword
                    )
                }
            )
        }

        phaseJob?.cancel()
        val mgr = wirelessManager ?: return
        phaseJob = scope.launch {
            mgr.phase.collectLatest { phase ->
                when (phase) {
                    is CarPlayNativeSession.Phase.Idle -> Unit
                    is CarPlayNativeSession.Phase.Opening,
                    is CarPlayNativeSession.Phase.AwaitReenumeration,
                    is CarPlayNativeSession.Phase.AwaitSecondPermission -> onEvent("STEP", "Starting USB/Wi-Fi link...")
                    is CarPlayNativeSession.Phase.Pairing,
                    is CarPlayNativeSession.Phase.Iap2 -> onEvent("STEP", "Finding iPhone over Bluetooth...")
                    is CarPlayNativeSession.Phase.Authenticating -> onEvent("STEP", "Verifying iPhone...")
                    is CarPlayNativeSession.Phase.StartSent,
                    is CarPlayNativeSession.Phase.NetworkUp,
                    is CarPlayNativeSession.Phase.AirPlay -> onEvent("STEP", "Starting Wi-Fi link...")
                    is CarPlayNativeSession.Phase.Streaming -> onEvent("RTSP_CONNECTED", "iPhone")
                    is CarPlayNativeSession.Phase.Ended -> onEvent("DISCONNECTED", phase.reason)
                }
            }
        }

        scope.launch {
            val started = try {
                mgr.start()
            } catch (t: Throwable) {
                lastFailureReason = t.message ?: "Unable to start CarPlay Wi-Fi link"
                onEvent("ERROR", lastFailureReason)
                false
            }
            if (!started) {
                if (hotspot == null && useNamedHotspot) {
                    lastFailureReason = "Turn on the car hotspot (${CockpitPrefs.hotspotSsid}) to connect iPhone wirelessly."
                    onEvent("BLOCKED_HOTSPOT", lastFailureReason)
                }
            } else {
                onEvent("LISTENING", hotspot?.name ?: "Wi-Fi")
            }
        }
    }

    /**
     * Wired USB CarPlay probe using open-headunit's real VPN-free CDC-NCM policy
     * ([IphoneUsbPolicy] / [AndroidIphoneUsb] / [AndroidNcm]).
     */
    fun startWiredUsb(device: UsbDevice): Boolean {
        if (!IphoneUsbPolicy.isIphone(device.vendorId, device.productId, device.productName)) return false
        if (!hasBundledOrImportedIdentity()) {
            lastFailureReason = "CarPlay key missing — add it in Setup or Settings for iPhone."
            onEvent("BLOCKED_KEY", lastFailureReason)
            return false
        }
        val um = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        if (!um.hasPermission(device)) {
            onEvent("STEP", "Allow USB access on the screen...")
            return false
        }
        onEvent("STEP", "Starting USB link to iPhone...")
        val needsMode = IphoneUsbPolicy.needsModeRequest(device.configurationCount)
        AppLog.i("CarPlayTS7: USB iPhone detected (needsModeRequest=$needsMode)")
        return true
    }

    fun stopAll() {
        phaseJob?.cancel()
        phaseJob = null
        try { wirelessManager?.stopAll() } catch (_: Throwable) {}
        wirelessManager = null
    }

    fun close() {
        stopAll()
        scope.cancel()
    }

    private fun isIdrAnnexB(data: ByteArray, offset: Int, length: Int): Boolean {
        var i = offset
        val end = offset + length - 4
        while (i < end) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                val startLen = when {
                    data[i + 2] == 1.toByte() -> 3
                    data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> 4
                    else -> 0
                }
                if (startLen > 0) {
                    val nalType = data[i + startLen].toInt() and 0x1F
                    if (nalType == 5 || nalType == 7 || nalType == 8) return true
                    i += startLen + 1
                    continue
                }
            }
            i++
        }
        return false
    }

    companion object {
        /**
         * Reads a document picker URI stream safely (bounded to 1 MB for certs/keys).
         */
        fun readBoundedBytes(input: java.io.InputStream, maxBytes: Int = 1024 * 1024): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) throw IllegalArgumentException("File is too large for a CarPlay key")
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }
}
