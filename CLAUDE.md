# LibreShock - BLE Shock Device Control

## Project Goal
Control BLE-based shock/vibration wearables without vendor apps.

## Status: WORKING

All core actions (vibrate, beep, zap) have been successfully reverse-engineered and tested.

## Project rule: Python first, full feature parity

New protocol features are implemented in `libreshock.py` **first**, then ported
to the Android app under `android/`. Both must stay at feature parity so users
can pick either tool with full functionality — some prefer scripting, some
prefer the GUI. If something exists in one, it must exist in the other.

## Project rule: keep README.md and docs/CLI.md current

When a feature is added, removed, or changed in a user-facing way, update
`README.md` and `docs/CLI.md` in the same commit. README.md stays short — a
quick-start with `# comments` explaining each example plus a link to detailed
docs. `docs/CLI.md` is the authoritative per-command reference for the Python
CLI; add/remove rows in the commands table and example blocks as the surface
changes. Don't let docs and code drift.

User-facing changes also get an entry in `CHANGELOG.md` under the next
version's `## vX.Y.Z (date)` heading, written for app users, not
developers. The release workflow copies that section to the top of the
GitHub Release when the tag is pushed.

---

## Target Device
- **BLE Name Pattern**: two vendor naming schemes seen in the wild —
  `Pavlok-<model>-<id>` (e.g. `Pavlok-3-XXXX`, the Pavlok 3) and a shorter
  `Pav<model>-<id>` (e.g. `Pav4-8cbf`, the Pavlok 4). Both start with `Pav`
  followed by either `lok` or the model digit. We match that shape (see
  `is_device_name` in libreshock.py / `ShockDevice.isDeviceName` in Kotlin)
  so new models pick up automatically without matching unrelated devices
  that merely contain `Pav`. Protocol was reverse-engineered against a
  Pavlok-3; other models likely share it but are untested.
- **Manufacturer**: Behavioral Technology Group, Inc.
- **Firmware (tested)**: 6.10.0
- **Hardware (tested)**: 6.0.0

## Important Notes
- **Avoid vendor brand names in code** - use generic terms like "ShockDevice", "device", etc.
- Device must be **paired in Windows Bluetooth** before scripts can connect
- Device goes to sleep quickly - wake it before connecting

---

## BLE Protocol (Reverse Engineered - COMPLETE)

### Key Discovery
The **trigger mechanism** is the `0x80` bit in the first byte:
- `0x01` = enabled (config only, no action)
- `0x81` = enabled + trigger (`0x80 | 0x01`) - **EXECUTES THE ACTION**

For vibrate and beep, the low 3 bits of that byte are the **pulse count**
(1-7): `0x81` = 1 pulse ... `0x87` = 7, spaced by the watch. Verified on
hardware Dec 9 2026: `0x82` → 2, `0x83` → 3, `0x85` → 5, `0x87` → 7, and
`0x8a` → 2 (bit `0x08` isn't part of the count; its meaning is unknown).
The vendor app sends `82 0c 64 16 16` after every button save: a 2-pulse
confirmation buzz. `encode_instant_action` / `encodeInstantAction`.

### Service UUID
`156e1000-a300-4fea-897b-86f698d74461` - Action Settings

### Action Commands

| Action | Characteristic UUID | Command Format | Example |
|--------|---------------------|----------------|---------|
| **Vibrate** | `00001001-0000-1000-8000-00805f9b34fb` | `[0x80\|count, 1, intensity, on_time, off_time]` | `[0x83, 1, 100, 22, 22]` (3 pulses) |
| **Beep** | `00001002-0000-1000-8000-00805f9b34fb` | `[0x80\|count, 1, intensity, on_time, off_time]` | `[0x82, 1, 80, 22, 22]` (2 beeps) |
| **Zap** | `00001003-0000-1000-8000-00805f9b34fb` | `[0x81, intensity]` | `[0x81, 70]` |
| **LED** | `00001004-0000-1000-8000-00805f9b34fb` | `[0x81, ?, intensity, ?, ?]` | TBD |

### Parameter Ranges
- **intensity**: 0-100 (percent) — actually honoured by the watch.
- **count**: 1-7, in the low 3 bits of byte 0 (see "Key Discovery").
- **byte 1 / on_time / off_time**: **ignored**. The original RE assumed
  byte 1 was the pulse count and the last two bytes the timing; May 2026
  testing showed the watch ignores them, which is why counts were sent as
  a loop of single commands until the real count field was found (Dec
  2026). We still write `1, 22, 22` for byte-compatibility.

### Reading Config (without triggering)
Reading characteristics returns current settings with `0x01` prefix (enabled, not triggered):
```
vibe: [1, 12, 100, 22, 22]  # enabled, count=12, intensity=100, timing
beep: [1, 12, 75, 22, 22]   # enabled, count=12, intensity=75, timing
zap:  [1, 70]               # enabled, intensity=70
```

---

## Usage

### CLI
```bash
# Install
pip install bleak

# Show help
python libreshock.py help

# Instant Actions
python libreshock.py vibe -i 100 -c 3    # Vibrate 100% intensity, 3 pulses
python libreshock.py beep -i 80 -c 2     # Beep 80% intensity, 2 beeps
python libreshock.py zap -i 50           # Zap 50% intensity
python libreshock.py status              # Read device config

# Alarm Management
python libreshock.py alarm --list        # List all alarms with full details

# Set alarm at 7:30 AM, weekdays only
python libreshock.py alarm -t 7:30 --days weekdays

# Full alarm config: 8AM daily, vibe+zap enabled, beep disabled
python libreshock.py alarm -t 8:00 --name "Wake up" \
    --days daily --vibe 80 --beep off --zap 50 --interval 15

# Add alarm to existing ones
python libreshock.py alarm --add 9:00 --days weekends
```

### CLI Options Reference

| Option | Description | Default |
|--------|-------------|---------|
| `-a, --address` | BLE device address | Auto-detect |
| `-i, --intensity` | Action intensity 0-100 | 50 |
| `-c, --count` | Pulse count for vibe/beep (1-7) | 1 |

#### Alarm Options
| Option | Description | Default |
|--------|-------------|---------|
| `-t, --time HH:MM` | Alarm time (can repeat for multiple) | - |
| `--add HH:MM` | Add to existing alarms | - |
| `-l, --list` | List current alarms | - |
| `--clear` | Clear all alarms | - |
| `-n, --name` | Alarm name | "alarm" |
| `-d, --days` | Repeat: daily, weekdays, weekends, or mon,tue,wed | daily |
| `--vibe 0-100\|off` | Vibration intensity or disable | 50 |
| `--beep 0-100\|off` | Beep volume or disable | 50 |
| `--zap 0-100\|off` | Zap intensity or disable | 50 |
| `--vibe-count` | Number of vibrations | 5 |
| `--beep-count` | Number of beeps | 5 |
| `--interval` | Seconds between stimuli | 15 |
| `--snooze/--no-snooze` | Enable/disable snooze | enabled |

### Python API
```python
from libreshock import ShockDevice, AlarmConfig, AlarmAction, Weekday

async def main():
    device = ShockDevice()
    await device.connect()

    # Instant actions
    await device.vibrate(intensity=100, count=3)
    await device.beep(intensity=80, count=2)
    await device.zap(intensity=50)

    # List alarms (returns List[AlarmConfig])
    alarms = await device.list_alarms()
    for alarm in alarms:
        print(f"{alarm.hour}:{alarm.minute} - {alarm.name}")
        print(f"  Days: {alarm.weekday_names()}")
        print(f"  Vibe: {alarm.vibration.enabled}, {alarm.vibration.intensity}%")

    # Set alarm with full config
    alarm = AlarmConfig(
        hour=7, minute=30,
        name="Morning",
        weekdays=Weekday.WEEKDAYS,  # Mon-Fri
        snooze=True,
        stimulus_interval=15,
        vibration=AlarmAction(enabled=True, count=5, intensity=80),
        beep=AlarmAction(enabled=False, count=5, intensity=50),
        zap=AlarmAction(enabled=True, count=1, intensity=50)
    )
    await device.set_alarms([alarm])

    # Simple alarm (uses defaults)
    await device.set_alarm(8, 0, name="Backup", weekdays=Weekday.EVERYDAY)

    await device.disconnect()
```

---

## Alarm Protocol (Reverse Engineered)

### Service 156e5000 - Alarm Control

| Characteristic | UUID | Purpose |
|----------------|------|---------|
| CTRL (5001) | `00005001-...` | Control commands |
| DATA (5002) | `00005002-...` | Alarm data packets |

### Commands
- `[0x01, 0x00] + profile` - Enter write mode
- `[0x00, 0x00] + profile` - Exit write mode
- `[0x06, 0x00] + profile` - Query alarms
- `[0x02, 0x00]` (no profile) - **Stop a currently-firing alarm**
- `[0x03, 0x01]` (no profile) - **Snooze a currently-firing alarm**

### Reading alarms (query 0x06): reply framing + flakiness

The reply to `[0x06, 0x00] + profile` arrives as CTRL (5001) notifications
carrying one AH frame: `AH <len:u16-LE> <crc:u16-LE> <content>`, where the
total size is `len + 4`. An empty alarm table still returns a header + AP
frame (18 bytes, `41480e00...`). Verified against every vendor query reply
in `captures/` (Nov 2026).

**The stored CRC goes stale.** The watch returns the CRC as it was
written. When a one-shot alarm fires, the watch clears that alarm's TM
byte 3 armed bit (`0x80`) in place but doesn't recompute the CRC.
Confirmed on hardware (Nov 25 2026): a reply with two fired one-shots had
stored CRC `0x184c`. Setting both armed bits back reproduces exactly
`0x184c`. Never reject a reply on CRC.

The vendor app enables the CTRL CCCD right before each query and disables
it right after (`0x5b ← 0100`, query, `0x5b ← 0000`). It does not keep
it on. **The watch sometimes ignores the query entirely.**
`captures/days_3.btsnoop` packet 685 shows the vendor app's own query
getting no reply.

**Root cause (reproduced on hardware Nov 30 2026, PC + bleak):** a save
that's cut off partway (e.g. a BLE error mid-DATA-write, which dropped the
link) leaves the watch **ignoring every 0x06 query** — zero bytes back —
until **one complete save** (enter-write / data / finalize / exit-write)
goes through. That's why "save an alarm in the vendor app" used to fix
LibreShock's alarm list. Both implementations therefore retry a failed
save from the start (`ALARM_SAVE_ATTEMPTS = 3`) and keep a local backup of
the last saved list so the app can offer to re-send it (see below).

