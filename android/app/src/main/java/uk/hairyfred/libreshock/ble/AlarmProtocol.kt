package uk.hairyfred.libreshock.ble

/**
 * Alarm protocol implementation for the BLE shock device.
 *
 * Mirrors libreshock.py's protocol builders byte-for-byte. Verified against
 * captured vendor app packets in scripts/verify_combos.py (Python) and
 * VerifyProtocolTest.kt (Kotlin).
 *
 * See CLAUDE.md for the full protocol reference.
 */

/** Alarm guarantor task ("wake-up task" in the vendor UI). Encoded as a bit
 *  in the AO byte of the alarm block. The vendor UI presents these as a
 *  single radio-button choice — only one is active at a time. */
enum class Guarantor(val aoBit: Int, val displayName: String) {
    NONE(0x01, "None"),
    JUMPING_JACKS(0x02, "Jumping Jacks"),
    QR_CODE(0x04, "QR code scan"),
    PUZZLE(0x80, "Puzzle unlock");

    companion object {
        /** Map an AO byte value back to a Guarantor. Falls back to NONE. */
        fun fromAo(ao: Int): Guarantor = values().firstOrNull { it.aoBit == ao } ?: NONE
    }
}

/** Additional wake-up feature flags. Each is an independent bit in either
 *  the SN byte or the AO byte; can be combined with any guarantor. */
internal const val SN_FLAG_SNOOZE_ZAP = 0x02
internal const val AO_FLAG_LIGHT_SLEEP = 0x08
internal const val AO_FLAG_ESCALATING = 0x20
internal const val AO_FLAG_SMART_ALARM = 0x40
internal val ES_DEFAULT_BODY = byteArrayOf(0x05)
internal val SM_DEFAULT_BODY = byteArrayOf(0x0f, 0x05, 0x06)

/** Weekday bitmask values for AlarmConfig.weekdays. */
object Weekday {
    const val SUNDAY = 0x01
    const val MONDAY = 0x02
    const val TUESDAY = 0x04
    const val WEDNESDAY = 0x08
    const val THURSDAY = 0x10
    const val FRIDAY = 0x20
    const val SATURDAY = 0x40
    const val WEEKDAYS = MONDAY or TUESDAY or WEDNESDAY or THURSDAY or FRIDAY
    const val WEEKENDS = SATURDAY or SUNDAY
    const val EVERYDAY = 0x7F
}

/** Configuration for a single stim (vibe, beep, or zap) in an alarm. */
data class AlarmAction(
    val enabled: Boolean = false,
    val count: Int = 5,
    val intensity: Int = 50,
)

/** Full alarm configuration. */
data class AlarmConfig(
    val hour: Int = 8,
    val minute: Int = 0,
    val name: String = "alarm",
    /** Day-of-week bitmask. 0 = one-shot today, [Weekday.EVERYDAY] = every day. */
    val weekdays: Int = Weekday.EVERYDAY,
    val snooze: Boolean = true,
    val enabled: Boolean = true,
    /** Seconds between successive stimuli within a single firing. */
    val stimulusInterval: Int = 15,
    val vibration: AlarmAction = AlarmAction(),
    val beep: AlarmAction = AlarmAction(),
    val zap: AlarmAction = AlarmAction(),
    /** Wake-up "guarantor" task that must be completed to stop the alarm. */
    val guarantor: Guarantor = Guarantor.NONE,
    /** Required reps for Guarantor.JUMPING_JACKS (1-20). Ignored otherwise. */
    val jumpingJacksCount: Int = 5,
    /** Zap when the user snoozes the alarm. Requires [snooze] = true to do
     *  anything; the vendor app keeps both bits in the SN byte. */
    val snoozeZap: Boolean = false,
    /** Watch monitors actigraphy and may fire up to 20 min early during
     *  detected light sleep. Phone-side schedules the early window. */
    val lightSleep: Boolean = false,
    /** Stim intensity ramps up over time until the user wakes or hits the cap. */
    val escalating: Boolean = false,
    /** After dismiss, watch re-arms if it detects no motion (~5 min default,
     *  ~30 min total per vendor description). */
    val smartAlarm: Boolean = false,
)

