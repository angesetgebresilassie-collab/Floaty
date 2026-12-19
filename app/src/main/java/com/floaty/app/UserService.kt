package com.floaty.app

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import android.view.Surface
import kotlin.system.exitProcess

/** Runs inside the Shizuku shell process (uid 2000). */
class UserService : IUserService.Stub() {

    private val displays = HashMap<Int, VirtualDisplay>()

    private val displayManager: DisplayManager by lazy {
        val at = Class.forName("android.app.ActivityThread")
        val thread = at.getMethod("systemMain").invoke(null)
        val sys = at.getMethod("getSystemContext").invoke(thread) as Context
        val ctor = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
        ctor.isAccessible = true
        ctor.newInstance(FakeContext(sys))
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

    override fun createDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int {
        // PUBLIC | OWN_CONTENT_ONLY | SUPPORTS_TOUCH | DESTROY_CONTENT_ON_REMOVAL
        var flags = 1 or 8 or (1 shl 6) or (1 shl 8)
        if (Build.VERSION.SDK_INT >= 33) {
            // TRUSTED | OWN_DISPLAY_GROUP | ALWAYS_UNLOCKED | TOUCH_FEEDBACK_DISABLED
            flags = flags or (1 shl 10) or (1 shl 11) or (1 shl 12) or (1 shl 13)
        }
        if (Build.VERSION.SDK_INT >= 34) {
            flags = flags or (1 shl 14) // OWN_FOCUS
        }
        val name = "floaty-${System.nanoTime()}"
        val vd = displayManager.createVirtualDisplay(name, width, height, dpi, surface, flags)
            ?: throw IllegalStateException("createVirtualDisplay returned null")

        // On some phones (seen on TECNO / HiOS) vd.display.displayId comes back as 0,
        // which is the main screen. Look the display up by its name instead.
        var id = try { vd.display?.displayId ?: -1 } catch (_: Throwable) { -1 }
        var tries = 0
        while (id <= 0 && tries < 15) {
            id = displayManager.displays.firstOrNull { it.name == name }?.displayId ?: -1
            if (id <= 0) Thread.sleep(100)
            tries++
        }
        if (id <= 0) {
            vd.release()
            throw IllegalStateException("could not find id of virtual display '$name' (got $id)")
        }
        displays[id] = vd
        return id
    }

    override fun releaseDisplay(displayId: Int) {
        displays.remove(displayId)?.release()
    }

    /** Waits for the display to register with the window manager, launches, returns the output. */
    override fun launch(displayId: Int, component: String): String {
        if (displayId <= 0) return "refusing to launch on display $displayId (that is the main screen)"
        Thread.sleep(700)
        return sh("am start --display $displayId -f 0x18000000 -n $component").replace("\n", " ").take(300)
    }

    /** Dumps what the system thinks about our display and where the app ended up. */
    override fun diagnose(displayId: Int, pkg: String): String {
        val sb = StringBuilder()
        sb.appendLine("[props]")
        sb.appendLine(sh("getprop ro.product.model; getprop ro.build.version.release; getprop ro.build.version.sdk; getprop ro.build.display.id"))
        sb.appendLine("[displays]")
        sb.appendLine(sh("dumpsys display | grep -v BrightnessEvent | grep -E 'Display [0-9]+:|mDisplayId=|floaty' | head -20"))
        sb.appendLine("[activities on display $displayId / $pkg]")
        sb.appendLine(sh("dumpsys activity activities | grep -E 'Display #|mDisplayId=|$pkg' | head -30"))
        return sb.toString().take(5000)
    }

    override fun injectTouch(displayId: Int, event: MotionEvent) {
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            setDisplayId.invoke(event, displayId)
            injectMethod.invoke(inputManager, event, 0)
        } catch (_: Throwable) {
        } finally {
            event.recycle()
        }
    }
}
