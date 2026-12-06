package uk.hairyfred.libreshock.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Same rules as libreshock.py's record_battery_sample. */
class BatteryHistoryTest {
    private val t0 = 1_800_000_000_000L
    private val minute = 60_000L

    @Test
    fun firstReadingIsSaved() {
        assertTrue(BatteryHistory.shouldRecord(null, 50, t0))
    }

    @Test
    fun sameLevelWithinTenMinutesIsSkipped() {
        assertFalse(BatteryHistory.shouldRecord(BatterySample(t0, 50), 50, t0 + 2 * minute))
        assertFalse(BatteryHistory.shouldRecord(BatterySample(t0, 50), 50, t0 + 9 * minute))
    }

    @Test
    fun onePercentFlickerIsSkipped() {
        assertFalse(BatteryHistory.shouldRecord(BatterySample(t0, 50), 49, t0 + 30_000))
        assertFalse(BatteryHistory.shouldRecord(BatterySample(t0, 50), 51, t0 + 30_000))
    }

    @Test
    fun realChangeIsSavedStraightAway() {
        assertTrue(BatteryHistory.shouldRecord(BatterySample(t0, 50), 48, t0 + 30_000))
        assertTrue(BatteryHistory.shouldRecord(BatterySample(t0, 20), 60, t0 + 30_000))  // charging
    }

    @Test
    fun sameLevelAfterTenMinutesIsSaved() {
        assertTrue(BatteryHistory.shouldRecord(BatterySample(t0, 50), 50, t0 + 10 * minute))
    }
}
