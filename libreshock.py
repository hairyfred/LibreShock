"""
LibreShock - Open Source BLE Shock Device Controller
Controls BLE shock/vibration wearables without vendor apps

Protocol reverse-engineered January 2026
https://github.com/XD/LibreShock
"""

import asyncio
import datetime
import json
import os
import argparse
import struct
import subprocess
import time
import copy
from dataclasses import dataclass, field
from typing import Dict, List, Optional, Tuple
from bleak import BleakScanner, BleakClient


# Alarm guarantor task ("wake-up task" in the vendor UI). Encoded as a bit
# in the AO byte of the alarm block:
#   AO=0x01: armed, no task
#   AO=0x02: Jumping Jacks (also adds a JL TLV holding the rep count)
#   AO=0x04: QR code scan
#   AO=0x80: Puzzle unlock
# These appear to be bit flags, but the vendor UI presents them as a single
# radio-button choice — only one can be active at a time.
class Guarantor:
    NONE = 0x01
    JUMPING_JACKS = 0x02
    QR_CODE = 0x04
    PUZZLE = 0x80


# Additional wake-up features. Each is an independent bit in either the SN
# byte or the AO byte. Two of them (Escalating + Smart Alarm) also emit a
# new TLV with the watch's hardcoded default config block (no UI exposes
# the byte values, so they're always the same).
SN_FLAG_SNOOZE_ZAP = 0x02
AO_FLAG_LIGHT_SLEEP = 0x08
AO_FLAG_ESCALATING = 0x20
AO_FLAG_SMART_ALARM = 0x40

# Hardcoded default ES / SM TLV bodies the vendor app writes — same bytes
# regardless of UI state because neither feature exposes any sliders.
ES_DEFAULT_BODY = bytes([0x05])
SM_DEFAULT_BODY = bytes([0x0f, 0x05, 0x06])


# Weekday constants for alarm repeat days
class Weekday:
    SUNDAY = 0x01
    MONDAY = 0x02
    TUESDAY = 0x04
    WEDNESDAY = 0x08
    THURSDAY = 0x10
    FRIDAY = 0x20
    SATURDAY = 0x40
    WEEKDAYS = MONDAY | TUESDAY | WEDNESDAY | THURSDAY | FRIDAY  # 0x3E
    WEEKENDS = SATURDAY | SUNDAY  # 0x41
    EVERYDAY = 0x7F


@dataclass
class AlarmAction:
    """Configuration for a single alarm action (vibe, beep, or zap)"""
    enabled: bool = True
    count: int = 5
    intensity: int = 50  # 0-100 (zap can go higher per screenshot)


@dataclass
class AlarmConfig:
    """Full alarm configuration matching vendor app features"""
    hour: int = 8
    minute: int = 0
    name: str = "alarm"
    weekdays: int = Weekday.EVERYDAY  # Bitmask of days to repeat
    snooze: bool = True
    enabled: bool = True
    stimulus_interval: int = 15  # Seconds between triggers

    # Action configurations
    vibration: AlarmAction = field(default_factory=lambda: AlarmAction(enabled=True, count=5, intensity=50))
    beep: AlarmAction = field(default_factory=lambda: AlarmAction(enabled=True, count=5, intensity=50))
    zap: AlarmAction = field(default_factory=lambda: AlarmAction(enabled=True, count=5, intensity=50))

    # Wake-up "guarantor" task that must be completed to stop the alarm.
    # See Guarantor enum for values.
    guarantor: int = Guarantor.NONE
    # Required jumps for the Jumping Jacks guarantor (1-N). Ignored for
    # other guarantor types.
    jumping_jacks_count: int = 1

    # "Additional wake-up features" from the vendor app — independent
    # flags that can each be on or off alongside any guarantor.
    snooze_zap: bool = False   # zap when user snoozes
    light_sleep: bool = False  # fire up to 20 min early when actigraphy detects light sleep
    escalating: bool = False   # ramp stim intensity until the user wakes
    smart_alarm: bool = False  # re-arm if no motion 5 min after dismiss (30 min total)

    def weekday_names(self) -> List[str]:
        """Return list of day names this alarm repeats on"""
        days = []
        day_map = [
            (Weekday.SUNDAY, "Sun"), (Weekday.MONDAY, "Mon"), (Weekday.TUESDAY, "Tue"),
            (Weekday.WEDNESDAY, "Wed"), (Weekday.THURSDAY, "Thu"),
            (Weekday.FRIDAY, "Fri"), (Weekday.SATURDAY, "Sat")
        ]
        for mask, name in day_map:
            if self.weekdays & mask:
                days.append(name)
        return days

# Timer & Stopwatch config. The watch's "Timer & Stopwatch" screen lets the
# user pick a mode (countdown timer with fixed duration, or open-ended
# stopwatch), then attach one or more recurring stim intervals. The config
# is written to the same characteristic as button rebinding (char 7001) but
# with opcode 0x22.
class TnsMode:
    TIMER = 0x12      # countdown for a fixed duration
    STOPWATCH = 0x13  # open-ended counter

# Timer/Stopwatch stim classes — same numbering as the per-button action
# classes (1=vibrate, 2=beep, 3=zap).
class TnsStim:
    VIBE = 0x01
    BEEP = 0x02
    ZAP = 0x03


@dataclass
class TnsInterval:
    """A single recurring stim during a Timer/Stopwatch run.

    The watch's per-interval intensity is clamped to a much narrower
    internal range (0x21–0x34) than the 0-100 used elsewhere, presumably
    as a safety cap since intervals can fire every second. The
    [intensity] field on this class is the user-facing 0-100; the
    encoder maps it onto the watch's range.
    """
    stim: int = TnsStim.ZAP
    intensity: int = 50  # 0-100, mapped onto 0x21..0x34 on the wire
    every_seconds: int = 5  # repeat interval, max 65535 (~18 hours)


@dataclass
class TnsConfig:
    """Timer & Stopwatch configuration. Has a single shared list of
    intervals; the vendor app only lets you have one stim per `every_seconds`
    value (i.e. you can have a Zap every 5s and a Beep every 10s, but not
    two stims both on the every-5s slot)."""
    mode: int = TnsMode.STOPWATCH
    duration_seconds: int = 0  # Timer countdown duration; ignored when mode=STOPWATCH
    intervals: List[TnsInterval] = field(default_factory=list)


# Watch's intensity range for Timer/Stopwatch intervals (vendor-app-imposed
# safety cap; outside this range the watch ignores the byte).
TNS_INTENSITY_MIN = 0x21  # 33 — corresponds to 0% on the slider
TNS_INTENSITY_MAX = 0x34  # 52 — corresponds to 100%
TNS_INTENSITY_RANGE = TNS_INTENSITY_MAX - TNS_INTENSITY_MIN  # 19


def tns_intensity_to_byte(percent: int) -> int:
    """Map a 0-100 user-facing intensity onto the watch's 0x21-0x34 byte.

    Vendor app uses integer truncation, not rounding — verified
    byte-exact for 0/50/75/100% (the only values we've captured).
    """
    p = max(0, min(100, percent))
    return TNS_INTENSITY_MIN + (p * TNS_INTENSITY_RANGE) // 100


def tns_intensity_from_byte(byte_val: int) -> int:
    """Inverse of tns_intensity_to_byte. Returns 0-100.

    Several percents share each byte, so prefer the 10% step (what the
    sliders use) that encodes to it: 0x2a reads back as 50%, not 48%.
    """
    for pct in range(0, 101, 10):
        if tns_intensity_to_byte(pct) == byte_val:
            return pct
    clamped = max(TNS_INTENSITY_MIN, min(TNS_INTENSITY_MAX, byte_val))
    # Round up so the parsed percent re-encodes to the same byte.
    return ((clamped - TNS_INTENSITY_MIN) * 100 + TNS_INTENSITY_RANGE - 1) // TNS_INTENSITY_RANGE


def build_tns_config(config: TnsConfig) -> bytes:
    """Build the BLE write payload for a Timer/Stopwatch config.

    Layout (full packet sent to char 7001):
      22 <body_len:u16-LE> <body> 00

      body = <mode:1> f5 02 01 <duration:1> f0
             <indicator:1> <intervals_data>

    Each interval is 3 bytes: <stim_class> <intensity_byte> <every_seconds:u8>.
    When multiple intervals are present they're joined with a `0x00`
    separator (so the watch can scan stim by stim). The indicator byte
    equals 1 + len(intervals_data) — effectively the offset from itself
    to the byte right after the last interval.

    Interval seconds are u8 (1..255). The vendor app caps the picker
    accordingly.
    """
    chunks = []
    for iv in config.intervals:
        secs = max(1, min(iv.every_seconds, 0xFF))
        chunks.append(bytes([
            iv.stim & 0xFF,
            tns_intensity_to_byte(iv.intensity),
            secs,
        ]))
    intervals_data = b'\x00'.join(chunks)
    indicator = 1 + len(intervals_data)
    duration = max(0, min(config.duration_seconds, 0xFF))
    body = bytes([
        config.mode & 0xFF,
        0xf5, 0x02, 0x01,
        duration,
        0xf0,
        indicator & 0xFF,
    ]) + intervals_data
    return bytes([0x22]) + struct.pack('<H', len(body)) + body + bytes([0x00])


def format_tns_config(config: TnsConfig) -> str:
    """One-line description, e.g. 'Timer for 60s: zap 50% every 5s'."""
    names = {TnsStim.VIBE: "vibe", TnsStim.BEEP: "beep", TnsStim.ZAP: "zap"}
    ivs = ", ".join(f"{names.get(iv.stim, '?')} {iv.intensity}% every {iv.every_seconds}s"
                    for iv in config.intervals) or "(no intervals)"
    name = "Timer" if config.mode == TnsMode.TIMER else "Stopwatch"
    dur = (f" for {config.duration_seconds}s"
           if config.mode == TnsMode.TIMER and config.duration_seconds > 0 else "")
    return f"{name}{dur}: {ivs}"


def parse_tns_reply(data: bytes) -> Optional[TnsConfig]:
    """Decode the watch's reply to a Timer/Stopwatch read (`10 12` / `10 13`
    written to char 7001).

    The reply is `12` + the same body build_tns_config writes + `00`, e.g.
    `12 12 f5 02 01 00 f0 04 03 34 05 00` = Timer, zap 100% every 5 s.
    A mode with nothing stored replies just `12 <mode>`. Returns None if
    the bytes aren't a complete reply (more notifications may follow).
    """
    if len(data) < 2 or data[0] != 0x12 or data[1] not in (TnsMode.TIMER, TnsMode.STOPWATCH):
        return None
    mode = data[1]
    if len(data) == 2:
        return TnsConfig(mode=mode)
    if len(data) < 8 or data[2:5] != b'\xf5\x02\x01' or data[6] != 0xf0:
        return None
    ivd = data[8:8 + data[7] - 1]
    if len(ivd) != data[7] - 1:
        return None
    intervals = []
    for off in range(0, len(ivd), 4):  # 3-byte intervals, 00 between them
        chunk = ivd[off:off + 3]
        if len(chunk) < 3:
            return None
        intervals.append(TnsInterval(stim=chunk[0],
                                     intensity=tns_intensity_from_byte(chunk[1]),
                                     every_seconds=chunk[2]))
    return TnsConfig(mode=mode, duration_seconds=data[5], intervals=intervals)


@dataclass
class AlarmDiagnostic:
    """One alarm parsed from the watch with the raw armed-state bytes
    preserved. Lets the Validate flow surface bugs where the parser/UI
    say one thing but the watch's behaviour disagrees — most notably the
    TM byte 3 armed bit being set while AO is 0 (a disabled alarm that
    still fires; fixed in v0.1.11 but old data can still be in this state)."""
    config: 'AlarmConfig'
    tm_flag_byte: int   # TM byte 3: high bit (0x80) = armed, low 7 = day mask
    ao_byte: int        # AO byte: 0 = disabled, otherwise armed + flag bits

    @property
    def warnings(self) -> List[str]:
        """Human-readable list of internal-consistency problems."""
        out: List[str] = []
        tm_armed = (self.tm_flag_byte & 0x80) != 0
        ao_armed = self.ao_byte != 0
        if tm_armed and not ao_armed:
            out.append(
                "TM byte 3 says armed (0x80 set) but AO = 0. The watch will "
                "fire this alarm even though the app shows it as disabled. "
                "Toggle the alarm off and on again to force a re-encode."
            )
        elif ao_armed and not tm_armed:
            out.append(
                "AO byte says armed but TM byte 3 bit 0x80 is clear. The "
                "watch may not fire this alarm even though the app shows "
                "it as enabled. Toggle the alarm off and on again to "
                "force a re-encode."
            )
        if (self.tm_flag_byte & 0x7F) > 0x7F:
            out.append(f"Day mask 0x{self.tm_flag_byte & 0x7F:02x} has bits "
                       "outside the Sun-Sat range (0x7F).")
        return out


def parse_alarm_diagnostics(data: bytes) -> List[AlarmDiagnostic]:
    """Parse the raw response bytes from a `0x06 + profile` alarm query
    into one [AlarmDiagnostic] per alarm. Internal-consistency checks
    on the watch's raw armed-state bytes (TM byte 3 vs AO byte) are
    exposed via [AlarmDiagnostic.warnings] for the Validate flow."""
    # Skip 6-byte AH header if present (AH + length + checksum).
    if data[:2] == b'AH' and len(data) > 6:
        data = data[6:]
    # Skip past the AP profile so we don't accidentally land on "HA" bytes
    # inside the profile content.
    ap_pos = data.find(b'AP')
    scan_start = 0
    if ap_pos >= 0 and ap_pos + 4 <= len(data):
        ap_len = data[ap_pos + 2] | (data[ap_pos + 3] << 8)
        scan_start = ap_pos + 4 + ap_len

    out: List[AlarmDiagnostic] = []
    pos = scan_start
    while pos + 4 <= len(data):
        if data[pos:pos+2] != b'HA':
            pos += 1
            continue
        content_len = data[pos + 2] | (data[pos + 3] << 8)
        block_start = pos + 4
        block_end = block_start + content_len
        if block_end > len(data):
            break
        block = data[block_start:block_end]
        pos = block_end

        config = AlarmConfig()
        tm_flag_byte = 0
        ao_byte = 0

        # AN (Alarm Name)
        an_pos = block.find(b'AN')
        if an_pos >= 0 and an_pos + 4 <= len(block):
            an_len = block[an_pos + 2] | (block[an_pos + 3] << 8)
            if an_pos + 4 + an_len <= len(block):
                config.name = block[an_pos + 4:an_pos + 4 + an_len].decode('utf-8', errors='ignore')

        # TM (Time). Layout: T M [len:2] [00, min_bcd, hour_bcd, flag|day_mask]
        tm_pos = block.find(b'TM')
        if tm_pos >= 0 and tm_pos + 8 <= len(block):
            config.minute = _bcd_to_int(block[tm_pos + 5])
            config.hour = _bcd_to_int(block[tm_pos + 6])
            tm_flag_byte = block[tm_pos + 7]
            config.weekdays = tm_flag_byte & 0x7F

        # WI (Stimulus Interval)
        wi_pos = block.find(b'WI')
        if wi_pos >= 0 and wi_pos + 6 <= len(block):
            config.stimulus_interval = block[wi_pos + 4] | (block[wi_pos + 5] << 8)

        # SN (Snooze + Snooze Zap). 2-bit field.
        sn_pos = block.find(b'SN')
        if sn_pos >= 0 and sn_pos + 5 <= len(block):
            sn_byte = block[sn_pos + 4]
            config.snooze = (sn_byte & 0x01) != 0
            config.snooze_zap = (sn_byte & SN_FLAG_SNOOZE_ZAP) != 0

        # AO (Alarm On/Enabled + Guarantor task + feature flags).
        ao_pos = block.find(b'AO')
        if ao_pos >= 0 and ao_pos + 5 <= len(block):
            ao_byte = block[ao_pos + 4]
            config.enabled = ao_byte != 0
            config.light_sleep = (ao_byte & AO_FLAG_LIGHT_SLEEP) != 0
            config.escalating = (ao_byte & AO_FLAG_ESCALATING) != 0
            config.smart_alarm = (ao_byte & AO_FLAG_SMART_ALARM) != 0
            guarantor_bits = ao_byte & ~(
                AO_FLAG_LIGHT_SLEEP | AO_FLAG_ESCALATING | AO_FLAG_SMART_ALARM
            )
            config.guarantor = guarantor_bits if guarantor_bits != 0 else Guarantor.NONE

        # The watch fires only while TM byte 3 bit 0x80 is set, and clears it
        # (leaving AO alone) once a one-shot alarm has rung. Reading "on" from
        # AO alone showed rung one-shots as still on, and the next save
        # re-armed them (Dec 30 2026). On = both say so. Mirrors Android.
        if not tm_flag_byte & 0x80:
            config.enabled = False

        # JL (Jumping-Jacks count) — only present when guarantor=JJ.
        jl_pos = block.find(b'JL')
        if jl_pos >= 0 and jl_pos + 5 <= len(block):
            config.jumping_jacks_count = block[jl_pos + 4]

        # Each stim block is omitted entirely when the stim is disabled.
        config.vibration = AlarmAction(enabled=False)
        config.beep = AlarmAction(enabled=False)
        config.zap = AlarmAction(enabled=False)

        mc_pos = block.find(b'MC')
        if mc_pos >= 0 and mc_pos + 7 <= len(block):
            config.vibration = AlarmAction(
                enabled=True, count=block[mc_pos + 5], intensity=block[mc_pos + 6],
            )
        pc_pos = block.find(b'PC')
        if pc_pos >= 0 and pc_pos + 7 <= len(block):
            config.beep = AlarmAction(
                enabled=True, count=block[pc_pos + 5], intensity=block[pc_pos + 6],
            )
        zc_pos = block.find(b'ZC')
        if zc_pos >= 0 and zc_pos + 6 <= len(block):
            zc_flags = block[zc_pos + 4]
            zc_count = zc_flags & 0x0F
            config.zap = AlarmAction(
                enabled=True,
                count=zc_count if zc_count > 0 else 1,
                intensity=block[zc_pos + 5],
            )

        out.append(AlarmDiagnostic(
            config=config, tm_flag_byte=tm_flag_byte, ao_byte=ao_byte,
        ))
    return out


