package com.example

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import java.io.File

/**
 * Live Topway TS7 Self-Probe Diagnostics and 3-channel audio verification bench.
 * Displays single-screen Self-Probe summary and saves CarPlay_TS7_SelfProbe.txt directly
 * into public Downloads (MediaStore on API 29+ / DIRECTORY_DOWNLOADS on API 26-28).
 */
class DiagnosticsActivity : Activity() {

    companion object {
        private const val REQ_WRITE_DOWNLOADS = 402
        private const val REPORT_FILENAME = "CarPlay_TS7_SelfProbe.txt"
    }

    private lateinit var tvSelfProbe: TextView
    private lateinit var tvLeft: TextView
    private lateinit var tvRight: TextView
    private lateinit var tvAudioLive: TextView
    private lateinit var tvHandshakeLog: TextView
    private lateinit var audioBench: ThreeChannelAudioBench

    private var lastFullReport = ""
    private var codecCheckNote = ""
    private val handler = Handler(Looper.getMainLooper())

    private val audioPoll = object : Runnable {
        override fun run() {
            val s = audioBench.getStats()
            val channels = buildString {
                if (s.ch1On) append("CH1 ")
                if (s.ch2On) append("CH2 ")
                if (s.ch3On) append("CH3 ")
            }.trim().ifEmpty { "NONE" }
            val extra = if (codecCheckNote.isNotBlank()) "\n$codecCheckNote" else ""
            tvAudioLive.text =
                "Audio Bench [$channels] · ${s.backend} · ${s.sampleRate} Hz · buf=${s.fillMs}ms " +
                "(Ch1=${s.ch1TargetMs}/Ch23=${s.ch23TargetMs}ms) · underruns=${s.underruns} · " +
                "drift=${s.driftPpm} ppm · duck=${String.format("%.2f", s.duckFactor)} · " +
                "focus=${if (s.focusHeld) "HELD" else "NONE"}\n${s.note}$extra"
            tvHandshakeLog.text = "CarPlay Handshake Log (last 100 events)\n" + CarPlayHandshakeLog.dump()
            handler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CockpitPrefs.init(this)
        setContentView(R.layout.activity_diagnostics)

        audioBench = ThreeChannelAudioBench(this)
        tvSelfProbe = findViewById(R.id.tv_self_probe_summary)
        tvLeft = findViewById(R.id.tv_diag_col_left)
        tvRight = findViewById(R.id.tv_diag_col_right)
        tvAudioLive = findViewById(R.id.tv_audio_live)
        tvHandshakeLog = findViewById(R.id.tv_handshake_log)

        findViewById<ImageButton>(R.id.btn_diag_back).setOnClickListener { finish() }
        findViewById<Button>(R.id.btn_diag_refresh).setOnClickListener { refreshProbeAsync() }

        findViewById<Button>(R.id.btn_run_codec_test).setOnClickListener {
            codecCheckNote = "Probing H.264 Baseline/Main…"
            Thread {
                val res = H264ZeroCopyProbe().runQuickBaselineCheck()
                handler.post {
                    codecCheckNote = res
                    Toast.makeText(this, res, Toast.LENGTH_LONG).show()
                }
            }.start()
        }

        findViewById<Button>(R.id.btn_diag_export).setOnClickListener {
            lastFullReport = HardwareProbe.capture(this).fullReport
            saveReportToDownloadsWithPermCheck()
        }

        findViewById<Button>(R.id.btn_tone_ch1).setOnClickListener { audioBench.toggleChannel(1) }
        findViewById<Button>(R.id.btn_tone_ch2).setOnClickListener { audioBench.toggleChannel(2) }
        findViewById<Button>(R.id.btn_tone_ch3).setOnClickListener { audioBench.toggleChannel(3) }
        findViewById<Button>(R.id.btn_tone_stop).setOnClickListener { audioBench.stopAll() }
    }

    override fun onResume() {
        super.onResume()
        refreshProbeAsync()
        handler.post(audioPoll)
    }

    override fun onPause() {
        handler.removeCallbacks(telemetryCleaner())
        audioBench.stopAll()
        super.onPause()
    }

    private fun telemetryCleaner(): Runnable = audioPoll

    private fun refreshProbeAsync() {
        Thread {
            val snap = HardwareProbe.capture(this)
            handler.post {
                if (!isFinishing && !isDestroyed) {
                    tvSelfProbe.text = snap.selfProbeSummary
                    tvLeft.text = snap.leftColumn
                    tvRight.text = snap.rightColumn
                    tvHandshakeLog.text = "CarPlay Handshake Log (last 100 events)\n" + CarPlayHandshakeLog.dump()
                    lastFullReport = snap.fullReport
                }
            }
        }.start()
    }

    private fun saveReportToDownloadsWithPermCheck() {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_WRITE_DOWNLOADS)
            return
        }
        saveReportToDownloads()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_WRITE_DOWNLOADS) {
            saveReportToDownloads()
        }
    }

    private fun saveReportToDownloads() {
        val text = lastFullReport.ifBlank { HardwareProbe.capture(this).fullReport }
        var savedWhere = ""

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, REPORT_FILENAME)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                    savedWhere = "Downloads/$REPORT_FILENAME"
                }
            } catch (_: Throwable) {}
        } else {
            try {
                @Suppress("DEPRECATION")
                val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!dlDir.exists()) dlDir.mkdirs()
                val file = File(dlDir, REPORT_FILENAME)
                file.writeText(text, Charsets.UTF_8)
                savedWhere = file.absolutePath
            } catch (_: Throwable) {}
        }

        if (savedWhere.isBlank()) {
            try {
                val fallback = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir, REPORT_FILENAME)
                fallback.writeText(text, Charsets.UTF_8)
                savedWhere = fallback.absolutePath
            } catch (_: Throwable) {
                savedWhere = "Save failed"
            }
        }

        Toast.makeText(this, "Saved: $savedWhere", Toast.LENGTH_LONG).show()

        // Also offer quick Share sheet so user can AirDrop/email/copy if preferred
        try {
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "CarPlay TS7 Self-Probe Report")
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(share, "Share Self-Probe Report"))
        } catch (_: Throwable) {}
    }
}
