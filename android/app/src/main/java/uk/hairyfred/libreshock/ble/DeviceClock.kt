package uk.hairyfred.libreshock.ble

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * The 8-byte clock value for char 1005, as the vendor app writes it on
 * every connect. Mirrors libreshock.py's encode_device_time:
 *
 *     [sec, min, hour, day, weekday, month, year-2000, utc_offset]
 *
 * Date/time fields are BCD local time, weekday is 0=Sunday..6=Saturday,
 * utc_offset is the local UTC offset in 15-minute steps (UK: 00 in winter,
 * 04 in summer). Negative offsets are unverified and sent as a signed byte.
 *
 * The watch runs alarms off this clock. If it's wrong (e.g. after the
 * battery ran flat) alarms ring at the wrong time or not at all.
 */
fun encodeDeviceTime(now: ZonedDateTime = ZonedDateTime.now()): ByteArray {
    fun bcd(v: Int) = (((v / 10) shl 4) or (v % 10)).toByte()
    val quarters = now.offset.totalSeconds.floorDiv(900)
    val weekday = now.dayOfWeek.value % 7   // java Mon=1..Sun=7 -> watch Sun=0
    return byteArrayOf(
        bcd(now.second), bcd(now.minute), bcd(now.hour), bcd(now.dayOfMonth),
        weekday.toByte(), bcd(now.monthValue), bcd(now.year % 100), quarters.toByte(),
    )
}

/**
 * The clock-change message for char 7001, as the vendor app sends it on
 * every connect: `12 0d <next change: u32 unix UTC> <UTC offset after it,
 * 15-minute steps>`. Lets the watch move its own clock at daylight saving
 * changes. Mirrors libreshock.py's encode_dst_info. Null if [zone] has no
 * upcoming clock change (vendor behaviour there is unknown, so nothing is
 * sent).
 */
fun encodeDstInfo(
    now: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
): ByteArray? {
    val change = zone.rules.nextTransition(now) ?: return null
    val whenSec = change.instant.epochSecond
    val quarters = change.offsetAfter.totalSeconds.floorDiv(900)
    return byteArrayOf(
        0x12, 0x0D,
        (whenSec and 0xFF).toByte(), ((whenSec shr 8) and 0xFF).toByte(),
        ((whenSec shr 16) and 0xFF).toByte(), ((whenSec shr 24) and 0xFF).toByte(),
        quarters.toByte(),
    )
}