**A cut-off save also stops alarms ringing.** Dec 10 2026: the watch's
0x82 event log showed three save attempts before bed, each logging
enter-write and the start of the data but no exit-write. The next
morning's alarms didn't ring and reads got no reply; one re-send fixed
both. So when a save that started fails after all retries, Android posts
an "Alarms didn't save" notification (`AlarmSaveWarning`, via
`ShockDevice.onAlarmSaveFailed`, cleared on the next good save) and the
CLI prints a warning pointing at `alarm --restore`.

**Three app-side ways saves got cut off (Dec 12 2026, all fixed):**
1. Saves ran in a screen's `rememberCoroutineScope`; leaving the screen
   cancelled them mid-write with nothing logged. `setAlarms` now runs in
   `withContext(NonCancellable)`. Reproduced (toggle + back 0.3 s later →
   watch stuck) and verified fixed on hardware.
2. Swiping the app from Recents (`REMOVE TASK` in exit-info) killed the
   process mid-save. `AlarmSaveService`, a foreground service driven by
   `ShockDevice.onSaveActive`, keeps the process alive for the save.
3. **No pacing.** Android wrote enter-write, 65 data chunks and exit-write
   back to back; libreshock.py sleeps 0.2 s / 0.05 s / 0.2 s. Android saw a
   chunk "refused" (writeChar false, status 0) ~1 in 10 saves, and with
   the app backgrounded (slower connection) the success reply took > 500 ms
   and saves broke, leaving the watch stuck. Now paced like Python, a
   refused single write is retried on its own (`writeCharRetrying` /
   `_write_retrying`), and the success reply may take up to 3 s. Each
   failed attempt's reason is logged ("data write 8/65 failed", "no reply
   after exit-write"). Verified Dec 12 2026 on the final build: 10
   foreground, 4 backgrounded, 2 swiped-away saves, all first attempt
   (plus 20/20 first attempt on the build before pacing); 4/4 via CLI.
5. **Shared link with the vendor app (Dec 14 2026, the real cause of
   v0.2.8 "no reply after exit-write" on every save).** Two apps on one
   phone share a single BLE link, and CCCDs belong to the link. The vendor
   app (connected in the background) subscribes per operation and turns
   CCCDs off afterwards, which silently cancelled LibreShock's connect-time
   CHAR_DATA subscription. Saves landed but never got the `04000000`
   reply, so they were retried 3 x 3 s and reported failed. Now CHAR_DATA
   is subscribed per save (`writeAlarmPacket`, like libreshock.py), and a
   missing reply is checked by reading the list back (`saveLocked` /
   `set_alarms`). Also: a connected watch stops advertising, so `scan()`
   lists `getConnectedDevices(GATT)` too; and the BT permission request
   is combined with POST_NOTIFICATIONS (two concurrent requests cancelled
   the BT one, and an empty result map read as "all granted").
