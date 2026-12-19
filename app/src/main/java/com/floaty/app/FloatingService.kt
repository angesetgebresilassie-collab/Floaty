package com.floaty.app

import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.view.*
import android.widget.FrameLayout
import android.widget.TextView

/**
 * One floating window = one virtual display. The app inside always renders at
 * VIRTUAL_W x VIRTUAL_H, so resizing the window only scales the picture.
 */
class FloatingService : Service() {

    companion object {
        const val VIRTUAL_W = 1080
        const val VIRTUAL_H = 2400
        const val VIRTUAL_DPI = 420
    }

    private lateinit var wm: WindowManager
    private var count = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val pkg = intent?.getStringExtra("pkg") ?: return START_NOT_STICKY
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        try {
            openWindow(pkg)
        } catch (e: Throwable) {
            AppLog.d("openWindow failed for $pkg: $e")
        }
        return START_NOT_STICKY
    }

    private fun logTrace(svc: IUserService) {
        try {
            val t = svc.trace()
            if (!t.isNullOrBlank()) AppLog.d("Service trace:\n$t")
        } catch (e: Throwable) {
            AppLog.d("trace failed: $e")
        }
    }

    private fun openWindow(pkg: String) {
        AppLog.d("Open requested: $pkg")
        val svc = Shell.service ?: run { AppLog.d("ERROR: Shizuku service not connected"); return }
        val component = packageManager.getLaunchIntentForPackage(pkg)?.component?.flattenToShortString()
            ?: run { AppLog.d("ERROR: no launch activity for $pkg"); return }
        val label = packageManager.getApplicationInfo(pkg, 0).loadLabel(packageManager).toString()
        AppLog.d("Component: $component")

        val dp = resources.displayMetrics.density
        val titleH = (40 * dp).toInt()
        val startW = (resources.displayMetrics.widthPixels * 0.62f).toInt()
        fun heightFor(w: Int) = (w.toFloat() * VIRTUAL_H / VIRTUAL_W).toInt() + titleH

        val root = FrameLayout(this).apply {
            background = GradientDrawable().apply { setColor(0xF01C1C1E.toInt()); cornerRadius = 26 * dp }
            clipToOutline = true
            outlineProvider = ViewOutlineProvider.BACKGROUND
            elevation = 18 * dp
        }

        val surface = SurfaceView(this)
        root.addView(surface, FrameLayout.LayoutParams(-1, -1).apply { topMargin = titleH })

        val bar = FrameLayout(this).apply { setBackgroundColor(0xFF2C2C2E.toInt()) }
        val title = TextView(this).apply {
            text = label; setTextColor(Color.WHITE); textSize = 13f
            maxLines = 1; setPadding((14 * dp).toInt(), 0, (48 * dp).toInt(), 0)
            gravity = Gravity.CENTER_VERTICAL
        }
        val close = TextView(this).apply {
            text = "✕"; setTextColor(0xFFFF453A.toInt()); textSize = 16f; gravity = Gravity.CENTER
        }
        bar.addView(title, FrameLayout.LayoutParams(-1, -1))
        bar.addView(close, FrameLayout.LayoutParams(titleH, -1, Gravity.END))
        root.addView(bar, FrameLayout.LayoutParams(-1, titleH))

        val handleSize = (30 * dp).toInt()
        val handle = View(this).apply {
            background = GradientDrawable().apply { setColor(0x66FFFFFF); cornerRadius = 8 * dp }
        }
        root.addView(handle, FrameLayout.LayoutParams(handleSize / 2, handleSize / 2, Gravity.END or Gravity.BOTTOM)
            .apply { setMargins(0, 0, (8 * dp).toInt(), (8 * dp).toInt()) })

        val lp = WindowManager.LayoutParams(
            startW, heightFor(startW),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (24 * dp).toInt() + count * (28 * dp).toInt()
            y = (80 * dp).toInt() + count * (28 * dp).toInt()
        }
        count++

        var displayId = -1

        // Fixed buffer size: the app sees 1080x2400; the compositor scales it to the window.
        surface.holder.setFixedSize(VIRTUAL_W, VIRTUAL_H)
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) { AppLog.d("Surface created") }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {
                if (displayId >= 0) return
                AppLog.d("Surface ready ${w}x$hh, creating virtual display ${VIRTUAL_W}x$VIRTUAL_H @${VIRTUAL_DPI}dpi")
                val id = try {
                    svc.createDisplay(h.surface, VIRTUAL_W, VIRTUAL_H, VIRTUAL_DPI)
                } catch (e: Throwable) {
                    AppLog.d("ERROR createDisplay: $e")
                    logTrace(svc)
                    return
                }
                displayId = id
                AppLog.d("Virtual display created: id=$id")
                logTrace(svc)
                // Worker thread: the service waits for the display to register before launching.
                Thread {
                    val out = try { svc.launch(id, component) } catch (e: Throwable) { "launch failed: $e" }
                    AppLog.d("am start result: $out")
                    try {
                        Thread.sleep(1500)
                        AppLog.d("Diagnostics after launch:\n" + svc.diagnose(id, pkg))
                    } catch (e: Throwable) {
                        AppLog.d("diagnose failed: $e")
                    }
                }.start()
            }
            override fun surfaceDestroyed(h: SurfaceHolder) { AppLog.d("Surface destroyed") }
        })

        // Touch: map window coordinates back to virtual display coordinates.
        surface.setOnTouchListener { v, ev ->
            if (displayId >= 0 && v.width > 0 && v.height > 0) {
                val copy = MotionEvent.obtain(ev)
                val m = Matrix().apply { setScale(VIRTUAL_W.toFloat() / v.width, VIRTUAL_H.toFloat() / v.height) }
                copy.transform(m)
                svc.injectTouch(displayId, copy)
            }
            true
        }

        // Drag by title bar.
        var dx = 0f; var dy = 0f; var sx = 0; var sy = 0
        bar.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dx = ev.rawX; dy = ev.rawY; sx = lp.x; sy = lp.y }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = sx + (ev.rawX - dx).toInt(); lp.y = sy + (ev.rawY - dy).toInt()
                    wm.updateViewLayout(root, lp)
                }
            }
            true
        }

        // Resize by corner handle, keeping the aspect ratio.
        var startRawX = 0f; var startWidth = 0
        handle.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { startRawX = ev.rawX; startWidth = lp.width }
                MotionEvent.ACTION_MOVE -> {
                    val w = (startWidth + (ev.rawX - startRawX).toInt())
                        .coerceIn((140 * dp).toInt(), resources.displayMetrics.widthPixels)
                    lp.width = w; lp.height = heightFor(w)
                    wm.updateViewLayout(root, lp)
                }
            }
            true
        }

        close.setOnClickListener {
            AppLog.d("Close window, display $displayId")
            if (displayId >= 0) svc.releaseDisplay(displayId)
            wm.removeView(root)
            count = (count - 1).coerceAtLeast(0)
        }

        wm.addView(root, lp)
        AppLog.d("Floating window added")
    }
}
