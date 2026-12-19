package com.floaty.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateListOf
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** In-app log: shown on the Logs screen, saved to a file so it survives crashes. */
object AppLog {
    val lines = mutableStateListOf<String>()

    private var file: File? = null
    private val main = Handler(Looper.getMainLooper())
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun init(ctx: Context) {
        if (file != null) return
        val f = File(ctx.filesDir, "floaty.log")
        file = f
        try {
            if (f.exists()) {
                var old = f.readLines()
                if (f.length() > 200_000) {
                    old = old.takeLast(400)
                    f.writeText(old.joinToString("\n") + "\n")
                }
                val tail = old.takeLast(400)
                main.post { lines.addAll(tail) }
            }
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    private fun writeFile(line: String) {
        try { file?.appendText(line + "\n") } catch (_: Throwable) {}
    }

    fun d(msg: String) {
        val line = "${fmt.format(Date())}  $msg"
        writeFile(line)
        main.post {
            lines.add(line)
            while (lines.size > 1000) lines.removeAt(0)
        }
    }

    /** File-only, synchronous: used when the process is about to die. */
    fun crash(msg: String) {
        writeFile("${fmt.format(Date())}  $msg")
    }

    fun text(): String = lines.joinToString("\n")

    fun clear() {
        try { file?.writeText("") } catch (_: Throwable) {}
        main.post { lines.clear() }
    }
}
