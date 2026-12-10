package uk.hairyfred.libreshock.ble

import android.content.Context
import android.util.Log
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Persistent log of what LibreShock did with the watch: connects, clock
 * sync, alarm saves/reads, alarms firing, button presses, reconnects.
 *
 * Android's logcat only holds a few hours, so a failed overnight save was
 * already gone by the afternoon (Dec 10 2026). This file keeps the last
 * [keepHours] (default 14 days, capped at [MAX_BYTES]; 0 = unlimited, no
 * cap) and is included in Settings →
 * Export debug log. Mirrors libreshock.py's log_event (events.log).
 * No identifiers are written, only events.
 *
 * Off by default: the file is only written while Settings → Enable debug
 * logging ([DebugLog.enabled]) is on. Events still go to logcat.
 */
object EventLog {
    private const val TAG = "LibreShockEvents"
    private const val MAX_BYTES = 300_000

    /** How long to keep events, in hours; 0 = unlimited. Settings dropdown
     *  (pref [PREF_KEEP_HOURS]). Mirrors libreshock.py's EVENT_LOG_KEEP_OPTIONS. */
    const val PREF_KEEP_HOURS = "event_log_keep_hours"
    const val DEFAULT_KEEP_HOURS = 14 * 24
    val KEEP_OPTIONS = listOf(6 to "6 hours", 24 to "1 day", 72 to "3 days",
        168 to "7 days", 336 to "14 days", 0 to "Unlimited")

    @Volatile var keepHours: Int = DEFAULT_KEEP_HOURS
    private val STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private var file: File? = null

    fun init(context: Context) {
        file = File(context.filesDir, "events.log")
    }

    @Synchronized
    fun log(message: String) {
        Log.i(TAG, message)
        if (!DebugLog.enabled) return
        val f = file ?: return
        try {
            f.appendText("${LocalDateTime.now().format(STAMP)}  $message\n")
            if (f.length() > MAX_BYTES * 4 / 3) trim(f)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't write events.log: $e")
        }
    }

    /** The whole log, oldest first, after dropping lines past [keepHours]. */
    @Synchronized
    fun read(): String {
        val f = file ?: return ""
        if (!f.exists()) return ""
        trim(f)
        return f.readText()
    }

    private fun trim(f: File) {
        if (keepHours <= 0) return  // unlimited
        val cutoff = LocalDateTime.now().minusHours(keepHours.toLong()).format(STAMP)
        var lines = f.readLines().filter { it.length < 19 || it.substring(0, 19) >= cutoff }
        while (lines.sumOf { it.length + 1 } > MAX_BYTES && lines.isNotEmpty()) {
            lines = lines.drop(lines.size / 10 + 1)
        }
        f.writeText(if (lines.isEmpty()) "" else lines.joinToString("\n", postfix = "\n"))
    }
}