# Sleep tracking history. The watch stores past sleep sessions in flash; the
# phone fetches them on demand via a request/response protocol on char 2002
# (the "events" char in service 156e2000). Two query types observed:
#   0x03 = sleep-stage records (~3-4KB each) — likely watch's own classifier output
#   0x82 = general event log (alarm sets, BLE traffic, etc.) — not actigraphy
#
# Request format (write to char 2002, 9 bytes each, send twice for start+end):
#   <query_type:1> <session_id:u24-LE> 00 <range:u32-LE>
#   range=00000000 marks start, range=ffffffff marks end of fetch
#
# When session_id=0 the watch returns ALL records of that type concatenated.
# Otherwise it returns just the one matching session.
#
# Response (delivered as notifications on the same char):
#   14-byte header: <op:1> 00 <id_echo:5> <count:u32-LE> <byte_count:u32-LE>
#   then `byte_count` bytes of body
#
# For the "all sessions" body, each per-session record begins with:
#   <sub_op:1> 03 <body_len:u16-LE> <session_id:u32-LE> <timestamp:u32-LE>
# sub_op is 0x3f for the first session and 0x7f for the rest. Timestamps are
# Unix seconds UTC, anchored near each tracked sleep window (decoded May 2026).
#
# The per-session body's TLV format (opcodes 0x01, 0x04, 0x10, 0x11, 0x20,
# 0x21, 0x22, 0x41 etc.) hasn't been fully decoded — needs controlled
# captures to map bytes to Awake/REM/Light/Deep stages. Listing sessions and
# exposing raw bytes for export is what we can ship today.
CHAR_EVENTS = "00002009-0000-1000-8000-00805f9b34fb"


@dataclass
class SleepSession:
    """One stored sleep session on the watch."""
    sid: int               # session ID (sequential)
    timestamp: int         # Unix epoch seconds (UTC) — checkpoint during the session
    body: bytes            # raw bytes from the watch (~3-4KB typically)


# ---- Sleep session body format (decoded Nov 30 2026) ----
#
# A session body is a flat stream of records, every one shaped:
#
#     <type:1> <n:1> <u16-LE> <n bytes of data>
#
# (Earlier decoders read `<type> <len> <len bytes>`, which loses step after
# the first record.) Record types seen:
#   0x01 n=5   clock anchor: data = <unix time u32> <1 byte>
#   0x20 n=2   30-minute tick (the record stream's clock), plus a u16 value
#   0x22 n=3   companion to each 0x20 tick (activity summary)
#   0x21 n>=8  SLEEP PERIOD: data = <start:u32 unix> <duration s:u16>
#              <2 bytes ?> <one activity byte per ~5 min>
#   0x11 n=5   stimulus events (alarm zaps/vibes); u16 = seconds since the
#              previous event, not a duration
#   0x10 n=3   live stage-change events <stage> <seq> <00>; u16 is an offset,
#              not a duration. Not needed: each finished sleep period gets a
#              0x21 summary
#   0x02-0x05  small status records
#
# Each 0x21 record is a complete sleep period. Its duration matches the
# vendor app's "total sleep" exactly (checked: May 14 7h50m, May 15 7h06m).
#
# Stages are classified per 15-minute epoch (3 activity bytes summed), the
# granularity the vendor app reports in:
#   sum < 10        Deep   (matches vendor exactly on both reference nights)
#   sum >= 200      Awake  (matches vendor exactly on both reference nights)
#   70 <= sum < 200 REM    (approximate: vendor +-1 epoch; the vendor's REM
#                          also depends on factors we can't see)
#   otherwise       Light
# The watch itself only knows activity, so Light/REM stays opt-in
# (estimate_rem_split) and is flagged approximate.
#
# Watch not worn: off the wrist the activity bytes are exact zeros for hours.
# Real nights have <= 26% zero bytes; off-wrist periods >= 50%. Records with
# at least half zero bytes are skipped (they used to show up as 13-hour
# "deep sleep" nights while the watch charged).
SLEEP_EPOCH_BYTES = 3                # 3 x ~5 min = one 15-minute epoch
SLEEP_EPOCH_DEEP_MAX = 10            # epoch activity sum < 10 -> Deep
SLEEP_EPOCH_AWAKE_MIN = 200          # >= 200 -> Awake
SLEEP_EPOCH_REM_MIN = 70             # 70..199 -> REM (when split is on)
SLEEP_NOT_WORN_ZERO_FRACTION = 0.5   # >= half zero bytes -> watch not worn


@dataclass
class SleepNight:
    """One sleep period (a 0x21 record)."""
    bedtime: int                      # Unix epoch seconds (UTC)
    wake_time: int                    # bedtime + duration
    awake_seconds: int
    sleep_seconds: int                # combined Light+REM (always set)
    deep_seconds: int
    light_seconds: int = 0            # 0 unless estimate_rem_split=True
    rem_seconds: int = 0              # 0 unless estimate_rem_split=True
    approximate_split: bool = False   # True if light/rem were estimated

    @property
    def duration_seconds(self) -> int:
        return self.wake_time - self.bedtime

    @property
    def total_classified_seconds(self) -> int:
        return self.awake_seconds + self.sleep_seconds + self.deep_seconds


@dataclass
class SleepSessionData:
    """Decoded sleep periods from one session body."""
    sid: int
    session_timestamp: int
    nights: List["SleepNight"]
    raw_segments: int                 # diagnostic: number of records parsed
    skipped_not_worn: int = 0         # sleep records skipped as "watch not worn"

    @property
    def bedtime(self) -> Optional[int]:
        return self.nights[0].bedtime if self.nights else None

    @property
    def wake_time(self) -> Optional[int]:
        return self.nights[-1].wake_time if self.nights else None

    @property
    def awake_seconds(self) -> int:
        return sum(n.awake_seconds for n in self.nights)

    @property
    def sleep_seconds(self) -> int:
        return sum(n.sleep_seconds for n in self.nights)

    @property
    def deep_seconds(self) -> int:
        return sum(n.deep_seconds for n in self.nights)

    @property
    def total_classified_seconds(self) -> int:
        return sum(n.total_classified_seconds for n in self.nights)


def iter_sleep_records(body: bytes):
    """Yield (type, u16, data) for each `<type><n><u16><n bytes>` record."""
    p = 0
    while p + 4 <= len(body):
        t, n = body[p], body[p + 1]
        if p + 4 + n > len(body):
            break
        yield t, struct.unpack_from('<H', body, p + 2)[0], body[p + 4:p + 4 + n]
        p += 4 + n


def sleep_period_not_worn(activity: bytes) -> bool:
    """True if the activity bytes look like the watch was off the wrist."""
    if not activity:
        return True
    zeros = sum(1 for v in activity if v == 0)
    return zeros / len(activity) >= SLEEP_NOT_WORN_ZERO_FRACTION


def classify_sleep_epochs(activity: bytes) -> List[str]:
    """Stage per 15-minute epoch: 'awake', 'rem', 'light' or 'deep'.
    A trailing partial epoch is scaled up to a full epoch's worth."""
    stages = []
    for i in range(0, len(activity), SLEEP_EPOCH_BYTES):
        chunk = activity[i:i + SLEEP_EPOCH_BYTES]
        total = sum(chunk) * SLEEP_EPOCH_BYTES / len(chunk)
        if total < SLEEP_EPOCH_DEEP_MAX:
            stages.append('deep')
        elif total >= SLEEP_EPOCH_AWAKE_MIN:
            stages.append('awake')
        elif total >= SLEEP_EPOCH_REM_MIN:
            stages.append('rem')
        else:
            stages.append('light')
    return stages


def decode_sleep_period(start: int, duration: int, activity: bytes,
                        estimate_rem_split: bool = False) -> SleepNight:
    """Turn one 0x21 sleep record into stage totals that add up to its
    duration exactly."""
    secs_per_byte = duration / len(activity) if activity else 0
    totals = {'awake': 0.0, 'rem': 0.0, 'light': 0.0, 'deep': 0.0}
    for i, stage in enumerate(classify_sleep_epochs(activity)):
        n = len(activity[i * SLEEP_EPOCH_BYTES:(i + 1) * SLEEP_EPOCH_BYTES])
        totals[stage] += n * secs_per_byte
    night = SleepNight(
        bedtime=start,
        wake_time=start + duration,
        awake_seconds=round(totals['awake']),
        sleep_seconds=round(totals['rem'] + totals['light']),
        deep_seconds=round(totals['deep']),
    )
    if estimate_rem_split:
        night.rem_seconds = round(totals['rem'])
        night.light_seconds = night.sleep_seconds - night.rem_seconds
        night.approximate_split = True
    return night


def parse_sleep_session_body(body: bytes, sid: int, session_ts: int,
                             estimate_rem_split: bool = False
                             ) -> SleepSessionData:
    """Decode a session body into its sleep periods (0x21 records).

    Periods where the watch wasn't worn are skipped and counted in
    `skipped_not_worn`. Set `estimate_rem_split=True` for the approximate
    Light/REM split (off by default).
    """
    nights: List[SleepNight] = []
    skipped = 0
    count = 0
    for t, _, data in iter_sleep_records(body):
        count += 1
        if t != 0x21 or len(data) < 9:
            continue
        start = struct.unpack_from('<I', data, 0)[0]
        duration = struct.unpack_from('<H', data, 4)[0]
        activity = data[8:]
        if sleep_period_not_worn(activity):
            skipped += 1
            continue
        nights.append(decode_sleep_period(start, duration, activity, estimate_rem_split))
    return SleepSessionData(
        sid=sid,
        session_timestamp=session_ts,
        nights=sorted(nights, key=lambda n: n.bedtime),
        raw_segments=count,
        skipped_not_worn=skipped,
    )


def parse_sleep_sessions(raw: bytes) -> List[SleepSession]:
    """Parse the response from `read_sleep_index()` into per-session metadata.

    The raw response is the 14-byte header followed by N concatenated
    session records, each with its own sub-header and TLV body. We don't
    decode the TLV — just the metadata + raw bytes for later analysis.
    """
    if len(raw) < 14:
        return []
    sessions: List[SleepSession] = []
    pos = 14  # skip response header
    while pos + 12 <= len(raw):
        op = raw[pos]
        type_byte = raw[pos + 1]
        if op not in (0x3f, 0x7f) or type_byte != 0x03:
            pos += 1
            continue
        length = struct.unpack('<H', raw[pos + 2:pos + 4])[0]
        sid = struct.unpack('<I', raw[pos + 4:pos + 8])[0]
        ts = struct.unpack('<I', raw[pos + 8:pos + 12])[0]
        body_start = pos + 12
        body_end = body_start + length
        if body_end > len(raw):
            break
        sessions.append(SleepSession(
            sid=sid,
            timestamp=ts,
            body=raw[body_start:body_end],
        ))
        pos = body_end
    return sessions


# Device identification. Vendor BLE advertisement names seen in the wild:
#   "Pavlok-3-XXXX"  — Pavlok 3 (Device Info model reads "Pavlok-S")
#   "Pav4-8cbf"      — Pavlok 4 (shorter "Pav<model>-<id>" scheme)
# Both start with "Pav" followed by either "lok" or the model digit. We
# match that shape so new models pick up automatically, without matching
# unrelated devices that merely contain "Pav". Protocol verified on
# Pavlok-3; other models likely share it but are untested.
DEVICE_NAME_LABEL = "Pavlok devices"


def is_device_name(name: Optional[str]) -> bool:
    """True if [name] looks like a Pavlok-family BLE advertisement name
    ("Pavlok-3-XXXX", "Pav4-8cbf", etc.)."""
    if not name:
        return False
    low = name.lower()
    if not low.startswith("pav"):
        return False
    rest = low[3:]
    return rest.startswith("lok") or (len(rest) > 0 and rest[0].isdigit())

# Characteristic UUIDs (Service 156e1000)
CHAR_VIBE = "00001001-0000-1000-8000-00805f9b34fb"
CHAR_BEEP = "00001002-0000-1000-8000-00805f9b34fb"
CHAR_ZAP  = "00001003-0000-1000-8000-00805f9b34fb"
CHAR_LED  = "00001004-0000-1000-8000-00805f9b34fb"

# Alarm control (Service 156e5000)
CHAR_CTRL = "00005001-0000-1000-8000-00805f9b34fb"
CHAR_DATA = "00005002-0000-1000-8000-00805f9b34fb"

# Sleep tracking lives in service 156e0000 char 0008 (write,notify). The
# enable/disable command is a 2-byte write to the *descriptor* immediately
# following the char value (handle+1). Bleak doesn't enumerate this descriptor,
# so we compute its handle from the characteristic at runtime.
CHAR_SLEEP_TRACKING = "00000008-0000-1000-8000-00805f9b34fb"

# Watch hardware button rebinding (service 156e7000, char 7001).
# Each of the 3 physical buttons has 2 press modes (short + long) = 6 slots:
#   slot 1 = top short    slot 4 = top long
#   slot 2 = middle short slot 5 = middle long
#   slot 3 = lower short  slot 6 = lower long
# Payload format: [0x02, slot, action_class, ...action_params]
# Action classes seen so far:
#   0x01 = vibrate   params [0x40|count, 0x0c, intensity, 0x16, 0x16]
#   0x02 = beep      params [0x40|count, 0x0c, intensity, 0x16, 0x16]
#   0x03 = zap       params [0x40|count, intensity]
#   0x11 = app toggle  params [0x02, 0x10, app_id] (app_id 1=stopwatch, 2=timer)
#   0x13 = sleep tracking toggle  params [0x01, 0x02]
#   0xff = disabled (no params)
CHAR_BUTTON_CONFIG = "00007001-0000-1000-8000-00805f9b34fb"

BUTTON_SLOTS = {
    "top-short": 1, "top-long": 4,
    "mid-short": 2, "mid-long": 5,
    "lower-short": 3, "lower-long": 6,
    # aliases
    "middle-short": 2, "middle-long": 5,
    "bottom-short": 3, "bottom-long": 6,
}

BUTTON_ACTIONS = ("vibrate", "vibe", "beep", "zap", "shock",
                  "stopwatch", "timer", "sleep", "disabled", "off")

BUTTON_SLOT_NAMES = {1: "top-short", 2: "mid-short", 3: "lower-short",
                     4: "top-long", 5: "mid-long", 6: "lower-long"}

# Live events (service 156e2000, char 2002 "Events"). Every button press is
# reported here as `05 <button><press>`, whatever the button is bound to on
# the watch, including "disabled" slots. button: 1=top, 2=middle, 4=lower;
# press: 1=quick, 3=long. Verified Dec 9 2026 (05 23 = middle long, 05 43 =
# lower long, 05 11 = top quick, 05 41 = lower quick). While subscribed the
# watch also sends a small `02 ...` status record every ~3 s, so only listen
# when something needs the presses. Char 2004 ("BC") is just a press counter.
CHAR_LIVE_EVENTS = "00002002-0000-1000-8000-00805f9b34fb"
_PRESS_BUTTONS = {0x1: "top", 0x2: "mid", 0x4: "lower"}
_PRESS_KINDS = {0x1: "short", 0x3: "long"}


