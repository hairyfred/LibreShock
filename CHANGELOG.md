# Changelog

User-facing changes in each release. The release workflow copies the
section for a tag (e.g. `## v0.2.3`) to the top of its GitHub Release.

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