4. The char 2002 live-events subscription (button phone actions) is
   paused during saves too (`saveLocked`). A PC save with it on dropped the
   link once (GATT error 14), but error 14 also happened once with it off,
   so it wasn't the main cause.

**Save speed (Dec 30 2026).** The watch keeps ATT MTU 23, so data goes in
20-byte writes (a 64-byte write made it drop the link); the vendor app
also writes 20-byte pieces at ~100 ms each and also rewrites the whole
table on every change. Android requests `CONNECTION_PRIORITY_HIGH` for
the save (BALANCED after): 24 alarms 9.8 s → 7.6 s, 14/14 first attempt
incl. 4 backgrounded. The 50 ms inter-chunk pause must stay: without it
10/10 foreground saves worked (5.5 s) but the first backgrounded one broke
and left the watch ignoring reads until the retry.

**No table-size limit found:** saves and reads worked for every size tried,
up to 25 alarms / 1793 bytes (16 alarms at 1016-1200 bytes, 17 alarms at
1017 and 1065 bytes, 21 alarms at 1509 bytes).

**No handshake needed:** cold reads from a fresh PC connection (no clock
or `0x90` write first) succeeded 3/3. The vendor app's pre-query writes
are just clock + timezone sync (see "Vendor connect sequence" below).

Both implementations therefore (`_query_alarms_raw` in libreshock.py,
`queryAlarmsRaw` in ShockDevice.kt):
- subscribe to CTRL per query and unsubscribe after, like the vendor app
  (Android no longer subscribes CTRL at connect)
- read until the frame is complete by its length field, instead of
  stopping at a gap between notifications
- accept the reply only if the AP block + HA blocks fill the frame exactly
  (`alarm_reply_frame` / `alarmReplyFrame`). Structure only, no CRC
  check (see above)
- retry up to 3 times, then report failure. Python raises `AlarmReadError`
  and Android returns `null`. Never return `[]` on failure: add/edit/delete
  re-read the table and rewrite all of it, so a failed or partial read
  would delete the alarms that weren't read.

### Vendor connect sequence (clock + DST)

On every connect the vendor app writes:
- char 1005 (handle 0x1d) — the device clock, 8-byte BCD as documented
- char 7001 (handle 0x90) — `12 0d <next DST change:u32-LE unix time>
  <UTC offset after it, 15-min units>`. Decoded Nov 30 2026 from the
  watch event log: May 2026 captures sent `2026-10-25 01:00 UTC, 00`
  (BST ends); Nov 2026 sends `2027-03-28, 04` (BST starts, +1h). It's
  timezone/DST info, not an auth token.

**LibreShock sends both on every connect** (since v0.2.7: `sync_clock`
in libreshock.py, `ShockDevice.syncClock` on Android). Not needed for
alarm *reads*, but the watch rings alarms off its own clock: after its
battery ran flat (Dec 2026) the clock sat at Nov 30 18:57 for 9 days and
two mornings' alarms never rang, because only the vendor app used to set
it. Formats, verified byte-exact against vendor writes and a readback:
- **Clock (char 1005):** `[sec, min, hour, day, weekday, month,
  year-2000, utc_offset]` — BCD local time, weekday 0=Sunday, utc_offset
  in 15-min steps (`encode_device_time` / `encodeDeviceTime`).
  `0310111700052604` = Sun 17 May 2026 11:10:03 BST;
  `2057183001112600` = Mon 30 Nov 2026 18:57:20 GMT.
- **Clock change (char 7001):** `12 0d <next change u32 unix UTC>
  <offset after, 15-min steps>` (`encode_dst_info` / `encodeDstInfo`);
  not sent if the timezone has no clock changes (vendor behaviour there
  unknown).

### Local alarm backup and restore prompts

Both tools keep the last alarm list LibreShock saved to (or first read
from) each watch: `~/.config/libreshock/alarms-<mac>.json` for the CLI,
SharedPreferences `alarm_backup_<mac>` on Android (`AlarmBackup.kt`,
updated from `ShockDevice.onAlarmsSaved` after every successful save).
Lists are compared by encoded packet (`alarm_lists_match` /
`alarmListsMatch`). A rung one-shot reads as **off**: `enabled` = AO != 0
**and** TM byte 3 bit `0x80`, because the watch clears only the armed bit
(reading AO alone showed rung one-shots as on, and the next save re-armed
them; fixed Dec 30 2026, verified on hardware). The comparison ignores the
on/off state of one-shots (`weekdays == 0`), so one firing isn't "a
change", and the backup is quietly updated. The save read-back check
still compares packets exactly. Android re-reads the list 2 s after a
stop/snooze confirmation (a read while ringing still shows it armed); the
watch never stops ringing by itself (re-fires every stimulus interval),
so every ring ends in one of those.
- Read differs from backup → Android: "Alarms changed on the watch —
  Restore N / Keep watch's"; CLI `--list` prints a note.
- Read gets no reply while connected → Android: "Watch isn't answering —
  Re-send N alarms?"; CLI suggests `alarm --restore`.
- `alarm --restore` writes the backup without reading first, so it works
  on a stuck watch.

### Watch event log (query 0x82)

The 0x82 event log (now included in both debug reports) records phone
writes (e.g. `0c09 .. 1d <clock>`, `0c08 .. 90 12 0d ..`) and alarm-table
saves: `31 41 48 <len:u16>` headers followed by per-alarm records
`00 80 <count> <index> <block>` holding each alarm's HA content. It does
**not** hold a full copy of each table, so it can show which alarms
existed but can't reliably rebuild an overwritten list.

**It proves commands reached and ran on the watch** (decoded Dec 30
2026). Records are `<type> <n> <u16> <n bytes>`, newest last:
- `0c <n> <u16> <handle> <data>`: a phone write. Handle `0x10` vibrate,
  `0x13` beep, `0x16` zap, `0x1d` clock, `0x90` button char/DST, `0x4a`
  events query. E.g. `0c 06 .. 10 83 01 32 16 16` = vibrate x3 at 50%.
- `1a 04 .. <count> <intensity> 01 16`: **vibration executed** (count
  matches the low bits of byte 0: `8a` logged 2, `87` 7, `83` 3).
- `1b 03 .. <count> <intensity> 16`: **beep executed**.
- `04 04 .. 70 <a> <a+1> <xx>` after a zap write: **zap executed**. `a`
  scales with intensity: `9c` (156) at 100%, `0f` (15) at 10%
  (Dec 30 2026), so it's likely a measured charge level. `xx` varies,
  unknown.
So "did my command work?" can be answered from the debug report alone.

