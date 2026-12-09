package uk.hairyfred.libreshock.ble

/** Most pulses one instant vibrate/beep can ask for. */
const val MAX_ACTION_COUNT = 7

/**
 * Vibrate/beep trigger payload: `[0x80 | count, 1, intensity, on, off]`.
 *
 * The pulse count is the low 3 bits of byte 0: 0x81 = 1 pulse ... 0x87 = 7,
 * and the watch spaces the pulses itself. Verified on the watch Dec 9 2026
 * (0x82 -> 2, 0x83 -> 3, 0x85 -> 5, 0x87 -> 7, 0x8a -> 2, so bit 0x08 isn't
 * part of the count). Byte 1, the old "count" byte, and the on/off times are
 * ignored by the watch. Mirrors libreshock.py's encode_instant_action.
 */
fun encodeInstantAction(intensity: Int, count: Int = 1, onTime: Int = 22, offTime: Int = 22): ByteArray {
    require(count in 1..MAX_ACTION_COUNT) { "count must be 1-$MAX_ACTION_COUNT, got $count" }
    require(intensity in 0..100) { "intensity must be 0-100, got $intensity" }
    return byteArrayOf(
        (0x80 or count).toByte(), 1, intensity.toByte(), onTime.toByte(), offTime.toByte(),
    )
}
