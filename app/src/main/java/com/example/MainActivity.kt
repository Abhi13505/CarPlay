package com.example

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast

/**
 * Pure XML/View dark cockpit home screen tuned for Topway TS7 (1024x600 landscape).
 * ZERO Jetpack Compose, ZERO heavy animations, minimal RAM footprint.
 */
class MainActivity : Activity() {

    private lateinit var tvWifi: TextView
    private lateinit var tvUsb: TextView
    private lateinit var tvBt: TextView
    private lateinit var tvModeValue: TextView
    private lateinit var tvDaemonStatus: TextView
    private lateinit var tvProfileSummary: TextView
    private lateinit var btnToggleDaemon: Button
    private lateinit var dotDaemon: View

    private val handler = Handler(Looper.getMainLooper())
    private val statusPoll = object : Runnable {
        override fun run() {
            refreshStatusStrip()
            handler.postDelayed(this, 2000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CockpitPrefs.init(this)
        setContentView(R.layout.activity_main)

        tvWifi = findViewById(R.id.tv_status_wifi)
        tvUsb = findViewById(R.id.tv_status_usb)
        tvBt = findViewById(R.id.tv_status_bt)
        tvModeValue = findViewById(R.id.tv_mode_value)
        tvDaemonStatus = findViewById(R.id.tv_daemon_status)
        tvProfileSummary = findViewById(R.id.tv_profile_summary)
        btnToggleDaemon = findViewById(R.id.btn_toggle_daemon)
        dotDaemon = findViewById(R.id.dot_daemon)

        findViewById<View>(R.id.btn_carplay).setOnClickListener {
            openBench("CARPLAY")
        }

        findViewById<View>(R.id.btn_android_auto).setOnClickListener {
            openBench("ANDROID_AUTO")
        }

        findViewById<View>(R.id.btn_mode).setOnClickListener {
            val next = (CockpitPrefs.connectionMode + 1) % 3
            CockpitPrefs.connectionMode = next
            CockpitPrefs.saveInt("connection_mode", next)
            tvModeValue.text = CockpitPrefs.modeLabel()
        }

        findViewById<View>(R.id.btn_diagnostics).setOnClickListener {
            startActivity(Intent(this, DiagnosticsActivity::class.java))
        }

        findViewById<View>(R.id.btn_settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        btnToggleDaemon.setOnClickListener {
            if (ProjectionDaemonService.isRunning) {
                ProjectionDaemonService.stop(this)
            } else {
                ProjectionDaemonService.start(this)
            }
            handler.postDelayed({ refreshDaemonBar() }, 250L)
        }
    }

    override fun onResume() {
        super.onResume()
        tvModeValue.text = CockpitPrefs.modeLabel()
        tvProfileSummary.text = "${CockpitPrefs.videoWidth()}×${CockpitPrefs.videoHeight()} · ${CockpitPrefs.densityDpi} DPI · ${CockpitPrefs.fpsCap} FPS"
        refreshStatusStrip()
        refreshDaemonBar()
        handler.postDelayed(statusPoll, 2000L)
    }

    override fun onPause() {
        handler.removeCallbacks(statusPoll)
        super.onPause()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                CockpitPrefs.swcPlayPause -> {
                    Toast.makeText(this, "SWC: Play/Pause (${event.keyCode})", Toast.LENGTH_SHORT).show()
                    return true
                }
                CockpitPrefs.swcNext -> {
                    Toast.makeText(this, "SWC: Next (${event.keyCode})", Toast.LENGTH_SHORT).show()
                    return true
                }
                CockpitPrefs.swcPrev -> {
                    Toast.makeText(this, "SWC: Prev (${event.keyCode})", Toast.LENGTH_SHORT).show()
                    return true
                }
                CockpitPrefs.swcVoice -> {
                    Toast.makeText(this, "SWC: Voice (${event.keyCode})", Toast.LENGTH_SHORT).show()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun openBench(protocol: String) {
        val intent = Intent(this, ProjectionActivity::class.java).apply {
            putExtra(ProjectionActivity.EXTRA_PROTOCOL, protocol)
        }
        startActivity(intent)
    }

    private fun refreshStatusStrip() {
        Thread {
            val snap = HardwareProbe.capture(this)
            handler.post {
                if (!isFinishing && !isDestroyed) {
                    tvWifi.text = snap.wifiPill
                    tvUsb.text = snap.usbPill
                    tvBt.text = snap.btPill
                    refreshDaemonBar()
                }
            }
        }.start()
    }

    private fun refreshDaemonBar() {
        val running = ProjectionDaemonService.isRunning
        if (running) {
            dotDaemon.setBackgroundColor(getColor(R.color.accent_aa))
            btnToggleDaemon.text = getString(R.string.btn_stop_daemon)
            btnToggleDaemon.setBackgroundResource(R.drawable.bg_btn_amber)
            tvDaemonStatus.text = "Daemon: ${ProjectionDaemonService.currentState} · ${ProjectionDaemonService.lastEventNote}"
        } else {
            dotDaemon.setBackgroundColor(getColor(R.color.accent_amber))
            btnToggleDaemon.text = getString(R.string.btn_start_daemon)
            btnToggleDaemon.setBackgroundResource(R.drawable.bg_btn_blue)
            tvDaemonStatus.text = "Daemon: Stopped · Audio Focus: None (Radio Unmuted)"
        }
    }
}