### Alarm-fire / Stop / Snooze notifications (on char 5003)
- `[0x54, 0x00, alarm_id, 0x00]` - Watch reports alarm `alarm_id` is firing
- `[0x55, 0x00, alarm_id, 0x00]` - Watch confirms snooze handled for `alarm_id`
- `[0x56, 0x00, alarm_id, 0x00]` - Watch confirms stop handled for `alarm_id`
- `[0x56, 0x00, 0x00, 0x00]` - Generic "write OK" response (alarm_id 0)

### Alarm Packet Structure

```
AH [length:2] [crc:2] AP [profile_len:2] [profile] (HA [length:2] [tags...])*
```

The outer wrapper is `AH + length(2) + crc(2)`, followed by an `AP` profile
TLV, followed by zero or more alarm TLV blocks. Each alarm block is
`HA + length(2 LE) + content`. The third byte of the alarm header therefore
varies with content size and frequently lands on a printable ASCII character
('9', '6', 'F', 'C', 'P', etc.) — those letters are NOT a tag, just the low
byte of the length field.

MH (vibration), PH (beep), and ZH (zap) containers are independently included
only when the corresponding stim is enabled. The vendor app does NOT emit a
disabled-stim block. Verified byte-exact against captured packets for all 7
non-empty stim combinations (May 17 2026).

### Alarm Block Tags (TLV Format: Tag + Length:2 LE + Data)

Tags appear in this order: AN, TM, WD, WI, SN, AO, then any of MH/PH/ZH
(only for enabled stims), then ID.

| Tag | Length | Data | Description |
|-----|--------|------|-------------|
| `AN` | var | UTF-8 string | Alarm name |
| `TM` | 4 | `[0x00, minute_bcd, hour_bcd, 0x80\|day_mask]` | Time (BCD) and repeat-day mask. flag=0x00 for stored templates that aren't actively armed. |
| `WD` | 1 | `0x1E` | Constant in all observed vendor packets; not the day mask |
| `WI` | 2 | uint16_le | Stimulus interval (seconds) |
| `SN` | 1 | bitfield | Snooze flags. bit 0 (`0x01`) = snooze enabled. bit 1 (`0x02`) = "Snooze Zap" (zap when the user snoozes). |
| `AO` | 1 | bitfield | Alarm on/enabled + guarantor task + additional wake-up features (see below) |
| `JL` | 1 | 1-20 | Jumping-Jacks rep count (present only when AO has the JJ bit set) |
| `ES` | 1 | `0x05` (vendor const) | Escalating Alarm config. Vendor app exposes no slider — always emits the same byte. Present only when AO bit `0x20` is set. |
| `SM` | 3 | `0f 05 06` (vendor const) | Smart Alarm config. Vendor app exposes no sliders — always emits the same 3 bytes (likely `[expiry?, recheck_min, ?]` matching "5 min recheck / 30 min total" defaults). Present only when AO bit `0x40` is set. |
| `MH` | 9 | contains MC | Vibration Habit (omitted when vibe disabled) |
| `MC` | 5 | `[flags, count, intensity, 0xfa, 0xfa]` | Vibration config |
| `PH` | 9 | contains PC | Beep Habit (omitted when beep disabled) |
| `PC` | 5 | `[flags, count, intensity, 0xfa, 0xfa]` | Beep config |
| `ZH` | 6 | contains ZC | Zap Habit (omitted when zap disabled) |
| `ZC` | 2 | `[flags, intensity]` | Zap config |
| `ID` | 2 | uint16_le | Alarm slot ID |

### AO byte — armed + guarantor task

The vendor app's "Wake up on time" screen offers one of three guarantor
tasks. Each gets its own bit in the AO byte:

The AO byte is a bitfield. Bits 0-2 and bit 7 are mutually-exclusive
guarantor tasks (only one set at a time); bits 3, 5, 6 are independent
"additional wake-up feature" flags that can be combined freely.

| AO bit | Meaning |
|--------|---------|
| `0x00` | Alarm disabled (whole byte = 0) |
| `0x01` | Armed, no guarantor task |
| `0x02` | Armed + **Jumping Jacks** guarantor (also adds `JL` TLV, rep count 1-20) |
| `0x04` | Armed + **QR code scan** guarantor (no extra TLV) |
| `0x08` | **Light Sleep** — watch monitors actigraphy and may fire up to 20 min early during light sleep |
| `0x10` | unobserved (no vendor toggle maps to this bit) |
| `0x20` | **Escalating Alarm** — stim intensity ramps up over time; also adds `ES` TLV |
| `0x40` | **Smart Alarm** — re-arms after dismiss if no motion detected; also adds `SM` TLV |
| `0x80` | Armed + **Puzzle unlock** guarantor (no extra TLV) |

Guarantor tasks are presented as a radio choice in the UI; the additional
feature bits are separate toggles. Decoded May 19 2026 from:
- 3 jumping-jacks captures (1/2/3 reps), 1 QR, 1 puzzle (guarantors)
- 1 isolated capture each for Snooze Zap, Disable Snooze, Light Sleep,
  Escalating Alarm, Smart Alarm (additional features)

All verified byte-exact in `scripts/verify_combos.py` and `AlarmProtocolTest.kt`.

The "Disable Snooze" toggle in the vendor "Additional wake-up features"
screen is **equivalent to clearing SN bit 0** — same wire effect as
flipping the regular alarm-edit Snooze switch off. Two UI paths to the
same byte, not two separate features.

### Stim Combination → HA length byte (observed)

| Combo | Content len | Header bytes | Hex appearance |
|-------|------------|--------------|----------------|
| vibe only | 57 | `48 41 39 00` | "HA9" |
| beep only | 57 | `48 41 39 00` | "HA9" |
| zap only | 54 | `48 41 36 00` | "HA6" |
| vibe + beep | 70 | `48 41 46 00` | "HAF" |
| vibe + zap | 67 | `48 41 43 00` | "HAC" |
| beep + zap | 67 | `48 41 43 00` | "HAC" |
| vibe + beep + zap | 80 | `48 41 50 00` | "HAP" |

Guarantor tasks add 5 bytes to any of the above when JJ is selected (the
JL TLV); QR and Puzzle add nothing. E.g. vibe+zap + JJ = HAC + 5 = HAH (72).

### MC / PC Flags (identical layout)
- `0x80` - Always set (enabled/active)
- `0x01` - Action enabled
- `0x04` - Secondary flag (always set with 0x01)
- Observed value when enabled: `0x85`. The `count` byte inside MC/PC is always
  `0x0c` regardless of user-facing pulse count (internal timing constant).

### ZC Flags (Zap)
- `0x80` - Always set
- Low nibble (`0x0F`) - Zap pulse count (1-15)
- Observed: `0x83` (3 zaps), `0x81` (1 zap)

