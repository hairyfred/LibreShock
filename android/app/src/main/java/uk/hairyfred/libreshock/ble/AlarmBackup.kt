package uk.hairyfred.libreshock.ble

import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Local copy of the last alarm list LibreShock saved to (or first read from)
 * each watch. Mirrors libreshock.py's load/save_alarm_backup.
 *
 * Used to:
 * - notice when another app (e.g. the vendor app) replaced the watch's
 *   alarms, and offer to restore them
 * - re-send the alarms when an interrupted save has left the watch ignoring
 *   reads (it answers again after one complete save)
 *
 * Stored as the encoded alarm packet, keyed by watch MAC.
 */
class AlarmBackup(private val prefs: SharedPreferences) {

    private fun key(mac: String) = "alarm_backup_" + mac.replace(":", "").lowercase()

    fun load(mac: String): List<AlarmConfig>? {
        val hex = prefs.getString(key(mac), null) ?: return null
        val bytes = try {
            ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        } catch (_: NumberFormatException) {
            return null
        }
        return parseAlarms(bytes)
    }

    fun save(mac: String, alarms: List<AlarmConfig>) {
        val hex = buildAlarmPacket(alarms).joinToString("") { "%02x".format(it) }
        prefs.edit { putString(key(mac), hex) }
    }
}

/** True if both lists encode to the same packet, ignoring the on/off state
 *  of one-shot alarms: the watch switches a one-shot off itself once it has
 *  rung, which isn't a change made by another app. Mirrors libreshock.py's
 *  alarm_lists_match. */
fun alarmListsMatch(a: List<AlarmConfig>, b: List<AlarmConfig>): Boolean =
    buildAlarmPacket(normalizeOneShots(a)).contentEquals(buildAlarmPacket(normalizeOneShots(b)))

private fun normalizeOneShots(list: List<AlarmConfig>) =
    list.map { if (it.weekdays == 0) it.copy(enabled = true) else it }
