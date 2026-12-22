package com.musebridge.app

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Rolling in-memory debug log, also appended to a file in app storage
 * (files/muse-bridge.log) so problems can be diagnosed after the fact.
 * MainActivity renders the tail of this in the on-screen log view.
 */
object BridgeLog {
    private const val MAX_LINES = 200
    private val lines = CopyOnWriteArrayList<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile
    private var appContext: Context? = null

    fun init(ctx: Context) {
        appContext = ctx.applicationContext
    }

    fun d(tag: String, msg: String) {
        val line = "${timeFmt.format(Date())} [$tag] $msg"
        lines.add(line)
        while (lines.size > MAX_LINES) lines.removeAt(0)
        try {
            val f = File(appContext?.filesDir, "muse-bridge.log")
            f.appendText(line + "\n")
            // keep the file from growing forever (~200 KB cap)
            if (f.length() > 200 * 1024) {
                val keep = f.readLines().takeLast(500).joinToString("\n")
                f.writeText(keep + "\n")
            }
        } catch (_: Exception) {
            // logging must never crash the bridge
        }
    }

    /** Newest-first, for the on-screen log view. */
    fun tail(): List<String> = lines.reversed()
}
