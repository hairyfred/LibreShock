package uk.hairyfred.libreshock.ble

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime

/** Same cases as libreshock.py's sorted_alarm_indices. */
class AlarmSortTest {

    private val alarms = listOf(
        AlarmConfig(hour = 7, minute = 0, weekdays = 0),                          // one-shot
        AlarmConfig(hour = 6, minute = 30, weekdays = Weekday.MONDAY),
        AlarmConfig(hour = 6, minute = 0, weekdays = Weekday.EVERYDAY, enabled = false),
        AlarmConfig(hour = 9, minute = 0, weekdays = Weekday.SATURDAY),
    )
    private val sundayNight = LocalDateTime.of(2026, 12, 6, 22, 0)

    private fun times(order: List<Int>) = order.map { "%02d:%02d".format(alarms[it].hour, alarms[it].minute) }

    @Test
    fun timeOfDayIsChronological() {
        assertEquals(listOf("06:00", "06:30", "07:00", "09:00"),
            times(sortedAlarmIndices(alarms, AlarmSort.TIME, sundayNight)))
    }

    @Test
    fun soonestPutsNextToRingFirstAndDisabledLast() {
        // Sunday 22:00: Monday 06:30, then tomorrow's one-shot 07:00, then
        // Saturday 09:00; the disabled 06:00 goes last.
        assertEquals(listOf("06:30", "07:00", "09:00", "06:00"),
            times(sortedAlarmIndices(alarms, AlarmSort.SOONEST, sundayNight)))
    }

    @Test
    fun newestIsReverseOfSavedOrder() {
        assertEquals(listOf(3, 2, 1, 0), sortedAlarmIndices(alarms, AlarmSort.NEWEST, sundayNight))
    }

    @Test
    fun watchOrderIsAsStored() {
        assertEquals(listOf(0, 1, 2, 3), sortedAlarmIndices(alarms, AlarmSort.WATCH, sundayNight))
    }

    @Test
    fun indicesPointAtTheOriginalAlarms() {
        // Sorting never reorders the list itself: every position appears once.
        for (sort in AlarmSort.entries) {
            assertEquals(alarms.indices.toSet(), sortedAlarmIndices(alarms, sort, sundayNight).toSet())
        }
    }
}