def parse_button_press(data: bytes) -> Optional[str]:
    """Slot name ('mid-long' etc.) for a button-press event on char 2002,
    or None if `data` isn't one we recognise."""
    if len(data) != 2 or data[0] != 0x05:
        return None
    button = _PRESS_BUTTONS.get(data[1] >> 4)
    kind = _PRESS_KINDS.get(data[1] & 0x0F)
    return f"{button}-{kind}" if button and kind else None


@dataclass
class ButtonBinding:
    """What one button slot does, as read back from the watch."""
    action: str          # vibrate / beep / zap / stopwatch / timer / sleep / disabled / unknown
    count: int = 1       # vibrate / beep / zap only
    intensity: int = 0   # vibrate / beep / zap only
    raw: bytes = b''

    def summary(self) -> str:
        if self.action in ("vibrate", "beep", "zap"):
            return f"{self.action} x{self.count} @ {self.intensity}%"
        if self.action == "unknown":
            return f"unknown ({self.raw.hex()})"
        return self.action


def parse_button_binding(data: bytes) -> Optional[Tuple[int, ButtonBinding]]:
    """Decode one reply to the button read (`01 01` written to char 7001).

    The watch sends one notification per slot: `01 <slot> <binding>`, where
    <binding> uses the same layout set_button writes, e.g.
    `01 01 01 41 0c 64 16 16` = top short: vibrate x1 @ 100%. The count's
    0x40 flag isn't always echoed (zap reads back `03 01 4f`), so only the
    low nibble is used. Returns (slot_id, binding) or None.
    """
    if len(data) < 3 or data[0] != 0x01 or data[1] not in BUTTON_SLOT_NAMES:
        return None
    slot, cls, p = data[1], data[2], data[3:]
    raw = bytes(data[2:])
    if cls in (0x01, 0x02) and len(p) >= 3:
        b = ButtonBinding("vibrate" if cls == 0x01 else "beep", (p[0] & 0x0F) or 1, p[2], raw)
    elif cls == 0x03 and len(p) >= 2:
        b = ButtonBinding("zap", (p[0] & 0x0F) or 1, p[1], raw)
    elif cls == 0x11 and len(p) >= 3 and p[2] in (1, 2):
        b = ButtonBinding("stopwatch" if p[2] == 1 else "timer", raw=raw)
    elif cls == 0x13:
        b = ButtonBinding("sleep", raw=raw)
    elif cls == 0xFF:
        b = ButtonBinding("disabled", raw=raw)
    else:
        b = ButtonBinding("unknown", raw=raw)
    return slot, b

# Hand-raise detection (service 156e1000, char 1006, user description "HD").
# 4-byte payload: [flags, 0x70, stim_type, intensity].
#   flags bit 0 = enabled, bits 1+2 always set, bit 3 = inside wrist,
#         bit 4 = left hand. Bits 5-7 unobserved.
#   stim_type: 0=vibrate, 1=beep, 2=zap, 3=countdown.
#   intensity: 0-100; only zap surfaces a slider in the vendor app
#              (other stims default to 30).
CHAR_HAND_RAISE = "00001006-0000-1000-8000-00805f9b34fb"

HAND_RAISE_STIMULI = {
    "vibrate": 0x00, "vibe": 0x00,
    "beep": 0x01,
    "zap": 0x02, "shock": 0x02,
    "countdown": 0x03,
}

# Standard Battery Service (0x180F)
CHAR_BATTERY = "00002a19-0000-1000-8000-00805f9b34fb"

# Standard Device Information Service (0x180A)
CHAR_MANUFACTURER = "00002a29-0000-1000-8000-00805f9b34fb"
CHAR_MODEL        = "00002a24-0000-1000-8000-00805f9b34fb"
CHAR_SERIAL       = "00002a25-0000-1000-8000-00805f9b34fb"
CHAR_HARDWARE_REV = "00002a27-0000-1000-8000-00805f9b34fb"
CHAR_FIRMWARE_REV = "00002a26-0000-1000-8000-00805f9b34fb"
CHAR_SOFTWARE_REV = "00002a28-0000-1000-8000-00805f9b34fb"  # used by vendor as timezone string

# Custom device-time characteristic. Lives in the action-settings service
# (156e1000), char 1005 — NOT in 156e2000 as a casual reading of CLAUDE.md
# might suggest. Returns an 8-byte BCD-encoded timestamp.
CHAR_TIME = "00001005-0000-1000-8000-00805f9b34fb"

# Default profile name for alarms
DEFAULT_PROFILE = b"Single 1"

# Alarm-query retry tuning. The watch sometimes ignores a query, so we
# re-send it rather than give up on the first silence.
ALARM_QUERY_ATTEMPTS = 3
ALARM_QUERY_FIRST_CHUNK_S = 3.0   # wait for the reply to start
ALARM_QUERY_CHUNK_GAP_S = 1.0     # max gap between notification chunks


# A failed save is retried from the start this many times (see set_alarms).
ALARM_SAVE_ATTEMPTS = 3
# DATA-char notifications the watch sends for a successful save.
ALARM_SAVE_OK = (b'\x00\x00\x00\x00', b'\x04\x00\x00\x00')


class AlarmReadError(RuntimeError):
    """The watch didn't return a complete alarm list."""

# Trigger flag - OR with enabled (0x01) to execute action
TRIGGER_FLAG = 0x80
ENABLED_FLAG = 0x01
TRIGGER_ENABLED = TRIGGER_FLAG | ENABLED_FLAG  # 0x81

# Instant vibrate/beep: the pulse count is the low 3 bits of byte 0, so
# 0x81 = 1 pulse ... 0x87 = 7 pulses (verified on the watch Dec 9 2026:
# 0x82 -> 2, 0x83 -> 3, 0x85 -> 5, 0x87 -> 7, and 0x8a -> 2, so bit 0x08
# isn't part of the count). Byte 1, the old "count" byte, is ignored.
MAX_ACTION_COUNT = 7


def encode_instant_action(intensity: int, count: int = 1,
                          on_time: int = 22, off_time: int = 22) -> bytes:
    """Vibrate/beep trigger payload: [0x80 | count, 1, intensity, on, off]."""
    if not 1 <= count <= MAX_ACTION_COUNT:
        raise ValueError(f"count must be 1-{MAX_ACTION_COUNT}, got {count}")
    if not 0 <= intensity <= 100:
        raise ValueError(f"intensity must be 0-100, got {intensity}")
    return bytes([TRIGGER_FLAG | count, 1, intensity, on_time, off_time])


_MONTH_NAMES = ["Jan", "Feb", "Mar", "Apr", "May", "Jun",
                "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"]


def _format_timezone(raw: str) -> str:
    """Vendor stores timezone as e.g. '+100' meaning UTC+1:00, or '-0530' meaning UTC-5:30.
    Reformat for display as 'UTC +1:00'."""
    if not raw:
        return raw
    sign = "+" if raw[0] != "-" else "-"
    digits = raw.lstrip("+-")
    if not digits.isdigit():
        return raw  # unknown shape
    digits = digits.zfill(3)
    minutes = digits[-2:]
    hours = digits[:-2].lstrip("0") or "0"
    return f"UTC {sign}{hours}:{minutes}"


