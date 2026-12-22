package com.example

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sin

/**
 * Zero-GC 3-channel audio verification bench tuned for Unisoc UIS8141E / Topway TS7 (API 27).
 *
 * Uses C++ Oboe forcing oboe::AudioApi::OpenSLES whenever libcarplay_audio.so is compiled
 * (GitHub Actions / local NDK builds), and falls back seamlessly to zero-GC Kotlin AudioTrack
 * (NORMAL performance mode — never forcing LOW_LATENCY) inside no-NDK preview containers.
 */
class ThreeChannelAudioBench(private val context: Context) {

    data class LiveStats(
        val active: Boolean,
        val backend: String,
        val sampleRate: Int,
        val ch1On: Boolean,
        val ch2On: Boolean,
        val ch3On: Boolean,
        val ch1TargetMs: Int,
        val ch23TargetMs: Int,
        val fillMs: Int,
        val underruns: Int,
        val driftPpm: Int,
        val duckFactor: Float,
        val focusHeld: Boolean,
        val note: String
    )

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val running = AtomicBoolean(false)
    @Volatile private var usingNativeOboe = false
    @Volatile private var ch1Enabled = false
    @Volatile private var ch2Enabled = false
    @Volatile private var ch3Enabled = false

    @Volatile private var currentUnderruns = 0
    @Volatile private var currentDriftPpm = 0
    @Volatile private var currentFillMs = 0
    @Volatile private var currentDuck = 1.0f
    @Volatile private var focusHeld = false
    @Volatile private var sampleRate = 48000
    @Volatile private var lastNote = "Idle (no AudioFocus held)"

    private var workerThread: Thread? = null
    private var focusRequest: AudioFocusRequest? = null

    fun setChannel(channel: Int, enabled: Boolean) {
        when (channel) {
            1 -> ch1Enabled = enabled
            2 -> ch2Enabled = enabled
            3 -> ch3Enabled = enabled
        }
        val any = ch1Enabled || ch2Enabled || ch3Enabled
        if (any && running.compareAndSet(false, true)) {
            startEngine()
        } else if (any && usingNativeOboe) {
            try { NativeOboeBridge.nativeSetChannel(channel, enabled) } catch (_: Throwable) {}
        } else if (!any) {
            stopAll()
        }
    }

    fun toggleChannel(channel: Int) {
        val next = when (channel) {
            1 -> !ch1Enabled
            2 -> !ch2Enabled
            3 -> !ch3Enabled
            else -> false
        }
        setChannel(channel, next)
    }

    fun stopAll() {
        ch1Enabled = false
        ch2Enabled = false
        ch3Enabled = false
        running.set(false)
        if (usingNativeOboe) {
            try { NativeOboeBridge.nativeStop() } catch (_: Throwable) {}
            usingNativeOboe = false
        }
        workerThread = null
        releaseFocus()
        currentDuck = 1.0f
        currentFillMs = 0
        lastNote = "Stopped (AudioFocus released — radio unmuted)"
    }

    fun getStats(): LiveStats {
        if (running.get() && usingNativeOboe) {
            val bufFrames = try { NativeOboeBridge.nativeGetBufferFrames() } catch (_: Throwable) { 0 }
            val fill = if (sampleRate > 0) bufFrames * 1000 / sampleRate else 0
            val xruns = try { NativeOboeBridge.nativeGetUnderruns() } catch (_: Throwable) { 0 }
            val drift = try { NativeOboeBridge.nativeGetDriftPpm() } catch (_: Throwable) { 0 }
            val duck = try { NativeOboeBridge.nativeGetDuckFactor() } catch (_: Throwable) { 1.0f }
            return LiveStats(
                active = true,
                backend = NativeOboeBridge.apiLabel(),
                sampleRate = sampleRate,
                ch1On = ch1Enabled,
                ch2On = ch2Enabled,
                ch3On = ch3Enabled,
                ch1TargetMs = CockpitPrefs.mediaBufferMs,
                ch23TargetMs = CockpitPrefs.voiceNavBufferMs,
                fillMs = fill,
                underruns = xruns,
                driftPpm = drift,
                duckFactor = duck,
                focusHeld = focusHeld,
                note = lastNote
            )
        }
        return LiveStats(
            active = running.get(),
            backend = NativeOboeBridge.apiLabel(),
            sampleRate = sampleRate,
            ch1On = ch1Enabled,
            ch2On = ch2Enabled,
            ch3On = ch3Enabled,
            ch1TargetMs = CockpitPrefs.mediaBufferMs,
            ch23TargetMs = CockpitPrefs.voiceNavBufferMs,
            fillMs = currentFillMs,
            underruns = currentUnderruns,
            driftPpm = currentDriftPpm,
            duckFactor = currentDuck,
            focusHeld = focusHeld,
            note = lastNote
        )
    }