All 7 non-empty stim combinations have been captured and verified byte-exact
against libreshock's output (May 17 2026 capture session, scripts/verify_combos.py).

### ZC Flags (Zap)
- `0x80` - Always set (enabled/active)
- `0x01` - Zap enabled

### Weekday Bitmask (TM byte 3, low 7 bits)

The day mask lives in the low 7 bits of TM byte 3. The high bit (0x80) marks
the alarm as armed; clear it to disable. Verified May 17 2026 by capturing
Wednesday-only (0x88), Monday-only (0x82), and Saturday-only (0xC0) alarms.

| Bit | Day |
|-----|-----|
| 0x01 | Sunday |
| 0x02 | Monday |
| 0x04 | Tuesday |
| 0x08 | Wednesday |
| 0x10 | Thursday |
| 0x20 | Friday |
| 0x40 | Saturday |
| 0x7F | Every day (all bits) |
| 0x3E | Weekdays (Mon-Fri) |
| 0x41 | Weekends (Sat-Sun) |

For an armed alarm, TM byte 3 = `0x80 | mask`. For a one-time alarm with no
repeat, TM byte 3 = `0x80` (no day bits set). **For a disabled alarm clear
bit 0x80** — the watch fires based on this bit, not the AO byte, so leaving
0x80 set makes the alarm trigger even when AO = 0. (Bug fixed v0.1.11; both
encoders now emit TM byte 3 = `day_mask` with bit 7 cleared when
`config.enabled` is false.)

---

## Other Services (Reference)

### Service 156e1000 - Action Settings (extended)
The action service has more characteristics than the four used for instant
actions. Verified via service enumeration (`scripts/dump_services.py`):

| Char | Properties | Notes |
|------|------------|-------|
| 1001 | write, read | Vibrate (see Action Commands) |
| 1002 | write, read | Beep |
| 1003 | write, read, notify | Zap |
| 1004 | write, read | LED |
| 1005 | write, read | **Device clock** — `[ss, mm, HH, DD, weekday, MM, YY, utc_offset_15min]` (see "Vendor connect sequence") |
| 1006 | write, read | Unknown (4 bytes) |
| 1007 | write, read | Unknown (4 bytes; alarm counter?) |
| 1008 | write, read | Unknown (8 bytes) |

### Service 156e0000 - Device State
| Char | Properties | Notes |
|------|------------|-------|
| 0007 | write, notify | Unknown |
| 0008 | write, notify | Unknown |

### Service 156e2000 - Events/Timers
| Char | Properties | Notes |
|------|------------|-------|
| 2001 | read, notify | Time |
| 2002 | write, notify | Events: **live button presses** (below) + a status record every ~3 s while subscribed |
| 2003 | read, write, notify | Timers |
| 2004 | read, notify | "BC": button-press counter (no slot info) |

#### Button presses (char 2002)

Every physical press is notified on 2002 as `05 <button><press>`, whatever
the slot is bound to on the watch, including `disabled`. button nibble:
`1` top, `2` middle, `4` lower; press nibble: `1` quick, `3` long.
Verified Dec 9 2026: `0523` middle long, `0543` lower long, `0511` top
quick, `0541` lower quick. A ~1 s hold still reports quick (`x1`); long
(`x3`) needs a clearly longer hold (a ~4 s hold gave `0543`). A double tap
is just two quick events. One unexplained `0540` (press nibble 0) was
seen once and not reproduced; it's ignored. While 2002 is subscribed the watch also sends
an 11-byte `02 ...` status record every ~3 s, so the Android app only
subscribes while some button has a phone action. `parse_button_press` /
`parseButtonPress`. Uses: Android "phone actions" (media keys / volume,
`ui/PhoneActions.kt`, handled in `LibreShockApp` so it works from the
background service) and CLI `button --listen --run SLOT CMD`.

### Service 156e5000 - Action Control
| Char | Properties | Notes |
|------|------------|-------|
| 5001 | read, write, notify | Mode setting ("Single 1") |
| 5002 | read, write, notify | Unknown |
| 5003 | read, notify | Unknown |

### Service 156e7000 - Buttons / misc
| Char | Properties | Notes |
|------|------------|-------|
| 7001 | read, write, notify | **Hardware button rebinding** (see below) |
| 7999 | read, write | Unknown (8-byte struct) |

#### Button rebinding (char 7001)

Each of the watch's three physical buttons has 2 press modes (short + long)
— 6 slots total. Each slot can be bound to a stimulus or a built-in app
toggle. Payload sent to char 7001: `[0x02, slot, action_class, ...params]`.

| Slot ID | Slot |
|---------|------|
| `0x01` | top short |
| `0x02` | middle short |
| `0x03` | lower short |
| `0x04` | top long |
| `0x05` | middle long |
| `0x06` | lower long |

| Action class | Action | Params |
|--------------|--------|--------|
| `0x01` | Vibrate | `[0x40\|count, 0x0c, intensity, 0x16, 0x16]` |
| `0x02` | Beep | `[0x40\|count, 0x0c, intensity, 0x16, 0x16]` |
| `0x03` | Zap | `[0x40\|count, intensity]` |
| `0x11` | App toggle | `[0x02, 0x10, app_id]` — app_id 1=stopwatch, 2=timer |
| `0x13` | Sleep tracking toggle | `[0x01, 0x02]` |
| `0xff` | Disabled | (no params) |

Where `count` is 1-15 packed into the low nibble of the byte OR'd with `0x40`.

**Reading the bindings:** write `01 01` to char 7001 with notifications on.
The watch sends one notification per slot, `01 <slot> <action_class>
<params>`, in the same layout as the write. Verified Dec 9 2026:
`010101410c641616` (top short: vibe x1 100%), `010203014f` (mid short: zap
79%), `0105ff` (disabled). Zap's count byte reads back without the `0x40`
(`01`), so decode only the low nibble. `parse_button_binding` /
`parseButtonBinding`; CLI `button --list`, and the app's Buttons screen
reads them on open.

### Timer & Stopwatch (same char 7001, opcode 0x22)

The watch's "Timer & Stopwatch" screen reuses the button-config
characteristic with a different opcode. Decoded May 19 2026.

Packet:

```
22 <body_len:u16-LE> <body> 00
```

Body:

```
<mode:1> f5 02 01 <duration:1> f0 <indicator:1> <intervals_data>
```

| Field | Bytes | Notes |
|-------|-------|-------|
| mode | 1 | `0x12` = Timer, `0x13` = Stopwatch |
| sub-mode | 3 | constant `f5 02 01` |
| duration | 1 | Timer countdown in seconds (u8 max 255). Stopwatch always 0. |
| sentinel | 1 | `f0` |
| indicator | 1 | `1 + len(intervals_data)` — offset from itself to byte after last interval |
| intervals_data | var | 3-byte intervals joined with `0x00` separator |

