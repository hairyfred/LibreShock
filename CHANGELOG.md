# Changelog

User-facing changes in each release. The release workflow copies the
section for a tag (e.g. `## v0.2.3`) to the top of its GitHub Release.

## v0.2.8.2 (2026-12-30)

### Fixed
- **One-time alarms stayed switched on after ringing**, and the next time
  you saved any alarm they were switched back on for real, so they rang
  again. The watch switches a one-time alarm off after it rings, but
  LibreShock was checking a different setting that the watch leaves alone.
  It now reads the same setting the watch uses, so a rung one-time alarm
  shows as off and stays off. A one-time alarm switching itself off is
  also no longer reported as "Alarms changed on the watch".
- **The alarm list now updates after you stop or snooze an alarm.** It
  used to keep showing what it read while the alarm was ringing, so a
  one-time alarm still looked switched on until you tapped Refresh.

### Changed
- **Saving alarms is about 20% faster** (24 alarms: about 7.6 s instead of
  9.8 s). The phone now uses a faster Bluetooth connection while it saves,
  then goes back to the battery-friendly setting. The watch only accepts
  the whole alarm list at once, in small pieces, so a long list still
  takes a few seconds (the vendor app is no faster).

### How this was tested
On a real watch: a one-time alarm was set for two minutes ahead, rang,
and was stopped. LibreShock then showed it as off and didn't report a
change. Saving the list again kept it off. The original 22 alarms were
then restored exactly. Also covered by new unit tests (92 pass).
Two more one-time alarms were rung and stopped from the app: each time
the list switched the alarm off by itself within 3 seconds, with no
"Alarms changed" message. The faster save was tested with 14 saves of a 24-alarm list (10 with the
app open, 4 with it in the background): all saved on the first try.

## v0.2.8.1 (2026-12-14)

### Fixed
- **Saving alarms was slow and reported failure even when it worked**
  (about 15 seconds, then "Alarms didn't save"). Cause: the vendor app,
  when it's installed and connected in the background, shares the phone's
  Bluetooth link to the watch and switches off the watch's "saved OK"
  messages after its own use. LibreShock only switched them on once, when
  it connected, so it stopped hearing them. It now switches them on for
  every save, and if a confirmation still doesn't arrive it reads the
  alarms back and accepts the save when the watch has them.
- **Bluetooth permission prompt not shown on a fresh install.** The app
  asked for Bluetooth and notifications at the same moment; Android only
  shows one prompt at a time, so the Bluetooth one was dropped and the app
  wrongly said "Permissions granted". It now asks for both in one go.
- **Scan couldn't find the watch while the vendor app was connected to
  it.** A connected watch stops advertising; Scan now also lists watches
  already connected to the phone.

### How this was tested
On a real watch with the vendor app installed and connected in the
background: 4 saves, including 2 straight after the vendor app had been
opened and had used the watch, all saved on the first try in about a
second, and the alarm list read back correctly. A fresh install showed
the Bluetooth prompt first, then notifications, and Scan found the
watch while the vendor app held it.

## v0.2.8 (2026-12-12)

This release fixes alarms being only half-sent to the watch. When that
happens the watch stops answering the app and **doesn't ring** the next
morning, so it's worth updating.

### Fixed
- **Alarm saves getting cut off halfway.** Four separate causes, all fixed:
  - **Data sent too fast.** The app sent the alarm list (about 65 small
    pieces) with no pause between pieces. Roughly 1 in 10 saves had a
    piece refused, and with the app in the background a save could break
    completely. The app now paces the pieces like the CLI does, re-sends a
    single refused piece instead of starting the whole save again, and
    gives the watch longer to confirm the save.
  - **Leaving the Alarms screen** (back, switching apps) within a few
    seconds of a change cancelled the save partway. A save now always
    finishes once it has started.
  - **Swiping LibreShock away** during a save killed it partway. A short
    "Saving alarms to watch…" notification now keeps the app running until
    the save is done.
  - **Button phone actions** (play/pause, Tasker, etc.) keep a live feed
    from the watch open. It's now paused for the few seconds a save takes.
- The CLI also re-sends a single refused piece instead of restarting the
  whole save.

### How this was tested
Every test was checked against the watch itself, by reading the alarm list
back from it, not just by trusting the app.

- **Finding the causes:** the app's event log (Settings → Enable debug
  logging) showed saves failing on the first attempt and the app being
  swiped away seconds after a save started. Each cause was then
  reproduced on purpose on a real watch: leaving the screen 0.3 seconds
  after a change, sending the app to the background mid-save, and
  swiping it away mid-save. Each one left the watch stuck before the fix.
