package uk.hairyfred.libreshock.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class InstantActionTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test fun singlePulseMatchesOldPayload() =
        assertArrayEquals(hex("81011e1616"), encodeInstantAction(30, 1))

    @Test fun countGoesInLowBitsOfFirstByte() {
        assertArrayEquals(hex("83011e1616"), encodeInstantAction(30, 3))
        assertArrayEquals(hex("87016416 16".replace(" ", "")), encodeInstantAction(100, 7))
    }

    @Test fun rejectsCountsTheWatchCantDo() {
        assertThrows(IllegalArgumentException::class.java) { encodeInstantAction(30, 0) }
        assertThrows(IllegalArgumentException::class.java) { encodeInstantAction(30, 8) }
    }
}