Each interval is 3 bytes: `<stim:1> <intensity:1> <every_seconds:u8>`.
Stim classes match button rebinding (`0x01` vibe, `0x02` beep, `0x03` zap).

**Intensity scale (different from alarms!)**: timer/stopwatch intensity
is mapped onto the watch's internal 0x21-0x34 range, presumably as a
safety cap since intervals can fire every second.

```
byte = 0x21 + (percent * 19) // 100   (integer truncation, not round)
percent = ceil((byte - 0x21) * 100 / 19)
```

So 0% → 0x21 (33), 50% → 0x2a (42), 75% → 0x2f (47), 100% → 0x34 (52).
Anything outside 0x21-0x34 is rejected by the watch.

The vendor app constrains the picker so that no two stim intervals can
share the same `every_seconds` value — you can have a Zap-every-5s and
a Beep-every-10s together, but not Zap-every-5s + Beep-every-5s.

Verified byte-exact in `scripts/verify_combos.py` and
`TimerStopwatchTest.kt` against 5 isolated captures (0%/100% intensity
extremes, vibe/beep/zap stim classes, both modes).

**Reading the stored config:** write `10 12` (timer) or `10 13`
(stopwatch) to char 7001 with notifications on. The reply is `12` + the
same body as the write + `00`, e.g. `1212f5020100f00403340500` = Timer,
zap 100% every 5 s; a mode with nothing stored replies just `12 13`.
Verified Dec 9 2026. `parse_tns_reply` / `parseTnsReply`; CLI
`timer --list` / `stopwatch --list`, and the app's Timer & Stopwatch
screen loads it on open.

### Hand-raise detection (service 156e1000, char 1006)

The watch can fire a stimulus when it detects you raising your hand. 4-byte
payload to char 1006: `[flags, 0x70, stim_type, intensity]`.

Flags byte:
- bit 0 (`0x01`): enabled
- bits 1, 2 (`0x06`): always set (sentinel)
- bit 3 (`0x08`): wrist position — `0`=outside, `1`=inside
- bit 4 (`0x10`): hand — `0`=right, `1`=left

Stim type:
- `0x00` = Vibrate
- `0x01` = Beep
- `0x02` = Zap
- `0x03` = Countdown (watch counts down via haptic cues then zaps; lowering
  the hand cancels)

Intensity is 0-100; only Zap exposes a slider in the vendor app — the others
use a fixed `0x1e` (30).

### Sleep tracking history (service 156e2000, char 2002)

The watch stores past sleep sessions in flash. The phone fetches them via
a request/response protocol on the "events" characteristic (handle ~0x004A,
UUID `00002002-0000-1000-8000-00805f9b34fb`).

Two query types observed:
- `0x03` — sleep-stage records (~3-4KB per session). Watch's own classifier output.
- `0x82` — general event log (alarm sets, BLE traffic, etc.). **Not** actigraphy.

Request format (write 9 bytes to char 2002, twice for start+end):

```
<query_type:1> <session_id:u24-LE> 00 <range:u32-LE>
range = 00000000 marks fetch start; range = ffffffff marks fetch end.
session_id = 0 returns ALL records of that type concatenated.
```

Response (delivered as notifications on the same char):

```
14-byte header: <op:1> 00 <id_echo:5> <count:u32-LE> <byte_count:u32-LE>
Then byte_count bytes of body.
```

For the "all sessions" body, each per-session record begins with:

```
<sub_op:1> 03 <body_len:u16-LE> <session_id:u32-LE> <timestamp:u32-LE>
sub_op = 0x3f for the first session, 0x7f for subsequent ones.
timestamp = Unix epoch seconds UTC, monotonic across sessions.
```

Each session covers about a week. **Session body format (decoded Nov 30
2026, `iter_sleep_records` / `sleepRecords`):** a flat stream of records,
every one shaped `<type:1> <n:1> <u16-LE> <n bytes>`. (Earlier decoders
read `<type> <len> <len bytes>`, which loses step after the first record:
that, not bad thresholds, is why they were only ±25% accurate.)

| Type | n | Meaning |
|------|---|---------|
| `0x01` | 5 | Clock anchor: `<unix time u32> <1 byte>` |
| `0x20` | 2 | 30-minute tick, the stream's clock. u16 + 2 data bytes are an activity value, not a duration |
| `0x22` | 3 | Companion to each `0x20` tick |
| `0x21` | ≥8 | **Sleep period**: `<start u32> <duration s u16> <2 bytes ?> <activity byte per ~5 min>` |
| `0x11` | 5 | Stimulus events (alarm zaps/vibes, e.g. `c0 8d 8d 42 00`); u16 = seconds since the previous event |
| `0x10` | 3 | Live stage-change events `<stage> <seq> 00`; u16 is an offset, not a duration. Not needed: each finished period gets a `0x21` |
| `0x02`-`0x05` | 0-4 | Small status records |

Clock model (verified): `0x01` sets the time and each `0x20` adds 30 min;
every `0x21` lands within about ±20 min of its period's end.

**`0x21` duration = the vendor app's total sleep, exactly** (May 14:
7h50m, May 15: 7h06m). Activity bytes are classified per **15-minute
epoch** (3 bytes summed), the granularity the vendor reports in:

| Epoch sum | Stage | vs vendor (May 14 / May 15, minutes) |
|-----------|-------|--------------------------------------|
| < 10 | Deep | 138 vs 135 / 46 vs 45 |
| ≥ 200 | Awake | 10 vs 15 / 30 vs 30 |
| 70-199 | REM (opt-in split) | 153 vs 165 / 122 vs 105 |
| other | Light (opt-in split) | 169 vs 165 / 229 vs 255 |

