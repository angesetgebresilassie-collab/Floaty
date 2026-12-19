package com.floaty.app

import android.content.Context
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import android.view.Surface
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** Runs inside the Shizuku shell process (uid 2000). */
class UserService : IUserService.Stub() {

    private val displays = HashMap<Int, VirtualDisplay>()
    private val traceBuf = StringBuilder()
    @Volatile private var binderResizeBroken = false

    @Synchronized
    private fun t(s: String) { traceBuf.appendLine(s) }

    /** Unwraps reflection/executor wrappers and keeps the first few stack lines. */
    private fun root(e: Throwable): String {
        var c: Throwable = e
        while (c.cause != null && (c is InvocationTargetException || c is ExecutionException)) c = c.cause!!
        val frames = c.stackTrace.take(4).joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
        return "$c [$frames]"
    }

    // ---------------------------------------------------------------- Route 2 (virtual display)

    private val mainHandler: Handler by lazy {
        val ready = CountDownLatch(1)
        var looper: Looper? = null
        val th = Thread({
            try {
                Looper.prepareMainLooper()
            } catch (_: Throwable) {
                try { Looper.prepare() } catch (_: Throwable) {}
            }
            looper = Looper.myLooper()
            ready.countDown()
            Looper.loop()
        }, "floaty-main")
        th.start()
        ready.await()
        Handler(looper!!)
    }

    private fun <T> onMain(block: () -> T): T {
        val task = FutureTask<T>(Callable { block() })
        mainHandler.post(task)
        try {
            return task.get(20, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    private fun systemContext(): Context {
        val atCls = Class.forName("android.app.ActivityThread")
        try {
            val ctor = atCls.getDeclaredConstructor()
            ctor.isAccessible = true
            val at = ctor.newInstance()
            atCls.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, at)
            atCls.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(at, true)
            val ctx = atCls.getDeclaredMethod("getSystemContext").invoke(at) as Context
            t("context: manual ActivityThread OK")
            return ctx
        } catch (e: Throwable) {
            t("context: manual ActivityThread failed: ${root(e)}")
        }
        val thread = atCls.getMethod("systemMain").invoke(null)
        val ctx = atCls.getMethod("getSystemContext").invoke(thread) as Context
        t("context: systemMain OK")
        return ctx
    }

    private var dm: DisplayManager? = null

    private fun displayManager(): DisplayManager {
        dm?.let { return it }
        val ctor = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
        ctor.isAccessible = true
        val made = ctor.newInstance(FakeContext(systemContext()))
        dm = made
        return made
    }

    private val inputManager: Any by lazy {
        Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null)!!
    }

    private val injectMethod by lazy {
        inputManager.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
    }

    private val setDisplayId by lazy {
        MotionEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
    }

    private fun sh(cmd: String): String = try {
        val p = ProcessBuilder("sh", "-c", "$cmd 2>&1").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        out.trim()
    } catch (e: Throwable) {
        "error: $e"
    }

    override fun destroy() {
        displays.values.forEach { it.release() }
        displays.clear()
        exitProcess(0)
    }

    private fun tryCreate(label: String, surface: Surface, w: Int, h: Int, dpi: Int, flags: Int): Int {
        val name = "floaty-${System.nanoTime()}"
        val start = System.currentTimeMillis()
        val mgr = try {
            displayManager()
        } catch (e: Throwable) {
            t("$label: could not build DisplayManager: ${root(e)}")
            return -1
        }
        val vd = try {
            mgr.createVirtualDisplay(name, w, h, dpi, surface, flags)
        } catch (e: Throwable) {
            t("$label: createVirtualDisplay threw ${root(e)}")
            return -1
        }
        if (vd == null) { t("$label: createVirtualDisplay returned null"); return -1 }

        var id = try { vd.display?.displayId ?: -1 } catch (e: Throwable) { -1 }
        t("$label: flags=0x${flags.toString(16)} name=$name vd.display.id=$id")

        var tries = 0
        while (id <= 0 && tries < 15) {
            val list = mgr.displays
            id = list.firstOrNull { it.name == name }?.displayId ?: -1
            if (tries == 0 || id > 0) t("$label: displays now = " + list.joinToString { "${it.displayId}:${it.name}" })
            if (id <= 0) Thread.sleep(100)
            tries++
        }
        if (id <= 0) {
            t("$label: no usable id after ${System.currentTimeMillis() - start}ms, releasing")
            vd.release()
            return -1
        }
        displays[id] = vd
        t("$label: OK id=$id in ${System.currentTimeMillis() - start}ms")
        return id
    }

    override fun createDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int = onMain {
        t("createDisplay: SDK ${Build.VERSION.SDK_INT}, ${width}x$height @$dpi")
        val base = 1 or 8 or (1 shl 6) or (1 shl 8)
        var full = base
        if (Build.VERSION.SDK_INT >= 33) {
            full = full or (1 shl 10) or (1 shl 11) or (1 shl 12) or (1 shl 13)
        }
        if (Build.VERSION.SDK_INT >= 34) {
            full = full or (1 shl 14)
        }

        var id = tryCreate("full", surface, width, height, dpi, full)
        if (id <= 0 && full != base) id = tryCreate("base", surface, width, height, dpi, base)
        if (id <= 0) throw IllegalStateException("could not create a virtual display with a real id (see trace)")
        id
    }

    @Synchronized
    override fun trace(): String {
        val s = traceBuf.toString().trim()
        traceBuf.setLength(0)
        return s
    }

    override fun releaseDisplay(displayId: Int) {
        try {
            onMain { displays.remove(displayId)?.release() }
        } catch (_: Throwable) {
        }
    }

    override fun launch(displayId: Int, component: String): String {
        if (displayId <= 0) return "refusing to launch on display $displayId (that is the main screen)"
        Thread.sleep(700)
        return sh("am start --display $displayId -f 0x18000000 -n $component").replace("\n", " ").take(300)
    }

    override fun diagnose(displayId: Int, pkg: String): String {
        val sb = StringBuilder()
        sb.appendLine("[features: secondary displays / freeform / multi-window]")
        sb.appendLine(sh("pm list features | grep -iE 'secondary|freeform|multi_window|multiwindow|picture_in_picture'; echo '(end of features)'"))
        sb.appendLine("[settings and props]")
        sb.appendLine(sh("echo force_resizable=\$(settings get global force_resizable_activities) freeform=\$(settings get global enable_freeform_support) low_ram=\$(getprop ro.config.low_ram) go=\$(getprop ro.config.go_edition)"))
        sb.appendLine("[where is $pkg, display $displayId]")
        sb.appendLine(sh("dumpsys activity activities | grep -E 'Display #|mDisplayId=$displayId|$pkg' | head -20"))
        sb.appendLine("[system log about the launch]")
        sb.appendLine(sh("logcat -d -t 800 -v time | grep -iE 'ActivityTaskManager|ActivityStarter|ActivityTaskSupervisor|WindowManager' | grep -iE 'display|secondary|resiz|not allowed|denied|multi|trusted' | tail -25"))
        return sb.toString().take(6000)
    }

    override fun injectTouch(displayId: Int, event: MotionEvent) {
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            setDisplayId.invoke(event, displayId)
            injectMethod.invoke(inputManager, event, 0)
        } catch (e: Throwable) {
            t("inject failed: ${root(e)}")
        } finally {
            event.recycle()
        }
    }

