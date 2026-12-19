package com.floaty.app

import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.*
import android.widget.FrameLayout
import android.widget.TextView
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Route 1: the app runs in a real Android freeform window. Floaty draws a title bar above it
 * and a resize handle on its corner, and applies every move/resize through the Shizuku service.
 * Note: Android re-lays out the app whenever its window size changes. That part is not ours.
 */
class FreeformService : Service() {

    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private var count = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val pkg = intent?.getStringExtra("pkg") ?: return START_NOT_STICKY
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val svc = Shell.service ?: run { AppLog.d("ERROR: Shizuku service not connected"); return START_NOT_STICKY }
        val component = packageManager.getLaunchIntentForPackage(pkg)?.component?.flattenToShortString()
            ?: run { AppLog.d("ERROR: no launch activity for $pkg"); return START_NOT_STICKY }
        val label = packageManager.getApplicationInfo(pkg, 0).loadLabel(packageManager).toString()

        val dm = resources.displayMetrics
        val dp = dm.density
        val offset = (count++ % 5) * (28 * dp).toInt()
        val l = (24 * dp).toInt() + offset
        val t = (110 * dp).toInt() + offset
        val r = (l + dm.widthPixels * 0.78f).toInt().coerceAtMost(dm.widthPixels)
        val b = (t + dm.heightPixels * 0.55f).toInt()

        AppLog.d("Freeform: launching $pkg ($component) with bounds [$l,$t][$r,$b] on ${dm.widthPixels}x${dm.heightPixels}")
        Thread {
            val res = try { svc.launchFreeform(component, pkg, l, t, r, b) } catch (e: Throwable) { "launchFreeform failed: $e" }
            AppLog.d("Freeform result for $pkg:\n$res")
            val taskId = Regex("TASK:(-?\\d+)").find(res)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            main.post {
                if (taskId > 0) addControls(svc, taskId, pkg, label, Rect(l, t, r, b))
                else AppLog.d("Freeform: no task found for $pkg, no controls added")
            }
        }.start()
        return START_NOT_STICKY
    }

    private fun addControls(svc: IUserService, taskId: Int, pkg: String, label: String, start: Rect) {
        val dm = resources.displayMetrics
        val dp = dm.density
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val barH = (32 * dp).toInt()
        val hs = (44 * dp).toInt()
        val minW = (200 * dp).toInt()
        val minH = (200 * dp).toInt()
        val cur = Rect(start)

        // Title bar (drag to move) with a close button.
        val bar = FrameLayout(this).apply {
            val rad = 14 * dp
            background = GradientDrawable().apply {
                setColor(0xEE2C2C2E.toInt())
                cornerRadii = floatArrayOf(rad, rad, rad, rad, 0f, 0f, 0f, 0f)
            }
        }
        val title = TextView(this).apply {
            text = label; setTextColor(Color.WHITE); textSize = 13f; maxLines = 1
            gravity = Gravity.CENTER_VERTICAL; setPadding((14 * dp).toInt(), 0, (48 * dp).toInt(), 0)
        }
        val close = TextView(this).apply {
            text = "✕"; setTextColor(0xFFFF453A.toInt()); textSize = 16f; gravity = Gravity.CENTER
        }
        bar.addView(title, FrameLayout.LayoutParams(-1, -1))
        bar.addView(close, FrameLayout.LayoutParams(barH + (8 * dp).toInt(), -1, Gravity.END))

        // Corner handle (drag to resize).
        val handle = FrameLayout(this)
        val dot = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xCCFFFFFF.toInt()) }
        }
        val dotSize = (18 * dp).toInt()
        handle.addView(dot, FrameLayout.LayoutParams(dotSize, dotSize, Gravity.CENTER))

        fun lp(w: Int, h: Int) = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        val barLp = lp(cur.width(), barH)
        val handleLp = lp(hs, hs)

        fun place() {
            barLp.x = cur.left; barLp.y = cur.top - barH; barLp.width = cur.width()
            handleLp.x = cur.right - hs; handleLp.y = cur.bottom - hs
            try { wm.updateViewLayout(bar, barLp); wm.updateViewLayout(handle, handleLp) } catch (_: Throwable) {}
        }

        // Latest-wins background worker so dragging never queues up shell calls.
        val pending = AtomicReference<Rect?>(null)
        val running = AtomicBoolean(false)
        var logged = 0
        fun push(r: Rect) {
            pending.set(Rect(r))
            if (running.compareAndSet(false, true)) {
                Thread {
                    try {
                        while (true) {
                            val n = pending.getAndSet(null) ?: break
                            val out = try { svc.resizeTask(taskId, n.left, n.top, n.right, n.bottom) } catch (e: Throwable) { "failed: $e" }
                            if (logged < 3 || out.contains("rror") || out.contains("xception") || out.contains("failed")) {
                                logged++
                                AppLog.d("resizeTask #$taskId [${n.left},${n.top}][${n.right},${n.bottom}] -> $out")
                            }
                        }
                    } finally {
                        running.set(false)
                    }
                }.start()
            }
        }

        // Move.
        var dx0 = 0f; var dy0 = 0f; val s0 = Rect()
        bar.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dx0 = ev.rawX; dy0 = ev.rawY; s0.set(cur) }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    val w = s0.width(); val h = s0.height()
                    val nl = (s0.left + (ev.rawX - dx0).toInt()).coerceIn(0, (screenW - w).coerceAtLeast(0))
                    val nt = (s0.top + (ev.rawY - dy0).toInt()).coerceIn(barH, (screenH - h).coerceAtLeast(barH))
                    cur.set(nl, nt, nl + w, nt + h)
                    place(); push(cur)
                }
            }
            true
        }

        // Resize.
        var rx0 = 0f; var ry0 = 0f
        handle.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { rx0 = ev.rawX; ry0 = ev.rawY; s0.set(cur) }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    val nr = (s0.right + (ev.rawX - rx0).toInt()).coerceIn(s0.left + minW, screenW)
                    val nb = (s0.bottom + (ev.rawY - ry0).toInt()).coerceIn(s0.top + minH, screenH)
                    cur.set(s0.left, s0.top, nr, nb)
                    place(); push(cur)
                }
            }
            true
        }

        close.setOnClickListener {
            AppLog.d("Freeform: closing $pkg (task #$taskId)")
            Thread { try { svc.forceStop(pkg) } catch (_: Throwable) {} }.start()
            try { wm.removeView(bar); wm.removeView(handle) } catch (_: Throwable) {}
        }

        barLp.x = cur.left; barLp.y = cur.top - barH
        handleLp.x = cur.right - hs; handleLp.y = cur.bottom - hs
        wm.addView(bar, barLp)
        wm.addView(handle, handleLp)
        AppLog.d("Freeform: controls added for task #$taskId")
    }
}
