package uk.hairyfred.libreshock.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [alarmListsMatch] decides when to offer "Restore previous alarms". */
class AlarmBackupTest {

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    // Read from a real watch: two one-shots that already fired, so the watch
    // cleared their TM armed bits (and left a stale CRC).
    private val fired = parseAlarms(hex(
        "414892004c184150080053696e676c65203148413900414e0500616c61726d544d" +
        "040000120700574401001e574902000f00534e010001414f0100014d4809004d43" +
        "0500850c32fafa49440200040048414300414e0500616c61726d544d0400000007" +
        "00574401001e574902000500534e010001414f0100014d4809004d430500850c32" +
        "fafa5a4806005a430200875a494402000100"
    ))

    @Test
    fun firedOneShotsMatchTheListThatWasSaved() {
        // What LibreShock saved: the same alarms, armed.
        val saved = fired.map { it.copy(enabled = true) }
        assertTrue(alarmListsMatch(saved, fired))
    }

    @Test
    fun replacedListIsDetected() {
        assertFalse(alarmListsMatch(fired, fired.take(1)))
        assertFalse(alarmListsMatch(fired, fired.map { it.copy(minute = (it.minute + 5) % 60) }))
    }

    @Test
    fun firedOneShotsReadAsOff() {
        // The watch cleared their armed bits after ringing (Dec 30 2026 fix).
        assertTrue(fired.none { it.enabled })
    }

    @Test
    fun disablingARepeatingAlarmIsAChange() {
        // One-shots switch themselves off after ringing, so only a repeating
        // alarm switched off counts as a change made elsewhere.
        val repeating = fired.map { it.copy(weekdays = 0x3E, enabled = true) }
        val disabled = repeating.mapIndexed { i, a -> if (i == 0) a.copy(enabled = false) else a }
        assertFalse(alarmListsMatch(repeating, disabled))
    }
}