- **After the fixes**, on the released version:
  - 10 saves in a row with the app open: all saved on the first try.
  - 4 saves with the app sent to the background straight away: all saved
    on the first try.
  - 2 saves with the app swiped away from recent apps mid-save: the app
    stayed alive and both saved on the first try.
  - 4 saves from the Python CLI: all saved, and the alarm list read back
    unchanged.
  - Button phone actions still work after saves (a long press still
    triggered a Tasker task).
- A test alarm was set, rang on time, and was stopped from the phone,
  confirming the watch rings normally once a save completes.

If a save does still fail, the "Alarms didn't save" notification (added in
v0.2.7.2) tells you straight away, and the event log records exactly which
step failed, so please send a debug log if you see it.

## v0.2.7.2 (2026-12-10)

### Fixed
- **No more silent failed alarm saves.** If saving alarms gets cut off
  (for example the watch drops out of range mid-save), the watch is left
  with a half-written alarm list and doesn't ring, which is what happened
  on the morning of Dec 10. The app now shows an "Alarms didn't save"
  notification straight away; tap it with the watch nearby and choose
  Re-send. The CLI prints a warning with the fix (`alarm --restore`).

- **Python CLI crashed on every command** in v0.2.7 and v0.2.7.1 (two
  options were both called `--on`). Fixed. The button command's option is
  now `button --listen --run SLOT CMD` (was `--on`).

### Added
- **Optional event log for tracking down problems.** Off by default. Turn
  on Settings → Enable debug logging and LibreShock keeps a log of
  connects and disconnects, clock sync, every alarm save and read (and
  whether it worked), alarms going off, stop/snooze, button presses and
  reconnects. Choose how long it's kept: 6 hours, 1 day, 3, 7 or 14 days
  (default), or unlimited. It's included in Settings → Export debug log,
  so problems like a missed alarm can be traced afterwards. CLI:
  `log --log-on`, `log --keep 36h` (any amount, e.g. 90s, 5d, 2w or
  unlimited), then `log` to view it; also included in `debug`.

## v0.2.7.1 (2026-12-09)

### Added
- **Run Tasker tasks from the watch's buttons.** Buttons screen → tap a
  button → On your phone → **Tasker 1**, **Tasker 2** or **Tasker 3**. In
  Tasker, make a profile with Event → System → Intent Received and set
  Action to `uk.hairyfred.libreshock.TASKER_1` (or `_2`, `_3`), then
  attach any task. Works with MacroDroid and other automation apps that
  can react to an intent. The button's name is included as `%slot` if you
  want one task for several buttons. Tip: the watch only counts a press
  as "long" if you hold it for a couple of seconds.

## v0.2.7 (2026-12-09)

### Added
- **Buttons screen shows what the watch's buttons really do.** It used to
  show only what LibreShock last set, so buttons set in the vendor app (or
  never changed) showed as "Disabled". It now reads them from the watch
  when you open it. CLI: `button --list`.
- **Use the watch's buttons to control your phone.** Give any button
  Play / pause, Next track, Previous track, Volume up or Volume down
  (Buttons screen → tap a button → On your phone). It works with any
  music or video app. By default a button does either a watch action or a
  phone action; Settings → "Watch and phone actions on one button" lets
  one press do both. CLI: `button --listen --on mid-long "playerctl
  play-pause"` runs any command on your computer.
- **Background mode reconnects.** Settings → "Run in the background"
  (previously "Background alarm notifications") now also keeps button
  phone actions working with the app closed, and reconnects to the watch
  if the connection drops, instead of silently stopping. The Buttons
  screen offers to turn it on when you set a phone action.
- **Timer & Stopwatch screen opens with the watch's saved settings**
  instead of defaults. CLI: `timer --list` / `stopwatch --list`.

### Changed
- **Multiple buzzes and beeps are now done by the watch itself.** Asking
  for 3 vibrations used to send 3 separate commands 0.2 s apart. It now
  sends one command and the watch spaces them evenly, the same way the
  vendor app does. The main screen's Vibrate (3 pulses) and Beep (2) buttons
  use it. CLI: `vibe -c 3` / `beep -c 3` now accept 1-7, the watch's limit.

### Fixed
- **Puzzle wake-up task described as "vendor-app only".** The alarm editor
  still said that, though LibreShock has had its own memory and maths
  puzzles for a while. It now says what it does.
- **"Minutes apart" slider in Duplicate** showed 60 tiny tick marks that
  looked like a dotted smear. It's a plain slider now.
- **Alarms not going off after the watch battery ran flat.** The watch
  rings alarms off its own clock, and only the vendor app ever set it.
  After a flat battery the clock was stuck 9 days behind, so alarms rang
  at the wrong time or not at all. LibreShock (app and CLI) now sets the
  watch's clock every time it connects, and tells it when the clocks next
  change for summer/winter time, so it stays right even when your phone
  isn't connected that night.

## v0.2.6 (2026-12-06)

