package uk.hairyfred.libreshock.ble

import org.junit.Assert.assertEquals
import org.junit.Test

/** [duplicateAlarmSeries]: same cases as libreshock.py's duplicate_alarm_series. */
class AlarmSeriesTest {

    private fun List<AlarmConfig>.times() = map { "%02d:%02d".format(it.hour, it.minute) }

    @Test
    fun threeCopiesFiveMinutesApart() {
        val src = AlarmConfig(hour = 6, minute = 45, weekdays = 0,
            zap = AlarmAction(enabled = true, count = 3, intensity = 70))
        val out = duplicateAlarmSeries(src, copies = 3, minutesApart = 5)
        assertEquals(listOf("06:50", "06:55", "07:00"), out.times())
        // Everything but the time is copied.
        out.forEach {
            assertEquals(src.zap, it.zap)
            assertEquals(0, it.weekdays)
        }
    }

    @Test
    fun crossingMidnightShiftsRepeatDaysForward() {
        val monday = AlarmConfig(hour = 23, minute = 55, weekdays = Weekday.MONDAY)
        val out = duplicateAlarmSeries(monday, copies = 2, minutesApart = 10)
        assertEquals(listOf("00:05", "00:15"), out.times())
        out.forEach { assertEquals(Weekday.TUESDAY, it.weekdays) }
    }

    @Test
    fun saturdayWrapsToSunday() {
        val sat = AlarmConfig(hour = 23, minute = 50, weekdays = Weekday.SATURDAY)
        assertEquals(Weekday.SUNDAY, duplicateAlarmSeries(sat, 1, 15).single().weekdays)
    }

    @Test
    fun oneShotStaysOneShotPastMidnight() {
        val oneShot = AlarmConfig(hour = 23, minute = 50, weekdays = 0)
        assertEquals(0, duplicateAlarmSeries(oneShot, 1, 15).single().weekdays)
    }

    @Test(expected = IllegalArgumentException::class)
    fun tooManyCopiesRejected() {
        duplicateAlarmSeries(AlarmConfig(), MAX_SERIES_COPIES + 1, 5)
    }

    @Test(expected = IllegalArgumentException::class)
    fun zeroSpacingRejected() {
        duplicateAlarmSeries(AlarmConfig(), 1, 0)
    }
}
