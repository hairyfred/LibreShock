package uk.hairyfred.libreshock.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Replies captured from the real watch (Dec 9 2026). */
class ButtonReadTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test fun decodesEveryButtonSlotReply() {
        assertEquals(ButtonSlot.TOP_SHORT to ButtonBinding(ButtonAction.VIBRATE, 1, 100),
            parseButtonBinding(hex("010101410c641616")))
        assertEquals(ButtonSlot.MID_SHORT to ButtonBinding(ButtonAction.ZAP, 1, 79),
            parseButtonBinding(hex("010203014f")))
        assertEquals(ButtonSlot.TOP_LONG to ButtonBinding(ButtonAction.BEEP, 3, 75),
            parseButtonBinding(hex("010402430c4b1616")))
        assertEquals(ButtonSlot.MID_LONG to ButtonBinding(ButtonAction.DISABLED),
            parseButtonBinding(hex("0105ff")))
    }

    @Test fun readBackMatchesWhatWeWrite() {
        for (b in listOf(ButtonBinding(ButtonAction.ZAP, 4, 30), ButtonBinding(ButtonAction.TIMER),
                         ButtonBinding(ButtonAction.SLEEP_TRACKING), ButtonBinding(ButtonAction.STOPWATCH))) {
            val written = b.toPayload(ButtonSlot.LOWER_LONG)
            written[0] = 0x01  // reply opcode instead of the write opcode
            val (slot, read) = parseButtonBinding(written)!!
            assertEquals(ButtonSlot.LOWER_LONG, slot)
            assertEquals(b.action, read.action)
            if (b.action.isStim) assertEquals(b, read)
        }
    }

    @Test fun ignoresOtherReplies() {
        assertNull(parseButtonBinding(hex("1212f5020100f00403340500")))
        assertNull(parseButtonBinding(hex("0109ff")))
    }

    @Test fun decodesTimerAndStopwatchReplies() {
        assertEquals(TnsConfig(TnsMode.TIMER, 0, listOf(TnsInterval(TnsStim.ZAP, 100, 5))),
            parseTnsReply(hex("1212f5020100f00403340500")))
        assertEquals(TnsConfig(TnsMode.STOPWATCH, 0, listOf(TnsInterval(TnsStim.BEEP, 50, 5))),
            parseTnsReply(hex("1213f5020100f004022a0500")))
        assertEquals(TnsConfig(TnsMode.STOPWATCH), parseTnsReply(hex("1213")))
        assertNull(parseTnsReply(hex("1212f5020100f008033405")))  // cut short
    }

    @Test fun timerReadBackMatchesWhatWeWrite() {
        val cfg = TnsConfig(TnsMode.TIMER, 60, listOf(
            TnsInterval(TnsStim.ZAP, 50, 5), TnsInterval(TnsStim.VIBE, 100, 10)))
        val w = buildTnsConfig(cfg)
        assertEquals(cfg, parseTnsReply(byteArrayOf(0x12) + w.copyOfRange(3, w.size)))
    }

    @Test fun decodesButtonPresses() {
        // Real presses, Dec 9 2026.
        assertEquals(ButtonSlot.MID_LONG, parseButtonPress(hex("0523")))
        assertEquals(ButtonSlot.LOWER_LONG, parseButtonPress(hex("0543")))
        assertEquals(ButtonSlot.TOP_SHORT, parseButtonPress(hex("0511")))
        assertEquals(ButtonSlot.LOWER_SHORT, parseButtonPress(hex("0541")))
        assertEquals(ButtonSlot.MID_SHORT, parseButtonPress(hex("0521")))
        assertEquals(ButtonSlot.TOP_LONG, parseButtonPress(hex("0513")))
        assertNull(parseButtonPress(hex("0522")))  // unknown press kind
        assertNull(parseButtonPress(hex("0253750300fa020e296200")))  // 3 s status record
    }
}