private const val MC_FLAG_ENABLED = 0x80
private const val MC_FLAG_VIBE = 0x01
private const val MC_FLAG_VIBE2 = 0x04
private const val PC_FLAG_ENABLED = 0x80
private const val PC_FLAG_BEEP = 0x01
private const val PC_FLAG_BEEP2 = 0x04
private const val ZC_FLAG_ENABLED = 0x80

private val DEFAULT_PROFILE = "Single 1".toByteArray(Charsets.UTF_8)

/** CRC-16/CCITT-FALSE: poly=0x1021, init=0xFFFF, no reflect. */
internal fun crc16Ccitt(data: ByteArray): Int {
    var crc = 0xFFFF
    for (byte in data) {
        crc = crc xor ((byte.toInt() and 0xFF) shl 8)
        repeat(8) {
            crc = if (crc and 0x8000 != 0) {
                ((crc shl 1) xor 0x1021) and 0xFFFF
            } else {
                (crc shl 1) and 0xFFFF
            }
        }
    }
    return crc
}

const val MAX_SERIES_COPIES = 10

/** [copies] copies of [alarm] spaced [minutesApart] after it. Mirrors
 *  libreshock.py's duplicate_alarm_series.
 *
 *  E.g. a 06:45 alarm with copies = 3, minutesApart = 5 gives 06:50, 06:55
 *  and 07:00. Everything except the time is copied. If a copy lands past
 *  midnight, a repeating alarm's day mask moves forward a day, so a
 *  Mon 23:55 alarm copied to 00:05 fires early Tuesday. One-shot alarms
 *  (mask 0) stay one-shot. */
fun duplicateAlarmSeries(alarm: AlarmConfig, copies: Int, minutesApart: Int): List<AlarmConfig> {
    require(copies in 1..MAX_SERIES_COPIES) { "copies must be 1-$MAX_SERIES_COPIES" }
    require(minutesApart in 1..720) { "minutes apart must be 1-720" }
    val start = alarm.hour * 60 + alarm.minute
    return (1..copies).map { i ->
        val total = start + i * minutesApart
        val daysOn = (total / 1440) % 7
        var mask = alarm.weekdays and 0x7F
        if (daysOn != 0 && mask != 0) {
            mask = ((mask shl daysOn) or (mask ushr (7 - daysOn))) and 0x7F
        }
        alarm.copy(hour = (total % 1440) / 60, minute = total % 60, weekdays = mask)
    }
}

/** Return the complete AH frame at the start of [buf] if it's all there and
 *  well-formed, else null. Mirrors libreshock.py's alarm_reply_frame.
 *
 *  Frame layout: `AH <len:u16-LE> <crc:u16-LE> AP-TLV HA-TLV*`, total size
 *  `len + 4`. "Well-formed" means the AP block and the HA alarm blocks fill
 *  the frame exactly. Used to tell a complete alarm-query reply from a
 *  truncated one. A truncated reply must never be treated as the alarm
 *  list, because saving would then rewrite the table without the alarms we
 *  missed.
 *
 *  The CRC is deliberately NOT checked. When a one-shot alarm fires, the
 *  watch clears its TM armed bit in place without updating the stored CRC,
 *  so any watch with a fired one-shot returns a stale CRC (confirmed on
 *  hardware Nov 2026). */
fun alarmReplyFrame(buf: ByteArray): ByteArray? {
    if (buf.size < 6 || buf[0] != 'A'.code.toByte() || buf[1] != 'H'.code.toByte()) return null
    val total = u16LeAt(buf, 2) + 4
    if (buf.size < total) return null
    val frame = buf.copyOfRange(0, total)
    var pos = 6
    var first = true
    while (pos < total) {
        if (pos + 4 > total) return null
        val expected = if (first) "AP" else "HA"
        if (frame[pos].toInt().toChar() != expected[0] ||
            frame[pos + 1].toInt().toChar() != expected[1]) return null
        pos += 4 + u16LeAt(frame, pos + 2)
        first = false
    }
    return if (pos == total && !first) frame else null
}

