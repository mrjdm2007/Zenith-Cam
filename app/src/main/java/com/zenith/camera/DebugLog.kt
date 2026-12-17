package com.zenith.camera

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

/** Logcat + rolling file log at files/zenith.log. */
object DebugLog {
    private var f: File? = null
    fun init(c: Context) { f = File(c.filesDir, "zenith.log").also { if (it.length() > 200_000) it.delete() } }
    fun tail(c: Context): String = runCatching { File(c.filesDir, "zenith.log").readLines().takeLast(60).joinToString("\n") }.getOrDefault("").ifBlank { "(empty)" }
    /** The last [max] characters of the log, for the in-app log panel and its copy button. */
    fun all(c: Context, max: Int = 60_000): String = runCatching { File(c.filesDir, "zenith.log").readText().takeLast(max) }.getOrDefault("").ifBlank { "(empty)" }
    fun clear(c: Context) { runCatching { File(c.filesDir, "zenith.log").delete() } }
    fun w(msg: String) {
        Log.w("Zenith", msg)
        runCatching { f?.appendText("${SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())} $msg\n") }
    }
}
