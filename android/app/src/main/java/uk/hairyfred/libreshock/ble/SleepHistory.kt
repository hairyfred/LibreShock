package uk.hairyfred.libreshock.ble

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 *  Sleep tracking history protocol.
 *
 *  The watch stores past sleep sessions in flash and the phone reads them
 *  on demand via char 2002 (the "events" char in service 156e2000). Two
 *  query types observed:
 *    0x03 = sleep-stage records (~3-4KB each) — watch's own classifier output
 *    0x82 = general event log — alarm sets / BLE traffic / etc, not actigraphy
 *
 *  Request format (write to char 2002, 9 bytes; send twice for start+end):
 *      <query_type:1> <session_id:u24-LE> 00 <range:u32-LE>
 *  range=00000000 marks start, range=ffffffff marks end of fetch. session_id=0
 *  returns ALL records of that type concatenated; otherwise one session.
 *
 *  Response (delivered as notifications on the same characteristic):
 *      14-byte header: <op:1> 00 <id_echo:5> <count:u32-LE> <byte_count:u32-LE>
 *      then byte_count bytes of body.
 *
 *  For the "all sessions" body, each per-session record begins with:
 *      <sub_op:1> 03 <body_len:u16-LE> <session_id:u32-LE> <timestamp:u32-LE>
 *  sub_op is 0x3f for the first session and 0x7f for the rest. Timestamps
 *  are Unix epoch seconds UTC, anchored near each tracked sleep window.
 *
 *  Per-session body (decoded Nov 30 2026, mirrors libreshock.py): a flat
 *  stream of `<type:1> <n:1> <u16-LE> <n bytes>` records. Sleep periods are
 *  0x21 records: `<start:u32> <duration s:u16> <2 bytes> <activity byte per
 *  ~5 min>`. Stages are classified per 15-minute epoch (3 bytes summed):
 *  Deep < 10, Awake >= 200, REM 70..199, else Light. Deep/Awake match the
 *  vendor app on the reference nights; Light/REM is an approximation and
 *  stays opt-in. Periods that are mostly exact zeros are the watch lying
 *  off the wrist and are skipped.
 */

/** One stored sleep session on the watch. The body is opaque (raw bytes)
 *  until the inner TLV format is cracked. */
data class SleepSession(
    val sid: Int,
    /** Unix epoch seconds (UTC) — a checkpoint timestamp during the session,
     *  not necessarily bedtime or wake. Monotonic across stored sessions. */
    val timestampSeconds: Long,
    val body: ByteArray,
) {
    override fun equals(other: Any?): Boolean = other is SleepSession
        && sid == other.sid && timestampSeconds == other.timestampSeconds
    override fun hashCode(): Int = sid * 31 + timestampSeconds.toInt()
}

/** Parse the response from `ShockDevice.readSleepIndex()` into per-session
 *  metadata + raw bodies. Empty list on short / malformed input. */
fun parseSleepSessions(raw: ByteArray): List<SleepSession> {
    if (raw.size < 14) return emptyList()
    val sessions = mutableListOf<SleepSession>()
    var pos = 14  // skip the response header
    while (pos + 12 <= raw.size) {
        val op = raw[pos].toInt() and 0xFF
        val typeByte = raw[pos + 1].toInt() and 0xFF
        if ((op != 0x3f && op != 0x7f) || typeByte != 0x03) {
            pos += 1
            continue
        }
        val length = ((raw[pos + 2].toInt() and 0xFF) or
                     ((raw[pos + 3].toInt() and 0xFF) shl 8))
        val sid = ByteBuffer.wrap(raw, pos + 4, 4)
            .order(ByteOrder.LITTLE_ENDIAN).int
        val ts = ByteBuffer.wrap(raw, pos + 8, 4)
            .order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
        val bodyStart = pos + 12
        val bodyEnd = bodyStart + length
        if (bodyEnd > raw.size) break
        sessions.add(SleepSession(
            sid = sid,
            timestampSeconds = ts,
            body = raw.sliceArray(bodyStart until bodyEnd),
        ))
        pos = bodyEnd
    }
    return sessions
}