private fun intToBcd(value: Int): Int = ((value / 10) shl 4) or (value % 10)

private fun bcdToInt(value: Int): Int = ((value shr 4) * 10) + (value and 0x0F)

private fun u16Le(value: Int): ByteArray =
    byteArrayOf((value and 0xFF).toByte(), ((value shr 8) and 0xFF).toByte())

/** Build a TLV (Tag + 2-byte LE length + data) block. */
private fun tlv(tag: String, data: ByteArray): ByteArray {
    val tagBytes = tag.toByteArray(Charsets.US_ASCII)
    require(tagBytes.size == 2) { "TLV tag must be 2 ASCII chars, got '$tag'" }
    return tagBytes + u16Le(data.size) + data
}

private fun buildMcBlock(config: AlarmConfig): ByteArray {
    // Inner MC: [flags, count=0x0c, intensity, 0xfa, 0xfa]
    val flags = MC_FLAG_ENABLED or MC_FLAG_VIBE or MC_FLAG_VIBE2
    return tlv("MC", byteArrayOf(
        flags.toByte(),
        0x0c,
        config.vibration.intensity.toByte(),
        0xfa.toByte(),
        0xfa.toByte(),
    ))
}

private fun buildPcBlock(config: AlarmConfig): ByteArray {
    val flags = PC_FLAG_ENABLED or PC_FLAG_BEEP or PC_FLAG_BEEP2
    return tlv("PC", byteArrayOf(
        flags.toByte(),
        0x0c,
        config.beep.intensity.toByte(),
        0xfa.toByte(),
        0xfa.toByte(),
    ))
}

private fun buildZcBlock(config: AlarmConfig): ByteArray {
    val count = config.zap.count.coerceIn(1, 15)
    val flags = ZC_FLAG_ENABLED or count
    return tlv("ZC", byteArrayOf(flags.toByte(), config.zap.intensity.toByte()))
}

/**
 * Build a single alarm block: `HA + length(2 LE) + content`.
 *
 * The third byte of the resulting block varies with content size — when
 * printable it appears as 'C', 'P', '9', '6', 'F' etc. in hex dumps. These
 * are NOT tag types; they're just the low byte of the length field.
 */
internal fun buildAlarmBlock(config: AlarmConfig, alarmId: Int): ByteArray {
    val nameBytes = config.name.toByteArray(Charsets.UTF_8).take(20).toByteArray()
    val an = tlv("AN", nameBytes)

    // TM: [0x00, minute_bcd, hour_bcd, flag|day_mask]. High bit 0x80 marks armed.
    // When config.enabled is false we clear that bit — the watch fires based
    // on the TM armed bit, NOT the AO byte, so leaving 0x80 set caused
    // disabled alarms to still trigger.
    val dayMask = config.weekdays and 0x7F
    val tmFlag = if (config.enabled) 0x80 else 0x00
    val tm = tlv("TM", byteArrayOf(
        0x00,
        intToBcd(config.minute).toByte(),
        intToBcd(config.hour).toByte(),
        (tmFlag or dayMask).toByte(),
    ))

    // WD is a device constant in all observed vendor packets.
    val wd = tlv("WD", byteArrayOf(0x1E))
    val wi = tlv("WI", u16Le(config.stimulusInterval))
    // SN is a 2-bit field: bit 0 = snooze enabled, bit 1 = Snooze Zap.
    // Snooze Zap requires snooze enabled to fire — we mirror the vendor app
    // and only set bit 1 when bit 0 is also set.
    var snValue = 0
    if (config.snooze) {
        snValue = snValue or 0x01
        if (config.snoozeZap) snValue = snValue or SN_FLAG_SNOOZE_ZAP
    }
    val sn = tlv("SN", byteArrayOf(snValue.toByte()))
    // AO encodes the armed/guarantor bits plus the additional wake-up feature
    // flags. Disabled alarms send 0x00.
    val aoValue = if (config.enabled) {
        var v = config.guarantor.aoBit
        if (config.lightSleep) v = v or AO_FLAG_LIGHT_SLEEP
        if (config.escalating) v = v or AO_FLAG_ESCALATING
        if (config.smartAlarm) v = v or AO_FLAG_SMART_ALARM
        v
    } else 0x00
    val ao = tlv("AO", byteArrayOf(aoValue.toByte()))
    val id = tlv("ID", u16Le(alarmId))

    var content = an + tm + wd + wi + sn + ao
    // Jumping Jacks adds a JL TLV (rep count) between AO and MH. Vendor app
    // caps the slider at 20 reps.
    if (config.enabled && config.guarantor == Guarantor.JUMPING_JACKS) {
        val reps = config.jumpingJacksCount.coerceIn(1, 20)
        content += tlv("JL", byteArrayOf(reps.toByte()))
    }
    // Escalating Alarm + Smart Alarm each emit a TLV with a hardcoded body
    // (the vendor app exposes no sliders for either). Order vs JL is
    // unobserved in captures; mirroring Python's order here.
    if (config.enabled && config.escalating) content += tlv("ES", ES_DEFAULT_BODY)
    if (config.enabled && config.smartAlarm) content += tlv("SM", SM_DEFAULT_BODY)
    if (config.vibration.enabled) content += tlv("MH", buildMcBlock(config))
    if (config.beep.enabled) content += tlv("PH", buildPcBlock(config))
    if (config.zap.enabled) content += tlv("ZH", buildZcBlock(config))
    content += id

    return "HA".toByteArray(Charsets.US_ASCII) + u16Le(content.size) + content
}

