package uk.hairyfred.libreshock.ble

import java.time.LocalDateTime

/** How the alarm list is ordered on screen. Mirrors libreshock.py's
 *  ALARM_SORTS / sorted_alarm_indices. */
enum class AlarmSort(val label: String) {
    /** Time of day, earliest first: 06:00, 06:30, 07:00. */
    TIME("Time"),
    /** Enabled alarms by when they next ring, then disabled ones by time. */
    SOONEST("Next to ring"),
    /** Most recently added first (end of the watch's list). */
    NEWEST("Newest"),
    /** The order the alarms are stored on the watch. */
    WATCH("Watch order"),
}

/**
 * Watch positions (0-based) in display order.
 *
 * Display order only: the watch stores alarms in the order they were saved,
 * and editing / toggling / deleting address alarms by that position, so the
 * list itself is never reordered.
 */
fun sortedAlarmIndices(
    alarms: List<AlarmConfig>,
    sort: AlarmSort,
    now: LocalDateTime = LocalDateTime.now(),
): List<Int> {
    val idx = alarms.indices.toList()
    val byTime = compareBy<Int>({ alarms[it].hour }, { alarms[it].minute }, { it })
    return when (sort) {
        AlarmSort.WATCH -> idx
        AlarmSort.NEWEST -> idx.reversed()
        AlarmSort.TIME -> idx.sortedWith(byTime)
        AlarmSort.SOONEST -> {
            val next = idx.associateWith { i ->
                if (alarms[i].enabled) nextFireTime(alarms[i], now) else null
            }
            val ringing = idx.filter { next[it] != null }
                .sortedWith(compareBy<Int>({ next[it] }, { it }))
            ringing + idx.filter { next[it] == null }.sortedWith(byTime)
        }
    }
}
