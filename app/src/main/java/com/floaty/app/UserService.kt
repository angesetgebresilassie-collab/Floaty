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
        val vd = displayManager.createVirtualDisplay(
            "floaty-${System.nanoTime()}", width, height, dpi, surface, flags
        )
        val id = vd.display.displayId
        displays[id] = vd
        return id
    }

    override fun releaseDisplay(displayId: Int) {
        displays.remove(displayId)?.release()
    }

    /** Waits for the display to register with the window manager, launches, returns the output. */
    override fun launch(displayId: Int, component: String): String {
        return try {
            Thread.sleep(700)
            val cmd = "am start --display $displayId -f 0x18000000 -n $component 2>&1"
            val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            out.replace("\n", " ").trim().take(260)
        } catch (e: Throwable) {
            "launch error: $e"
        }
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