/** Build the 9-byte request payload for the sleep-history protocol. */
internal fun buildSleepRequest(queryType: Int, sessionId: Int, rangeEnd: Boolean): ByteArray {
    val out = ByteArray(9)
    out[0] = queryType.toByte()
    // session_id is a 3-byte little-endian field starting at offset 1
    out[1] = (sessionId and 0xFF).toByte()
    out[2] = ((sessionId shr 8) and 0xFF).toByte()
    out[3] = ((sessionId shr 16) and 0xFF).toByte()
    out[4] = 0x00
    val fill: Byte = if (rangeEnd) 0xff.toByte() else 0x00
    for (i in 5..8) out[i] = fill
    return out
}

// ---------- Per-night decoder ----------

private const val EPOCH_BYTES = 3                // 3 x ~5 min = 15-minute epoch
private const val EPOCH_DEEP_MAX = 10            // epoch sum < 10 -> Deep
private const val EPOCH_AWAKE_MIN = 200          // >= 200 -> Awake
private const val EPOCH_REM_MIN = 70             // 70..199 -> REM (split on)
private const val NOT_WORN_ZERO_FRACTION = 0.5   // >= half zero bytes -> not worn

/** A discrete stage label on the sleep chart. SLEEP is the combined
 *  Light+REM bucket emitted when the approximate split is off. */
enum class SleepStage { AWAKE, REM, LIGHT, SLEEP, DEEP }

/** One run of the same stage in the chronological timeline of a night. */
data class SleepTimelineEntry(
    /** Offset from bedtime in seconds (start of this run). */
    val offsetSeconds: Int,
    val durationSeconds: Int,
    val stage: SleepStage,
)

/** One sleep period (a 0x21 record). */
data class SleepNight(
    /** Unix epoch seconds (UTC). */
    val bedtimeSeconds: Long,
    val wakeTimeSeconds: Long,
    val awakeSeconds: Int,
    /** Combined Light + REM. Always populated. */
    val sleepSeconds: Int,
    val deepSeconds: Int,
    /** 0 unless [approximateSplit] is true. */
    val lightSeconds: Int = 0,
    val remSeconds: Int = 0,
    /** True if light/rem were estimated (opt-in). */
    val approximateSplit: Boolean = false,
    /** Per-run stage timeline in chronological order. */
    val timeline: List<SleepTimelineEntry> = emptyList(),
) {
    val durationSeconds: Long get() = wakeTimeSeconds - bedtimeSeconds
}

/** One `<type> <n> <u16> <n bytes>` record from a session body. */
internal class SleepRecord(val type: Int, val u16: Int, val data: ByteArray)

/** Split a session body into records. Mirrors libreshock.py's iter_sleep_records. */
internal fun sleepRecords(body: ByteArray): List<SleepRecord> {
    val out = mutableListOf<SleepRecord>()
    var p = 0
    while (p + 4 <= body.size) {
        val t = body[p].toInt() and 0xFF
        val n = body[p + 1].toInt() and 0xFF
        if (p + 4 + n > body.size) break
        val u16 = (body[p + 2].toInt() and 0xFF) or ((body[p + 3].toInt() and 0xFF) shl 8)
        out.add(SleepRecord(t, u16, body.copyOfRange(p + 4, p + 4 + n)))
        p += 4 + n
    }
    return out
}

/** True if the activity bytes look like the watch was off the wrist. */
internal fun sleepPeriodNotWorn(activity: ByteArray): Boolean {
    if (activity.isEmpty()) return true
    val zeros = activity.count { it.toInt() == 0 }
    return zeros.toDouble() / activity.size >= NOT_WORN_ZERO_FRACTION
}

/** Compress consecutive same-stage entries into one run. */
private fun compressRuns(entries: List<SleepTimelineEntry>): List<SleepTimelineEntry> {
    if (entries.isEmpty()) return entries
    val out = mutableListOf<SleepTimelineEntry>()
    var cur = entries[0]
    for (i in 1 until entries.size) {
        val e = entries[i]
        if (e.stage == cur.stage &&
            e.offsetSeconds == cur.offsetSeconds + cur.durationSeconds) {
            cur = cur.copy(durationSeconds = cur.durationSeconds + e.durationSeconds)
        } else {
            out.add(cur)
            cur = e
        }
    }
    out.add(cur)
    return out
}

