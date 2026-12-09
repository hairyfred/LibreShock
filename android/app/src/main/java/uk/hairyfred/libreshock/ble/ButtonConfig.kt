package uk.hairyfred.libreshock.ble

/**
 * Decode one reply to the button read (`01 01` written to char 7001).
 *
 * The watch sends one notification per slot: `01 <slot> <binding>`, where
 * `<binding>` has the same layout [ButtonBinding.toPayload] writes, e.g.
 * `01 01 01 41 0c 64 16 16` = top short: vibrate x1 @ 100%. The count's 0x40
 * flag isn't always echoed (zap reads back `03 01 4f`), so only the low nibble
 * is used. Returns null for anything else, including binding types we don't
 * know. Mirrors libreshock.py's parse_button_binding.
 */
fun parseButtonBinding(data: ByteArray): Pair<ButtonSlot, ButtonBinding>? {
    if (data.size < 3 || data[0].toInt() != 0x01) return null
    val slot = ButtonSlot.entries.firstOrNull { it.id == data[1].toInt() } ?: return null
    val p = data.drop(3).map { it.toInt() and 0xFF }
    fun count(b: Int) = (b and 0x0F).takeIf { it > 0 } ?: 1
    val binding = when (data[2].toInt() and 0xFF) {
        0x01 -> if (p.size >= 3) ButtonBinding(ButtonAction.VIBRATE, count(p[0]), p[2]) else null
        0x02 -> if (p.size >= 3) ButtonBinding(ButtonAction.BEEP, count(p[0]), p[2]) else null
        0x03 -> if (p.size >= 2) ButtonBinding(ButtonAction.ZAP, count(p[0]), p[1]) else null
        0x11 -> when (p.getOrNull(2)) {
            1 -> ButtonBinding(ButtonAction.STOPWATCH)
            2 -> ButtonBinding(ButtonAction.TIMER)
            else -> null
        }
        0x13 -> ButtonBinding(ButtonAction.SLEEP_TRACKING)
        0xFF -> ButtonBinding(ButtonAction.DISABLED)
        else -> null
    } ?: return null
    return slot to binding
}

/**
 * Decode a button-press event from the watch's live events char (2002):
 * `05 <button><press>`, button 1=top, 2=middle, 4=lower; press 1=quick,
 * 3=long. Sent for every press, including slots bound to "Disabled" on the
 * watch. Verified Dec 9 2026. Mirrors libreshock.py's parse_button_press.
 */
fun parseButtonPress(data: ByteArray): ButtonSlot? {
    if (data.size != 2 || data[0].toInt() != 0x05) return null
    val b = data[1].toInt() and 0xFF
    val long = when (b and 0x0F) { 1 -> false; 3 -> true; else -> return null }
    return when (b shr 4) {
        1 -> if (long) ButtonSlot.TOP_LONG else ButtonSlot.TOP_SHORT
        2 -> if (long) ButtonSlot.MID_LONG else ButtonSlot.MID_SHORT
        4 -> if (long) ButtonSlot.LOWER_LONG else ButtonSlot.LOWER_SHORT
        else -> null
    }
}
