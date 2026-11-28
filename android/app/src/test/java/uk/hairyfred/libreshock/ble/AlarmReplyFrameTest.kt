package uk.hairyfred.libreshock.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [alarmReplyFrame] decides whether an alarm-query reply is complete. Fixtures
 * are real query replies: vendor-app ones from captures/combos_5.btsnoop
 * and one read from a Pavlok-3 by LibreShock (CTRL notifications
 * concatenated).
 */
class AlarmReplyFrameTest {

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    // One alarm (vibe + zap, 15:00 daily).
    private val oneAlarm = hex(
        "4148550099464150080053696e676c65203148414300414e0500616c61726d544d" +
        "040000300780574401007f574902000f00534e010001414f0100014d4809004d43" +
        "0500850c32fafa5a4806005a4302008132494402000100"
    )

    // Watch has no alarms: header + AP profile only.
    private val empty = hex("41480e0022994150080053696e676c652031")

    @Test
    fun completeReplyIsAccepted() {
        val frame = alarmReplyFrame(oneAlarm)
        assertNotNull(frame)
        frame!!
        assertArrayEquals(oneAlarm, frame)
        assertEquals(1, parseAlarms(frame).size)
    }

    @Test
    fun emptyAlarmListIsAccepted() {
        val frame = alarmReplyFrame(empty)!!
        assertEquals(0, parseAlarms(frame).size)
    }

    @Test
    fun truncatedReplyIsRejected() {
        // Missing the final notification chunk.
        assertNull(alarmReplyFrame(oneAlarm.copyOf(oneAlarm.size - 9)))
        assertNull(alarmReplyFrame(oneAlarm.copyOf(5)))
        assertNull(alarmReplyFrame(ByteArray(0)))
    }

    // Two one-shot alarms that have already fired: the watch cleared their
    // TM armed bits without updating the stored CRC (0x184c is the CRC of
    // the frame with both bits still set). Must still be accepted.
    private val staleCrc = hex(
        "414892004c184150080053696e676c65203148413900414e0500616c61726d544d" +
        "040000120700574401001e574902000f00534e010001414f0100014d4809004d43" +
        "0500850c32fafa49440200040048414300414e0500616c61726d544d0400000007" +
        "00574401001e574902000500534e010001414f0100014d4809004d430500850c32" +
        "fafa5a4806005a430200875a494402000100"
    )

    @Test
    fun staleCrcFromFiredOneShotIsAccepted() {
        val frame = alarmReplyFrame(staleCrc)
        assertNotNull(frame)
        assertEquals(2, parseAlarms(frame!!).size)
    }

    @Test
    fun malformedBlockLengthIsRejected() {
        // Mangle the first HA block's length so the blocks no longer fill
        // the frame exactly.
        val bad = oneAlarm.copyOf().also { it[20] = (it[20].toInt() xor 0x10).toByte() }
        assertNull(alarmReplyFrame(bad))
    }

    @Test
    fun trailingBytesAreTrimmed() {
        assertArrayEquals(oneAlarm, alarmReplyFrame(oneAlarm + byteArrayOf(0x04, 0, 0, 0)))
    }
}
