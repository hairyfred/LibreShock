# Python CLI reference

`libreshock.py` is a command-line interface to the same protocol the Android
app uses. It runs anywhere [bleak](https://github.com/hbldh/bleak) does
(Windows, Linux, macOS).

## Setup

```
pip install bleak
```

Pair the device in your OS Bluetooth settings first (Windows: Settings →
Bluetooth → Add device). The CLI auto-scans for any `Pavlok-*` device on
each run, so no address needs to be passed.

Every command that connects also sets the watch's clock to your computer's
time and tells it when the clocks next change for summer/winter time, like
the vendor app does. The watch rings alarms off its own clock, so this
keeps alarms on time (for example after the watch battery has run flat).

## Commands

| Command | What it does |
|---------|-------------|
| `vibe` | Trigger a vibration |
| `beep` | Trigger a beep |
| `zap` | Trigger an electric pulse |
| `led` | Pulse the device LED |
| `alarm` | Manage alarms (see sub-commands below) |
| `stop` | Stop a currently-firing alarm |
| `snooze` | Snooze a currently-firing alarm |
| `battery` | Show the watch's battery percentage (and log it); `--history` shows the last 14 days |
| `info` | Show device info (name, model, serial, firmware, clock, timezone) |
| `sleep` | Enable/disable automatic sleep tracking (`--on` / `--off`) |
| `handraise` | Configure hand-raise detection (`--on`/`--off`, `--hand`, `--wrist`, `--stim`) |
| `button` | Show what each of the 6 hardware-button slots does (`--list`), rebind one (`--slot`, `--act`), or run commands on presses (`--listen --run SLOT CMD`) |
| `timer` | Show the watch's stored Timer (`--list`), or configure it with a recurring stim interval (`--duration`, `--every`, `--stim`, `-i`) |
| `stopwatch` | Show the watch's stored Stopwatch (`--list`), or configure it with a recurring stim interval (`--every`, `--stim`, `-i`) |
| `status` | Show the raw vibe / beep / zap / LED config currently stored on the device |
| `log` | Show LibreShock's event log; `--log-on` / `--log-off` to keep it (off by default) |
| `debug` | Print a debug report (GATT services, characteristic values, battery, device info, the watch's event log and LibreShock's own event log) for issue reports. Use `--censor` to redact MAC / name suffix / serial. |
| `help` | Print full help with all options |

Run `python libreshock.py help` for a full option list at any time.

## Instant actions

```
python libreshock.py vibe -i 100 -c 3   # vibrate at 100% intensity, 3 pulses
python libreshock.py beep -i 80  -c 2   # beep at 80%, 2 beeps
python libreshock.py zap  -i 50         # one zap at 50% intensity
```

Common flags:

- `-i, --intensity 0-100` — power level for the action (default 50)
- `-c, --count 1-7` — number of pulses for vibe / beep (default 1). Sent
  as one command; the watch spaces the pulses itself. 7 is the watch's
  limit.
- `-a, --address F1:1F:...` — BLE MAC, if you want to skip the scan

## Alarms

```
python libreshock.py alarm --list                  # what's on the device, by time of day
python libreshock.py alarm --list --sort soonest    # next to ring first (or: newest, watch)
python libreshock.py alarm --clear                 # remove all alarms

# Wednesday 07:30 alarm with vibe + zap, no beep
python libreshock.py alarm -t 7:30 --days wed --vibe 50 --beep off --zap 30

# One-shot alarm (no repeat) for today at 18:00, all three stims
python libreshock.py alarm -t 18:00 --days none --vibe 60 --beep 60 --zap 40

# Add another alarm without overwriting existing ones
python libreshock.py alarm --add 8:00 --days weekdays

# Enable / disable an alarm without deleting it (1-based index from --list)
python libreshock.py alarm --disable 2
python libreshock.py alarm --enable 2

# Copy alarm 1 into a series: if it's at 06:45, this adds 06:50, 06:55
# and 07:00 right after it, with the same settings
python libreshock.py alarm --duplicate 1 --copies 3 --spacing 5

# Sanity-check: re-read alarms and flag any internal-consistency bugs
# (e.g. a disabled alarm whose TM-byte-3 armed bit was left set, which
# would cause the watch to fire it anyway). Mirrors the Android app's
# Alarms screen → Validate button.
python libreshock.py alarm --validate
```

Reading alarms: the watch sometimes ignores a request for its alarm list,
so `--list`, `--add`, `--enable/--disable` and `--validate` retry the
read up to 3 times and check that the reply is complete and well-formed.
If the watch still doesn't answer, the command stops with
`Error: The watch didn't return its alarm list...` and changes nothing.
In particular, `--add` will never overwrite your alarms from a failed or
partial read. Press a button on the watch to wake it and run the command
again.

If reads keep failing, a save was probably cut off partway: the watch then
ignores alarm reads until one complete save goes through. `alarm --restore`
fixes it by re-sending your last saved alarms (saves also retry
automatically if anything goes wrong mid-save).

Local backup: every successful save (and the first read of a watch) is
kept in `~/.config/libreshock/alarms-<mac>.json`. If another app replaces
the watch's alarms, `alarm --list` prints a note, and `alarm --restore`
puts them back:

```
python libreshock.py alarm --restore    # re-send the last alarms LibreShock saved
```

Alarm flags:

- `-t, --time HH:MM` — alarm time, 24-hour
- `--add HH:MM` — append instead of replace
- `--enable N`, `--disable N` — flip the "alarm on" flag for the alarm at
  1-based index N (see `--list` for indexes). Keeps the alarm in the list;
  only stops/starts it firing
- `--sort time|soonest|newest|watch` — order for `--list`: time of day
  (default), next to ring first (disabled alarms last), most recently
  added first, or the order they're stored on the watch. Each alarm keeps its own number, so `--enable N` and friends
  still work whatever the sort
- `--restore` — re-send the last alarm list LibreShock saved to this watch
  (from the local backup). Doesn't read first, so it also un-sticks a watch
  that stopped answering after an interrupted save
- `--duplicate N` — copy the alarm at 1-based index N into a series of
  later alarms with the same settings. `--copies C` sets how many (1-10,
  default 1) and `--spacing M` the minutes between each (default 5). If a
  copy crosses midnight, a repeating alarm's days move forward one day
  (a Monday 23:55 copy at 00:05 fires on Tuesday)
- `-d, --days …` — repeat days. Accepts `daily`, `weekdays`, `weekends`,
  `none` (one-shot), or a comma list like `mon,wed,fri`
- `--vibe N|off`, `--beep N|off`, `--zap N|off` — per-stim intensity (0-100)
  or `off` to disable that stim
- `--vibe-count N`, `--beep-count N` — pulse counts
- `--interval S` — seconds between stimulus rounds (default 15)
- `--snooze` / `--no-snooze` — enable / disable snooze (default on)
- `--guarantor TASK` — wake-up task that must be completed to stop the
  alarm. One of `none` (default), `jjacks` (Jumping Jacks),
  `qr` (QR code scan), or `puzzle` (Puzzle unlock). The CLI sets the flag
  on the watch but doesn't implement the scan/puzzle UI itself — that's
  the Android app's job. If you set `--guarantor=qr` via the CLI and the
  alarm fires, you'll need the Android app (or the vendor app) to
  complete the task and stop it.
- `--jjacks N` — required Jumping-Jacks reps when `--guarantor=jjacks`
  (1-20, default 5)
- `-n, --name "Wake up"` — friendly name for the alarm
- `--snooze-zap` — give the watch a zap when the user snoozes the alarm
  (requires `--snooze` to be on; otherwise the bit gets cleared by the
  encoder)
- `--light-sleep` — watch starts actigraphy 20 min before the alarm and
  fires up to 20 min early if it detects light sleep
- `--escalating` — stim intensity ramps up over time until you wake or
  hit the cap
- `--smart-alarm` — after dismiss, watch re-arms if it detects no
  motion (~5 min default re-fire, ~30 min total). Vendor app exposes
  no slider for the timing values, so the CLI sends the same bytes
  the vendor app does.

```
# 7am alarm that requires 10 jumping jacks to stop
python libreshock.py alarm -t 7:00 --vibe 60 --zap 40 --guarantor jjacks --jjacks 10

# Mean wake-up: zap on snooze + escalating intensity + smart-alarm re-fire
python libreshock.py alarm -t 7:00 --vibe 50 --zap 50 \
    --snooze-zap --escalating --smart-alarm
```

## Stop / snooze a firing alarm

When an alarm is going off on the device:

```
python libreshock.py stop      # silences and clears
python libreshock.py snooze    # silences and re-fires after the snooze interval
```

## Inspecting the device

```
python libreshock.py battery   # one-line battery %
python libreshock.py battery --history   # last 14 days of logged readings (no watch needed)
python libreshock.py info      # name, manufacturer, model, serial,
                               # firmware/hardware, on-device clock, timezone
python libreshock.py status    # current vibe/beep/zap/LED raw config bytes
```

## Hardware button rebinding

The watch has three physical buttons (top / middle / lower), each with a
short-press and a long-press action — six slots total. Any slot can be
bound to a stimulus or a built-in app toggle.

```
# Show what every button does right now (read from the watch)
python libreshock.py button --list
#   top-short    vibrate x1 @ 100%
#   mid-short    zap x1 @ 79%
#   ...

# Top short press triggers two vibrates
python libreshock.py button --slot top-short --act vibrate -c 2

# Top long press triggers three beeps at 75% intensity
python libreshock.py button --slot top-long --act beep -c 3 -i 75

# Middle short press triggers four zaps at 70%
python libreshock.py button --slot mid-short --act zap -c 4 -i 70

# Disable the middle long press
python libreshock.py button --slot mid-long --act disabled

# Lower short toggles the device's built-in stopwatch app
python libreshock.py button --slot lower-short --act stopwatch

# Lower long toggles sleep tracking
python libreshock.py button --slot lower-long --act sleep
```

### Use buttons to control your computer

Every press is reported to the connected computer, including on slots set
to `disabled`. `--listen` prints them and runs a command for each `--on`
slot until Ctrl-C, reconnecting if the watch drops:

```
# Middle long press = play/pause, lower long = next track (Linux, playerctl)
python libreshock.py button --slot mid-long --act disabled
python libreshock.py button --slot lower-long --act disabled
python libreshock.py button --listen --run mid-long "playerctl play-pause" \
    --run lower-long "playerctl next"
```

Bind the slots you use to `disabled` first so the watch doesn't also
buzz or zap. Commands run through your shell. Only one device can be
connected to the watch at a time, so close the app (or turn the phone's
Bluetooth off) while listening from a computer.

Flags:

- `--slot top-short|top-long|mid-short|mid-long|lower-short|lower-long`
  (aliases: `middle-` and `bottom-`)
- `--act vibrate|beep|zap|stopwatch|timer|sleep|disabled`
- `-c, --count N` — repetition count 1-15 (vibrate / beep / zap only)
- `-i, --intensity N` — 0-100 (vibrate / beep / zap only)
- `--list` — show what every slot does now (read from the watch)
- `--listen` — print each press until Ctrl-C
- `--run SLOT CMD` — with `--listen`, run CMD when SLOT is pressed (repeatable)

## Hand-raise detection

The watch can detect when you raise your hand toward your face (e.g.
when reaching for a phone or a snack) and trigger a stim. The vendor app
exposes 4 settings: enable, which hand the device is worn on, whether
it's strapped inside or outside the wrist, and the stimulus type.
Only zap has a user-configurable intensity; the others fire at 30%.

```
# Enable hand-raise on the right wrist, outside-strap, vibrate on detection
python libreshock.py handraise --on

# Right wrist, inside-strap, zap at 60%
python libreshock.py handraise --on --wrist inside --stim zap -i 60

# Left wrist, outside, beep
python libreshock.py handraise --on --hand left --stim beep

# Countdown — watch counts down (via vibration / beep cues) then zaps.
# Lowering your hand before time's up cancels the zap.
python libreshock.py handraise --on --stim countdown

# Disable
python libreshock.py handraise --off
```

Flags:

- `--hand left|right` — which wrist the watch is worn on (default `right`)
- `--wrist inside|outside` — strap orientation (default `outside`)
- `--stim vibrate|beep|zap|countdown` — what fires when a raise is detected
  (default `vibrate`)
- `-i, --intensity 0-100` — zap intensity (default 30, only applies to zap)

## Sleep tracking

The watch logs sleep data when tracking is on: when each sleep period
started, how long it lasted, and a motion level for every 5 minutes.
LibreShock turns that into Awake / Sleep / Deep, plus an optional
Light / REM split.
Time-range scheduling (e.g. "track only between midnight and 5 AM") is
entirely phone-side — the BLE command is just on / off.

```
python libreshock.py sleep --on    # start tracking
python libreshock.py sleep --off   # stop tracking
```

To pull and decode the stored sessions afterwards, see [Sleep history](#sleep-history)
below.

**Heads up:** the vendor app stores its sleep-tracking time range locally
on the phone, not on the watch. If you toggle via libreshock the watch
will obey, but the vendor app may show a blank "-- and --" time range
afterwards because we bypassed its scheduling. Re-set the time range in
the vendor app to clear the blank state.

### Sleep history

The watch retains past sleep sessions in flash. LibreShock can enumerate
them, decode per-night summaries (bedtime, wake, Awake/Sleep/Deep totals),
and export raw bytes for offline analysis.

```
# List stored sleep sessions (metadata only)
python libreshock.py sleep --list

# Decode each session into per-night Awake / Sleep / Deep
python libreshock.py sleep --list --decode

# Same but with an approximate Light/REM split of the Sleep band
python libreshock.py sleep --list --decode --estimate-rem

# Save one session's raw bytes for later analysis
python libreshock.py sleep --dump-session 77
```

Each session covers about a week of tracking (one session can contain
multiple nights). Each night's total time matches the vendor app exactly,
and Awake and Deep come within about 5 minutes of it. Periods where the
watch wasn't on your wrist (e.g. charging) are skipped and noted.

The vendor app works out Light vs REM on its own servers. Pass
`--estimate-rem` for LibreShock's estimate based on how much you moved
in each 15 minutes. It's usually within 15–30 minutes of the vendor's
numbers and is printed with a `≈` qualifier.

## Timer & Stopwatch

The watch has a Timer & Stopwatch screen with one or more recurring
stim intervals. The CLI lets you configure a single-interval setup:

```
# Show what's stored on the watch
python libreshock.py timer --list        # e.g. "Timer: zap 100% every 5s"
python libreshock.py stopwatch --list

# 1-minute timer that zaps at 50% every 5 seconds
python libreshock.py timer --duration 60 --every 5 --stim zap -i 50

# Stopwatch that beeps at 75% every 10 seconds (runs until you stop on the watch)
python libreshock.py stopwatch --every 10 --stim beep -i 75
```

Flags:

- `--duration SEC` — timer countdown duration (1-255 seconds, default 60).
  Ignored for `stopwatch`.
- `--every SEC` — repeat interval for the stim (1-255 seconds, default 5).
- `--stim` — one of `vibe`, `beep`, `zap` (default `zap`).
- `-i, --intensity` — 0-100% (default 50). The watch's internal range
  for these intervals is 0x21-0x34 (a safety cap, since the interval
  can fire every second); 0-100% is mapped onto that range with
  integer truncation.

Start and stop the timer/stopwatch with the watch buttons (the default
binding is middle-long-press; see [Configure device buttons](#hardware-button-rebinding)).

The Android app supports multiple intervals per Timer/Stopwatch via the
"Timer & Stopwatch" button on the main screen.

## Debug report

If your watch is a Pavlok model LibreShock doesn't fully support yet,
generate a debug report and attach it to a GitHub issue so we can extend
the protocol:

```
python libreshock.py debug --censor > debug.txt
```

The report walks the full GATT tree and dumps every readable
characteristic value (hex + ASCII) along with battery level and the
Device Information service strings. `--censor` redacts the BLE MAC,
the trailing characters of the BLE name, and the serial-number string
so you can share the file publicly. Omit `--censor` if you're attaching
it to a private channel.

### Event log

Off by default. When on, every CLI run appends to
`~/.config/libreshock/events.log`: connects, clock sync, each alarm save
and read attempt with its result, stop/snooze, and button presses (with
`button --listen`). It keeps the last 14 days by default and is included
at the end of the `debug` report.

```
python libreshock.py log --log-on    # start keeping the log
python libreshock.py log             # show it (and whether it's on)
python libreshock.py log --keep 36h  # keep any amount: 90s, 30m, 36h, 5d, 2w or unlimited
python libreshock.py log --log-off   # stop
```

## Remote API server

A separate script, `libreshock_server.py`, runs a small aiohttp HTTP
server that exposes vibrate / beep / zap / alarm-stop over the network
so external devices can trigger them. Off by default (you have to run
the script). Same wire format as the Android app's `Settings → Remote
API`. Full spec in [API.md](API.md).

```sh
pip install bleak aiohttp
python libreshock_server.py
```

Useful flags:

- `--port 9000` — change the port (default 8765).
- `--bind 0.0.0.0` — make the API reachable from other devices on the
  LAN (default `127.0.0.1`, localhost-only).
- `--token <token>` — override the auto-generated token. Default reads
  and writes `~/.libreshock/server-token.txt`.
- `--address F1:1F:...` — connect to a specific BLE MAC instead of
  auto-scanning.

The script prints the bind address and auth token on startup. Wake the
watch (tap any button) just before launching — Pavloks sleep within
seconds when idle and the scan needs to see them advertising.
