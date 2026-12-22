package com.example

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast

/**
 * Full-screen zero-copy SurfaceView hardware bench.
 * Milestone 1 runs REAL H.264 Baseline/Main MediaCodec -> SurfaceView loopback,
 * zero-allocation lock-free touch ring scaling, and reverse-camera rebind timing (<500 ms).
 * Milestone 2 plugs in shihabal3amri/DiPlay; Milestone 3 plugs in shihabal3amri/DiAuto.
 */
class ProjectionActivity : Activity(), SurfaceHolder.Callback {

    companion object {
        const val EXTRA_PROTOCOL = "extra_protocol"
    }

    private lateinit var surfaceView: SurfaceView
    private lateinit var hudTop: View
    private lateinit var hudBottom: View
    private lateinit var tvProtocol: TextView
    private lateinit var tvStats: TextView
    private lateinit var tvTouchCoords: TextView

    private val videoProbe = H264ZeroCopyProbe()
    private val touchRing = LockFreeTouchRing(64)
    private val handler = Handler(Looper.getMainLooper())
    private var overlayVisible = true
    private var protocolLabel = "CARPLAY"
    private var lastTouchEventCount = 0

    private val telemetryRunnable = object : Runnable {
        override fun run() {
            val s = videoProbe.getStats()
            val rebindStr = if (s.lastRebindMs > 0) " · Rebind ${s.lastRebindMs}ms" else ""
            val throttleStr = if (s.thermalThrottleCount > 0) " · THR:${s.thermalThrottleCount}" else ""
            tvStats.text = "${s.decoderName} (${if (s.isHardware) "HW" else "SW"}) · " +
                String.format("%.1f", s.lastDecodeMs) + "ms (avg " +
                String.format("%.1f", s.avgDecodeMs) + ") · Drops:${s.droppedFrames}$rebindStr$throttleStr"

            val evDelta = touchRing.totalEvents - lastTouchEventCount
            lastTouchEventCount = touchRing.totalEvents
            touchRing.drain { _, _, _, _, _ -> /* drained zero-alloc; wired to HID/AAP in M2/M3 */ }

            val x = touchRing.lastScaledX
            val y = touchRing.lastScaledY
            val coord = if (x >= 0) "($x, $y)" else "(--, --)"
            tvTouchCoords.text = "Touch ${CockpitPrefs.videoWidth()}×${CockpitPrefs.videoHeight()}: $coord · ${evDelta} ev/s"

            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CockpitPrefs.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_projection)

        protocolLabel = intent.getStringExtra(EXTRA_PROTOCOL) ?: "CARPLAY"

        surfaceView = findViewById(R.id.projection_surface)
        hudTop = findViewById(R.id.hud_top)
        hudBottom = findViewById(R.id.hud_bottom)
        tvProtocol = findViewById(R.id.tv_proj_protocol)
        tvStats = findViewById(R.id.tv_proj_stats)
        tvTouchCoords = findViewById(R.id.tv_touch_coords)

        val engineNote = if (protocolLabel == "ANDROID_AUTO") {
            "ANDROID AUTO BENCH (DiAuto M3 Pending) · H.264 ZERO-COPY"
        } else {
            "CARPLAY BENCH (DiPlay M2 Pending) · H.264 ZERO-COPY"
        }
        tvProtocol.text = engineNote
        tvProtocol.setTextColor(
            getColor(if (protocolLabel == "ANDROID_AUTO") R.color.accent_aa else R.color.accent_carplay)
        )

        surfaceView.holder.addCallback(this)

        // Zero-allocation fast-path touch listener pushing scaled coords into lock-free ring
        surfaceView.setOnTouchListener { v, ev ->
            val targetW = CockpitPrefs.videoWidth()
            val targetH = CockpitPrefs.videoHeight()
            val ptrId = ev.getPointerId(ev.actionIndex)
            touchRing.enqueue(
                action = ev.actionMasked,
                pointerId = ptrId,
                rawX = ev.x,
                rawY = ev.y,
                surfaceW = v.width,
                surfaceH = v.height,
                targetW = targetW,
                targetH = targetH,
                timestampNs = ev.eventTime * 1_000_000L
            )
            if (ev.actionMasked == MotionEvent.ACTION_UP) {
                v.performClick()
            }
            true
        }

        findViewById<Button>(R.id.btn_proj_home).setOnClickListener {
            finish()
        }

        findViewById<Button>(R.id.btn_proj_diag).setOnClickListener {
            startActivity(Intent(this, DiagnosticsActivity::class.java))
        }

        findViewById<Button>(R.id.btn_proj_switch).setOnClickListener {
            protocolLabel = if (protocolLabel == "CARPLAY") "ANDROID_AUTO" else "CARPLAY"
            tvProtocol.text = if (protocolLabel == "ANDROID_AUTO") {
                "ANDROID AUTO BENCH (DiAuto M3 Pending) · H.264 ZERO-COPY"
            } else {
                "CARPLAY BENCH (DiPlay M2 Pending) · H.264 ZERO-COPY"
            }
            tvProtocol.setTextColor(
                getColor(if (protocolLabel == "ANDROID_AUTO") R.color.accent_aa else R.color.accent_carplay)
            )
            Toast.makeText(this, "Switch Phone target -> $protocolLabel", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btn_proj_rebind).setOnClickListener {
            val holder = surfaceView.holder
            if (holder.surface != null && holder.surface.isValid) {
                videoProbe.detachSurfaceOnly()
                handler.postDelayed({
                    if (holder.surface != null && holder.surface.isValid) {
                        videoProbe.rebindSurface(
                            holder.surface,
                            CockpitPrefs.videoWidth(),
                            CockpitPrefs.videoHeight(),
                            CockpitPrefs.fpsCap
                        )
                    }
                }, 120L)
            }
        }

        findViewById<Button>(R.id.btn_overlay_toggle).setOnClickListener {
            overlayVisible = !overlayVisible
            val vis = if (overlayVisible) View.VISIBLE else View.GONE
            hudTop.visibility = vis
            hudBottom.visibility = vis
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemUi()
        handler.post(telemetryRunnable)
    }

    override fun onPause() {
        handler.removeCallbacks(telemetryRunnable)
        // Reverse-camera survival contract: detach surface cleanly without killing daemon
        videoProbe.detachSurfaceOnly()
        super.onPause()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val surface = holder.surface ?: return
        videoProbe.startOnSurface(
            surface = surface,
            width = CockpitPrefs.videoWidth(),
            height = CockpitPrefs.videoHeight(),
            fps = CockpitPrefs.fpsCap
        )
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // Hardware Composer scales SurfaceView natively — no EGL resize needed.
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        videoProbe.detachSurfaceOnly()
    }

    override fun onDestroy() {
        videoProbe.stop()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
            )
    }
}
