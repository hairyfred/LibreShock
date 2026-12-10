# LibreShock

> **WARNING: AI Slop Coded**
>
> This software was AI slop coded. While it has been tested, do not use
> this in mission-critical situations. Use at your own risk. The code may
> contain bugs, security issues, or unexpected behavior.

---

LibreShock is a Python library + Android app that talks BLE to Pavlok
Devices without the vendor app. The BLE protocol was reverse-engineered
from adb btsnoop captures of the vendor app and is documented in
[CLAUDE.md](CLAUDE.md).

Two interfaces:

- **`libreshock.py`** — Python CLI (uses [bleak](https://github.com/hbldh/bleak))
- **`android/`** — Kotlin / Jetpack Compose Android app

## Features

✓ = available in the Android app / the Python CLI. Full CLI reference:
[docs/CLI.md](docs/CLI.md).

### Alarms

| Feature | App | CLI |
|---|:-:|:-:|
| Create, edit, enable/disable, delete, per-day repeats | ✓ | ✓ |
| Sort by time of day, next to ring, newest, or watch order | ✓ | ✓ |
| Duplicate into a series (e.g. 06:45 → 06:50, 06:55, 07:00) | ✓ | ✓ |
| Stop or snooze a ringing alarm | ✓ | ✓ |
| Backup + restore if another app replaces your alarms | ✓ | ✓ |
| Validate: spot alarms that look off but would still fire | ✓ | ✓ |
| Multi-select for bulk enable / disable / delete | ✓ | – |
| Ringing-alarm pop-up + notification with Stop / Snooze | ✓ | – |

### Stimuli

| Feature | App | CLI |
|---|:-:|:-:|
| Vibrate / beep / zap, intensity in 10% steps | ✓ | ✓ |
| Timer & Stopwatch with repeating vibe / beep / zap intervals | ✓ | ✓ |
| Hand-raise detection (vibe / beep / zap / countdown) | ✓ | ✓ |
| See and rebind the watch's 3 buttons (short + long press) | ✓ | ✓ |
| Use watch buttons to control your phone/PC (play/pause, next track, volume, Tasker; CLI: any command) | ✓ | ✓ |

### Wake-up features

| Feature | App | CLI |
|---|:-:|:-:|
| Wake-up task: Jumping Jacks, [QR code](docs/images/libreshock-qr.png) or Puzzle | ✓ | ✓ ¹ |
| Snooze Zap, Light Sleep, Escalating Alarm, Smart Alarm | ✓ | ✓ |

¹ The CLI sets the task on the watch; the QR scan and puzzle are solved in the app.

### Sleep

| Feature | App | CLI |
|---|:-:|:-:|
| Turn automatic sleep tracking on / off | ✓ | ✓ |
| Nightly bedtime, wake-up and Awake / Sleep / Deep times ² | ✓ | ✓ |
| Optional Light / REM estimate (marked `≈`) | ✓ | ✓ |
| Per-night sleep chart | ✓ | – |

² Night lengths match the vendor app exactly; Awake / Deep within about 5
minutes. Times the watch wasn't worn (e.g. charging) are skipped.

### Watch info

| Feature | App | CLI |
|---|:-:|:-:|
| Keeps the watch's clock right, incl. summer/winter time changes | ✓ | ✓ |
| Battery level | ✓ | ✓ |
| Device info: model, serial, firmware, clock, timezone | ✓ | ✓ |
| Debug report for bug reports (includes the watch's event log, plus LibreShock's optional 14-day event log) | ✓ | ✓ |
| Warns you if alarms didn't save (so the watch won't silently skip them) | ✓ | ✓ |
| Battery history (last 14 days) | ✓ graph | ✓ `--history` |
| Live battery (red below 10%) + next alarm on the main screen | ✓ | – |

### App and integrations

| Feature | App | CLI |
|---|:-:|:-:|
| Remote API: trigger the watch from Home Assistant, scripts, etc. ([docs/API.md](docs/API.md)) | ✓ | ✓ ³ |
| Auto-reconnect, Bluetooth-off warning | ✓ | – |
| Optional daily update check (asks on first open) | ✓ | – |

³ Via the standalone `libreshock_server.py`. Both are token-protected and off by default.

## Status

Tested against:

- **BLE name**: `Pavlok-3-XXXX`. The scanner also recognises the shorter
  `Pav<model>-XXXX` names (e.g. `Pav4-XXXX`), but the Pavlok 4 isn't
  supported yet (see below)
- **Manufacturer**: Behavioral Technology Group, Inc.
- **Model**: Pavlok-S (Pavlok 3)
- **Hardware**: 6.0.0
- **Firmware**: 6.10.0

Other Pavlok models likely share the same protocol but are untested. (I do not own any other Pavlok device, if there are issues please create an issue with logs and I will try my best to support it)

### Pavlok 4 / Shock Clock Max — currently unsupported

A user-supplied debug scan of a **Pavlok 4** (marketed as the
**Shock Clock Max**; BLE name `Pav4-XXXX`, manufacturer "Pavlok Inc.",
firmware `1.4.35.999`) confirmed that it ships with an **entirely
different BLE service layout** from the Pavlok 3:

- Pavlok 3: vendor services `156e1000`, `156e2000`, `156e5000`, `156e7000`
  with documented characteristics for vibe / beep / zap / alarm / etc.
- Pavlok 4: a single command-channel service `66651000-39f4-11ed-92bd-832abac11ab4`
  (two characteristics, write-no-resp + notify) plus an auth/identity
  service `66657000-39f4-11ed-...`. None of the Pavlok-3 characteristics
  exist.

LibreShock detects this at connect time and shows an *"Unsupported device"*
status rather than silently failing every operation. Adding Pavlok-4
support is a separate reverse-engineering effort comparable in scope to
the original Pavlok-3 work — captures from a Pavlok 4 user willing to
follow [docs/btsnoop-capture.md](docs/btsnoop-capture.md) would be the
biggest unblock. Track / contribute on the
[Pavlok 4 support issue](https://github.com/hairyfred/LibreShock/issues).

If your watch doesn't work with LibreShock, please export a debug log and attach it to a [GitHub issue](https://github.com/hairyfred/LibreShock/issues):

- **Android app**: Settings → **Export debug log**. Leave "Censor sensitive info" ticked unless you're comfortable sharing your MAC / serial publicly, then use the share sheet to send the `.txt` file to yourself and attach it to the issue.
- **Python CLI**: `python libreshock.py debug --censor > debug.txt`, then drag-and-drop `debug.txt` onto the new GitHub issue.

The log contains the full GATT tree, characteristic values, battery level, firmware/hardware revisions and the watch's internal event log — enough for us to extend protocol support to your model or diagnose alarm problems.

## Python CLI

```
pip install bleak

# Show the watch's name, model, serial, firmware, clock and timezone
python libreshock.py info

# Vibrate at 100% intensity, 3 pulses
python libreshock.py vibe -i 100 -c 3

# Set a recurring 07:30 Wednesday alarm with all three stimuli
#   --vibe 50      vibrate at 50%
#   --beep 70      beep at 70%
#   --zap 30       zap at 30%
#   --interval 15  15 seconds between stimulus rounds
python libreshock.py alarm -t 7:30 --days wed --vibe 50 --beep 70 --zap 30 --interval 15
```

Full command reference: **[docs/CLI.md](docs/CLI.md)**.

## Android app

| Main | Alarms | Edit alarm |
|------|--------|------------|
| ![Main screen](docs/images/main.png) | ![Alarms list](docs/images/alarms.png) | ![Edit alarm](docs/images/edit-alarm.png) |
| **Wake-up features** | **Duplicate into a series** | **Hand raise** |
| ![Wake-up features](docs/images/edit-alarm-features.png) | ![Duplicate an alarm into a series](docs/images/duplicate.png) | ![Hand raise](docs/images/hand-raise.png) |
| **Sleep history** | **Battery usage** | **Buttons** |
| ![Sleep history](docs/images/sleep-history.png) | ![Battery usage](docs/images/battery.png) | ![Buttons, incl. phone actions](docs/images/buttons.png) |

Pre-built signed APKs are attached to each release on the
**[Releases page](https://github.com/hairyfred/LibreShock/releases)** — grab
the `libreshock-vX.Y.Z.apk` from the latest release, transfer to your phone,
and install (you'll need to allow installs from unknown sources).
What changed in each version: [CHANGELOG.md](CHANGELOG.md).

To build it yourself: project lives under `android/`. Open in Android Studio,
build, and install on a connected phone with USB debugging on. Min SDK 26
(Android 8.0). Or from the command line, with Android Studio's bundled JDK
on `JAVA_HOME`:

```
cd android
./gradlew :app:installDebug
./gradlew :app:testDebugUnitTest
```

The unit tests check the Kotlin protocol code against captured vendor-app
packets and real watch data (alarms, timer/stopwatch, sleep history), the
same checks `scripts/verify_combos.py` runs for the Python side.

Permissions: `BLUETOOTH_SCAN` and `BLUETOOTH_CONNECT` (API 31+); falls
back to `ACCESS_FINE_LOCATION` on older Android. `POST_NOTIFICATIONS`
(Android 13+) for the alarm-firing notification. `INTERNET` is used only
by two opt-in features: the update check (a plain GET on GitHub's public
Releases API, nothing about you is sent) and the Remote API server on
your local network. `FOREGROUND_SERVICE` keeps the Remote API, background alarm
notifications and button phone actions running when they're switched on.
`CAMERA` is requested the first time you scan a QR-guarded alarm.
Bluetooth, location, notification and camera permissions are asked for
at runtime; `INTERNET` and `FOREGROUND_SERVICE` are granted at install.

### Limitations

The alarm-firing notification is **process-alive by default** — without
a foreground service, the watch can only emit the alarm-fire BLE packet
to something actively connected, so the app needs to be running
(foreground or backgrounded) to receive it and post the notification. If
you swipe LibreShock away from Recents, the BLE connection drops and
you'll only get the alarm on the watch itself.

**Opt-in workaround**: `Settings → Run in the background`. Turning
this on starts the same foreground service used by the Remote API,
which keeps the BLE connection alive (reconnecting if the watch drops)
so alarm notifications and button phone actions keep working with the
app swiped away. The cost is a persistent notification icon and some
background battery use. Off by default; the Buttons screen offers to
turn it on when you give a button a phone action.

The system notification posted by the background service is intentionally
"dumb" — no guarantor-aware text or actions. If the firing alarm has a
QR-code or Puzzle guarantor, tap the notification to open the app and
complete the gate in the in-app dialog. Stop and Snooze actions in the
notification work directly when the app is killed.

## Repository layout

```
libreshock.py        Python CLI (reference implementation)
libreshock_server.py Optional aiohttp HTTP server exposing the Remote API
parse_btsnoop.py     btsnoop_hci.log parser used during RE
CHANGELOG.md         What changed in each release
docs/
  CLI.md                       Full Python CLI reference
  API.md                       Remote API reference
  btsnoop-capture.md           How to capture Bluetooth traffic for new models
android/             Kotlin / Compose Android app
  app/src/main/.../ble/        Protocol + BLE wrapper
  app/src/main/.../ui/         Compose screens
  app/src/test/.../             JUnit tests (byte-exact protocol verification)
scripts/
  extract_alarm_writes.py      Decode alarm transactions from a btsnoop
  verify_combos.py             Byte-exact test vs captured vendor packets
  parse_alarm_packet.py        Decode a single packet
  timeline.py                  Chronological dump of writes/notifications
  dump_services.py             List every BLE service/characteristic on a watch
  decode_sleep_capture.py      Reassemble + decode sleep-history response from a btsnoop
  generate_qr.py               Regenerate the bundled alarm-stop QR PNG
docs/images/libreshock-qr.png  Printable alarm-stop QR (QR guarantor)
CLAUDE.md            Full reverse-engineered protocol documentation
```

## Protocol

The BLE protocol — services, characteristics, alarm packet format, day-mask
encoding, CRC algorithm, fire/stop/snooze commands — is fully documented
in [CLAUDE.md](CLAUDE.md). That file is the canonical reference.

## Credits

LibreShock is MIT-licensed but ships on the shoulders of several open-source
projects:

- **[bleak](https://github.com/hbldh/bleak)** (MIT) — cross-platform BLE
  library powering the Python CLI.
- **[zxing-android-embedded](https://github.com/journeyapps/zxing-android-embedded)**
  (Apache 2.0) — barcode/QR scanner used by the Android app's
  "scan-to-stop" alarm guarantor.
- **[ZXing core](https://github.com/zxing/zxing)** (Apache 2.0) — the
  decoder zxing-android-embedded wraps.
- **[Konfetti](https://github.com/DanielMartinus/Konfetti)** (ISC) —
  the confetti animation shown on successful alarm dismissal (toggleable
  in Settings, off by default).
- **AndroidX / Jetpack Compose / Material 3** (Apache 2.0) — the Android
  UI toolkit.

## Disclaimer

This is an **unofficial project**. LibreShock is not affiliated with,
endorsed by, sponsored by, or in any way officially connected to Behavioral
Technology Group, Inc. or Pavlok. "Pavlok" and any related product names are
trademarks of their respective owners and are used here solely to identify
the hardware this project targets. The protocol implemented here was
reverse-engineered from publicly observable Bluetooth LE traffic for personal
interoperability purposes.