/** Build a complete alarm packet wrapped in the AH/AP envelope with CRC-16. */
fun buildAlarmPacket(
    alarms: List<AlarmConfig>,
    profile: ByteArray = DEFAULT_PROFILE,
): ByteArray {
    val ap = "AP".toByteArray(Charsets.US_ASCII) + u16Le(profile.size) + profile
    var content = ap
    alarms.forEachIndexed { i, cfg ->
        content += buildAlarmBlock(cfg, alarmId = i + 1)
    }

    val header = "AH".toByteArray(Charsets.US_ASCII)
    val length = content.size + 2
    val pktForCrc = header + u16Le(length) + byteArrayOf(0x00, 0x00) + content
    val crc = crc16Ccitt(pktForCrc)
    return header + u16Le(length) + u16Le(crc) + content
}

/** CTRL char commands (write to characteristic 5001). */
object CtrlCommand {
    fun enterWriteMode(profile: ByteArray = DEFAULT_PROFILE): ByteArray =
        byteArrayOf(0x01, 0x00) + profile

    fun exitWriteMode(profile: ByteArray = DEFAULT_PROFILE): ByteArray =
        byteArrayOf(0x00, 0x00) + profile

    fun queryAlarms(profile: ByteArray = DEFAULT_PROFILE): ByteArray =
        byteArrayOf(0x06, 0x00) + profile

    /** Stop a currently-firing alarm. No profile name. */
    val STOP_ALARM = byteArrayOf(0x02, 0x00)

    /** Snooze a currently-firing alarm. No profile name. */
    val SNOOZE_ALARM = byteArrayOf(0x03, 0x01)
}

/** Notification opcodes on the alarm-notify characteristic (5003). */
object NotifyOpcode {
    /** Watch reports an alarm is firing. Format: [0x54, 0x00, alarm_id, 0x00]. */
    const val ALARM_FIRING = 0x54

    /** Watch confirms snooze handled. Format: [0x55, 0x00, alarm_id, 0x00]. */
    const val SNOOZE_OK = 0x55

    /** Watch confirms stop handled / generic write-OK. Format: [0x56, 0x00, alarm_id, 0x00]. */
    const val STOP_OK = 0x56
}

/** Parse an alarm-notify event from the watch. Returns null for unknown opcodes. */
data class NotifyEvent(val opcode: Int, val alarmId: Int)

fun parseNotifyEvent(data: ByteArray): NotifyEvent? {
    if (data.size < 4) return null
    val op = data[0].toInt() and 0xFF
    val id = data[2].toInt() and 0xFF
    return when (op) {
        NotifyOpcode.ALARM_FIRING, NotifyOpcode.SNOOZE_OK, NotifyOpcode.STOP_OK -> NotifyEvent(op, id)
        else -> null
    }
}

