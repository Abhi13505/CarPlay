package com.example

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared zero-copy hardware MediaCodec (video/avc) decoder rendering straight to SurfaceView.
 * - Dynamically selects first non-Google hardware OMX decoder, falling back to OMX.google.h264.decoder.
 * - H.264 Baseline/Main only (HEVC OFF, no B-frames, 30 FPS default).
 * - KEY_PRIORITY = 0 and properly sized KEY_MAX_INPUT_SIZE.
 * - Allocation-free hot path (reuses MediaCodec.BufferInfo).
 * - Drops stale frames on backpressure / continuous >33 ms decode latency to protect audio.
 * - Supports instant rebindSurface() for Reverse Camera survival (<0.5s resume).
 */
class HardwareVideoDecoder(
    private val onRequestKeyframe: (() -> Unit)? = null
) {

    private var codec: MediaCodec? = null
    private val bufferInfo = MediaCodec.BufferInfo()
    private val running = AtomicBoolean(false)

    @Volatile private var activeWidth = 800
    @Volatile private var activeHeight = 480
    @Volatile private var activeFps = 30
    @Volatile private var slowStreak = 0
    @Volatile var selectedCodecName: String = ""
        private set
    @Volatile var droppedFrames: Long = 0
        private set

    fun selectDecoderName(): String? {
        val infos = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        } catch (_: Throwable) {
            return null
        }
        val preferSw = CockpitPrefs.decoderMode == CockpitPrefs.DECODER_SW_GOOGLE
        var hw: String? = null
        var googleSw: String? = null
        var anySw: String? = null

        for (info in infos) {
            if (info.isEncoder) continue
            if (info.supportedTypes.none { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) }) continue
            val lower = info.name.lowercase(Locale.US)
            when {
                lower == "omx.google.h264.decoder" -> googleSw = info.name
                lower.startsWith("omx.google.") || lower.startsWith("c2.android.") || lower.contains(".sw.") -> {
                    if (anySw == null) anySw = info.name
                }
                else -> if (hw == null) hw = info.name
            }
        }
        return when {
            preferSw -> googleSw ?: anySw ?: hw
            hw != null -> hw
            else -> googleSw ?: anySw
        }
    }

    @Synchronized
    fun configureAndStart(surface: Surface, width: Int, height: Int, fps: Int): Boolean {
        release()
        val name = selectDecoderName() ?: return false
        selectedCodecName = name
        activeWidth = width
        activeHeight = height
        activeFps = fps
        slowStreak = 0

        val maxInputBytes = ((width * height * 3) / 4).coerceAtLeast(262_144)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputBytes)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
        }

        return try {
            codec = MediaCodec.createByCodecName(name).apply {
                configure(format, surface, null, 0)
                start()
            }
            running.set(true)
            true
        } catch (_: Throwable) {
            release()
            false
        }
    }

    /**
     * Reverse-camera resume path: rebinds MediaCodec cleanly to the new Surface and
     * immediately requests an IDR keyframe from the active phone protocol engine.
     */
    fun rebindSurface(newSurface: Surface): Boolean {
        val ok = configureAndStart(newSurface, activeWidth, activeHeight, activeFps)
        if (ok) {
            onRequestKeyframe?.invoke()
        }
        return ok
    }

    fun detachSurface() {
        release()
    }

    /**
     * Feeds a raw H.264 NAL/access unit zero-allocation into the hardware decoder.
     * Drops stale frames if the decoder queue is busy or thermal decode latency exceeds 33 ms.
     */
    fun submitAccessUnit(data: ByteArray, offset: Int, length: Int, ptsUs: Long, isKeyFrame: Boolean) {
        val c = codec ?: return
        if (!running.get() || length <= 0) return

        // Audio-first thermal drop: skip non-IDR frames when decode continuously exceeds 33 ms
        if (slowStreak >= 3 && !isKeyFrame) {
            droppedFrames++
            return
        }

        try {
            val inIdx = c.dequeueInputBuffer(2_000)
            if (inIdx < 0) {
                droppedFrames++
                if (!isKeyFrame) return
                onRequestKeyframe?.invoke()
                return
            }
            val inBuf = c.getInputBuffer(inIdx) ?: return
            inBuf.clear()
            val copyLen = length.coerceAtMost(inBuf.capacity())
            inBuf.put(data, offset, copyLen)
            val flags = if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            val startNs = System.nanoTime()
            c.queueInputBuffer(inIdx, 0, copyLen, ptsUs, flags)

            var outIdx = c.dequeueOutputBuffer(bufferInfo, 2_000)
            while (outIdx >= 0) {
                val decodeMs = (System.nanoTime() - startNs) / 1_000_000f
                if (decodeMs > 33f) slowStreak++ else slowStreak = 0
                c.releaseOutputBuffer(outIdx, true)
                outIdx = c.dequeueOutputBuffer(bufferInfo, 0)
            }
        } catch (_: Throwable) {
            droppedFrames++
        }
    }

    fun requestSyncFrameIfSupported() {
        try {
            val params = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
            codec?.setParameters(params)
        } catch (_: Throwable) {}
    }

    @Synchronized
    fun release() {
        running.set(false)
        try { codec?.stop() } catch (_: Throwable) {}
        try { codec?.release() } catch (_: Throwable) {}
        codec = null
    }
}
