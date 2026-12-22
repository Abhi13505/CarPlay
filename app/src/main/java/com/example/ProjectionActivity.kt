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
import com.andrerinas.openheadunit.connection.carplaynative.airplay.AirPlayTouchReport
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure full-screen zero-copy hardware SurfaceView projection screen.
 * ZERO debug text, ZERO FPS/drop overlays, ZERO test buttons.
 * Shows only a tiny semi-transparent auto-hiding floating pill with Home & Switch Phone icons.
 */
class ProjectionActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var surfaceView: SurfaceView
    private lateinit var floatingPill: View

    private val touchRing = LockFreeTouchRing(64)
    private val touchRunning = AtomicBoolean(false)
    private var touchThread: Thread? = null
    private val activeContacts = LinkedHashMap<Int, AirPlayTouchReport.Contact>()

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
            val targetW = CockpitPrefs.videoWidth()
            val targetH = CockpitPrefs.videoHeight()
            val action = ev.actionMasked
            val tsNs = ev.eventTime * 1_000_000L
            when (action) {
                MotionEvent.ACTION_MOVE -> {
                    for (i in 0 until ev.pointerCount) {
                        touchRing.enqueue(
                            action = MotionEvent.ACTION_MOVE,
                            pointerId = ev.getPointerId(i),
                            rawX = ev.getX(i),
                            rawY = ev.getY(i),
                            surfaceW = v.width,
                            surfaceH = v.height,
                            targetW = targetW,
                            targetH = targetH,
                            timestampNs = tsNs
                        )
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    touchRing.enqueue(
                        action = MotionEvent.ACTION_CANCEL,
                        pointerId = -1,
                        rawX = 0f,
                        rawY = 0f,
                        surfaceW = v.width,
                        surfaceH = v.height,
                        targetW = targetW,
                        targetH = targetH,
                        timestampNs = tsNs
                    )
                }
                else -> {
                    val idx = ev.actionIndex
                    touchRing.enqueue(
                        action = action,
                        pointerId = ev.getPointerId(idx),
                        rawX = ev.getX(idx),
                        rawY = ev.getY(idx),
                        surfaceW = v.width,
                        surfaceH = v.height,
                        targetW = targetW,
                        targetH = targetH,
                        timestampNs = tsNs
                    )
                }
            }
            if (action == MotionEvent.ACTION_DOWN) {
                revealPillTemporarily()
            }
            if (action == MotionEvent.ACTION_UP) {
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
        startTouchSender()
    }

    override fun onPause() {
        stopTouchSender()
        handler.removeCallbacks(hidePillRunnable)
        // Reverse-camera survival: detach Surface only — keep background session & audio alive
        ProjectionDaemonService.sharedDecoder?.detachSurface()
        super.onPause()
    }

    private fun startTouchSender() {
        if (!touchRunning.compareAndSet(false, true)) return
        touchThread = Thread({
            while (touchRunning.get()) {
                val drained = touchRing.drain { action, pointerId, x, y, _ ->
                    val slot = if (pointerId in 0..1) pointerId else -1
                    when (action) {
                        MotionEvent.ACTION_DOWN,
                        MotionEvent.ACTION_POINTER_DOWN,
                        MotionEvent.ACTION_MOVE -> {
                            if (slot >= 0) {
                                activeContacts[slot] = AirPlayTouchReport.Contact(slot, x.toDouble(), y.toDouble(), down = true)
                            }
                        }
                        MotionEvent.ACTION_UP,
                        MotionEvent.ACTION_POINTER_UP -> {
                            if (slot >= 0) {
                                activeContacts[slot] = AirPlayTouchReport.Contact(slot, x.toDouble(), y.toDouble(), down = false)
                                ProjectionDaemonService.sendTouch(activeContacts.values.toList())
                                activeContacts.remove(slot)
                            }
                            return@drain
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            if (activeContacts.isNotEmpty()) {
                                val lifted = activeContacts.values.map {
                                    AirPlayTouchReport.Contact(it.id, it.x, it.y, down = false)
                                }
                                ProjectionDaemonService.sendTouch(lifted)
                                activeContacts.clear()
                            }
                            return@drain
                        }
                    }
                    if (activeContacts.isNotEmpty()) {
                        ProjectionDaemonService.sendTouch(activeContacts.values.toList())
                    }
                }
                if (drained == 0) {
                    try { Thread.sleep(6L) } catch (_: InterruptedException) { break }
                }
            }
        }, "carplay-touch-hid").apply { isDaemon = true; start() }
    }

    private fun stopTouchSender() {
        if (!touchRunning.compareAndSet(true, false)) return
        touchThread?.interrupt()
        touchThread = null
        activeContacts.clear()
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
