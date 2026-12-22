package com.example

/**
 * Safe JNI wrapper for libcarplay_audio.so (C++ Oboe forced OpenSLES on API 27).
 * Loads cleanly on GitHub Actions / local NDK builds, and falls back gracefully
 * to Kotlin AudioTrack inside no-NDK preview containers.
 */
object NativeOboeBridge {

    val isLoaded: Boolean = try {
        System.loadLibrary("carplay_audio")
        true
    } catch (_: Throwable) {
        false
    }

    fun apiLabel(): String = if (isLoaded) {
        try { nativeGetApiName() } catch (_: Throwable) { "Oboe OpenSLES" }
    } else {
        "AudioTrack Fallback (No NDK lib)"
    }

    external fun nativeStart(sampleRate: Int, framesPerBurst: Int, mediaBufferMs: Int): Boolean
    external fun nativeStop()
    external fun nativeSetChannel(channel: Int, enabled: Boolean)
    external fun nativeGetUnderruns(): Int
    external fun nativeGetDriftPpm(): Int
    external fun nativeGetDuckFactor(): Float
    external fun nativeGetBufferFrames(): Int
    external fun nativeGetApiName(): String
}