    // ---------------------------------------------------------------- Route 1 (freeform windows)

    /** Finds the top standard task id of a package, or -1. */
    private fun findTask(pkg: String): Int {
        val out = sh("dumpsys activity activities | grep -E 'Task\\{[0-9a-f]+ #[0-9]+ type=standard A=[0-9]+:$pkg'")
        return Regex("#(\\d+) type=standard").find(out)?.groupValues?.get(1)?.toIntOrNull() ?: -1
    }

    /** Resizes a task. Tries the system binder first, then the `am task resize` shell command. */
    override fun resizeTask(taskId: Int, left: Int, top: Int, right: Int, bottom: Int): String {
        if (!binderResizeBroken) {
            try {
                val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
                val m = atm.javaClass.getMethod(
                    "resizeTask", Int::class.javaPrimitiveType, Rect::class.java, Int::class.javaPrimitiveType
                )
                m.invoke(atm, taskId, Rect(left, top, right, bottom), 1)
                return "binder ok"
            } catch (e: Throwable) {
                binderResizeBroken = true
                t("binder resizeTask failed, using shell: ${root(e)}")
            }
        }
        return "shell: " + sh("am task resize $taskId $left $top $right $bottom").replace("\n", " ").take(200)
    }

    /**
     * Starts the app in freeform windowing mode, finds its task, applies the bounds and reports
     * which windowing mode the system actually gave it. First line is TASK:<id> (or -1).
     */
    override fun launchFreeform(component: String, pkg: String, left: Int, top: Int, right: Int, bottom: Int): String {
        val sb = StringBuilder()
        val started = sh("am start --windowingMode 5 -f 0x18000000 -n $component").replace("\n", " ").take(250)
        Thread.sleep(1000)
        val id = findTask(pkg)
        sb.appendLine("TASK:$id")
        sb.appendLine("am start: $started")
        if (id > 0) {
            sb.appendLine("resize: " + resizeTask(id, left, top, right, bottom))
            Thread.sleep(400)
            sb.appendLine("task now: " + sh("dumpsys activity activities | grep -E 'Task\\{[0-9a-f]+ #$id ' | head -2").replace("\n", " ").take(300))
            sb.appendLine("bounds: " + sh("dumpsys activity activities | grep -A12 -E 'Task\\{[0-9a-f]+ #$id ' | grep -iE 'bounds|mode=' | head -4").replace("\n", " ").take(300))
        }
        val tr = trace()
        if (tr.isNotBlank()) sb.appendLine("service trace: $tr")
        return sb.toString().trim()
    }

    override fun forceStop(pkg: String) {
        sh("am force-stop $pkg")
    }
}
