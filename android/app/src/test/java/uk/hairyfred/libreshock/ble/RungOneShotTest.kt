package uk.hairyfred.libreshock.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The watch clears TM byte 3 bit 0x80 (not AO) when a one-shot alarm has
 *  rung. It must read as off, must not count as "changed by another app",
 *  and must stay off when the list is saved again (Dec 30 2026). */
class RungOneShotTest {
    private val oneShot = AlarmConfig(hour = 6, minute = 50, weekdays = 0, enabled = true)
    private val repeating = AlarmConfig(hour = 7, minute = 0, weekdays = 0x3E, enabled = true)

    private fun afterRinging(): List<AlarmConfig> {
        val pkt = buildAlarmPacket(listOf(oneShot, repeating))
        val tm = (0 until pkt.size - 1).first { pkt[it] == 'T'.code.toByte() && pkt[it + 1] == 'M'.code.toByte() }
        pkt[tm + 7] = (pkt[tm + 7].toInt() and 0x7F).toByte()
        return parseAlarms(pkt)
    }

    @Test fun rungOneShotReadsAsOff() {
        val read = afterRinging()
        assertFalse(read[0].enabled)
        assertTrue(read[1].enabled)
    }

    @Test fun rungOneShotIsNotAChangeByAnotherApp() =
        assertTrue(alarmListsMatch(afterRinging(), listOf(oneShot, repeating)))

    @Test fun savingAgainKeepsItOff() =
        assertFalse(parseAlarms(buildAlarmPacket(afterRinging()))[0].enabled)

    @Test fun switchingARepeatingAlarmOffStillCountsAsAChange() =
        assertFalse(alarmListsMatch(listOf(oneShot, repeating.copy(enabled = false)), listOf(oneShot, repeating)))
}