    private fun startEngine() {
        val hal = HardwareProbe.probeAudioHal(context)
        sampleRate = hal.nativeSampleRate.coerceIn(16000, 48000)
        requestFocus()

        if (NativeOboeBridge.isLoaded) {
            val ok = try {
                NativeOboeBridge.nativeStart(sampleRate, hal.framesPerBuffer, CockpitPrefs.mediaBufferMs)
            } catch (_: Throwable) {
                false
            }
            if (ok) {
                usingNativeOboe = true
                NativeOboeBridge.nativeSetChannel(1, ch1Enabled)
                NativeOboeBridge.nativeSetChannel(2, ch2Enabled)
                NativeOboeBridge.nativeSetChannel(3, ch3Enabled)
                lastNote = "Streaming via C++ Oboe (forced OpenSLES) @ $sampleRate Hz · burst=${hal.framesPerBuffer}"
                return
            }
        }

        usingNativeOboe = false
        val t = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runMixerLoop(sampleRate, hal.framesPerBuffer)
        }, "carplay-audio-bench")
        t.isDaemon = true
        workerThread = t
        t.start()
    }

    private fun runMixerLoop(rate: Int, framesPerBurst: Int) {
        val minBytes = AudioTrack.getMinBufferSize(
            rate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val mediaMs = CockpitPrefs.mediaBufferMs.coerceIn(220, 500)
        val targetBytes = ((rate * mediaMs) / 1000 * 4).coerceAtLeast(minBytes)

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(rate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()

        // Intentionally NORMAL performance mode (never force LOW_LATENCY on Cortex-A7 HALs).
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(targetBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (t: Throwable) {
            lastNote = "AudioTrack init failed: ${t.javaClass.simpleName}"
            running.set(false)
            releaseFocus()
            return
        }

        val chunkFrames = (framesPerBurst.coerceAtLeast(256) * 2).coerceAtMost(1024)
        val pcmBuffer = ShortArray(chunkFrames * 2)

        var phase1 = 0.0
        var phase2 = 0.0
        var phase3 = 0.0
        val inc1 = 2.0 * Math.PI * 261.63 / rate
        val inc2 = 2.0 * Math.PI * 659.25 / rate
        val inc3 = 2.0 * Math.PI * 440.00 / rate

        var duck = 1.0f
        var framesWritten = 0L
        val startNs = System.nanoTime()
        val windowNs = 8_000_000_000L
        var windowStartNs = startNs
        var windowStartFrames = 0L

        currentUnderruns = 0
        lastNote = "Streaming AudioTrack fallback ${rate} Hz · buf=${targetBytes / 4 * 1000 / rate}ms · NORMAL mode"

        try {
            track.play()
            while (running.get()) {
                val c1 = ch1Enabled
                val c2 = ch2Enabled
                val c3 = ch3Enabled
                val targetDuck = when {
                    c3 -> 0.08f
                    c2 -> 0.25f
                    else -> 1.0f
                }

                for (i in 0 until chunkFrames) {
                    duck += (targetDuck - duck) * 0.004f
                    var sample = 0.0
                    if (c1) {
                        sample += sin(phase1) * 0.22 * duck
                        phase1 += inc1
                        if (phase1 > 2.0 * Math.PI) phase1 -= 2.0 * Math.PI
                    }
                    if (c2) {
                        val env = if ((framesWritten + i) % (rate / 2) < (rate / 3)) 0.24 else 0.02
                        sample += sin(phase2) * env
                        phase2 += inc2
                        if (phase2 > 2.0 * Math.PI) phase2 -= 2.0 * Math.PI
                    }
                    if (c3) {
                        sample += sin(phase3) * 0.20
                        phase3 += inc3
                        if (phase3 > 2.0 * Math.PI) phase3 -= 2.0 * Math.PI
                    }
                    val s = (sample.coerceIn(-0.98, 0.98) * Short.MAX_VALUE).toInt().toShort()
                    val idx = i shl 1
                    pcmBuffer[idx] = s
                    pcmBuffer[idx + 1] = s
                }

                val written = track.write(pcmBuffer, 0, pcmBuffer.size)
                if (written > 0) framesWritten += written / 2

                currentDuck = duck
                currentFillMs = targetBytes * 1000 / (rate * 4)
                currentUnderruns = try { track.underrunCount } catch (_: Throwable) { 0 }

                val nowNs = System.nanoTime()
                val elapsedNs = nowNs - windowStartNs
                if (elapsedNs >= windowNs) {
                    val expectedFrames = elapsedNs * rate / 1_000_000_000.0
                    val actualFrames = (framesWritten - windowStartFrames).toDouble()
                    val rawPpm = ((actualFrames - expectedFrames) / expectedFrames * 1_000_000.0).toInt()
                    currentDriftPpm = if (abs(rawPpm) < 150) 0 else rawPpm
                    windowStartNs = nowNs
                    windowStartFrames = framesWritten
                }
            }
        } catch (t: Throwable) {
            lastNote = "Audio loop error: ${t.javaClass.simpleName}"
        } finally {
            try {
                track.pause()
                track.flush()
                track.stop()
            } catch (_: Throwable) {}
            try { track.release() } catch (_: Throwable) {}
            releaseFocus()
        }
    }

    private fun requestFocus() {
        if (focusHeld) return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { }
            .build()
        focusRequest = req
        val res = audioManager.requestAudioFocus(req)
        focusHeld = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
    }

    private fun releaseFocus() {
        val req = focusRequest ?: return
        try {
            audioManager.abandonAudioFocusRequest(req)
        } catch (_: Throwable) {}
        focusRequest = null
        focusHeld = false
    }
}
