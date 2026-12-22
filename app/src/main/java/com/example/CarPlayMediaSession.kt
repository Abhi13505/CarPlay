package com.example

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import com.shilapi.xcertplay.CarBluetoothPlayerFocus

/**
 * Early MediaSession & Bluetooth player focus coordinator (ported from DiPlay).
 *
 * - Initializes the MediaSession early so steering wheel keys & phone audio route cleanly.
 * - NEVER requests AudioFocus while idle (car FM radio keeps playing undisturbed).
 * - When "Music via Car Bluetooth" is ON, delegates audio focus recovery to DiPlay's
 *   [CarBluetoothPlayerFocus] so the head unit's own BT player resumes smoothly.
 */
class CarPlayMediaSession(
    private val context: Context,
    private val onMediaKey: (action: String) -> Unit
) {
    private var mediaSession: MediaSession? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var holdsFocus = false
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val btFocus = CarBluetoothPlayerFocus.android(context)

    fun initEarly() {
        if (mediaSession != null) return
        try {
            mediaSession = MediaSession(context.applicationContext, "CarPlay").apply {
                setCallback(object : MediaSession.Callback() {
                    override fun onPlay() = onMediaKey("PLAY")
                    override fun onPause() = onMediaKey("PAUSE")
                    override fun onSkipToNext() = onMediaKey("NEXT")
                    override fun onSkipToPrevious() = onMediaKey("PREV")
                })
                // Stay inactive until a phone actually projects audio — never steal FM radio focus.
                setPlaybackState(
                    PlaybackState.Builder()
                        .setState(PlaybackState.STATE_NONE, 0L, 1f)
                        .setActions(
                            PlaybackState.ACTION_PLAY or
                                PlaybackState.ACTION_PAUSE or
                                PlaybackState.ACTION_PLAY_PAUSE or
                                PlaybackState.ACTION_SKIP_TO_NEXT or
                                PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        )
                        .build()
                )
                isActive = false
            }
        } catch (_: Throwable) {}
    }

    fun onSessionConnected() {
        initEarly()
        try { mediaSession?.isActive = true } catch (_: Throwable) {}
        if (CockpitPrefs.musicViaCarBt) {
            // Do NOT grab audio focus; let the head unit's Bluetooth player own music playback.
            btFocus.ask("session_connected") { report ->
                CockpitPrefs.hotLog("CarBtFocus", report)
            }
            return
        }
        requestProjectionAudioFocus()
    }

    fun onMusicStateChanged(playing: Boolean) {
        val state = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        try {
            mediaSession?.setPlaybackState(
                PlaybackState.Builder()
                    .setState(state, 0L, 1f)
                    .setActions(
                        PlaybackState.ACTION_PLAY or
                            PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_PLAY_PAUSE or
                            PlaybackState.ACTION_SKIP_TO_NEXT or
                            PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    )
                    .build()
            )
        } catch (_: Throwable) {}
        if (playing && CockpitPrefs.musicViaCarBt) {
            btFocus.ask("music_playing") { report ->
                CockpitPrefs.hotLog("CarBtFocus", report)
            }
        }
    }

    fun onSessionDisconnected() {
        try {
            mediaSession?.setPlaybackState(
                PlaybackState.Builder()
                    .setState(PlaybackState.STATE_NONE, 0L, 1f)
                    .build()
            )
            mediaSession?.isActive = false
        } catch (_: Throwable) {}
        abandonProjectionAudioFocus()
    }

    fun release() {
        onSessionDisconnected()
        try { mediaSession?.release() } catch (_: Throwable) {}
        mediaSession = null
    }

    private fun requestProjectionAudioFocus() {
        val am = audioManager ?: return
        if (holdsFocus) return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener { change ->
                    if (change == AudioManager.AUDIOFOCUS_LOSS) holdsFocus = false
                }
                .build()
            audioFocusRequest = req
            am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) ==
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        holdsFocus = granted
    }

    private fun abandonProjectionAudioFocus() {
        val am = audioManager ?: return
        if (!holdsFocus) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(null)
        }
        holdsFocus = false
    }
}
