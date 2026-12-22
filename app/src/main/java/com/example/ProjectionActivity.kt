package com.example

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton

/**
 * Pure full-screen zero-copy hardware SurfaceView projection screen.
 * ZERO debug text, ZERO FPS/drop overlays, ZERO test buttons.
 * Shows only a tiny semi-transparent auto-hiding floating pill with Home & Switch Phone icons.
 */
class ProjectionActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var surfaceView: SurfaceView
    private lateinit var floatingPill: View

    private val touchRing = LockFreeTouchRing(64)
    private val handler = Handler(Looper.getMainLooper())
    private val hidePillRunnable = Runnable {
        floatingPill.visibility = View.GONE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CockpitPrefs.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_projection)

        surfaceView = findViewById(R.id.projection_surface)
        floatingPill = findViewById(R.id.floating_edge_pill)
        surfaceView.holder.addCallback(this)

        surfaceView.setOnTouchListener { v, ev ->
            val ptrId = ev.getPointerId(ev.actionIndex)
            touchRing.enqueue(
                action = ev.actionMasked,
                pointerId = ptrId,
                rawX = ev.x,
                rawY = ev.y,
                surfaceW = v.width,
                surfaceH = v.height,
                targetW = CockpitPrefs.videoWidth(),
                targetH = CockpitPrefs.videoHeight(),
                timestampNs = ev.eventTime * 1_000_000L
            )
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                revealPillTemporarily()
            }
            if (ev.actionMasked == MotionEvent.ACTION_UP) {
                v.performClick()
            }
            true
        }

        findViewById<ImageButton>(R.id.btn_proj_home).setOnClickListener {
            finish()
        }

        findViewById<ImageButton>(R.id.btn_proj_switch).setOnClickListener {
            ProjectionDaemonService.switchPhone(this)
            revealPillTemporarily()
        }

        revealPillTemporarily()
    }

    override fun onResume() {
        super.onResume()
        hideSystemUi()
    }

    override fun onPause() {
        handler.removeCallbacks(hidePillRunnable)
        // Reverse-camera survival: detach Surface only — keep background session & audio alive
        ProjectionDaemonService.sharedDecoder?.detachSurface()
        super.onPause()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val surface = holder.surface ?: return
        val w = CockpitPrefs.videoWidth()
        val h = CockpitPrefs.videoHeight()
        ProjectionDaemonService.sharedDecoder?.configureAndStart(
            surface = surface,
            width = w,
            height = h,
            fps = CockpitPrefs.fpsCap
        )
        ProjectionDaemonService.notifySurfaceReady(w, h)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // Hardware Composer scales SurfaceView natively — zero EGL shaders.
        if (width > 0 && height > 0) {
            ProjectionDaemonService.notifySurfaceReady(width, height)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        ProjectionDaemonService.sharedDecoder?.detachSurface()
    }

    private fun revealPillTemporarily() {
        floatingPill.visibility = View.VISIBLE
        handler.removeCallbacks(hidePillRunnable)
        handler.postDelayed(hidePillRunnable, 3500L)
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