/** Parse a list-alarms response into AlarmConfigs. Mirrors Python's list_alarms. */
fun parseAlarms(raw: ByteArray): List<AlarmConfig> =
    parseAlarmDiagnostics(raw).map { it.config }

/** One alarm parsed from the watch with the raw armed-state bytes
 *  preserved. Used by the Validate flow to surface internal-consistency
 *  bugs (e.g. an alarm with TM-byte-3 bit 0x80 set but AO = 0, which the
 *  watch fires on despite our parser/UI saying it's disabled). */
data class AlarmDiagnostic(
    val config: AlarmConfig,
    val tmFlagByte: Int,
    val aoByte: Int,
) {
    val warnings: List<String> get() {
        val out = mutableListOf<String>()
        val tmArmed = (tmFlagByte and 0x80) != 0
        val aoArmed = aoByte != 0
        if (tmArmed && !aoArmed) {
            out += "TM byte 3 says armed (0x80 set) but AO = 0. The watch " +
                "will fire this alarm even though the app shows it as " +
                "disabled. Toggle the alarm off and on again to re-encode."
        } else if (aoArmed && !tmArmed) {
            out += "AO byte says armed but TM byte 3 bit 0x80 is clear. " +
                "The watch may not fire this alarm even though the app " +
                "shows it as enabled. Toggle the alarm off and on again " +
                "to re-encode."
        }
        return out
    }
}

/** One issue found by the Validate flow, attached to a particular alarm
 *  (1-based for display) or to the whole list (alarmIndex = 0). */
data class AlarmValidationIssue(val alarmIndex: Int, val message: String)

/** Combine internal-consistency warnings (raw armed-state bytes) with a
 *  field-by-field diff against the app's expected state. Pass `expected =
 *  null` to skip the diff and only return raw-byte warnings (useful when
 *  the app has no prior alarm state to compare). */
fun computeAlarmValidationIssues(
    fresh: List<AlarmDiagnostic>,
    expected: List<AlarmConfig>?,
): List<AlarmValidationIssue> {
    val out = mutableListOf<AlarmValidationIssue>()
    fresh.forEachIndexed { i, d ->
        for (w in d.warnings) out += AlarmValidationIssue(i + 1, w)
    }
    if (expected != null) {
        if (fresh.size != expected.size) {
            out += AlarmValidationIssue(
                alarmIndex = 0,
                message = "Alarm count mismatch: app shows ${expected.size}, " +
                    "watch has ${fresh.size}.",
            )
        }
        val n = minOf(fresh.size, expected.size)
        for (i in 0 until n) {
            val e = expected[i]
            val w = fresh[i].config
            if (e.enabled != w.enabled)
                out += AlarmValidationIssue(i + 1,
                    "enabled: app=${e.enabled} watch=${w.enabled}")
            if (e.hour != w.hour || e.minute != w.minute)
                out += AlarmValidationIssue(i + 1, String.format(
                    "time: app=%02d:%02d watch=%02d:%02d",
                    e.hour, e.minute, w.hour, w.minute))
            if (e.weekdays != w.weekdays)
                out += AlarmValidationIssue(i + 1, String.format(
                    "weekdays: app=0x%02x watch=0x%02x", e.weekdays, w.weekdays))
            if (e.snooze != w.snooze)
                out += AlarmValidationIssue(i + 1,
                    "snooze: app=${e.snooze} watch=${w.snooze}")
            if (e.snoozeZap != w.snoozeZap)
                out += AlarmValidationIssue(i + 1,
                    "snoozeZap: app=${e.snoozeZap} watch=${w.snoozeZap}")
            if (e.lightSleep != w.lightSleep)
                out += AlarmValidationIssue(i + 1,
                    "lightSleep: app=${e.lightSleep} watch=${w.lightSleep}")
            if (e.escalating != w.escalating)
                out += AlarmValidationIssue(i + 1,
                    "escalating: app=${e.escalating} watch=${w.escalating}")
            if (e.smartAlarm != w.smartAlarm)
                out += AlarmValidationIssue(i + 1,
                    "smartAlarm: app=${e.smartAlarm} watch=${w.smartAlarm}")
            if (e.guarantor != w.guarantor)
                out += AlarmValidationIssue(i + 1,
                    "guarantor: app=${e.guarantor} watch=${w.guarantor}")
            if (e.vibration.enabled != w.vibration.enabled)
                out += AlarmValidationIssue(i + 1,
                    "vibration: app=${e.vibration.enabled} watch=${w.vibration.enabled}")
            if (e.beep.enabled != w.beep.enabled)
                out += AlarmValidationIssue(i + 1,
                    "beep: app=${e.beep.enabled} watch=${w.beep.enabled}")
            if (e.zap.enabled != w.zap.enabled)
                out += AlarmValidationIssue(i + 1,
                    "zap: app=${e.zap.enabled} watch=${w.zap.enabled}")
        }
    }
    return out
}

