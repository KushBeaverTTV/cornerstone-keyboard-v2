package com.cornerstone.keyboard.ime

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tiny privacy-safe persistent ring buffer (`files/swipe-diag.log`, max 80 lines) for live
 * device troubleshooting. Records ONLY numeric/structural swipe telemetry (package, inputType,
 * point counts, dp distances, decode latency, drop reason) — NEVER typed or swiped text.
 */
object SwipeDiagLog {
    private const val TAG = "CornerstoneSwipe"
    private const val MAX_LINES = 80
    private val lock = Any()
    @Volatile
    private var logFile: File? = null
    private val ring = ArrayDeque<String>(MAX_LINES + 4)
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        val file = File(context.filesDir, "swipe-diag.log")
        synchronized(lock) {
            logFile = file
            if (ring.isEmpty() && file.isFile) {
                runCatching {
                    file.readLines().takeLast(MAX_LINES).forEach { ring.addLast(it) }
                }
            }
        }
    }

    fun record(event: String) {
        runCatching { Log.d(TAG, event) }
        val file = logFile ?: return
        synchronized(lock) {
            val line = "${fmt.format(Date())} $event"
            ring.addLast(line)
            while (ring.size > MAX_LINES) ring.removeFirst()
            runCatching { file.writeText(ring.joinToString("\n") + "\n") }
        }
    }
}