/** Decode one sleep period. Stage totals add up to [durationSeconds].
 *  Mirrors libreshock.py's decode_sleep_period. */
internal fun decodeSleepPeriod(
    startSeconds: Long,
    durationSeconds: Int,
    activity: ByteArray,
    estimateRemSplit: Boolean,
): SleepNight {
    val secsPerByte = if (activity.isEmpty()) 0.0 else durationSeconds.toDouble() / activity.size
    var awake = 0.0; var rem = 0.0; var light = 0.0; var deep = 0.0
    val entries = mutableListOf<SleepTimelineEntry>()
    var offset = 0.0
    var i = 0
    while (i < activity.size) {
        val end = minOf(i + EPOCH_BYTES, activity.size)
        val n = end - i
        var sum = 0
        for (k in i until end) sum += activity[k].toInt() and 0xFF
        // Scale a trailing partial epoch up to a full epoch's worth.
        val total = sum.toDouble() * EPOCH_BYTES / n
        val secs = n * secsPerByte
        val stage = when {
            total < EPOCH_DEEP_MAX -> { deep += secs; SleepStage.DEEP }
            total >= EPOCH_AWAKE_MIN -> { awake += secs; SleepStage.AWAKE }
            total >= EPOCH_REM_MIN -> {
                rem += secs
                if (estimateRemSplit) SleepStage.REM else SleepStage.SLEEP
            }
            else -> {
                light += secs
                if (estimateRemSplit) SleepStage.LIGHT else SleepStage.SLEEP
            }
        }
        val startOff = Math.round(offset).toInt()
        offset += secs
        entries.add(SleepTimelineEntry(startOff, Math.round(offset).toInt() - startOff, stage))
        i = end
    }
    val sleepS = Math.round(rem + light).toInt()
    val remS = if (estimateRemSplit) Math.round(rem).toInt() else 0
    return SleepNight(
        bedtimeSeconds = startSeconds,
        wakeTimeSeconds = startSeconds + durationSeconds,
        awakeSeconds = Math.round(awake).toInt(),
        sleepSeconds = sleepS,
        deepSeconds = Math.round(deep).toInt(),
        lightSeconds = if (estimateRemSplit) sleepS - remS else 0,
        remSeconds = remS,
        approximateSplit = estimateRemSplit,
        timeline = compressRuns(entries),
    )
}

/** Decode a session body into its sleep periods (0x21 records), skipping
 *  periods where the watch wasn't worn. Mirrors libreshock.py's
 *  parse_sleep_session_body.
 *
 *  When [estimateRemSplit] is true, the Sleep band is split into Light +
 *  REM (approximate; the vendor app works this out on its servers).
 *  Resulting nights are marked `approximateSplit = true` so the UI can
 *  render an "≈" qualifier.
 */
@Suppress("UNUSED_PARAMETER")
fun decodeSleepNights(
    body: ByteArray,
    sessionTimestampSeconds: Long,
    estimateRemSplit: Boolean = false,
): List<SleepNight> =
    sleepRecords(body)
        .filter { it.type == 0x21 && it.data.size >= 9 }
        .mapNotNull { r ->
            val start = (r.data[0].toLong() and 0xFF) or
                ((r.data[1].toLong() and 0xFF) shl 8) or
                ((r.data[2].toLong() and 0xFF) shl 16) or
                ((r.data[3].toLong() and 0xFF) shl 24)
            val duration = (r.data[4].toInt() and 0xFF) or ((r.data[5].toInt() and 0xFF) shl 8)
            val activity = r.data.copyOfRange(8, r.data.size)
            if (sleepPeriodNotWorn(activity)) null
            else decodeSleepPeriod(start, duration, activity, estimateRemSplit)
        }
        .sortedBy { it.bedtimeSeconds }
