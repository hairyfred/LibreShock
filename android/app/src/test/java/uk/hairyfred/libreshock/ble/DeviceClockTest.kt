package uk.hairyfred.libreshock.ble

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** Same samples as libreshock.py's encode_device_time check. */
class DeviceClockTest {
    private val uk = ZoneId.of("Europe/London")
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test
    fun matchesVendorAppWriteInSummerTime() {
        // Captured vendor write: Sun 17 May 2026 11:10:03 BST.
        assertEquals("0310111700052604", hex(encodeDeviceTime(ZonedDateTime.of(2026, 5, 17, 11, 10, 3, 0, uk))))
    }

    @Test
    fun matchesWatchReadbackInWinterTime() {
        // Read back from a watch: Mon 30 Nov 2026 18:57:20 GMT.
        assertEquals("2057183001112600", hex(encodeDeviceTime(ZonedDateTime.of(2026, 11, 30, 18, 57, 20, 0, uk))))
    }

    @Test
    fun dstInfoMatchesVendorWriteBeforeAutumnChange() {
        // Vendor write in May: next change 25 Oct 2026 01:00 UTC, then UTC+0.
        val may = ZonedDateTime.of(2026, 5, 17, 11, 10, 0, 0, uk).toInstant()
        assertEquals("120d9054dd6a00", hex(encodeDstInfo(may, uk)!!))
    }

    @Test
    fun dstInfoMatchesVendorWriteBeforeSpringChange() {
        // Vendor write in Nov: next change 28 Mar 2027 01:00 UTC, then UTC+1.
        val nov = ZonedDateTime.of(2026, 11, 30, 12, 56, 0, 0, uk).toInstant()
        assertEquals("120d905ba86b04", hex(encodeDstInfo(nov, uk)!!))
    }

    @Test
    fun noDstInfoForZonesWithoutClockChanges() {
        assertEquals(null, encodeDstInfo(java.time.Instant.EPOCH, java.time.ZoneOffset.UTC))
    }
}