fun parseAlarmDiagnostics(raw: ByteArray): List<AlarmDiagnostic> {
    var pos = 0
    // Skip the AH/length/crc header if present
    if (raw.size >= 6 && raw[0].toInt().toChar() == 'A' && raw[1].toInt().toChar() == 'H') {
        pos = 6
    }
    // Skip past the AP profile TLV if present
    val apPos = indexOfTag(raw, "AP", pos)
    if (apPos >= 0 && apPos + 4 <= raw.size) {
        val apLen = u16LeAt(raw, apPos + 2)
        pos = apPos + 4 + apLen
    }

    val out = mutableListOf<AlarmDiagnostic>()
    while (pos + 4 <= raw.size) {
        if (raw[pos].toInt().toChar() != 'H' || raw[pos + 1].toInt().toChar() != 'A') {
            pos++
            continue
        }
        val contentLen = u16LeAt(raw, pos + 2)
        val blockStart = pos + 4
        val blockEnd = blockStart + contentLen
        if (blockEnd > raw.size) break
        parseAlarmBlockWithDiagnostics(raw, blockStart, blockEnd)?.let { out.add(it) }
        pos = blockEnd
    }
    return out
}

private fun parseAlarmBlockWithDiagnostics(
    buf: ByteArray, start: Int, end: Int,
): AlarmDiagnostic? {
    var name = "alarm"
    var hour = 0
    var minute = 0
    var dayMask = 0
    var tmFlagByte = 0
    var aoByte = 0
    var stimulusInterval = 15
    var snooze = true
    var enabled = true
    var vibeIntensity = 0
    var beepIntensity = 0
    var zapIntensity = 0
    var zapCount = 1
    var hasVibe = false
    var hasBeep = false
    var hasZap = false
    var guarantor = Guarantor.NONE
    var jumpingJacksCount = 5
    var snoozeZap = false
    var lightSleep = false
    var escalating = false
    var smartAlarm = false

    var p = start
    while (p + 4 <= end) {
        val tag = String(buf, p, 2, Charsets.US_ASCII)
        val len = u16LeAt(buf, p + 2)
        val valStart = p + 4
        val valEnd = valStart + len
        if (valEnd > end) break

        when (tag) {
            "AN" -> name = String(buf, valStart, len, Charsets.UTF_8)
            "TM" -> if (len == 4) {
                minute = bcdToInt(buf[valStart + 1].toInt() and 0xFF)
                hour = bcdToInt(buf[valStart + 2].toInt() and 0xFF)
                tmFlagByte = buf[valStart + 3].toInt() and 0xFF
                dayMask = tmFlagByte and 0x7F
            }
            "WI" -> if (len == 2) stimulusInterval = u16LeAt(buf, valStart)
            "SN" -> if (len >= 1) {
                val snByte = buf[valStart].toInt() and 0xFF
                snooze = (snByte and 0x01) != 0
                snoozeZap = (snByte and SN_FLAG_SNOOZE_ZAP) != 0
            }
            "AO" -> if (len >= 1) {
                aoByte = buf[valStart].toInt() and 0xFF
                enabled = aoByte != 0
                lightSleep = (aoByte and AO_FLAG_LIGHT_SLEEP) != 0
                escalating = (aoByte and AO_FLAG_ESCALATING) != 0
                smartAlarm = (aoByte and AO_FLAG_SMART_ALARM) != 0
                val guarantorBits = aoByte and
                    (AO_FLAG_LIGHT_SLEEP or AO_FLAG_ESCALATING or AO_FLAG_SMART_ALARM).inv()
                guarantor = if (guarantorBits == 0) Guarantor.NONE
                            else Guarantor.fromAo(guarantorBits and 0xFF)
            }
            "JL" -> if (len >= 1) jumpingJacksCount = buf[valStart].toInt() and 0xFF
            "MH" -> findTagWithin(buf, valStart, valEnd, "MC")?.let { (vs, _) ->
                if (vs + 2 < end) {
                    hasVibe = true
                    vibeIntensity = buf[vs + 2].toInt() and 0xFF
                }
            }
            "PH" -> findTagWithin(buf, valStart, valEnd, "PC")?.let { (vs, _) ->
                if (vs + 2 < end) {
                    hasBeep = true
                    beepIntensity = buf[vs + 2].toInt() and 0xFF
                }
            }
            "ZH" -> findTagWithin(buf, valStart, valEnd, "ZC")?.let { (vs, _) ->
                if (vs + 1 < end) {
                    val flags = buf[vs].toInt() and 0xFF
                    hasZap = true
                    zapCount = (flags and 0x0F).coerceAtLeast(1)
                    zapIntensity = buf[vs + 1].toInt() and 0xFF
                }
            }
        }
        p = valEnd
    }

    // The watch fires an alarm only while TM byte 3 bit 0x80 is set, and it
    // clears that bit (leaving AO alone) when a one-shot alarm has rung.
    // Reading "on" from AO alone showed rung one-shots as still on, and the
    // next save re-armed them, so they rang again the following day
    // (Dec 30 2026). On = both say so. Mirrors libreshock.py.
    if (tmFlagByte and 0x80 == 0) enabled = false

    val config = AlarmConfig(
        hour = hour, minute = minute, name = name,
        weekdays = dayMask, snooze = snooze, enabled = enabled,
        stimulusInterval = stimulusInterval,
        vibration = if (hasVibe) AlarmAction(enabled = true, count = 5, intensity = vibeIntensity)
                    else AlarmAction(enabled = false),
        beep = if (hasBeep) AlarmAction(enabled = true, count = 5, intensity = beepIntensity)
               else AlarmAction(enabled = false),
        zap = if (hasZap) AlarmAction(enabled = true, count = zapCount, intensity = zapIntensity)
              else AlarmAction(enabled = false),
        guarantor = guarantor,
        jumpingJacksCount = jumpingJacksCount,
        snoozeZap = snoozeZap,
        lightSleep = lightSleep,
        escalating = escalating,
        smartAlarm = smartAlarm,
    )
    return AlarmDiagnostic(config = config, tmFlagByte = tmFlagByte, aoByte = aoByte)
}

private fun u16LeAt(buf: ByteArray, offset: Int): Int =
    (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

private fun indexOfTag(buf: ByteArray, tag: String, from: Int): Int {
    val a = tag[0].code.toByte()
    val b = tag[1].code.toByte()
    for (i in from..buf.size - 2) {
        if (buf[i] == a && buf[i + 1] == b) return i
    }
    return -1
}

/** Find a 2-char tag within [start, end) and return (value-start, value-end). */
private fun findTagWithin(buf: ByteArray, start: Int, end: Int, tag: String): Pair<Int, Int>? {
    val a = tag[0].code.toByte()
    val b = tag[1].code.toByte()
    var i = start
    while (i + 4 <= end) {
        if (buf[i] == a && buf[i + 1] == b) {
            val len = u16LeAt(buf, i + 2)
            val valStart = i + 4
            val valEnd = valStart + len
            if (valEnd <= end) return valStart to valEnd
        }
        i++
    }
    return null
}
