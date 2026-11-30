package uk.hairyfred.libreshock.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepHistoryTest {

    @Test
    fun buildsRequestPayloads() {
        // All-sessions, range start
        assertArrayEquals(
            byteArrayOf(0x03, 0, 0, 0, 0, 0, 0, 0, 0),
            buildSleepRequest(queryType = 0x03, sessionId = 0, rangeEnd = false),
        )
        // All-sessions, range end
        assertArrayEquals(
            byteArrayOf(0x03, 0, 0, 0, 0,
                0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte()),
            buildSleepRequest(queryType = 0x03, sessionId = 0, rangeEnd = true),
        )
        // Specific session 0x4d, range start
        assertArrayEquals(
            byteArrayOf(0x03, 0x4d, 0, 0, 0, 0, 0, 0, 0),
            buildSleepRequest(queryType = 0x03, sessionId = 0x4d, rangeEnd = false),
        )
        // 0x82 query type, session 0x01f1, range end
        assertArrayEquals(
            byteArrayOf(
                0x82.toByte(), 0xf1.toByte(), 0x01, 0, 0,
                0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(),
            ),
            buildSleepRequest(queryType = 0x82, sessionId = 0x01f1, rangeEnd = true),
        )
    }

    @Test
    fun parsesEmptyOnShortInput() {
        assertTrue(parseSleepSessions(byteArrayOf()).isEmpty())
        assertTrue(parseSleepSessions(ByteArray(10)).isEmpty())
    }

    private fun bytes(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun parsesSingleSessionFromMinimalIndex() {
        // 14-byte response header (count=1, byte_count=17)
        val responseHeader = bytes(0x43, 0x00, 0x44, 0x00, 0x00, 0x00,
                                   0x01, 0, 0, 0, 0x11, 0, 0, 0)
        // Sub-header: first-session op (0x3f), len=5, sid=68, ts=1774033206 LE
        val subHeader = bytes(0x3f, 0x03, 0x05, 0x00,
                              0x44, 0x00, 0x00, 0x00,
                              0x36, 0x99, 0xbd, 0x69)
        val body = bytes(1, 2, 3, 4, 5)
        val sessions = parseSleepSessions(responseHeader + subHeader + body)
        assertEquals(1, sessions.size)
        assertEquals(68, sessions[0].sid)
        assertEquals(1774033206L, sessions[0].timestampSeconds)
        assertArrayEquals(body, sessions[0].body)
    }

    @Test
    fun parsesMultipleConcatenatedSessions() {
        val responseHeader = bytes(0x43, 0x00, 0x44, 0, 0, 0, 0x02, 0, 0, 0, 0x1e, 0, 0, 0)
        val first = bytes(0x3f, 0x03, 0x03, 0x00, 0x44, 0, 0, 0,
                          0x36, 0x99, 0xbd, 0x69, 0x11, 0x22, 0x33)
        val second = bytes(0x7f, 0x03, 0x03, 0x00, 0x45, 0, 0, 0,
                           0x40, 0x99, 0xbd, 0x69, 0x44, 0x55, 0x66)
        val sessions = parseSleepSessions(responseHeader + first + second)
        assertEquals(2, sessions.size)
        assertEquals(68, sessions[0].sid)
        assertEquals(69, sessions[1].sid)
        assertArrayEquals(bytes(0x11, 0x22, 0x33), sessions[0].body)
        assertArrayEquals(bytes(0x44, 0x55, 0x66), sessions[1].body)
    }

    private fun hex(h: String) = ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    // Real 0x21 sleep records read from a watch. The vendor app showed
    // (minutes): May 14 total 470, Awake 15, REM 165, Light 165, Deep 135;
    // May 15 total 426, Awake 30, REM 105, Light 255, Deep 45.
    // Expected values below are libreshock.py's output for the same bytes.
    private val may14 = hex(
        "216400008ffb046a326e1c8b4e0100000000000300000101000201010e520231290154040203000c4a37010901" +
        "4b2023022b68000109000101000000000011011d090e03020e03090302040403030302044f0a56024f073d0100" +
        "01210101390501055502033fb468"
    )
    private val may15 = hex(
        "215cac11604e066a0464020e0303050105050201020247030f020302020401020f021c0303030f040416010118" +
        "0506012a0516062803010000012c0501010f0d120138501f024502003a01010d4f0449042b240102ff04090450" +
        "600536509051"
    )
    // 13.6 h of almost all zeros: the watch charging, not sleep.
    private val notWorn = hex(
        "21aa940ef6ef0b6bf8bf0f7b0400000000000000000000000000000000000400000000000000000003000000" +
        "0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
        "0000000004000000000000000000000000000000000000000000000300000004000400000000000000000004" +
        "000303000004000004000000000000000000000000000000000000000400000000000300000000040080"
    )

    @Test
    fun decodesReferenceNightsLikePython() {
        val a = decodeSleepNights(may14, 0, estimateRemSplit = true).single()
        assertEquals(1778711439L, a.bedtimeSeconds)
        assertEquals(28210L, a.durationSeconds)      // 7h50m, vendor total
        assertEquals(613, a.awakeSeconds)
        assertEquals(8279, a.deepSeconds)            // vendor 135 min
        assertEquals(19318, a.sleepSeconds)
        assertEquals(10119, a.lightSeconds)
        assertEquals(9199, a.remSeconds)
        assertTrue(a.approximateSplit)

        val b = decodeSleepNights(may15, 0, estimateRemSplit = true).single()
        assertEquals(25604L, b.durationSeconds)      // 7h06m, vendor total
        assertEquals(1829, b.awakeSeconds)           // vendor 30 min
        assertEquals(2743, b.deepSeconds)            // vendor 45 min
        assertEquals(21032, b.sleepSeconds)
        assertEquals(13717, b.lightSeconds)
        assertEquals(7315, b.remSeconds)
    }

    @Test
    fun stagesAddUpToDurationAndTimelineCoversNight() {
        for (rec in listOf(may14, may15)) {
            val n = decodeSleepNights(rec, 0, estimateRemSplit = true).single()
            assertEquals(n.durationSeconds.toInt(), n.awakeSeconds + n.sleepSeconds + n.deepSeconds)
            val last = n.timeline.last()
            assertEquals(n.durationSeconds.toInt(), last.offsetSeconds + last.durationSeconds)
        }
    }

    @Test
    fun withoutSplitLightAndRemAreCombined() {
        val n = decodeSleepNights(may14, 0, estimateRemSplit = false).single()
        assertEquals(19318, n.sleepSeconds)
        assertEquals(0, n.remSeconds)
        assertEquals(0, n.lightSeconds)
        assertTrue(n.timeline.none { it.stage == SleepStage.REM || it.stage == SleepStage.LIGHT })
    }

    @Test
    fun skipsPeriodsWhereWatchWasNotWorn() {
        assertTrue(decodeSleepNights(notWorn, 0).isEmpty())
        // Mixed into a body with a real night, only the night comes back.
        assertEquals(1, decodeSleepNights(notWorn + may14, 0).size)
    }
}