(The old decoder gave Awake 70/50 and Deep 170/85 for the same nights.)
Totals are scaled so the stages add up to the duration exactly. The
vendor app computes stages **on its servers** (its sleep screen shows "No
internet connection" offline), so the Light/REM split stays opt-in and
flagged `approximate_split`.

**Watch not worn:** off the wrist the activity bytes are exact zeros for
hours. Across 35 real nights the zero fraction was ≤ 26%; off-wrist
periods (charging etc.) were ≥ 50%. Periods with ≥ 50% zero bytes are
skipped (`skipped_not_worn`); they used to show as 13-hour "deep sleep".

Fixtures: real `0x21` records for both reference nights plus a not-worn
period are in `SleepHistoryTest.kt`; Python and Kotlin produce identical
numbers for them.

### Sleep tracking (service 156e0000, char 0008)

The watch can stream actigraphy samples (accelerometer-derived motion data)
on the events characteristic, which the vendor app post-processes into
Awake/REM/Light/Deep stages. The toggle is a 2-byte write `[0x02, 0x01]`
(enable) or `[0x02, 0x00]` (disable) sent to the char value at handle
0x008B. The vendor app actually writes to a vendor descriptor at handle+1
(value `[0x02, 0x01]`); the watch accepts both. Time-range scheduling
("track only between midnight and 5 AM") is entirely phone-side.

### Standard Services

**Battery Service** (`0000180f-0000-1000-8000-00805f9b34fb`)
- Char `0x2A19` Battery Level: uint8 0-100. Read + notify (level updates).

**Device Information Service** (`0000180a-0000-1000-8000-00805f9b34fb`)
- Char `0x2A29` Manufacturer Name: e.g. "Behavioral Technology Group, Inc."
- Char `0x2A24` Model Number: e.g. "Pavlok-S 03" (truncated read returns "Pavlok-S")
- Char `0x2A25` Serial Number: 12 hex chars matching the BLE MAC tail, e.g. "107C6224F11F"
- Char `0x2A26` Firmware Revision: e.g. "6.10.0"
- Char `0x2A27` Hardware Revision: e.g. "6.0.0"

All ASCII strings. Read once on connect; values don't change at runtime.

### Custom date/time and timezone (decode TBD)
The vendor app reads two more characteristics on the Device Info screen
that we haven't fully decoded:
- Timezone offset: 4-byte ASCII like `"+100"` (= UTC+1:00). Vendor handle 0x0079 (UUID TBD).
- Date/time on device: 8-byte binary blob like `13 50 12 17 00 05 26 04`. Pattern suggests `min sec hour day ?? month year-2000 ??` but offset/order not verified.

---

## Development

### Python (libreshock.py)
```bash
pip install bleak
```

### Files
| File | Purpose |
|------|---------|
| `libreshock.py` | Reference controller library + CLI (bleak-based) |
| `parse_btsnoop.py` | btsnoop_hci.log parser for reverse engineering |
| `scripts/extract_alarm_writes.py` | Decode alarm transactions from a btsnoop |
| `scripts/verify_combos.py` | Byte-exact verification of protocol against captured packets |
| `scripts/timeline.py` | Chronological dump of writes/notifications around an event |
| `android/` | Kotlin Android app (see below) |
| `CLAUDE.md` | Protocol documentation |

### Android app (android/)

Kotlin + Jetpack Compose app. Package `uk.hairyfred.libreshock`, min SDK 26.

```
android/app/src/main/java/uk/hairyfred/libreshock/
├── MainActivity.kt           # Compose UI, screen navigation
├── ble/
│   ├── AlarmProtocol.kt      # Pure-Kotlin protocol port (mirrors libreshock.py)
│   └── ShockDevice.kt        # BLE wrapper over BluetoothGatt + coroutines
└── ui/theme/                 # Default Compose theme
app/src/test/java/.../ble/AlarmProtocolTest.kt   # Byte-exact tests vs captures
```

**Current features:**
- Scan for `Pavlok-3-*` devices, connect, instant actions (vibe/beep/zap with intensity sliders)
- Auto-scan on app launch (toggleable in Settings)
- Auto-reconnect to last-used device on launch (toggleable; respects manual-disconnect)
- Settings screen: auto-scan toggle, auto-reconnect toggle, "Forget device" button
- Alarm CRUD: list device alarms, add/edit/delete with time, repeat days, per-stim toggles + intensity, zap count, snooze, stimulus interval
- Alarm list read is retried and checked for completeness (see "Reading alarms" above). The Alarms screen shows "Reading alarms from the watch..." while a read is in progress and a clear failure message when the watch doesn't answer, instead of sitting on "Loading..." forever
- Leaving the alarm editor (system back or top-bar arrow) with unsaved changes asks "Discard changes?" first. Unchanged forms close straight away
- **Duplicate into a series**: in alarm multi-select, Duplicate (one alarm selected) opens a dialog for copies (1-10) and minutes apart (1-60), with a live preview of the times. Copies are inserted right after the original in one watch write. "Edit a copy" keeps the old open-in-editor behaviour. Logic is `duplicateAlarmSeries` (AlarmProtocol.kt) / `duplicate_alarm_series` (libreshock.py, CLI `alarm --duplicate N --copies C --spacing M`); crossing midnight rotates a repeating alarm's day mask forward a day
- **Main-screen stats auto-refresh**: battery + alarm list are re-read every time the app returns to the foreground and every time the user navigates back to the main screen (`refreshStats()`, skipped if one ran in the last 3 s). While the app stays open the battery alone is re-read every N seconds (Settings → Refresh battery: 10s / 20s / 30s / 1m / 5m, default 30s, pref `stats_refresh_sec`). The alarm list is deliberately not polled: a read holds the GATT mutex ~2 s and would delay instant actions. The next-alarm label is recomputed from the cached list every minute without a BLE read. All paused in the background via `repeatOnLifecycle(STARTED)`
- **Intensity sliders** use the shared `IntensitySlider` (ui/IntensitySlider.kt): 0-100% in 10% steps like the vendor app, values rounded exactly
- **Alarm list sorting**: ⇅ icon (SwapVert) at the end of the Add / Refresh / Validate row opens a dropdown (Time / Next to ring / Newest / Watch order, default Time, pref `alarm_sort`). Display order only: `sortedAlarmIndices` (ble/AlarmSort.kt) / `sorted_alarm_indices` (libreshock.py, CLI `alarm --list --sort`) return watch positions, and every action (edit, toggle, bulk, duplicate) still uses the watch position, because saves rewrite the whole table in that order
- **Alarm restore prompts** (see "Local alarm backup and restore prompts" above): offers to restore the last saved list when another app replaced the watch's alarms, and to re-send it when the watch stops answering reads
- **Update check** (`ui/UpdateChecker.kt`): opt-in daily check of the GitHub "latest release" API. First open shows a one-time "Check for updates?" dialog (`PREF_ASKED`); the answer and the Settings toggle both go through `UpdateChecker.recordChoice`. Android-only by nature: the CLI is a script you update with git
- Every GATT read/write/descriptor op has a 5 s timeout, and pending ops are failed on disconnect, so one lost BLE callback can't hold the GATT mutex and freeze every later BLE call
- Time entry uses Material 3 TimePicker (clock dial) in a dialog opened by tapping the time card
- Fire/stop/snooze: when the watch fires an alarm (0x54 notification on char 5003), an in-app dialog pops up with Stop and Snooze buttons. Dialog auto-dismisses if the user stops/snoozes on the watch directly (0x55/0x56 confirmation). In addition to the in-app dialog, a system notification with Stop / Snooze actions is posted via [AlarmNotifier](app/src/main/java/uk/hairyfred/libreshock/ui/AlarmNotifier.kt) — works while the app process is alive (foreground or backgrounded), even if the dialog isn't on-screen. The notification is dismissed automatically when the watch confirms stop/snooze. Lightweight (no foreground service) — won't fire if the user swipes the app away because the BLE connection dies with the process.
- System back / swipe-back navigates back through screens (alarm-edit → alarms → main)
- **Device info** screen: reads BLE name, manufacturer, model, serial, firmware/hardware revisions, timezone, device clock (mirrors the vendor app's Device Info screen)
- **Battery usage** screen: current %, "last charged" approximation, line graph of the last 14 days. `BatteryHistory` (`battery_history.csv` in app storage) records a reading only if it's the first, the level moved ≥ 2% (the watch's reading flickers by 1%), or 10 min passed; readings older than 14 days are deleted on the next save. CLI parity: `record_battery_sample` / `load_battery_history` (`~/.config/libreshock/battery-<mac>.csv`, `battery --history`). **The watch keeps no battery history of its own**: checked Dec 6 2026 against 7 months of phone-logged readings, neither the sleep stream's 30-min ticks nor any event-log record tracks the level (the one 0.92 correlation, record `0x1a`, is alarm stimulus settings), so history only covers times LibreShock read the battery
- **Live battery %** inline with the connection status, e.g. "Connected to Pavlok-3-XXXX  •  Battery 26%". Updates in real time via watch battery notifications (CCCD subscription on `0x2A19`). Below 10% (`LOW_BATTERY_PERCENT`) just the "Battery X%" part turns bold strong red (`#FF3B30`)
- **Button phone actions** (Dec 2026): each watch button slot can also send Play/pause, Next, Previous, Volume up/down, or Tasker 1-3 (broadcast `uk.hairyfred.libreshock.TASKER_<n>` with extras `slot`/`button`/`press`, caught by Tasker's Intent Received event) to the phone (`PhoneActions.kt`, pref `button_phone_action_<SLOT>`), from the live press events on char 2002. Single choice per button by default (a phone action sets the watch side to Disabled); Settings → "Watch and phone actions on one button" (`button_both_actions`) allows both. Assigning one while background mode is off shows a "Keep working in the background?" popup plus a warning card with Turn on
- **Run in the background** (Settings, pref `bg_alarms_enabled`, formerly "Background alarm notifications"): starts `RemoteApiService`, which keeps the process (alarm listener + button phone actions) alive and reconnects if the watch drops (15 s, backing off to 5 min; skipped while BT is off or after a manual Disconnect)
- **Bluetooth-off detection**: a `BluetoothAdapter.ACTION_STATE_CHANGED` receiver surfaces a persistent "Bluetooth is off" snackbar with a "Turn on" action that opens the system enable-BT prompt. The snackbar auto-dismisses when BT comes back on.
- **Auto-reconnect**: when the watch disconnects unexpectedly (Out of range / BT toggled / etc.) the app attempts to reconnect to the last-known MAC. Distinguishes intentional disconnects (user tapped the Disconnect button) from lost connections via an `intentionalDisconnect` flag inside `ShockDevice`. Reconnect kicks in either immediately (BT still on) or when BT comes back on (BT-state receiver).
- **Debug logging** toggle in Settings: turns on verbose BLE read/write logcat traces via `DebugLog.d(...)` calls inside `ShockDevice.kt`. Off by default; persisted across launches. View via `adb logcat -s ShockDevice`.
- **Alarm wake-up guarantors** (Phases A-E, May 19 2026): the alarm-edit screen exposes the watch's four guarantor modes (None / Jumping Jacks / QR code / Puzzle). When such an alarm fires the in-app dialog and system notification swap their Stop action for the appropriate gate:
  - **Jumping Jacks** — counted on the watch, no app interaction.
  - **QR code** — opens the in-app camera (`zxing-android-embedded`); only stops if the scan matches the bundled `ALARM_QR_CONTENT`. The bundled QR PNG ships in both `res/drawable/libreshock_qr.png` and `docs/images/libreshock-qr.png` for printing. The alarm-edit guarantor row has a "View / print QR code" dialog with print/share + raw-GitHub-link download.
  - **Puzzle** — opens `AlarmPuzzleScreen`, which randomly picks between a 3×4 memory-grid puzzle (5 lit tiles, 5s show with progress bar countdown) and an arithmetic equation puzzle (`+/-` under 100, `×` under 10, `/` whole-number). Wrong answer rolls a fresh puzzle (toggleable in Settings to keep the same one). Snooze always available; back-button trapped so the user can't escape without solving or snoozing.
- **Confetti on alarm dismiss** (Konfetti, ISC license, off by default): a short popper-style burst on successful stop — origin (button vs center) varies by which path stopped the alarm. Not fired on snooze.
- **Event log** (`ble/EventLog.kt`, `files/events.log`; kept 6h / 1d / 3d / 7d / 14d (default, 300 KB cap) / unlimited via a Settings dropdown shown under the toggle, pref `event_log_keep_hours`, 0 = unlimited; CLI `log --keep` takes any duration, `event_log_keep_seconds` in settings.json; **off by default**, written only while Settings → Enable debug logging is on, CLI `log --log-on` / `settings.json`): connects, lost connections, clock sync, alarm save/read attempts, alarms firing/stopped/snoozed, button presses, phone actions, reconnects, BT on/off, background service start/stop. Added Dec 10 2026 because logcat had rotated before a failed overnight save could be investigated. Appended to the debug report. Python parity: `log_event` / `read_event_log` (`~/.config/libreshock/events.log`)
- **Export debug log** button in Settings: generates a text report (full GATT tree with hex + ASCII characteristic values, battery, device-info strings) into the app cache and fires `Intent.ACTION_SEND` via FileProvider so the user can share it to email / Drive / GitHub. "Censor sensitive info" checkbox (default on) redacts MAC, BLE name suffix, and serial. Equivalent to `python libreshock.py debug --censor` — both paths produce the same report so users with unsupported Pavlok models can submit one file for protocol extension.

**Build/install:**
```
cd android
./gradlew :app:installDebug    # builds APK and pushes to connected adb device
./gradlew :app:testDebugUnitTest --tests "uk.hairyfred.libreshock.ble.AlarmProtocolTest"
```

The unit tests verify the Kotlin protocol output byte-matches captured vendor-app packets — same validation as `scripts/verify_combos.py` for the Python implementation.

---

## Resources
- bleak library: https://github.com/hbldh/bleak
- BLE GATT specs: https://www.bluetooth.com/specifications/gatt/
