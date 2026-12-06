package uk.hairyfred.libreshock.ble

import android.content.Context
import java.io.File

data class BatterySample(val timestampMs: Long, val percent: Int)

/**
 * Log of (timestamp, percent) battery readings, persisted to a plain CSV
 * file in the app's private storage. Mirrors libreshock.py's
 * record_battery_sample / load_battery_history:
 * - a reading is saved only if it's the first, the level moved by
 *   [MIN_CHANGE_PERCENT] or more (the watch's reading flickers by 1%), or
 *   [MIN_INTERVAL_MS] has passed since the last saved one (the main screen
 *   re-reads the battery every ~30 s, which used to log thousands of
 *   identical samples a day)
 * - samples older than [DEFAULT_MAX_AGE_MS] are deleted from the file when a
 *   new one is saved (they used to be hidden but kept forever)
 */
class BatteryHistory(context: Context) {
    private val file: File = File(context.filesDir, "battery_history.csv")

    /** Last saved sample, cached so most reads don't touch the file. */
    @Volatile private var last: BatterySample? = null
    @Volatile private var lastLoaded = false

    /** Record a reading if it's new information. Returns true if saved. Silent on errors. */
    @Synchronized
    fun append(percent: Int, timestampMs: Long = System.currentTimeMillis()): Boolean {
        if (!lastLoaded) {
            last = samples(nowMs = timestampMs).lastOrNull()
            lastLoaded = true
        }
        if (!shouldRecord(last, percent, timestampMs)) return false
        return try {
            val kept = samples(nowMs = timestampMs) + BatterySample(timestampMs, percent)
            file.writeText(kept.joinToString("") { "${it.timestampMs},${it.percent}\n" })
            last = kept.last()
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Return samples sorted by timestamp ascending. Older-than [maxAgeMs] are excluded. */
    fun samples(
        maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
        nowMs: Long = System.currentTimeMillis(),
    ): List<BatterySample> {
        if (!file.exists()) return emptyList()
        val cutoff = nowMs - maxAgeMs
        val out = mutableListOf<BatterySample>()
        try {
            file.forEachLine { line ->
                val parts = line.split(",")
                if (parts.size != 2) return@forEachLine
                val ts = parts[0].toLongOrNull() ?: return@forEachLine
                val pct = parts[1].toIntOrNull() ?: return@forEachLine
                if (ts >= cutoff) out.add(BatterySample(ts, pct))
            }
        } catch (_: Exception) {
        }
        return out.sortedBy { it.timestampMs }
    }

    /** Wipe the log. */
    @Synchronized
    fun clear() {
        try { file.delete() } catch (_: Exception) {}
        last = null
        lastLoaded = true
    }

    companion object {
        const val DEFAULT_MAX_AGE_MS: Long = 14L * 24 * 3600 * 1000  // 14 days
        const val MIN_INTERVAL_MS: Long = 10L * 60 * 1000            // 10 minutes
        const val MIN_CHANGE_PERCENT = 2

        /** Save a reading only if it's the first, the level moved by
         *  [MIN_CHANGE_PERCENT]+, or [MIN_INTERVAL_MS] has passed since [last]. */
        fun shouldRecord(last: BatterySample?, percent: Int, nowMs: Long): Boolean =
            last == null ||
                kotlin.math.abs(percent - last.percent) >= MIN_CHANGE_PERCENT ||
                nowMs - last.timestampMs >= MIN_INTERVAL_MS
    }
}