### Added
- **Alarms are listed in time order.** The alarm list now shows 06:00,
  06:30, 07:00… by default. Tap the ⇅ button next to Validate to switch to
  **Next to ring** (the alarm that goes off soonest first, so a Monday
  alarm tops the list on Sunday night), **Newest** (last added first) or
  **Watch order** (the order they're stored on the watch).
  The app remembers your choice. CLI: `alarm --list --sort soonest`.
- **Battery history in the CLI.** `python libreshock.py battery` now logs
  each reading, and `battery --history` shows the last 14 days (works
  without the watch connected).
- **Low battery stands out.** On the main screen, "Battery X%" turns bold
  red when the watch is below 10%.

### Fixed
- **Battery history stays small and accurate.** The app was saving a
  reading every 30 seconds (and every 1% flicker) and never deleting old
  ones. It now saves only when the level moves 2% or more, or every 10
  minutes, and deletes readings older than 14 days.

## v0.2.5 (2026-11-30)

### Added
- **Choose update checks on first open.** The first time you open the app
  it asks whether to check GitHub for new versions automatically (once a
  day; nothing about you is sent). You can change it any time in Settings
  → Check for updates automatically. Existing users are asked once too,
  unless they'd already turned it on.

### Fixed
- **Sleep history is now much more accurate.** The sleep data was being
  read slightly out of step, so stages were off by up to an hour.
  Re-decoded from scratch: each night's total time now matches the vendor
  app exactly, and Awake / Deep come within about 5 minutes (they were off
  by up to 55 minutes). The Light / REM estimate is also much closer.
- **No more fake "sleep" while the watch is charging.** Long stretches
  where the watch wasn't on your wrist used to show up as many hours of
  deep sleep. They're now skipped.
- **Sleep history "Load" button looked dead.** It now shows a spinner while
  the session loads from the watch, and an error if it can't be read.

### Changed
- **Remote API token is hidden by default.** Settings → Remote API shows
  dots instead of the token (and `<token>` in the example commands); tap
  the eye icon to reveal it. Copy still copies the real token.

## v0.2.4 (2026-11-30)

### Added
- **Duplicate an alarm into a series.** Long-press an alarm, tap
  Duplicate, then pick how many copies and how many minutes apart, e.g.
  06:45 → 06:50, 06:55, 07:00. "Edit a copy" still opens a single copy in
  the editor. CLI: `alarm --duplicate 1 --copies 3 --spacing 5`.
- **Main screen stats stay up to date.** Battery and alarms are re-read
  every time you reopen the app or go back to the main screen from a menu.
  While the app stays open the battery also refreshes every 30 seconds.
  Change that under Settings → Refresh battery (10s / 20s / 30s / 1m / 5m).
- **Restore your alarms if another app replaces them.** LibreShock keeps
  a copy of the last alarm list it saved. If the watch's alarms change
  behind its back (for example the vendor app overwrites them), it asks
  whether to restore them. CLI: `alarm --list` notes the difference and
  `alarm --restore` puts them back.

### Fixed
- **"Can't load alarms" for good.** Found the real cause: if saving alarms
  gets cut off partway, the watch ignores every alarm read until one
  complete save goes through (which is why saving an alarm in the vendor
  app used to fix it). Saves now retry from the start if anything goes
  wrong, and if the watch still isn't answering the app offers to re-send
  your last saved alarms, which un-sticks it.

### Changed
- **Intensity sliders move in 10% steps**, like the vendor app.
- **Debug reports include the watch's event log** (app: Settings → Export
  debug log; CLI: `debug`). It records alarm saves and app connections,
  which helps track down alarm problems.

## v0.2.3 (2026-11-28)

### Fixed
- **Alarm list not loading.** The app could connect to the watch and then
  refuse to show your alarms, sometimes until you'd made one in the vendor
  app. It now asks the watch the same way the vendor app does, retries if
  the watch doesn't answer, and correctly reads alarm lists that contain
  one-shot alarms that have already gone off.
- **Saving could delete alarms.** If the watch's reply was cut short,
  saving or deleting an alarm rewrote the list without the alarms that
  were missed. The app (and the Python CLI) now refuses to save from an
  incomplete read and shows an error instead.
- **App going unresponsive to the watch.** One lost Bluetooth reply could
  stall every later command until the app was restarted. Each command now
  times out after 5 seconds.

### Added
- **Unsaved-changes warning.** Leaving the alarm editor with unsaved edits
  (back gesture or the back arrow) now asks "Discard changes?" first.
- **Clear status on the Alarms screen.** It shows "Reading alarms from the
  watch..." while loading, and tells you to wake the watch and tap Refresh
  if it doesn't answer, instead of sitting on "Loading alarms..." forever.

### Python CLI
- `alarm --list`, `--add`, `--enable`/`--disable` and `--validate` retry
  the read up to 3 times. If the watch still doesn't answer they stop with
  an error and change nothing, instead of acting as if you had no alarms.