def encode_device_time(when: Optional[datetime.datetime] = None) -> bytes:
    """The 8-byte clock value for char 1005, as the vendor app writes it on
    every connect:

        [sec, min, hour, day, weekday, month, year-2000, utc_offset]

    Date/time fields are BCD local time, weekday is 0=Sunday..6=Saturday,
    and utc_offset is the local UTC offset in 15-minute steps (UK: 00 in
    winter, 04 in summer). Checked against a vendor write (`0310111700052604`
    = Sun 17 May 2026 11:10:03 BST) and a watch readback (`2057183001112600`
    = Mon 30 Nov 2026 18:57:20 GMT). Negative offsets are unverified and
    sent as a signed byte.
    """
    when = when or datetime.datetime.now().astimezone()
    if when.tzinfo is None:
        when = when.astimezone()
    bcd = lambda v: ((v // 10) << 4) | (v % 10)
    offset = when.utcoffset() or datetime.timedelta(0)
    quarters = int(offset.total_seconds() // 900) & 0xFF
    weekday = (when.weekday() + 1) % 7          # Python Mon=0 -> watch Sun=0
    return bytes([bcd(when.second), bcd(when.minute), bcd(when.hour), bcd(when.day),
                  weekday, bcd(when.month), bcd(when.year % 100), quarters])


def _local_utc_offset(ts: float) -> int:
    """This computer's UTC offset in seconds at unix time `ts` (system tz rules)."""
    return time.localtime(ts).tm_gmtoff


def next_utc_offset_change(now: Optional[float] = None, offset_at=_local_utc_offset,
                           horizon_days: int = 400) -> Optional[tuple]:
    """(unix time of the next clock change, UTC offset in seconds after it),
    or None if the timezone has no clock changes in the next ~year."""
    now = now if now is not None else time.time()
    start = offset_at(now)
    step = 3600
    t = now
    while t < now + horizon_days * 86400:
        t2 = t + step
        if offset_at(t2) != start:
            lo, hi = t, t2              # binary search to the exact second
            while hi - lo > 1:
                mid = (lo + hi) // 2
                if offset_at(mid) == start:
                    lo = mid
                else:
                    hi = mid
            return int(hi), offset_at(hi)
        t = t2
    return None


def encode_dst_info(now: Optional[float] = None, offset_at=_local_utc_offset) -> Optional[bytes]:
    """The clock-change message for char 7001, as the vendor app sends it on
    every connect: `12 0d <next change: u32 unix UTC> <UTC offset after it,
    15-minute steps>`. Lets the watch move its own clock at daylight saving
    changes. Checked against vendor writes: `120d9054dd6a00` (25 Oct 2026
    01:00 UTC, then +0) and `120d905ba86b04` (28 Mar 2027 01:00 UTC, then
    +1h). None if the timezone has no clock changes (vendor behaviour there
    is unknown, so nothing is sent)."""
    change = next_utc_offset_change(now, offset_at)
    if change is None:
        return None
    when, offset = change
    return bytes([0x12, 0x0D]) + struct.pack('<I', when) + bytes([(offset // 900) & 0xFF])


def _decode_device_time(buf: bytes) -> Optional[dict]:
    """Decode the 8-byte BCD date/time blob from char 1005.

    Format: [sec_bcd, min_bcd, hour_bcd, day_bcd, 0x00, month_bcd, year_bcd, ??]
    The 8th byte doesn't match any standard day-of-week encoding — ignored.
    """
    if len(buf) < 8:
        return None
    sec = _bcd_to_int(buf[0])
    minute = _bcd_to_int(buf[1])
    hour = _bcd_to_int(buf[2])
    day = _bcd_to_int(buf[3])
    month = _bcd_to_int(buf[5])
    year = 2000 + _bcd_to_int(buf[6])
    month_name = _MONTH_NAMES[month - 1] if 1 <= month <= 12 else f"M{month}"
    return {
        "date": f"{month_name} {day} {year}",
        "time": f"{hour:02d}:{minute:02d}:{sec:02d}",
    }


def _crc16_ccitt(data: bytes) -> int:
    """CRC-16/CCITT-FALSE: poly=0x1021, init=0xFFFF, no reflect"""
    crc = 0xFFFF
    for byte in data:
        crc ^= byte << 8
        for _ in range(8):
            if crc & 0x8000:
                crc = (crc << 1) ^ 0x1021
            else:
                crc <<= 1
            crc &= 0xFFFF
    return crc


def alarm_reply_frame(buf: bytes) -> Optional[bytes]:
    """Return the complete AH frame at the start of ``buf`` if it's all
    there and well-formed, else None.

    Frame layout: ``AH <len:u16-LE> <crc:u16-LE> AP-TLV HA-TLV*`` where the
    total size is ``len + 4``. "Well-formed" means the AP block and the
    HA alarm blocks fill the frame exactly. A truncated or mangled reply
    fails that check.

    The CRC is deliberately NOT checked. The watch stores the CRC as
    written, but when a one-shot alarm fires it clears that alarm's TM
    armed bit in place without updating the CRC. Any watch with a fired
    one-shot alarm therefore returns a stale CRC (confirmed on hardware
    Nov 2026: re-setting the armed bits reproduces the stored CRC exactly).
    """
    if len(buf) < 6 or buf[0:2] != b'AH':
        return None
    total = struct.unpack_from('<H', buf, 2)[0] + 4
    if len(buf) < total:
        return None
    frame = bytes(buf[:total])
    pos = 6
    first = True
    while pos < total:
        if pos + 4 > total:
            return None
        tag = frame[pos:pos + 2]
        if tag != (b'AP' if first else b'HA'):
            return None
        pos += 4 + struct.unpack_from('<H', frame, pos + 2)[0]
        first = False
    if pos != total or first:
        return None
    return frame


# TLV tag builder helper
def _tlv(tag: bytes, data: bytes) -> bytes:
    """Build a TLV (Tag-Length-Value) block"""
    return tag + struct.pack('<H', len(data)) + data


# MC block flags (Mode Config - vibration)
MC_FLAG_ENABLED = 0x80  # Always set when active
MC_FLAG_VIBE = 0x01     # Vibration action
MC_FLAG_VIBE2 = 0x04    # Vibration type marker (same as beep)

# PC block flags (Pulse Config - beep). Identical bit layout to MC.
PC_FLAG_ENABLED = 0x80
PC_FLAG_BEEP = 0x01
PC_FLAG_BEEP2 = 0x04

# ZC block flags (Zap Config)
ZC_FLAG_ENABLED = 0x80  # Always set when active
ZC_FLAG_ZAP = 0x01      # Zap enabled


def _int_to_bcd(val: int) -> int:
    """Convert integer to BCD (Binary-Coded Decimal). E.g., 30 -> 0x30, 45 -> 0x45"""
    return ((val // 10) << 4) | (val % 10)


def _bcd_to_int(val: int) -> int:
    """Convert BCD to integer. E.g., 0x30 -> 30, 0x45 -> 45"""
    return ((val >> 4) * 10) + (val & 0x0F)


def _build_mc_block(config: AlarmConfig) -> bytes:
    """Build MC block for vibration. Only called when vibration is enabled —
    MH/MC is omitted entirely when vibration is off."""
    flags = MC_FLAG_ENABLED | MC_FLAG_VIBE | MC_FLAG_VIBE2
    count = 0x0c  # Internal timing constant (vendor app always sends 0x0c)
    intensity = config.vibration.intensity
    return _tlv(b'MC', bytes([flags, count, intensity, 0xfa, 0xfa]))


def _build_pc_block(config: AlarmConfig) -> bytes:
    """Build PC block for beep. Only called when beep is enabled — PH/PC is
    omitted entirely when beep is off."""
    flags = PC_FLAG_ENABLED | PC_FLAG_BEEP | PC_FLAG_BEEP2
    count = 0x0c
    intensity = config.beep.intensity
    return _tlv(b'PC', bytes([flags, count, intensity, 0xfa, 0xfa]))


def _build_zc_block(config: AlarmConfig) -> bytes:
    """Build ZC block for zap. Only called when zap is enabled — ZH/ZC is
    omitted entirely when zap is off."""
    count = min(max(config.zap.count, 1), 15)  # 1-15, encoded in low nibble of flags
    flags = ZC_FLAG_ENABLED | count
    return _tlv(b'ZC', bytes([flags, config.zap.intensity]))


def _build_alarm_hac_block(config: AlarmConfig, alarm_id: int) -> bytes:
    """Build a complete alarm block from AlarmConfig.

    Block layout: HA + length(2 bytes LE) + content. The "HAC"/"HAP"/"HA9"
    etc. that show in hex dumps are coincidental ASCII renderings of the
    1-byte length (with high byte always 0 for typical alarms).

    MH/PH/ZH containers are independently included only when the corresponding
    stim is enabled. The vendor app does not write disabled-stim blocks.
    """
    name_bytes = config.name.encode('utf-8')[:20]
    an_block = _tlv(b'AN', name_bytes)

    # TM: [0x00, minute_bcd, hour_bcd, flag|day_mask]. The high bit (0x80) marks
    # the alarm as armed; bits 0-6 are the weekday repeat mask using the same
    # values as Weekday.* constants. When config.enabled is False we clear the
    # armed bit — the watch fires based on the TM armed bit, NOT the AO byte,
    # so leaving 0x80 set caused disabled alarms to still trigger.
    minute_bcd = _int_to_bcd(config.minute)
    hour_bcd = _int_to_bcd(config.hour)
    day_mask = config.weekdays & 0x7F
    tm_flag = 0x80 if config.enabled else 0x00
    tm_block = _tlv(b'TM', bytes([0x00, minute_bcd, hour_bcd, tm_flag | day_mask]))

    # WD is a device constant in all observed vendor-app packets (0x1E).
    # The actual repeat-day mask lives in TM byte 3.
    wd_block = _tlv(b'WD', bytes([0x1E]))
    wi_block = _tlv(b'WI', struct.pack('<H', config.stimulus_interval))
    # SN is a 2-bit field: bit 0 = snooze enabled, bit 1 = Snooze Zap.
    # Snooze Zap requires snooze to be enabled to actually fire — we mirror
    # the vendor app behavior and only set bit 1 when bit 0 is also set.
    sn_value = 0
    if config.snooze:
        sn_value |= 0x01
        if config.snooze_zap:
            sn_value |= SN_FLAG_SNOOZE_ZAP
    sn_block = _tlv(b'SN', bytes([sn_value]))

    # AO encodes the armed bit, the guarantor task, and the additional
    # wake-up feature flags. When disabled the whole byte is 0; otherwise
    # we OR the guarantor bit with the feature flags.
    if config.enabled:
        ao_value = config.guarantor
        if config.light_sleep:
            ao_value |= AO_FLAG_LIGHT_SLEEP
        if config.escalating:
            ao_value |= AO_FLAG_ESCALATING
        if config.smart_alarm:
            ao_value |= AO_FLAG_SMART_ALARM
    else:
        ao_value = 0x00
    ao_block = _tlv(b'AO', bytes([ao_value]))
    id_block = _tlv(b'ID', struct.pack('<H', alarm_id))

    content = an_block + tm_block + wd_block + wi_block + sn_block + ao_block
    # Jumping Jacks needs a rep-count TLV (JL) sandwiched between AO and MH.
    # Vendor app caps the user-visible slider at 20 reps.
    if config.enabled and config.guarantor == Guarantor.JUMPING_JACKS:
        jl_count = max(1, min(config.jumping_jacks_count, 20))
        content += _tlv(b'JL', bytes([jl_count]))
    # Escalating Alarm adds an ES TLV between AO/JL and MH. Vendor app
    # ships a hardcoded body — no UI sliders for it.
    if config.enabled and config.escalating:
        content += _tlv(b'ES', ES_DEFAULT_BODY)
    # Smart Alarm adds an SM TLV in the same position. Body is also
    # hardcoded — the vendor's "5 min recheck / 30 min expiry" defaults
    # appear to be baked in here without a UI override.
    if config.enabled and config.smart_alarm:
        content += _tlv(b'SM', SM_DEFAULT_BODY)
    if config.vibration.enabled:
        content += _tlv(b'MH', _build_mc_block(config))
    if config.beep.enabled:
        content += _tlv(b'PH', _build_pc_block(config))
    if config.zap.enabled:
        content += _tlv(b'ZH', _build_zc_block(config))
    content += id_block

    return b'HA' + struct.pack('<H', len(content)) + content


def _build_alarm_packet(alarms: List[AlarmConfig], profile: bytes = DEFAULT_PROFILE) -> bytes:
    """
    Build an alarm packet with one or more alarms.

    Args:
        alarms: List of AlarmConfig objects
        profile: Profile name bytes

    Returns:
        Complete packet ready to send to device
    """
    # Build AP header + profile name
    ap_block = b'AP' + struct.pack('<H', len(profile)) + profile

    # Build HAC blocks for each alarm
    hac_blocks = b''
    for i, config in enumerate(alarms, start=1):
        hac_blocks += _build_alarm_hac_block(config, i)

    # Combine content
    content = ap_block + hac_blocks

    # Build packet with CRC
    header = b'AH'
    length = len(content) + 2

    pkt_for_crc = header + struct.pack('<H', length) + b'\x00\x00' + content
    crc = _crc16_ccitt(pkt_for_crc)

    return header + struct.pack('<H', length) + struct.pack('<H', crc) + content


class ShockDevice:
    """Controller for BLE shock devices"""

    def __init__(self, address=None):
        self.address = address
        self.client = None
        self.device = None

    async def find_device(self, timeout=10.0):
        """Scan for device"""
        print(f"Scanning for {DEVICE_NAME_LABEL}...")
        self.device = await BleakScanner.find_device_by_filter(
            lambda d, adv: is_device_name(d.name),
            timeout=timeout
        )
        if self.device:
            self.address = self.device.address
            print(f"Found: {self.device.name} ({self.address})")
            return True
        print("Device not found!")
        return False

    async def connect(self):
        """Connect to device"""
        if not self.address and not await self.find_device():
            return False

        # On Windows (bleak's WinRT backend), passing a bare MAC address
        # to BleakClient does a fresh device lookup that fails with
        # BleakDeviceNotFoundError unless the device is already in the
        # OS's BLE cache. Pass the BLEDevice object from the scan when we
        # have one — bleak then uses it directly and the connect succeeds.
        target = self.device if self.device is not None else self.address
        self.client = BleakClient(target, timeout=20.0)
        try:
            await self.client.connect()
        except Exception as e:
            log_event(f"Connect failed: {type(e).__name__}")
            raise
        print(f"Connected: {self.client.is_connected}")
        log_event("Connected (CLI)" if self.client.is_connected else "Connect failed")
        if self.client.is_connected:
            await self.sync_clock()
        return self.client.is_connected

    async def sync_clock(self) -> bool:
        """Set the watch's clock to this computer's local time, and tell it
        when the next daylight saving change is (see encode_dst_info).

        Done on every connect, like the vendor app. The watch keeps its own
        clock for alarms; if it's wrong (e.g. after the battery ran flat)
        alarms ring at the wrong time or not at all, and only the vendor app
        used to correct it.
        """
        try:
            await self.client.write_gatt_char(CHAR_TIME, encode_device_time(), response=True)
            dst = encode_dst_info()
            if dst:
                await self.client.write_gatt_char(CHAR_BUTTON_CONFIG, dst, response=True)
            log_event("Clock sync: ok" + (" (with DST)" if dst else ""))
            return True
        except Exception as e:
            print(f"(couldn't set the watch clock: {e})")
            log_event(f"Clock sync FAILED: {type(e).__name__}")
            return False

    async def disconnect(self):
        """Disconnect from device"""
        if self.client and self.client.is_connected:
            await self.client.disconnect()
            print("Disconnected")
            log_event("Disconnected (CLI)")

    async def vibrate(self, intensity=100, count=1, on_time=22, off_time=22):
        """
        Vibrate `count` times (1-7). The watch spaces the pulses itself.

        Args:
            intensity: 0-100 (percent).
            count: 1-7, carried in the low 3 bits of byte 0 (see
                encode_instant_action).
            on_time, off_time: sent for byte-compatibility; the watch
                ignores them.
        """
        data = encode_instant_action(intensity, count, on_time, off_time)
        await self.client.write_gatt_char(CHAR_VIBE, data)
        print(f"Vibrate: intensity={intensity}%, count={count}")

    async def beep(self, intensity=80, count=1, on_time=22, off_time=22):
        """Beep `count` times (1-7). Same format as [vibrate]."""
        data = encode_instant_action(intensity, count, on_time, off_time)
        await self.client.write_gatt_char(CHAR_BEEP, data)
        print(f"Beep: intensity={intensity}%, count={count}")

    async def zap(self, intensity=50):
        """
        Trigger electric shock

        Args:
            intensity: 0-100 (percent) - recommend starting low!
        """
        data = bytes([TRIGGER_ENABLED, intensity])
        await self.client.write_gatt_char(CHAR_ZAP, data)
        print(f"Zap: intensity={intensity}%")

    async def led(self, enabled=True, intensity=50):
        """
        Control LED

        Args:
            enabled: True/False
            intensity: 0-100 (percent)
        """
        flag = TRIGGER_ENABLED if enabled else TRIGGER_FLAG
        data = bytes([flag, 0x11, intensity, 0x12, 0x29])  # Pattern from device
        await self.client.write_gatt_char(CHAR_LED, data)
        print(f"LED: {'on' if enabled else 'off'}, intensity={intensity}%")

    async def read_config(self):
        """Read current device configuration"""
        configs = {}
        for name, char in [("vibe", CHAR_VIBE), ("beep", CHAR_BEEP),
                           ("zap", CHAR_ZAP), ("led", CHAR_LED)]:
            try:
                val = await self.client.read_gatt_char(char)
                configs[name] = list(val)
            except:
                configs[name] = None
        return configs

    async def set_button(
        self,
        slot: str,
        action: str,
        count: int = 1,
        intensity: int = 50,
    ) -> bool:
        """Bind one of the watch's 6 button slots (3 buttons x 2 press modes)
        to a stimulus or built-in app action.

        Slot is one of: top-short, top-long, mid-short, mid-long,
        lower-short, lower-long (with middle-/bottom- aliases).

        Action is one of: vibrate, beep, zap, stopwatch, timer, sleep, disabled.
        `count` (1-15) applies only to vibrate/beep/zap.
        `intensity` (0-100) applies only to vibrate/beep/zap.
        """
        slot_id = BUTTON_SLOTS.get(slot.lower())
        if slot_id is None:
            print(f"Unknown slot '{slot}'. Use one of: {', '.join(sorted(set(BUTTON_SLOTS)))}")
            return False
        action_l = action.lower()
        if action_l not in BUTTON_ACTIONS:
            print(f"Unknown action '{action}'. Use one of: {', '.join(BUTTON_ACTIONS)}")
            return False

        count_byte = 0x40 | max(1, min(15, int(count)))
        i = max(0, min(100, int(intensity)))
        params: bytes
        if action_l in ("vibrate", "vibe"):
            params = bytes([0x01, count_byte, 0x0c, i, 0x16, 0x16])
        elif action_l == "beep":
            params = bytes([0x02, count_byte, 0x0c, i, 0x16, 0x16])
        elif action_l in ("zap", "shock"):
            params = bytes([0x03, count_byte, i])
        elif action_l == "stopwatch":
            params = bytes([0x11, 0x02, 0x10, 0x01])
        elif action_l == "timer":
            params = bytes([0x11, 0x02, 0x10, 0x02])
        elif action_l == "sleep":
            params = bytes([0x13, 0x01, 0x02])
        elif action_l in ("disabled", "off"):
            params = bytes([0xff])
        else:
            print(f"Unhandled action '{action_l}'")
            return False

        payload = bytes([0x02, slot_id]) + params
        try:
            await self.client.write_gatt_char(CHAR_BUTTON_CONFIG, payload, response=True)
            print(f"Bound {slot} -> {action_l}"
                  + (f" x{count} @ {i}%" if action_l in ('vibrate', 'vibe', 'beep', 'zap', 'shock') else ""))
            return True
        except Exception as e:
            print(f"Button bind failed: {e}")
            return False

    async def _ask_button_char(self, payload: bytes, done, timeout: float = 3.0) -> List[bytes]:
        """Write `payload` to char 7001 and collect its notifications until
        done(list_so_far) is true or `timeout` passes."""
        got: List[bytes] = []
        finished = asyncio.Event()

        def on_notify(_, d):
            got.append(bytes(d))
            if done(got):
                finished.set()

        await self.client.start_notify(CHAR_BUTTON_CONFIG, on_notify)
        try:
            await self.client.write_gatt_char(CHAR_BUTTON_CONFIG, payload, response=True)
            try:
                await asyncio.wait_for(finished.wait(), timeout)
            except asyncio.TimeoutError:
                pass
        finally:
            await self.client.stop_notify(CHAR_BUTTON_CONFIG)
        return got

    async def listen_buttons(self, on_press) -> None:
        """Call on_press(slot_name_or_None, raw_bytes) for every button press
        until the connection drops. slot_name is None for press events we
        don't recognise (raw bytes are passed so they can be reported)."""
        def cb(_, d):
            d = bytes(d)
            if len(d) == 2 and d[0] == 0x05:
                on_press(parse_button_press(d), d)
        await self.client.start_notify(CHAR_LIVE_EVENTS, cb)
        try:
            while self.client.is_connected:
                await asyncio.sleep(2)
        finally:
            if self.client.is_connected:
                await self.client.stop_notify(CHAR_LIVE_EVENTS)

    async def read_buttons(self) -> Dict[int, ButtonBinding]:
        """Read all 6 button bindings from the watch. Returns {slot_id: binding};
        slots the watch didn't report are missing."""
        def slots(got):
            return {r[0]: r[1] for r in map(parse_button_binding, got) if r}
        got = await self._ask_button_char(bytes([0x01, 0x01]),
                                          lambda g: len(slots(g)) >= len(BUTTON_SLOT_NAMES))
        return slots(got)

    async def read_tns_config(self, mode: int) -> Optional[TnsConfig]:
        """Read the Timer (TnsMode.TIMER) or Stopwatch config stored on the
        watch. None if it didn't answer."""
        got = await self._ask_button_char(bytes([0x10, mode]),
                                          lambda g: parse_tns_reply(b''.join(g)) is not None)
        return parse_tns_reply(b''.join(got))

    async def set_tns_config(self, config: TnsConfig) -> bool:
        """Write a Timer/Stopwatch configuration to the watch.

        Goes through the same characteristic as button rebinding (char 7001)
        but with opcode 0x22. The watch parses the payload, switches its
        display to Timer or Stopwatch mode (per `config.mode`), and arms
        the recurring intervals. Start/stop is done from the watch buttons.
        """
        payload = build_tns_config(config)
        try:
            await self.client.write_gatt_char(CHAR_BUTTON_CONFIG, payload, response=True)
            print(format_tns_config(config))
            return True
        except Exception as e:
            print(f"Timer/Stopwatch config failed: {e}")
            return False

    async def read_hand_raise(self) -> Optional[bytes]:
        """Read the current 4-byte hand-raise config from the watch."""
        try:
            return bytes(await self.client.read_gatt_char(CHAR_HAND_RAISE))
        except Exception as e:
            print(f"Hand-raise read failed: {e}")
            return None

    async def set_hand_raise(
        self,
        enabled: bool,
        hand: str = "right",         # "left" or "right"
        wrist: str = "outside",      # "outside" or "inside"
        stimulus: str = "vibrate",   # vibrate / beep / zap / countdown
        intensity: int = 30,         # 0-100; only zap exposes a slider in vendor app
    ) -> bool:
        """Configure the watch's hand-raise detection feature.

        Mirrors the vendor app's Hand Raise Detection screen. Sends a single
        4-byte write to char 1006 (handle 0x0020 on observed devices).
        """
        if stimulus.lower() not in HAND_RAISE_STIMULI:
            print(f"Unknown stimulus '{stimulus}'. Use one of: vibrate, beep, zap, countdown")
            return False

        flags = 0x06  # bits 1+2 always set
        if enabled: flags |= 0x01
        if wrist.lower() == "inside": flags |= 0x08
        if hand.lower() == "left":   flags |= 0x10

        stim_byte = HAND_RAISE_STIMULI[stimulus.lower()]
        intensity_byte = max(0, min(100, int(intensity)))
        payload = bytes([flags, 0x70, stim_byte, intensity_byte])

        try:
            await self.client.write_gatt_char(CHAR_HAND_RAISE, payload, response=True)
            state = "enabled" if enabled else "disabled"
            print(f"Hand-raise {state} ({hand} hand, {wrist} wrist, {stimulus} @ {intensity_byte}%)")
            return True
        except Exception as e:
            print(f"Hand-raise write failed: {e}")
            return False

    async def set_sleep_tracking(self, enabled: bool) -> bool:
        """Enable or disable automatic sleep tracking on the watch.

        Vendor app writes `[0x02, enabled_flag]` to a vendor-specific
        descriptor at `(char 0x0008 value handle) + 1`. The Windows BLE
        stack and bleak don't expose that descriptor (UUID isn't a
        recognized standard one), so we first try writing the same payload
        to the char value itself — some Pavlok firmware accepts both —
        then fall back to the descriptor write if a UUID exposes it.
        """
        payload = bytes([0x02, 0x01 if enabled else 0x00])
        char = self.client.services.get_characteristic(CHAR_SLEEP_TRACKING)
        if char is None:
            print("Sleep tracking characteristic not found on device")
            return False

        # Attempt 1: write to the char value itself.
        try:
            await self.client.write_gatt_char(CHAR_SLEEP_TRACKING, payload, response=True)
            print(f"Sleep tracking {'enabled' if enabled else 'disabled'}.")
            print("Note: the vendor app schedules sleep tracking on the phone side"
                  " using a time range that's stored locally. Toggling directly via"
                  " libreshock bypasses that — the app may show a blank '-- and --'"
                  " time range until you re-set it in the app.")
            return True
        except Exception as char_err:
            char_error = char_err

        # Attempt 2: descriptor write (will fail on Windows if not enumerated).
        try:
            desc_handle = char.handle + 1
            await self.client.write_gatt_descriptor(desc_handle, payload)
            print(f"Sleep tracking {'enabled' if enabled else 'disabled'} (via descriptor write)")
            return True
        except Exception as desc_err:
            print(f"Sleep tracking write failed.")
            print(f"  char-value attempt: {char_error}")
            print(f"  descriptor attempt: {desc_err}")
            return False

    async def read_sleep_index(self, query_type: int = 0x03, session_id: int = 0,
                                timeout: float = 30.0) -> Optional[bytes]:
        """Pull stored sleep-session data from the watch via char 2002.

        Defaults fetch the full index of type-0x03 records (the watch's own
        sleep-stage classifications). Pass a specific [session_id] to fetch
        just one session, or [query_type]=0x82 for the general event log.

        Returns the assembled raw response (14-byte header + body) or None
        on timeout / error. Use [parse_sleep_sessions] to decode the
        per-session metadata; the per-session TLV body is not yet decoded.
        """
        received = bytearray()
        done = asyncio.Event()
        expected_total = None
        # The first write produces a 14-byte ack notification we don't want
        # mixed in with the real response — discard everything before this
        # flips to False (after the second write goes out).
        capturing_real_response = False

        def callback(_handle, data: bytearray):
            nonlocal expected_total
            if not capturing_real_response:
                return  # discard the first-write ack
            received.extend(data)
            if expected_total is None and len(received) >= 14:
                expected_total = 14 + struct.unpack('<I', received[10:14])[0]
            if expected_total is not None and len(received) >= expected_total:
                done.set()

        try:
            await self.client.start_notify(CHAR_EVENTS, callback)
            sid_bytes = struct.pack('<I', session_id)[:3]
            base = bytes([query_type & 0xFF]) + sid_bytes + bytes([0x00])
            await self.client.write_gatt_char(
                CHAR_EVENTS, base + bytes([0x00, 0x00, 0x00, 0x00]), response=True,
            )
            # Brief pause to let the first-write ack arrive and be discarded.
            await asyncio.sleep(0.3)
            capturing_real_response = True
            await self.client.write_gatt_char(
                CHAR_EVENTS, base + bytes([0xff, 0xff, 0xff, 0xff]), response=True,
            )
            await asyncio.wait_for(done.wait(), timeout=timeout)
        except asyncio.TimeoutError:
            if len(received) == 0:
                return None
            # Best-effort partial return
        finally:
            try:
                await self.client.stop_notify(CHAR_EVENTS)
            except Exception:
                pass
        return bytes(received)

    async def list_sleep_sessions(self) -> List[SleepSession]:
        """Convenience wrapper: fetch the index and parse session metadata."""
        raw = await self.read_sleep_index(query_type=0x03, session_id=0)
        return parse_sleep_sessions(raw or b'')

    async def stop_alarm(self) -> bool:
        """Stop a currently-firing alarm on the device.

        Vendor app sends `[0x02, 0x00]` (no profile) to CTRL when Stop is
        pressed. Device confirms with `[0x56, 0x00, alarm_id, 0x00]` on the
        alarm-notify characteristic.
        """
        await self.client.write_gatt_char(CHAR_CTRL, bytes([0x02, 0x00]), response=True)
        print("Stop sent")
        log_event("Stop alarm sent")
        return True

    async def snooze_alarm(self) -> bool:
        """Snooze a currently-firing alarm on the device.

        Vendor app sends `[0x03, 0x01]` (no profile) to CTRL when Snooze is
        pressed. Device confirms with `[0x55, 0x00, alarm_id, 0x00]` on the
        alarm-notify characteristic.
        """
        await self.client.write_gatt_char(CHAR_CTRL, bytes([0x03, 0x01]), response=True)
        print("Snooze sent")
        log_event("Snooze alarm sent")
        return True

    async def read_battery(self) -> Optional[int]:
        """Read the watch's battery percentage (0-100). Returns None on error."""
        try:
            val = await self.client.read_gatt_char(CHAR_BATTERY)
            return val[0] if val else None
        except Exception as e:
            print(f"Battery read failed: {e}")
            return None

    async def read_device_info(self) -> dict:
        """Read everything shown on the vendor app's Device Info screen.

        Returns a dict with keys: name (BLE adv name), manufacturer, model,
        serial, hardware_revision, firmware_revision, timezone, date, time,
        weekday. Missing fields are omitted.
        """
        out: dict = {}

        # BLE advertisement name (used by the vendor app as "Device name")
        if self.device is not None and self.device.name:
            out["name"] = self.device.name

        # Standard Device Information Service strings
        str_fields = {
            "manufacturer": CHAR_MANUFACTURER,
            "model": CHAR_MODEL,
            "serial": CHAR_SERIAL,
            "hardware_revision": CHAR_HARDWARE_REV,
            "firmware_revision": CHAR_FIRMWARE_REV,
        }
        for key, char in str_fields.items():
            try:
                val = await self.client.read_gatt_char(char)
                out[key] = val.decode("utf-8", errors="ignore").rstrip("\x00").strip()
            except Exception:
                pass

        # Vendor repurposes Software Revision String as timezone ("+100" = UTC+1:00)
        try:
            val = await self.client.read_gatt_char(CHAR_SOFTWARE_REV)
            raw = val.decode("utf-8", errors="ignore").rstrip("\x00").strip()
            out["timezone"] = _format_timezone(raw)
        except Exception:
            pass

        # Date/time on device (char 00001005)
        try:
            val = await self.client.read_gatt_char(CHAR_TIME)
            decoded = _decode_device_time(val)
            if decoded:
                out.update(decoded)
        except Exception:
            pass

        return out

    async def set_alarms(self, alarms: List[AlarmConfig], profile: bytes = DEFAULT_PROFILE) -> bool:
        """
        Set one or more alarms on the device. Pass empty list to clear all alarms.

        A save that's cut off partway (Bluetooth error, dropped connection)
        leaves the watch stuck: it ignores every alarm read until one
        complete save goes through (reproduced on hardware Nov 30 2026). So
        each attempt runs the whole enter-write / data / exit-write sequence,
        and a failed attempt is retried from the start (reconnecting if the
        link dropped) up to ALARM_SAVE_ATTEMPTS times.

        Args:
            alarms: List of AlarmConfig objects (empty list clears alarms)
            profile: Profile name (default: "Single 1")

        Returns:
            True if successful, False otherwise
        """
        packet = _build_alarm_packet(alarms, profile)
        last_error = "no response"
        for attempt in range(1, ALARM_SAVE_ATTEMPTS + 1):
            try:
                if not (self.client and self.client.is_connected):
                    await self.connect()
                response = await self._write_alarm_packet(packet, profile)
            except Exception as e:  # BLE error or disconnect mid-save
                last_error = f"{type(e).__name__}: {e}"
                response = None
            if response is None and self.client and self.client.is_connected:
                # Everything was written but no "saved" reply came: check what
                # the watch holds before retrying (mirrors Android's
                # saveLocked read-back, added Dec 14 2026).
                try:
                    back = [d.config for d in parse_alarm_diagnostics(
                        await self._query_alarms_raw(profile))]
                    if _build_alarm_packet(back) == _build_alarm_packet(alarms):
                        log_event(f"Alarm save attempt {attempt}: no reply, but the watch has the new list (read back)")
                        response = ALARM_SAVE_OK[0]
                except Exception:
                    pass
            if response in ALARM_SAVE_OK:
                log_event(f"Alarm save attempt {attempt}: OK, {len(alarms)} alarms, {len(packet)} bytes")
                save_alarm_backup(self.address, alarms)
                for i, cfg in enumerate(alarms, start=1):
                    days = ','.join(cfg.weekday_names()) if cfg.weekdays != Weekday.EVERYDAY else "Daily"
                    actions = []
                    if cfg.vibration.enabled:
                        actions.append(f"vibe:{cfg.vibration.intensity}%")
                    if cfg.beep.enabled:
                        actions.append(f"beep:{cfg.beep.intensity}%")
                    if cfg.zap.enabled:
                        actions.append(f"zap:{cfg.zap.intensity}%")
                    print(f"Alarm {i}: {cfg.hour:02d}:{cfg.minute:02d} [{days}] - {', '.join(actions)}")
                return True
            if response is not None:
                last_error = response.hex()
            print(f"Alarm save attempt {attempt}/{ALARM_SAVE_ATTEMPTS} failed: {last_error}")
            log_event(f"Alarm save attempt {attempt}/{ALARM_SAVE_ATTEMPTS} FAILED: {last_error}")
            await asyncio.sleep(1.0)
        print(f"Failed to set alarms: {last_error}")
        log_event("Alarm save FAILED after retries: watch may not ring until re-sent")
        print("WARNING: the save was cut off, so the watch may now have a half-written "
              "alarm list and NOT RING. Wake the watch and run:\n"
              "    python libreshock.py alarm --restore")
        return False

    async def _write_retrying(self, char: str, data: bytes, what: str) -> None:
        """Write with response, retrying one failed write (an occasional GATT
        error, ~1 in 10 saves in Dec 2026) up to twice before giving up on the
        whole save. The watch didn't store a refused write, so re-sending it
        is safe. Mirrors ShockDevice.writeCharRetrying on Android."""
        for attempt in range(1, 4):
            try:
                await self.client.write_gatt_char(char, data, response=True)
                if attempt > 1:
                    log_event(f"Alarm save: {what} OK on retry {attempt}")
                return
            except Exception as e:
                if not self.client.is_connected or attempt == 3:
                    raise
                log_event(f"Alarm save: {what} failed ({type(e).__name__}: {e}), retrying")
                await asyncio.sleep(0.15)

    async def _write_alarm_packet(self, packet: bytes, profile: bytes) -> Optional[bytes]:
        """One complete save sequence. Returns the watch's last DATA
        notification (the save result) or None if it sent none."""
        response = []

        def on_notify(sender, data):
            response.append(bytes(data))

        await self.client.start_notify(CHAR_DATA, on_notify)
        await asyncio.sleep(0.2)
        try:
            # Enter write mode
            await self._write_retrying(CHAR_CTRL, bytes([0x01, 0x00]) + profile, "enter-write")
            await asyncio.sleep(0.2)
            # Send packet in 20-byte chunks
            for i in range(0, len(packet), 20):
                await self._write_retrying(CHAR_DATA, packet[i:i + 20], f"data write at byte {i}")
                await asyncio.sleep(0.05)
            # Finalize with empty write
            await self._write_retrying(CHAR_DATA, b'', "finalize write")
            await asyncio.sleep(0.2)
            # Exit write mode
            await self._write_retrying(CHAR_CTRL, bytes([0x00, 0x00]) + profile, "exit-write")
            await asyncio.sleep(0.3)
        finally:
            if self.client.is_connected:
                await self.client.stop_notify(CHAR_DATA)
        return response[-1] if response else None

    async def set_alarm(self, hour: int, minute: int = 0, **kwargs) -> bool:
        """
        Set a single alarm (convenience wrapper).

        Args:
            hour: Hour (0-23)
            minute: Minute (0-59)
            **kwargs: Additional AlarmConfig fields (weekdays, snooze, vibration, beep, zap, etc.)
        """
        config = AlarmConfig(hour=hour, minute=minute, **kwargs)
        return await self.set_alarms([config])

    async def _query_alarms_raw(self, profile: bytes = DEFAULT_PROFILE) -> bytes:
        """Send the 0x06 alarm query and return the watch's complete,
        well-formed AH reply (see alarm_reply_frame).

        The watch firmware occasionally ignores the query outright (seen in
        vendor-app captures too) or the reply arrives truncated, so this
        retries up to ALARM_QUERY_ATTEMPTS times. Each attempt subscribes
        to CTRL just before the query and unsubscribes after, which is
        exactly what the vendor app does.

        Raises AlarmReadError if no attempt yields a valid reply. Callers
        must not treat that as "no alarms": several of them rewrite the
        whole alarm table afterwards, which would wipe the alarms we
        failed to read.
        """
        cmd = bytes([0x06, 0x00]) + profile
        for attempt in range(1, ALARM_QUERY_ATTEMPTS + 1):
            buf = bytearray()
            got_data = asyncio.Event()

            def on_notify(sender, data):
                buf.extend(data)
                got_data.set()

            await self.client.start_notify(CHAR_CTRL, on_notify)
            try:
                await asyncio.sleep(0.1)
                await self.client.write_gatt_char(CHAR_CTRL, cmd, response=True)
                # Wait for the reply to start, then until it's complete or
                # the notifications stop arriving.
                timeout = ALARM_QUERY_FIRST_CHUNK_S
                while alarm_reply_frame(bytes(buf)) is None:
                    got_data.clear()
                    try:
                        await asyncio.wait_for(got_data.wait(), timeout)
                    except asyncio.TimeoutError:
                        break
                    timeout = ALARM_QUERY_CHUNK_GAP_S
            finally:
                await self.client.stop_notify(CHAR_CTRL)

            frame = alarm_reply_frame(bytes(buf))
            if frame is not None:
                log_event(f"Alarm read attempt {attempt}: OK, {len(frame)} bytes")
                return frame
            what = "no reply" if not buf else f"incomplete/corrupt reply ({len(buf)} bytes)"
            print(f"Alarm query attempt {attempt}/{ALARM_QUERY_ATTEMPTS}: {what}")
            log_event(f"Alarm read attempt {attempt}: {what}")
            await asyncio.sleep(0.5)
        raise AlarmReadError(
            "The watch didn't return its alarm list. Try again in a few seconds "
            "(press a button on the watch to make sure it's awake)."
        )

    async def list_alarms(self, profile: bytes = DEFAULT_PROFILE) -> List[AlarmConfig]:
        """
        List current alarms on the device.

        Returns:
            List of AlarmConfig objects with all alarm settings. An empty
            list means the watch confirmed it has no alarms.

        Raises:
            AlarmReadError if the watch didn't answer (see _query_alarms_raw).
        """
        raw = await self._query_alarms_raw(profile)
        alarms = [d.config for d in parse_alarm_diagnostics(raw)]
        if load_alarm_backup(self.address) is None:
            save_alarm_backup(self.address, alarms)  # first read of this watch
        return alarms

    async def validate_alarms(self) -> List['AlarmDiagnostic']:
        """Re-read alarms from the watch and return raw diagnostic info per
        alarm — including the TM byte 3 flag byte and AO byte. Lets callers
        check for internal-consistency bugs like the watch having a
        TM-armed alarm with AO=0 (i.e. the encoder said "disabled" via AO
        but left the TM armed bit set, so the watch fires anyway).

        Raises AlarmReadError if the watch didn't answer."""
        return parse_alarm_diagnostics(await self._query_alarms_raw())


# ---- Local alarm backup ----
# The last alarm list LibreShock saved to (or first read from) each watch.
# Lets the CLI notice when another app replaced the alarms, and re-send them
# when an interrupted save has left the watch ignoring reads
# (`alarm --restore`). Mirrors the Android app's AlarmBackup.
ALARM_BACKUP_DIR = os.path.join(
    os.environ.get('XDG_CONFIG_HOME') or os.path.expanduser('~/.config'), 'libreshock')


EVENT_LOG_MAX_BYTES = 300_000
# How long to keep events, in seconds (0 = unlimited); `log --keep` takes any
# duration like 90s, 30m, 12h, 5d, 2w. The Android app offers a dropdown of
# common values (EventLog.KEEP_OPTIONS). Default 14 days.
EVENT_LOG_DEFAULT_KEEP_S = 14 * 86400
_DURATION_UNITS = {'s': 1, 'm': 60, 'h': 3600, 'd': 86400, 'w': 604800}


def parse_duration(text: str) -> int:
    """'90s' / '30m' / '12h' / '5d' / '2w' -> seconds; 'unlimited' -> 0.
    Raises ValueError for anything else."""
    t = text.strip().lower()
    if t in ('unlimited', 'forever', 'none', '0'):
        return 0
    import re
    m = re.fullmatch(r'(\d+)\s*([smhdw])', t)
    if not m or int(m.group(1)) == 0:
        raise ValueError(f"not a duration: {text!r} (use e.g. 90s, 30m, 12h, 5d, 2w or unlimited)")
    return int(m.group(1)) * _DURATION_UNITS[m.group(2)]


def format_duration(seconds: int) -> str:
    if seconds <= 0:
        return "unlimited"
    for unit, size in (('w', 604800), ('d', 86400), ('h', 3600), ('m', 60)):
        if seconds % size == 0:
            return f"{seconds // size}{unit}"
    return f"{seconds}s"


def _event_log_path() -> str:
    return os.path.join(ALARM_BACKUP_DIR, 'events.log')


def _settings_path() -> str:
    return os.path.join(ALARM_BACKUP_DIR, 'settings.json')


def _load_settings() -> dict:
    try:
        with open(_settings_path()) as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}


def _save_setting(key: str, value) -> None:
    settings = _load_settings()
    settings[key] = value
    os.makedirs(ALARM_BACKUP_DIR, exist_ok=True)
    with open(_settings_path(), 'w') as f:
        json.dump(settings, f, indent=1)


def event_log_enabled() -> bool:
    """Off by default; `log --log-on` / `--log-off` change it."""
    return bool(_load_settings().get('event_log', False))


def set_event_log_enabled(on: bool) -> None:
    _save_setting('event_log', on)


def event_log_keep_seconds() -> int:
    """How long events are kept, in seconds; 0 = unlimited. Default 14 days."""
    try:
        return int(_load_settings().get('event_log_keep_seconds', EVENT_LOG_DEFAULT_KEEP_S))
    except (TypeError, ValueError):
        return EVENT_LOG_DEFAULT_KEEP_S


def set_event_log_keep_seconds(seconds: int) -> None:
    _save_setting('event_log_keep_seconds', seconds)


def log_event(message: str) -> None:
    """Append a timestamped line to ~/.config/libreshock/events.log: connects,
    clock sync, alarm saves/reads, alarms firing, button presses. Kept for
    event_log_keep_seconds() and included in `debug`. Mirrors the Android
    app's EventLog (events.log in app storage). No identifiers are written.
    Off by default (event_log_enabled), like the app's debug-logging toggle."""
    if not event_log_enabled():
        return
    path = _event_log_path()
    try:
        os.makedirs(ALARM_BACKUP_DIR, exist_ok=True)
        with open(path, 'a') as f:
            f.write(f"{datetime.datetime.now():%Y-%m-%d %H:%M:%S}  {message}\n")
        if os.path.getsize(path) > EVENT_LOG_MAX_BYTES * 4 // 3:
            read_event_log()
    except OSError:
        pass


def read_event_log() -> str:
    """The event log, oldest first, after dropping lines older than
    event_log_keep_seconds() and trimming it to EVENT_LOG_MAX_BYTES (neither
    when unlimited)."""
    path = _event_log_path()
    try:
        with open(path) as f:
            lines = f.read().splitlines()
    except OSError:
        return ""
    keep = event_log_keep_seconds()
    if keep <= 0:
        return "".join(l + "\n" for l in lines)
    cutoff = f"{datetime.datetime.now() - datetime.timedelta(seconds=keep):%Y-%m-%d %H:%M:%S}"
    lines = [l for l in lines if len(l) < 19 or l[:19] >= cutoff]
    while lines and sum(len(l) + 1 for l in lines) > EVENT_LOG_MAX_BYTES:
        lines = lines[len(lines) // 10 + 1:]
    text = "".join(l + "\n" for l in lines)
    try:
        with open(path, 'w') as f:
            f.write(text)
    except OSError:
        pass
    return text


def _alarm_backup_path(address: Optional[str]) -> str:
    key = (address or 'default').replace(':', '').replace('-', '').lower()
    return os.path.join(ALARM_BACKUP_DIR, f'alarms-{key}.json')


def load_alarm_backup(address: Optional[str]) -> Optional[List[AlarmConfig]]:
    """The backed-up alarm list for this watch, or None if there isn't one."""
    try:
        with open(_alarm_backup_path(address)) as f:
            packet = bytes.fromhex(json.load(f)['packet'])
    except (OSError, ValueError, KeyError):
        return None
    return [d.config for d in parse_alarm_diagnostics(packet)]


def save_alarm_backup(address: Optional[str], alarms: List[AlarmConfig]) -> None:
    try:
        os.makedirs(ALARM_BACKUP_DIR, exist_ok=True)
        with open(_alarm_backup_path(address), 'w') as f:
            json.dump({'saved': datetime.datetime.now().isoformat(timespec='seconds'),
                       'packet': _build_alarm_packet(alarms).hex()}, f)
    except OSError as e:
        print(f"(couldn't save local alarm backup: {e})")


def _normalize_one_shots(alarms: List[AlarmConfig]) -> List[AlarmConfig]:
    out = []
    for c in alarms:
        c = copy.deepcopy(c)
        if c.weekdays == 0:
            c.enabled = True
        out.append(c)
    return out


def alarm_lists_match(a: List[AlarmConfig], b: List[AlarmConfig]) -> bool:
    """True if both lists encode to the same packet, ignoring the on/off
    state of one-shot alarms: the watch switches a one-shot off itself once
    it has rung, which isn't a change made by another app. Mirrors Android's
    alarmListsMatch."""
    return _build_alarm_packet(_normalize_one_shots(a)) == _build_alarm_packet(_normalize_one_shots(b))


# ---- Battery history ----
# A local log of battery readings per watch, so `battery --history` can show
# how the level changed over time. Same rules as the Android BatteryHistory:
# a reading is saved only if it's the first, the level moved by 2% or more
# (the watch's reading flickers by 1%), or 10 minutes have passed since the
# last saved one; anything older than 14 days is deleted. File format: one `<unix ms>,<percent>` line per sample.
BATTERY_HISTORY_MIN_INTERVAL_S = 10 * 60
BATTERY_HISTORY_MIN_CHANGE = 2
BATTERY_HISTORY_MAX_AGE_S = 14 * 24 * 3600


def _battery_history_path(address: Optional[str]) -> str:
    key = (address or 'default').replace(':', '').replace('-', '').lower()
    return os.path.join(ALARM_BACKUP_DIR, f'battery-{key}.csv')


def load_battery_history(address: Optional[str] = None,
                         now: Optional[float] = None) -> List[tuple]:
    """[(unix seconds, percent), ...] oldest first, last 14 days only.
    With no address, uses the most recently updated watch's log."""
    import glob
    path = _battery_history_path(address)
    if address is None and not os.path.exists(path):
        files = glob.glob(os.path.join(ALARM_BACKUP_DIR, 'battery-*.csv'))
        if not files:
            return []
        path = max(files, key=os.path.getmtime)
    now = now if now is not None else datetime.datetime.now().timestamp()
    out = []
    try:
        with open(path) as f:
            for line in f:
                parts = line.strip().split(',')
                if len(parts) != 2:
                    continue
                try:
                    ts, pct = int(parts[0]) / 1000.0, int(parts[1])
                except ValueError:
                    continue
                if now - ts <= BATTERY_HISTORY_MAX_AGE_S:
                    out.append((ts, pct))
    except OSError:
        return []
    return sorted(out)


def record_battery_sample(address: Optional[str], percent: int,
                          now: Optional[float] = None) -> bool:
    """Save a reading if it's new information. Returns True if saved."""
    now = now if now is not None else datetime.datetime.now().timestamp()
    history = load_battery_history(address, now)
    if history:
        last_ts, last_pct = history[-1]
        if (abs(percent - last_pct) < BATTERY_HISTORY_MIN_CHANGE
                and now - last_ts < BATTERY_HISTORY_MIN_INTERVAL_S):
            return False
    history.append((now, percent))
    try:
        os.makedirs(ALARM_BACKUP_DIR, exist_ok=True)
        # Rewrite rather than append, so samples past 14 days are deleted.
        with open(_battery_history_path(address), 'w') as f:
            for ts, pct in history:
                f.write(f"{int(ts * 1000)},{pct}\n")
    except OSError as e:
        print(f"(couldn't save battery history: {e})")
        return False
    return True


# ---- Alarm list sorting ----
# Display order only. The watch stores alarms in the order they were saved,
# and commands like `--enable N` use that position, so sorting returns
# positions rather than reordering the list. Mirrors the Android AlarmSort.
ALARM_SORTS = ('time', 'soonest', 'newest', 'watch')


def alarm_next_fire(cfg: AlarmConfig,
                    now: Optional[datetime.datetime] = None) -> Optional[datetime.datetime]:
    """When this alarm will next ring, ignoring whether it's enabled.
    One-shot alarms (no repeat days) ring today if the time hasn't passed,
    else tomorrow."""
    now = now or datetime.datetime.now()
    mask = cfg.weekdays & 0x7F
    at = datetime.time(min(max(cfg.hour, 0), 23), min(max(cfg.minute, 0), 59))
    if mask == 0:
        today = datetime.datetime.combine(now.date(), at)
        return today if today > now else today + datetime.timedelta(days=1)
    for offset in range(8):
        date = now.date() + datetime.timedelta(days=offset)
        bit = 1 << ((date.weekday() + 1) % 7)   # Sun=0x01, Mon=0x02 ... Sat=0x40
        if not mask & bit:
            continue
        candidate = datetime.datetime.combine(date, at)
        if offset == 0 and candidate <= now:
            continue
        return candidate
    return None


def sorted_alarm_indices(alarms: List[AlarmConfig], by: str = 'time',
                         now: Optional[datetime.datetime] = None) -> List[int]:
    """Watch positions (0-based) in display order.
    - 'time': time of day, earliest first (06:00, 06:30, 07:00)
    - 'soonest': enabled alarms by when they next ring, then disabled ones
      by time of day
    - 'newest': most recently added first (end of the watch's list)
    - 'watch': the order the alarms are stored on the watch"""
    idx = list(range(len(alarms)))
    if by == 'watch':
        return idx
    if by == 'newest':
        return idx[::-1]
    by_time = lambda i: (alarms[i].hour, alarms[i].minute, i)
    if by == 'soonest':
        now = now or datetime.datetime.now()
        def key(i):
            a = alarms[i]
            nxt = alarm_next_fire(a, now) if a.enabled else None
            return (0, nxt, i) if nxt else (1, datetime.datetime.max, by_time(i))
        return sorted(idx, key=key)
    return sorted(idx, key=by_time)


MAX_SERIES_COPIES = 10


def duplicate_alarm_series(alarm: AlarmConfig, copies: int,
                           minutes_apart: int) -> List[AlarmConfig]:
    """Return ``copies`` copies of ``alarm`` spaced ``minutes_apart`` after it.

    E.g. a 06:45 alarm with copies=3, minutes_apart=5 gives 06:50, 06:55
    and 07:00. Everything except the time is copied. If a copy lands past
    midnight, a repeating alarm's day mask moves forward a day, so a
    Mon 23:55 alarm copied to 00:05 fires early Tuesday. One-shot alarms
    (mask 0) stay one-shot.
    """
    if not 1 <= copies <= MAX_SERIES_COPIES:
        raise ValueError(f"copies must be 1-{MAX_SERIES_COPIES}")
    if not 1 <= minutes_apart <= 720:
        raise ValueError("minutes apart must be 1-720")
    out = []
    start = alarm.hour * 60 + alarm.minute
    for i in range(1, copies + 1):
        total = start + i * minutes_apart
        days_on = (total // 1440) % 7
        mask = alarm.weekdays & 0x7F
        if days_on and mask:
            mask = ((mask << days_on) | (mask >> (7 - days_on))) & 0x7F
        c = copy.deepcopy(alarm)
        c.hour, c.minute = (total % 1440) // 60, total % 60
        c.weekdays = mask
        out.append(c)
    return out


def _parse_weekdays(days_str: str) -> int:
    """Parse weekday string to bitmask.
    Accepts: 'daily'/'everyday'/'all', 'weekdays'/'workdays', 'weekends'/'weekend',
    'none' (one-shot, no repeat), or a comma list like 'mon,wed,fri'."""
    days_str = days_str.lower().strip()

    if days_str in ('daily', 'everyday', 'all'):
        return Weekday.EVERYDAY
    if days_str in ('weekdays', 'workdays'):
        return Weekday.WEEKDAYS
    if days_str in ('weekends', 'weekend'):
        return Weekday.WEEKENDS
    if days_str in ('none', 'once', 'one-shot', 'oneshot'):
        return 0  # one-shot today; TM byte 3 = 0x80 with no day bits

    day_map = {
        'sun': Weekday.SUNDAY, 'sunday': Weekday.SUNDAY,
        'mon': Weekday.MONDAY, 'monday': Weekday.MONDAY,
        'tue': Weekday.TUESDAY, 'tuesday': Weekday.TUESDAY,
        'wed': Weekday.WEDNESDAY, 'wednesday': Weekday.WEDNESDAY,
        'thu': Weekday.THURSDAY, 'thursday': Weekday.THURSDAY,
        'fri': Weekday.FRIDAY, 'friday': Weekday.FRIDAY,
        'sat': Weekday.SATURDAY, 'saturday': Weekday.SATURDAY,
    }

    mask = 0
    for day in days_str.replace(' ', '').split(','):
        if day in day_map:
            mask |= day_map[day]
        else:
            raise ValueError(f"Unknown day: {day}")
    return mask if mask else Weekday.EVERYDAY


def _print_alarm(idx: int, cfg: AlarmConfig):
    """Pretty print an alarm configuration"""
    days = ','.join(cfg.weekday_names()) if cfg.weekdays != Weekday.EVERYDAY else "Daily"
    status = "ON" if cfg.enabled else "OFF"
    print(f"\n  Alarm {idx}: {cfg.hour:02d}:{cfg.minute:02d} [{days}] - {status}")
    print(f"    Name: {cfg.name}")
    print(f"    Snooze: {'Yes' if cfg.snooze else 'No'}")
    print(f"    Interval: {cfg.stimulus_interval}s between triggers")
    print(f"    Vibration: {'ON' if cfg.vibration.enabled else 'OFF'} - {cfg.vibration.count}x @ {cfg.vibration.intensity}%")
    print(f"    Beep: {'ON' if cfg.beep.enabled else 'OFF'} - {cfg.beep.count}x @ {cfg.beep.intensity}%")
    print(f"    Zap: {'ON' if cfg.zap.enabled else 'OFF'} - @ {cfg.zap.intensity}%")
    guarantor_names = {
        Guarantor.NONE: "None",
        Guarantor.JUMPING_JACKS: f"Jumping Jacks ({cfg.jumping_jacks_count} reps)",
        Guarantor.QR_CODE: "QR code scan",
        Guarantor.PUZZLE: "Puzzle unlock",
    }
    if cfg.guarantor != Guarantor.NONE:
        print(f"    Guarantor: {guarantor_names.get(cfg.guarantor, f'unknown 0x{cfg.guarantor:02x}')}")
    extras = []
    if cfg.snooze_zap: extras.append("Snooze Zap")
    if cfg.light_sleep: extras.append("Light Sleep")
    if cfg.escalating: extras.append("Escalating")
    if cfg.smart_alarm: extras.append("Smart Alarm")
    if extras:
        print(f"    Wake-up features: {', '.join(extras)}")


def print_help():
    """Print comprehensive help message"""
    help_text = """
LibreShock - BLE Shock Device Controller

USAGE:
    python libreshock.py <action> [options]

ACTIONS:
    vibe      Trigger vibration
    beep      Trigger beep/buzzer
    zap       Trigger electric shock
    led       Control LED
    alarm     Manage alarms
    stop      Stop a currently-firing alarm
    snooze    Snooze a currently-firing alarm
    battery   Show watch battery percentage
    info      Show device info (manufacturer, model, serial, fw/hw versions)
    sleep     Sleep tracking: --on / --off to toggle on the watch,
              --list to enumerate stored sessions, --list --decode for
              per-night Awake/Sleep/Deep totals, optional --estimate-rem
              to approximate the Light/REM split.
    handraise Configure hand-raise detection (--on/--off, --hand, --wrist, --stim)
    button    Rebind one of the watch's hardware-button slots (--slot, --act)
    debug     Print a debug report (services, chars, descriptors, device info)
              for use in bug reports. Redirect to a file with `> debug.txt`.
    log       Show the event log; --log-on / --log-off to keep it (off by default),
              --keep <90s|30m|12h|5d|2w|unlimited>
    status    Show device configuration
    help      Show this help message

COMMON OPTIONS:
    -a, --address <addr>    BLE device address (auto-detect if omitted)
    -i, --intensity <0-100> Action intensity (default: 50)
    -c, --count <1-7>       Pulse count for vibe/beep (default: 1)

EXAMPLES:

  Instant Actions:
    python libreshock.py vibe -i 100 -c 3    # Vibrate 100%, 3 pulses
    python libreshock.py beep -i 80 -c 2     # Beep 80%, 2 times
    python libreshock.py zap -i 50           # Zap at 50% (start low!)
    python libreshock.py status              # Show device config

  Alarm Management:
    python libreshock.py alarm --list        # List all alarms

    # Set alarm at 7:30 AM, weekdays only
    python libreshock.py alarm -t 7:30 --days weekdays

    # Full alarm config: 8AM daily, vibe+zap, no beep
    python libreshock.py alarm -t 8:00 --name "Wake up" \\
        --days daily --vibe 80 --beep off --zap 50 --interval 15

    # Add alarm to existing ones
    python libreshock.py alarm --add 9:00

ALARM OPTIONS:
    -t, --time <HH:MM>      Alarm time (24h format, can repeat)
    --add <HH:MM>           Add to existing alarms
    -l, --list              List current alarms
    --clear                 Clear all alarms
    -n, --name <name>       Alarm name (default: "alarm")
    -d, --days <days>       Repeat days: daily, weekdays, weekends,
                            or comma-separated: mon,tue,wed,thu,fri
    --vibe <0-100|off>      Vibration intensity or 'off'
    --beep <0-100|off>      Beep volume or 'off'
    --zap <0-100|off>       Zap intensity or 'off'
    --vibe-count <n>        Vibration count (default: 5)
    --beep-count <n>        Beep count (default: 5)
    --interval <sec>        Seconds between stimuli (default: 15)
    --snooze/--no-snooze    Enable/disable snooze (default: on)

Full per-command flag reference: docs/CLI.md
"""
    print(help_text)


def _redact_address(addr: Optional[str]) -> str:
    """Replace the last 3 octets of a MAC with XX so the OUI (manufacturer) is
    still visible for debugging but the unique device id isn't."""
    if not addr or len(addr) < 8:
        return "XX:XX:XX:XX:XX:XX"
    parts = addr.split(":")
    if len(parts) != 6:
        return "XX:XX:XX:XX:XX:XX"
    return ":".join(parts[:3] + ["XX", "XX", "XX"])


def _redact_name(name: Optional[str]) -> str:
    """Strip the unique suffix from a BLE name. Handles both schemes:
    `Pavlok-3-XXXX` → `Pavlok-3-XXXX` and `Pav4-8cbf` → `Pav4-XXXX`.
    The last hyphen-separated segment is the unique device id."""
    if not name:
        return "(unknown)"
    parts = name.split("-")
    if len(parts) >= 2:
        return "-".join(parts[:-1]) + "-XXXX"
    return name


def _redact_serial(value: bytes) -> bytes:
    """Replace any printable hex-id payload with X's of the same length."""
    return b"X" * len(value)


# Standard GATT characteristics that contain unique device identifiers we
# want to redact in censored debug reports.
_REDACT_CHAR_UUIDS = {
    "00002a00-0000-1000-8000-00805f9b34fb",  # GAP Device Name
    "00002a25-0000-1000-8000-00805f9b34fb",  # Serial Number String
}


async def _print_debug_report(device: "ShockDevice", censor: bool = False) -> None:
    """Dump a human-readable report describing the connected device: BLE name,
    all DIS strings, every service / characteristic / descriptor with read
    values. Designed to be redirected to a file so users with non-Pavlok-3
    devices can paste it into a bug report and we can extend support.

    Usage:
        python libreshock.py debug > libreshock-debug.txt
        python libreshock.py debug --censor > debug.txt   # safer for sharing
    """
    import datetime
    print("# LibreShock debug report")
    print(f"Generated: {datetime.datetime.now().isoformat(timespec='seconds')}")
    print(f"Library:   libreshock.py")
    if censor:
        print(f"Censored:  yes (BLE MAC, name suffix, serial redacted)")
    print()

    # Advertisement name + DIS strings
    print("## Device")
    ble_name = device.device.name if device.device is not None else None
    print(f"  ble_name: {_redact_name(ble_name) if censor else ble_name}")
    print(f"  address:  {_redact_address(device.address) if censor else device.address}")
    info = await device.read_device_info()
    for key, value in info.items():
        if censor and key == "serial" and isinstance(value, str):
            value = "X" * len(value)
        if censor and key == "name" and isinstance(value, str):
            value = _redact_name(value)
        print(f"  {key}: {value}")
    print()

    # Battery
    print("## Battery")
    pct = await device.read_battery()
    print(f"  level: {pct}%" if pct is not None else "  level: (read failed)")
    print()

    # Service tree with descriptors
    print("## GATT services")
    for service in device.client.services:
        print(f"SERVICE {service.uuid}")
        for char in service.characteristics:
            props = ",".join(char.properties)
            line = f"  CHAR {char.uuid}  handle=0x{char.handle:04x}  [{props}]"
            if "read" in char.properties:
                try:
                    val = await device.client.read_gatt_char(char.uuid)
                    if censor and str(char.uuid).lower() in _REDACT_CHAR_UUIDS:
                        val = _redact_serial(val)
                    ascii_part = "".join(chr(b) if 32 <= b < 127 else "." for b in val)
                    line += f"  value={val.hex()} ascii={ascii_part!r}"
                except Exception as e:
                    line += f"  read_error={e}"
            print(line)
            for desc in char.descriptors:
                dline = f"      DESC {desc.uuid}  handle=0x{desc.handle:04x}"
                try:
                    dval = await device.client.read_gatt_descriptor(desc.handle)
                    dline += f"  value={bytes(dval).hex()}"
                except Exception as e:
                    dline += f"  read_error={e}"
                print(dline)
    print()
    # The watch's general event log (query 0x82). Includes copies of recent
    # alarm-table writes, so it helps diagnose (and recover from) an alarm
    # list being overwritten. Mirrors the Android debug report.
    print("## Event log (query 0x82)")
    try:
        log = await device.read_sleep_index(query_type=0x82, session_id=0)
    except Exception:
        log = None
    if not log:
        print("  (no reply)")
    else:
        print(f"  {len(log)} bytes")
        for k in range(0, len(log), 32):
            print("  " + log[k:k + 32].hex())
    print()
    print(f"## LibreShock event log (kept: {format_duration(event_log_keep_seconds())})")
    events = read_event_log().splitlines()
    if not events:
        print("  (empty: turn it on with `python libreshock.py log --log-on`)")
    for line in events:
        print("  " + line)
    print()
    print("# end of report")


async def _listen_buttons_cli(device: "ShockDevice", on: List[List[str]]) -> None:
    """`button --listen`: report presses, run --on commands, and reconnect
    (15 s, then backing off to 5 min) whenever the watch drops."""
    commands = {}
    for slot, cmd in on:
        slot_id = BUTTON_SLOTS.get(slot.lower())
        if slot_id is None:
            print(f"Unknown slot '{slot}'. Use one of: {', '.join(sorted(set(BUTTON_SLOTS)))}")
            return
        commands[BUTTON_SLOT_NAMES[slot_id]] = cmd

    def on_press(name, raw):
        stamp = datetime.datetime.now().strftime("%H:%M:%S")
        if name is None:
            print(f"{stamp}  unknown press {raw.hex()}", flush=True)
            return
        cmd = commands.get(name)
        print(f"{stamp}  {name}" + (f"  -> {cmd}" if cmd else ""), flush=True)
        log_event(f"Button {name}" + (" -> ran command" if cmd else ""))
        if cmd:
            subprocess.Popen(cmd, shell=True)

    print("Listening for button presses (Ctrl-C to stop). Tip: bind the slots "
          "you use here to 'disabled' so the watch doesn't also buzz or zap.", flush=True)
    wait = 15
    try:
        while True:
            if device.client and device.client.is_connected:
                wait = 15
                await device.listen_buttons(on_press)
                print("Watch disconnected, reconnecting...", flush=True)
            await asyncio.sleep(wait)
            if not await device.connect():
                wait = min(wait * 2, 300)
    except (KeyboardInterrupt, asyncio.CancelledError):
        pass


async def main():
    parser = argparse.ArgumentParser(
        description="LibreShock - BLE Shock Device Controller",
        formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("action", nargs='?', default="help",
                        choices=["vibe", "beep", "zap", "led", "alarm", "stop", "snooze",
                                 "battery", "info", "sleep", "handraise", "button",
                                 "timer", "stopwatch", "debug", "status", "log", "help"],
                        help="Action to perform")

    # Common options
    parser.add_argument("-a", "--address", type=str, default=None,
                        help="Device BLE address (optional)")
    parser.add_argument("-i", "--intensity", type=int, default=50,
                        help="Intensity 0-100 (default: 50)")
    parser.add_argument("-c", "--count", type=int, default=1,
                        help="Pulse count for vibe/beep, 1-7 (default: 1)")

    # Alarm options
    parser.add_argument("-t", "--time", type=str, action="append",
                        help="Alarm time HH:MM (can use multiple times)")
    parser.add_argument("--add", type=str, action="append",
                        help="Add alarm to existing ones HH:MM")
    parser.add_argument("--validate", action="store_true",
                        help="With 'alarm': re-read alarms from the watch and check the "
                             "raw armed-state bytes for internal-consistency bugs "
                             "(e.g. an alarm that looks disabled but the watch will "
                             "still fire). Reports any inconsistencies found.")
    parser.add_argument("--history", action="store_true",
                        help="With 'battery': show the logged battery readings from the "
                             "last 14 days (no watch connection needed)")
    parser.add_argument("--sort", choices=ALARM_SORTS, default="time",
                        help="With 'alarm --list': order by time of day (default), "
                             "soonest (next to ring first), newest (last added first) "
                             "or watch (as stored on the watch)")
    parser.add_argument("-l", "--list", action="store_true",
                        help="List current alarms (alarm), button bindings (button) "
                             "or the stored timer/stopwatch config")
    parser.add_argument("--restore", action="store_true",
                        help="With 'alarm': re-send the last alarm list LibreShock saved to "
                             "this watch. Use it if another app replaced your alarms, or if "
                             "alarm reads keep failing (an interrupted save leaves the watch "
                             "ignoring reads until a full save goes through)")
    parser.add_argument("--clear", action="store_true",
                        help="Clear all alarms")
    parser.add_argument("--enable", type=int, metavar="INDEX",
                        help="Enable the alarm at the given 1-based index (see --list)")
    parser.add_argument("--disable", type=int, metavar="INDEX",
                        help="Disable the alarm at the given 1-based index (see --list)")
    parser.add_argument("--duplicate", type=int, metavar="INDEX",
                        help="Copy the alarm at the given 1-based index (see --list) "
                             "into a series of later alarms; use with --copies/--spacing")
    parser.add_argument("--copies", type=int, default=1,
                        help=f"With --duplicate: number of copies, 1-{MAX_SERIES_COPIES} (default: 1)")
    parser.add_argument("--spacing", type=int, default=5, metavar="MINUTES",
                        help="With --duplicate: minutes between each copy (default: 5)")
    parser.add_argument("-n", "--name", type=str, default="alarm",
                        help="Alarm name (default: alarm)")
    parser.add_argument("-d", "--days", type=str, default="daily",
                        help="Repeat days: daily, weekdays, weekends, or mon,tue,wed...")
    parser.add_argument("--vibe", type=str, default="50",
                        help="Vibration intensity 0-100 or 'off'")
    parser.add_argument("--beep", type=str, default="50",
                        help="Beep intensity 0-100 or 'off'")
    parser.add_argument("--zap", type=str, default="50",
                        help="Zap intensity 0-100 or 'off'")
    parser.add_argument("--vibe-count", type=int, default=5,
                        help="Vibration count (default: 5)")
    parser.add_argument("--beep-count", type=int, default=5,
                        help="Beep count (default: 5)")
    parser.add_argument("--interval", type=int, default=15,
                        help="Seconds between stimuli (default: 15)")
    parser.add_argument("--snooze", dest="snooze", action="store_true", default=True,
                        help="Enable snooze (default)")
    parser.add_argument("--no-snooze", dest="snooze", action="store_false",
                        help="Disable snooze")
    parser.add_argument("--guarantor", type=str, default="none",
                        choices=["none", "jjacks", "jumping-jacks", "qr", "qr-code", "puzzle"],
                        help="Wake-up guarantor task that must be completed to stop the alarm "
                             "(default: none). Note: the Python CLI sets the flag on the watch; "
                             "actually completing a scan / puzzle requires the Android app.")
    parser.add_argument("--jjacks", type=int, default=5,
                        help="Required Jumping-Jacks reps when --guarantor=jjacks (1-20, default: 5)")

    # Additional wake-up feature flags. Each is independent; can be combined
    # with any guarantor.
    parser.add_argument("--snooze-zap", dest="snooze_zap", action="store_true",
                        help="Give a zap when the alarm is snoozed (requires --snooze)")
    parser.add_argument("--light-sleep", dest="light_sleep", action="store_true",
                        help="Watch monitors actigraphy and fires up to 20 min early if you're in light sleep")
    parser.add_argument("--escalating", action="store_true",
                        help="Stim intensity ramps up over time until you wake or hit the cap")
    parser.add_argument("--smart-alarm", dest="smart_alarm", action="store_true",
                        help="After dismiss, watch re-arms if it detects no motion (~5 min default, ~30 min total)")

    # Sleep-tracking + hand-raise shared on/off flags
    parser.add_argument("--on", dest="sleep_on", action="store_true",
                        help="With 'sleep'/'handraise' action: turn the feature on")
    parser.add_argument("--off", dest="sleep_off", action="store_true",
                        help="With 'sleep'/'handraise' action: turn the feature off")

    # Hand-raise specifics
    parser.add_argument("--hand", type=str, default="right", choices=["left", "right"],
                        help="Hand-raise: which hand the watch is on (default: right)")
    parser.add_argument("--wrist", type=str, default="outside", choices=["inside", "outside"],
                        help="Hand-raise: wrist position (default: outside)")
    parser.add_argument("--stim", type=str, default="vibrate",
                        choices=["vibrate", "vibe", "beep", "zap", "shock", "countdown"],
                        help="Hand-raise stimulus type (default: vibrate)")

    # Button rebinding
    parser.add_argument("--slot", type=str,
                        choices=list(BUTTON_SLOTS.keys()),
                        help="Button slot for the 'button' action")
    parser.add_argument("--act", type=str,
                        choices=list(BUTTON_ACTIONS),
                        help="Action to bind to the slot")

    parser.add_argument("--log-on", action="store_true",
                        help="With 'log': start keeping the 14-day event log (off by default)")
    parser.add_argument("--log-off", action="store_true",
                        help="With 'log': stop keeping the event log")
    parser.add_argument("--keep", type=str, metavar="DURATION",
                        help="With 'log': how long to keep events, e.g. 90s, 30m, "
                             "12h, 5d, 2w or unlimited (default 14d)")
    parser.add_argument("--listen", action="store_true",
                        help="With 'button': print every button press (and run --on "
                             "commands) until Ctrl-C. Reconnects if the watch drops.")
    parser.add_argument("--run", nargs=2, action="append", metavar=("SLOT", "CMD"),
                        help="With 'button --listen': run shell command CMD when SLOT "
                             "is pressed, e.g. --run mid-long 'playerctl play-pause'. "
                             "Repeatable.")

    # Debug-report options
    parser.add_argument("--censor", action="store_true",
                        help="With 'debug': redact identifying info (BLE MAC, "
                             "BLE name suffix, serial number)")

    # Timer & Stopwatch options
    parser.add_argument("--every", type=int, default=5, metavar="SEC",
                        help="With 'timer'/'stopwatch': stim interval in seconds (1-255, default: 5)")
    parser.add_argument("--duration", type=int, default=60, metavar="SEC",
                        help="With 'timer': countdown duration in seconds (default: 60). Ignored for 'stopwatch'.")

    # Sleep history options
    parser.add_argument("--dump-session", type=int, default=None, metavar="SID",
                        help="With 'sleep': dump raw bytes for one session ID to sleep-session-<sid>.bin")
    parser.add_argument("--decode", action="store_true",
                        help="With 'sleep --list': decode each session into per-night summaries "
                             "(bedtime, wake, Awake/Sleep/Deep totals).")
    parser.add_argument("--estimate-rem", action="store_true",
                        help="With 'sleep --list --decode': also estimate Light/REM split of the "
                             "Sleep band. The watch only stores 3 stages — the vendor app applies "
                             "a proprietary classifier to split Sleep. Our estimate is approximate.")

    args = parser.parse_args()

    # Handle help
    if args.action == "help":
        print_help()
        return

    # Battery history is read from the local log: no connection needed.
    if args.action == "log":
        # Offline: the event log lives on this computer.
        if args.log_on or args.log_off:
            set_event_log_enabled(bool(args.log_on))
        if args.keep:
            try:
                set_event_log_keep_seconds(parse_duration(args.keep))
            except ValueError as e:
                print(e)
                return
        on = event_log_enabled()
        print(f"Event log is {'ON' if on else 'OFF'}, keeping "
              f"{format_duration(event_log_keep_seconds())} ({_event_log_path()})")
        if not on:
            print("Turn it on with: python libreshock.py log --log-on")
        text = read_event_log()
        if text:
            print()
            print(text, end="")
        return

    if args.action == "battery" and args.history:
        history = load_battery_history(args.address)
        if not history:
            print("No battery history yet. Run `python libreshock.py battery` "
                  "to take a reading (each one is logged).")
            return
        print(f"Battery history (last 14 days, {len(history)} readings):")
        prev_day = None
        for ts, pct in history:
            dt = datetime.datetime.fromtimestamp(ts)
            day = dt.strftime('%a %d %b')
            bar = '#' * round(pct / 5)
            print(f"  {day if day != prev_day else '':10s} {dt:%H:%M}  {pct:3d}%  {bar}")
            prev_day = day
        return

    if args.action in ("vibe", "beep") and not 1 <= args.count <= MAX_ACTION_COUNT:
        print(f"--count must be 1-{MAX_ACTION_COUNT} (the watch's limit)")
        return

    device = ShockDevice(args.address)

    if not await device.connect():
        return

    try:
        if args.action == "vibe":
            await device.vibrate(intensity=args.intensity, count=args.count)
        elif args.action == "beep":
            await device.beep(intensity=args.intensity, count=args.count)
        elif args.action == "zap":
            await device.zap(intensity=args.intensity)
        elif args.action == "led":
            await device.led(enabled=True, intensity=args.intensity)
        elif args.action == "stop":
            await device.stop_alarm()
        elif args.action == "snooze":
            await device.snooze_alarm()
        elif args.action == "sleep":
            requested = None
            if args.sleep_on: requested = True
            elif args.sleep_off: requested = False
            if args.list:
                # List all stored sleep sessions on the watch.
                sessions = await device.list_sleep_sessions()
                if not sessions:
                    print("No sleep sessions found (or fetch failed).")
                else:
                    from datetime import datetime as _dt, timezone
                    print(f"Found {len(sessions)} sleep sessions on watch:")
                    for s in sessions:
                        try:
                            dt = _dt.fromtimestamp(s.timestamp, tz=timezone.utc)
                            dt_str = dt.astimezone().strftime("%Y-%m-%d %H:%M %Z")
                        except Exception:
                            dt_str = f"ts={s.timestamp}"
                        print(f"  sid={s.sid:3d}  {dt_str}  ({len(s.body)} bytes)")
                        if args.decode:
                            decoded = parse_sleep_session_body(
                                s.body, s.sid, s.timestamp,
                                estimate_rem_split=args.estimate_rem,
                            )
                            if not decoded.nights:
                                print("        (no sleep recorded in this session)")
                            if decoded.skipped_not_worn:
                                print(f"        ({decoded.skipped_not_worn} period(s) skipped: "
                                      f"watch not worn, e.g. charging)")
                            for night in decoded.nights:
                                bt = _dt.fromtimestamp(
                                    night.bedtime, tz=timezone.utc).astimezone()
                                wk = _dt.fromtimestamp(
                                    night.wake_time, tz=timezone.utc).astimezone()
                                total_min = night.duration_seconds // 60
                                print(f"        bed {bt.strftime('%a %d %b %H:%M')} "
                                      f"-> wake {wk.strftime('%H:%M')}  "
                                      f"(tracked {total_min//60}h{total_min%60:02d}m)")
                                a = night.awake_seconds // 60
                                d = night.deep_seconds // 60
                                if night.approximate_split:
                                    l = night.light_seconds // 60
                                    r = night.rem_seconds // 60
                                    print(f"          Awake {a}m  "
                                          f"≈Light {l}m  ≈REM {r}m  Deep {d}m  "
                                          f"(Light/REM are approximate — phone-side estimate)")
                                else:
                                    s_m = night.sleep_seconds // 60
                                    print(f"          Awake {a}m  Sleep {s_m}m  Deep {d}m")
                    if not args.decode:
                        print("Pass --decode to extract per-night Awake/Sleep/Deep totals; "
                              "add --estimate-rem for an approximate Light/REM split. "
                              "The watch only stores motion per 5 minutes; Light/REM is an "
                              "estimate (the vendor app works it out on its servers).")
            elif args.dump_session is not None:
                # Fetch one specific session and write raw bytes to a file.
                sid = args.dump_session
                raw = await device.read_sleep_index(query_type=0x03, session_id=sid)
                if raw is None or len(raw) == 0:
                    print(f"Session {sid}: no data returned")
                else:
                    path = f"sleep-session-{sid}.bin"
                    with open(path, "wb") as f:
                        f.write(raw)
                    print(f"Wrote {len(raw)} bytes to {path}")
            elif requested is None:
                print("Usage: python libreshock.py sleep --on    (enable sleep tracking)")
                print("       python libreshock.py sleep --off   (disable sleep tracking)")
                print("       python libreshock.py sleep --list  (list stored sessions)")
                print("       python libreshock.py sleep --dump-session <sid>  (raw bytes)")
            else:
                await device.set_sleep_tracking(requested)
        elif args.action == "button" and args.listen:
            await _listen_buttons_cli(device, args.run or [])
        elif args.action == "button" and (args.list or not (args.slot or args.act)):
            bindings = await device.read_buttons()
            if not bindings:
                print("The watch didn't report its buttons. Wake it and try again.")
            for slot_id, name in BUTTON_SLOT_NAMES.items():
                b = bindings.get(slot_id)
                print(f"  {name:12s} {b.summary() if b else '(no reply)'}")
            if not args.list:
                print("\nChange one: python libreshock.py button --slot <slot> --act <action> [-c N] [-i N]")
        elif args.action == "button":
            if not args.slot or not args.act:
                print("Usage: python libreshock.py button --slot <slot> --act <action> [-c N] [-i N]")
                print("  slot: " + ", ".join(sorted(set(BUTTON_SLOTS))))
                print("  action: " + ", ".join(BUTTON_ACTIONS))
                print("  -c, --count   for vibrate/beep/zap (default 1)")
                print("  -i, --intensity  for vibrate/beep/zap (default 50)")
            else:
                await device.set_button(
                    slot=args.slot,
                    action=args.act,
                    count=args.count,
                    intensity=args.intensity,
                )
        elif args.action == "handraise":
            requested = None
            if args.sleep_on: requested = True
            elif args.sleep_off: requested = False
            if requested is None:
                print("Usage: python libreshock.py handraise --on [--hand left|right]")
                print("                              [--wrist inside|outside]")
                print("                              [--stim vibrate|beep|zap|countdown]")
                print("                              [-i N]    (intensity, zap only)")
                print("       python libreshock.py handraise --off")
            else:
                await device.set_hand_raise(
                    enabled=requested,
                    hand=args.hand,
                    wrist=args.wrist,
                    stimulus=args.stim,
                    intensity=args.intensity,
                )
        elif args.action == "debug":
            await _print_debug_report(device, censor=args.censor)
        elif args.action in ("timer", "stopwatch") and args.list:
            mode = TnsMode.TIMER if args.action == "timer" else TnsMode.STOPWATCH
            cfg = await device.read_tns_config(mode)
            if cfg is None:
                print("The watch didn't answer. Wake it and try again.")
            else:
                print(format_tns_config(cfg))
        elif args.action in ("timer", "stopwatch"):
            stim_map = {
                "vibe": TnsStim.VIBE, "vibrate": TnsStim.VIBE,
                "beep": TnsStim.BEEP,
                "zap": TnsStim.ZAP, "shock": TnsStim.ZAP,
            }
            stim = stim_map.get((args.stim or "zap").lower(), TnsStim.ZAP)
            mode = TnsMode.TIMER if args.action == "timer" else TnsMode.STOPWATCH
            duration = args.duration if mode == TnsMode.TIMER else 0
            cfg = TnsConfig(
                mode=mode,
                duration_seconds=duration,
                intervals=[TnsInterval(
                    stim=stim,
                    intensity=args.intensity,
                    every_seconds=args.every,
                )],
            )
            await device.set_tns_config(cfg)
        elif args.action == "battery":
            level = await device.read_battery()
            if level is None:
                print("Could not read battery")
            else:
                print(f"Battery: {level}%")
                record_battery_sample(device.address, level)
        elif args.action == "info":
            info = await device.read_device_info()
            if not info:
                print("No device info available")
            else:
                print("Device Info:")
                for key, value in info.items():
                    print(f"  {key.replace('_', ' ').title():20s} {value}")
        elif args.action == "alarm":
            if args.validate:
                diags = await device.validate_alarms()
                if not diags:
                    print("No alarms set.")
                else:
                    issues = 0
                    print(f"\nValidating {len(diags)} alarm(s) on the watch:\n")
                    for i, d in enumerate(diags, 1):
                        cfg = d.config
                        days_str = ",".join(cfg.weekday_names()) or "(no repeat)"
                        state = "ENABLED" if cfg.enabled else "disabled"
                        print(f"  #{i}  {cfg.hour:02d}:{cfg.minute:02d}  "
                              f"{cfg.name!r:20s} {days_str:30s} {state}")
                        print(f"        raw: TM-byte-3=0x{d.tm_flag_byte:02x}  "
                              f"AO=0x{d.ao_byte:02x}")
                        for w in d.warnings:
                            issues += 1
                            print(f"        ⚠ {w}")
                    print()
                    if issues == 0:
                        print(f"OK — all {len(diags)} alarms are internally consistent.")
                    else:
                        print(f"Found {issues} issue(s) across {len(diags)} alarm(s).")

            elif args.list:
                alarms = await device.list_alarms()
                if alarms:
                    order = sorted_alarm_indices(alarms, args.sort)
                    label = {'time': 'by time of day', 'soonest': 'next to ring first',
                             'newest': 'newest first', 'watch': 'in watch order'}[args.sort]
                    print(f"\nCurrent Alarms ({label}; the number is what "
                          f"--enable/--disable/--duplicate use):")
                    for i in order:
                        _print_alarm(i + 1, alarms[i])
                else:
                    print("No alarms set")
                backup = load_alarm_backup(device.address)
                if (backup is not None and alarm_lists_match(alarms, backup)
                        and _build_alarm_packet(alarms) != _build_alarm_packet(backup)):
                    # Only one-shots the watch switched off after ringing:
                    # keep the backup in step so --restore doesn't re-arm them.
                    save_alarm_backup(device.address, alarms)
                elif backup is not None and not alarm_lists_match(alarms, backup):
                    times = ", ".join(f"{c.hour:02d}:{c.minute:02d}" for c in backup) or "none"
                    print(f"\nNote: these differ from the {len(backup)} alarm(s) LibreShock last "
                          f"saved to this watch ({times}). Another app may have replaced them.\n"
                          f"Run `python libreshock.py alarm --restore` to put them back.")

            elif args.restore:
                # Doesn't read first, so it also works when an interrupted
                # save has left the watch ignoring reads.
                backup = load_alarm_backup(device.address)
                if backup is None:
                    print("No local alarm backup for this watch yet.")
                else:
                    print(f"Restoring {len(backup)} alarm(s) from the local backup...")
                    ok = await device.set_alarms(backup)
                    print("Restored." if ok else "Failed to write alarms.")

            elif args.clear:
                # Clear by sending empty alarm packet
                await device.set_alarms([])
                print("Alarms cleared.")
                print("Note: the vendor app may still show these alarms "
                      "cached locally — they're no longer on the watch.")

            elif args.duplicate is not None:
                existing = await device.list_alarms()
                idx = args.duplicate
                if not existing:
                    print("No alarms set")
                elif idx < 1 or idx > len(existing):
                    print(f"Index {idx} out of range; have {len(existing)} alarm(s). Use --list.")
                else:
                    try:
                        series = duplicate_alarm_series(existing[idx - 1], args.copies, args.spacing)
                    except ValueError as e:
                        print(f"Error: {e}")
                        return
                    # Insert right after the original so the series stays together.
                    new_list = existing[:idx] + series + existing[idx:]
                    ok = await device.set_alarms(new_list)
                    times = ", ".join(f"{c.hour:02d}:{c.minute:02d}" for c in series)
                    print(f"Added {len(series)} copies of alarm {idx}: {times}"
                          if ok else "Failed to write alarms")

            elif args.enable is not None or args.disable is not None:
                idx = args.enable if args.enable is not None else args.disable
                want_enabled = args.enable is not None
                existing = await device.list_alarms()
                if not existing:
                    print("No alarms set")
                elif idx < 1 or idx > len(existing):
                    print(f"Index {idx} out of range; have {len(existing)} alarm(s). Use --list.")
                else:
                    target = existing[idx - 1]
                    if target.enabled == want_enabled:
                        action = "already" + (" enabled" if want_enabled else " disabled")
                        print(f"Alarm {idx} is {action}")
                    else:
                        target.enabled = want_enabled
                        ok = await device.set_alarms(existing)
                        verb = "Enabled" if want_enabled else "Disabled"
                        print(f"{verb} alarm {idx}" if ok else f"Failed to update alarm {idx}")

            elif args.add or args.time:
                # Parse action settings
                def parse_action(val: str, default_count: int) -> AlarmAction:
                    if val.lower() == 'off':
                        return AlarmAction(enabled=False, count=default_count, intensity=0)
                    return AlarmAction(enabled=True, count=default_count, intensity=int(val))

                try:
                    weekdays = _parse_weekdays(args.days)
                except ValueError as e:
                    print(f"Error: {e}")
                    return

                vibe_action = parse_action(args.vibe, args.vibe_count)
                beep_action = parse_action(args.beep, args.beep_count)
                zap_action = parse_action(args.zap, 1)

                guarantor_map = {
                    "none": Guarantor.NONE,
                    "jjacks": Guarantor.JUMPING_JACKS,
                    "jumping-jacks": Guarantor.JUMPING_JACKS,
                    "qr": Guarantor.QR_CODE,
                    "qr-code": Guarantor.QR_CODE,
                    "puzzle": Guarantor.PUZZLE,
                }
                guarantor = guarantor_map[args.guarantor]

                if args.add:
                    # Add to existing alarms
                    existing = await device.list_alarms()
                    alarm_list = list(existing)

                    for time_str in args.add:
                        try:
                            h, m = map(int, time_str.split(':'))
                            if not (0 <= h <= 23 and 0 <= m <= 59):
                                raise ValueError()
                            new_alarm = AlarmConfig(
                                hour=h, minute=m, name=args.name,
                                weekdays=weekdays, snooze=args.snooze,
                                stimulus_interval=args.interval,
                                vibration=vibe_action, beep=beep_action, zap=zap_action,
                                guarantor=guarantor, jumping_jacks_count=args.jjacks,
                                snooze_zap=args.snooze_zap,
                                light_sleep=args.light_sleep,
                                escalating=args.escalating,
                                smart_alarm=args.smart_alarm,
                            )
                            alarm_list.append(new_alarm)
                        except ValueError:
                            print(f"Error: Invalid time format '{time_str}'. Use HH:MM")
                            return

                    if len(alarm_list) > 3:
                        print(f"Error: Maximum 3 alarms supported (would have {len(alarm_list)})")
                        return
                    await device.set_alarms(alarm_list)

                elif args.time:
                    # Set new alarm(s), replacing existing
                    alarm_list = []
                    for time_str in args.time:
                        try:
                            h, m = map(int, time_str.split(':'))
                            if not (0 <= h <= 23 and 0 <= m <= 59):
                                raise ValueError()
                            new_alarm = AlarmConfig(
                                hour=h, minute=m, name=args.name,
                                weekdays=weekdays, snooze=args.snooze,
                                stimulus_interval=args.interval,
                                vibration=vibe_action, beep=beep_action, zap=zap_action,
                                guarantor=guarantor, jumping_jacks_count=args.jjacks,
                                snooze_zap=args.snooze_zap,
                                light_sleep=args.light_sleep,
                                escalating=args.escalating,
                                smart_alarm=args.smart_alarm,
                            )
                            alarm_list.append(new_alarm)
                        except ValueError:
                            print(f"Error: Invalid time format '{time_str}'. Use HH:MM")
                            return

                    if len(alarm_list) > 3:
                        print(f"Error: Maximum 3 alarms supported")
                        return
                    await device.set_alarms(alarm_list)
            else:
                print("Usage: alarm --time HH:MM [options]")
                print("       alarm --add HH:MM [options]")
                print("       alarm --list")
                print("\nRun 'python libreshock.py help' for full options")

        elif args.action == "status":
            config = await device.read_config()
            print("\nDevice Configuration:")
            for name, val in config.items():
                print(f"  {name}: {val}")
    except AlarmReadError as e:
        print(f"Error: {e}")
        if load_alarm_backup(device.address) is not None:
            print("If this keeps happening, a save was probably interrupted, which leaves "
                  "the watch ignoring reads. `python libreshock.py alarm --restore` re-sends "
                  "your last saved alarms and fixes it.")
    finally:
        await device.disconnect()


if __name__ == "__main__":
    asyncio.run(main())
