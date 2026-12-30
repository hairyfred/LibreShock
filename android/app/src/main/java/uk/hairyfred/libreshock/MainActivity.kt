package uk.hairyfred.libreshock

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.edit
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import androidx.lifecycle.repeatOnLifecycle
import uk.hairyfred.libreshock.ble.AlarmConfig
import uk.hairyfred.libreshock.ble.BatteryHistory
import uk.hairyfred.libreshock.ble.ConnectionState
import uk.hairyfred.libreshock.ble.NotifyOpcode
import uk.hairyfred.libreshock.ble.ShockDevice
import uk.hairyfred.libreshock.ble.formatNextAlarm
import uk.hairyfred.libreshock.ble.nextEnabledAlarm
import uk.hairyfred.libreshock.ui.AlarmEditScreen
import uk.hairyfred.libreshock.ui.AlarmFiringDialog
import uk.hairyfred.libreshock.ui.AlarmNotifier
import uk.hairyfred.libreshock.ui.AlarmPuzzleScreen
import uk.hairyfred.libreshock.ui.AlarmsScreen
import uk.hairyfred.libreshock.ui.ConfettiOverlay
import uk.hairyfred.libreshock.ui.PuzzleSettings
import uk.hairyfred.libreshock.ui.StopOrigin
import uk.hairyfred.libreshock.ui.celebrationParties
import nl.dionsegijn.konfetti.core.Party
import uk.hairyfred.libreshock.ui.BatteryUsageScreen
import uk.hairyfred.libreshock.ui.ButtonsScreen
import uk.hairyfred.libreshock.ui.PREF_BUTTON_BOTH_ACTIONS
import uk.hairyfred.libreshock.ui.DeviceInfoScreen
import uk.hairyfred.libreshock.ui.HandRaiseScreen
import uk.hairyfred.libreshock.ble.SleepNight
import uk.hairyfred.libreshock.ui.SleepHistoryScreen
import uk.hairyfred.libreshock.ui.ApiSettingsScreen
import uk.hairyfred.libreshock.ui.SleepNightDetailScreen
import uk.hairyfred.libreshock.ui.TimerStopwatchScreen
import uk.hairyfred.libreshock.ui.theme.LibreShockTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            LibreShockTheme {
                AppRoot()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoot() {
    var screen by remember { mutableStateOf("main") }
    var editingAlarm by remember { mutableStateOf<AlarmConfig?>(null) }
    var editingIndex by remember { mutableStateOf<Int?>(null) }
    // Selected night + its session bytes when viewing the per-night detail.
    var viewingNight by remember { mutableStateOf<SleepNight?>(null) }
    var viewingNightSid by remember { mutableStateOf(0) }
    var viewingNightBody by remember { mutableStateOf<ByteArray?>(null) }
    var firingAlarmId by remember { mutableStateOf<Int?>(null) }
    var postRingRefresh by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var batteryPercent by remember { mutableStateOf<Int?>(null) }
    var nextAlarmLabel by remember { mutableStateOf<String?>(null) }
    // Single source of truth for the alarm list. Refreshed on connect and
    // after alarm-edit; both the next-alarm label and the AlarmsScreen list
    // read from this state so we never issue parallel listAlarms() queries.
    var alarms by remember { mutableStateOf<List<AlarmConfig>?>(null) }
    // Number of alarm reads in flight (reads queue on the GATT mutex, so
    // more than one can be pending) and whether the latest one failed.
    var alarmLoadsInFlight by remember { mutableStateOf(0) }
    var alarmsLoadFailed by remember { mutableStateOf(false) }
    // Alarm-edit form differs from what it opened with → confirm on back.
    var alarmEditDirty by remember { mutableStateOf(false) }
    var showDiscardEditDialog by remember { mutableStateOf(false) }
    // Local copy of the last alarm list saved to the watch (see AlarmBackup).
    val alarmBackup = LocalContext.current.let { ctx -> remember { ctx.alarmBackup() } }
    // (backup, what the watch has now) when the watch's alarms changed
    // behind LibreShock's back, e.g. the vendor app replaced them.
    var alarmsChangedPrompt by remember {
        mutableStateOf<Pair<List<AlarmConfig>, List<AlarmConfig>>?>(null)
    }
    // Backup to re-send when the watch stops answering reads.
    var watchStuckPrompt by remember { mutableStateOf<List<AlarmConfig>?>(null) }
    // Don't re-ask about the same change / the same stuck episode.
    var changePromptHandledFor by remember { mutableStateOf<List<AlarmConfig>?>(null) }
    var stuckPromptShown by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("libreshock", Context.MODE_PRIVATE) }
    // Alarm list display order, remembered between launches.
    var alarmSort by remember {
        mutableStateOf(
            uk.hairyfred.libreshock.ble.AlarmSort.entries.firstOrNull {
                it.name == prefs.getString(PREF_ALARM_SORT, null)
            } ?: uk.hairyfred.libreshock.ble.AlarmSort.TIME
        )
    }
    // How often (seconds) to re-read the battery while the app stays open.
    // Changed from Settings.
    var statsRefreshSec by remember {
        mutableStateOf(prefs.getInt(PREF_STATS_REFRESH_SEC, STATS_REFRESH_DEFAULT_SEC))
    }
    // ShockDevice is owned by [LibreShockApp] so it can be shared with the
    // optional Remote API foreground service. While that service isn't
    // running, the device's lifecycle is effectively identical to before
    // (process dies on swipe-away → device with it).
    val device = remember { context.shockDevice() }
    val batteryHistory = remember { BatteryHistory(context) }
    val snackbarHostState = remember { SnackbarHostState() }

    // Apply persisted debug-logging preference at start.
    remember {
        uk.hairyfred.libreshock.ble.DebugLog.enabled = prefs.getBoolean("debug_logging", false)
        Unit
    }

    suspend fun refreshAlarms() {
        if (device.connectionState.value !is ConnectionState.Connected) {
            alarms = null; nextAlarmLabel = null; return
        }
        // listAlarms returns null when the read fails — in that case keep
        // whatever cache we had rather than wiping the UI to "no alarms".
        alarmLoadsInFlight++
        val fresh = try {
            device.listAlarms()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            alarmLoadsInFlight--
        }
        alarmsLoadFailed = fresh == null
        if (fresh != null) {
            alarms = fresh
            nextAlarmLabel = nextEnabledAlarm(fresh)?.let { (_, fireAt) -> formatNextAlarm(fireAt) }
        }
        val mac = device.connectedAddress ?: return
        val backup = alarmBackup.load(mac)
        if (fresh != null) {
            stuckPromptShown = false
            when {
                backup == null -> alarmBackup.save(mac, fresh)  // first read of this watch
                // Same list, but one-shots the watch switched off after they
                // rang: keep the backup in step, so a later Restore / Re-send
                // doesn't switch them back on.
                uk.hairyfred.libreshock.ble.alarmListsMatch(backup, fresh) &&
                    !uk.hairyfred.libreshock.ble.buildAlarmPacket(backup)
                        .contentEquals(uk.hairyfred.libreshock.ble.buildAlarmPacket(fresh)) ->
                    alarmBackup.save(mac, fresh)
                !uk.hairyfred.libreshock.ble.alarmListsMatch(backup, fresh) &&
                    changePromptHandledFor?.let {
                        uk.hairyfred.libreshock.ble.alarmListsMatch(it, fresh)
                    } != true -> alarmsChangedPrompt = backup to fresh
            }
        } else if (backup != null && !stuckPromptShown &&
            device.connectionState.value is ConnectionState.Connected
        ) {
            // Connected but no reply after retries: most likely an
            // interrupted save. One complete save un-sticks the watch.
            stuckPromptShown = true
            watchStuckPrompt = backup
        }
    }

    val rootScope = rememberCoroutineScope()

    // Re-send [list] to the watch (restore / un-stick), then re-read.
    fun restoreAlarms(list: List<AlarmConfig>) {
        rootScope.launch {
            alarms = list  // optimistic
            val ok = try { device.setAlarms(list) } catch (_: Exception) { false }
            snackbarHostState.showSnackbar(
                if (ok) "Restored ${list.size} alarm" + (if (list.size == 1) "" else "s")
                else "Couldn't write the alarms to the watch",
            )
            refreshAlarms()
        }
    }

    // Keep the main-screen stats current:
    // - every time the app comes back to the foreground, and every time the
    //   user returns to the main screen from a menu, battery + alarm list
    //   are re-read from the watch
    // - while the app stays open, the battery is re-read every
    //   [statsRefreshSec] seconds (the watch rarely sends battery
    //   notifications on its own). The alarm list isn't polled: a read ties
    //   up BLE for ~2 s and would delay instant actions like Zap
    // - the "Next alarm" label is recomputed from the cached list every
    //   minute so "Today" / "Tomorrow" roll over without a BLE read.
    // Everything pauses in the background to save watch battery.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    var lastStatsRefreshMs by remember { mutableStateOf(0L) }

    // Full refresh (battery + alarms). Skipped if one just ran, e.g. the
    // on-connect read, so opening the app doesn't read the watch twice.
    suspend fun refreshStats() {
        if (device.connectionState.value !is ConnectionState.Connected) return
        if (System.currentTimeMillis() - lastStatsRefreshMs < 3_000L) return
        lastStatsRefreshMs = System.currentTimeMillis()
        try { device.readBattery() } catch (_: Exception) {}
        refreshAlarms()
    }

    LaunchedEffect(device) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            refreshStats()  // app reopened
            while (true) {
                alarms?.let { list ->
                    nextAlarmLabel = nextEnabledAlarm(list)?.let { (_, at) -> formatNextAlarm(at) }
                }
                delay(60_000)
            }
        }
    }
    LaunchedEffect(device, statsRefreshSec) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                delay(statsRefreshSec * 1_000L)
                if (device.connectionState.value is ConnectionState.Connected) {
                    try { device.readBattery() } catch (_: Exception) {}
                }
            }
        }
    }
    // Back on the main screen from a menu → refresh.
    var previousScreen by remember { mutableStateOf(screen) }
    LaunchedEffect(screen) {
        if (screen == "main" && previousScreen != "main") refreshStats()
        previousScreen = screen
    }

    // Listen for alarm-fire / stop / snooze notifications from the watch.
    // ALARM_FIRING also posts a system notification with Stop/Snooze actions
    // so the user can act from the shade without opening the app. If the
    // firing alarm has a QR guarantor, we mark the dialog so its Stop button
    // becomes "Scan QR to stop", and the notification points back to the app
    // (since scanning needs the camera) instead of stopping directly.
    var firingRequiresQrScan by remember { mutableStateOf(false) }
    var firingRequiresPuzzle by remember { mutableStateOf(false) }
    var firingSnoozeAllowed by remember { mutableStateOf(true) }
    var confettiParties by remember { mutableStateOf<List<Party>>(emptyList()) }

    fun celebrate(relX: Float = 0.5f, relY: Float = 0.5f) {
        if (!prefs.getBoolean("confetti_enabled", false)) return
        confettiParties = celebrationParties(relX, relY)
        rootScope.launch {
            delay(2000)
            confettiParties = emptyList()
        }
    }
    LaunchedEffect(device) {
        device.alarmEvents.collect { event ->
            when (event.opcode) {
                NotifyOpcode.ALARM_FIRING -> {
                    // alarm_id from the watch is 1-based; the cached list is
                    // zero-indexed in the same order setAlarms() wrote them.
                    val firingAlarm = alarms?.getOrNull(event.alarmId - 1)
                    val g = firingAlarm?.guarantor
                    val qrGuarded = g == uk.hairyfred.libreshock.ble.Guarantor.QR_CODE
                    val puzzleGuarded = g == uk.hairyfred.libreshock.ble.Guarantor.PUZZLE
                    // Default to allowing snooze if we don't know — safer to
                    // surface the option than to hide it incorrectly.
                    val snoozeOk = firingAlarm?.snooze ?: true
                    firingAlarmId = event.alarmId
                    firingRequiresQrScan = qrGuarded
                    firingRequiresPuzzle = puzzleGuarded
                    firingSnoozeAllowed = snoozeOk
                    AlarmNotifier.notifyFiring(
                        context, event.alarmId,
                        requiresQrScan = qrGuarded,
                        requiresPuzzle = puzzleGuarded,
                        snoozeAllowed = snoozeOk,
                    )
                }
                NotifyOpcode.STOP_OK, NotifyOpcode.SNOOZE_OK -> {
                    firingAlarmId = null
                    firingRequiresQrScan = false
                    firingRequiresPuzzle = false
                    firingSnoozeAllowed = true
                    AlarmNotifier.cancel(context)
                    // The watch switches a one-time alarm off once it's been
                    // dealt with; re-read so the list doesn't keep showing it
                    // on (a read while it was ringing still had it armed).
                    // Debounced: the watch can repeat these notifications.
                    postRingRefresh?.cancel()
                    postRingRefresh = rootScope.launch {
                        delay(2_000)
                        refreshAlarms()
                    }
                }
            }
        }
    }

    // Handle Stop / Snooze actions tapped from the system notification.
    DisposableEffect(context, device) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                when (intent.action) {
                    AlarmNotifier.ACTION_STOP -> rootScope.launch {
                        val ok = device.stopAlarm()
                        firingAlarmId = null
                        firingRequiresQrScan = false
                        firingRequiresPuzzle = false
                        AlarmNotifier.cancel(context)
                        if (ok) celebrate(0.5f, 0.5f)
                        snackbarHostState.showSnackbar(
                            if (ok) "Alarm dismissed" else "Failed to stop alarm"
                        )
                    }
                    AlarmNotifier.ACTION_SNOOZE -> rootScope.launch {
                        val ok = device.snoozeAlarm()
                        firingAlarmId = null
                        firingRequiresQrScan = false
                        firingRequiresPuzzle = false
                        AlarmNotifier.cancel(context)
                        snackbarHostState.showSnackbar(
                            if (ok) "Alarm snoozed" else "Failed to snooze alarm"
                        )
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(AlarmNotifier.ACTION_STOP)
            addAction(AlarmNotifier.ACTION_SNOOZE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        onDispose { try { context.unregisterReceiver(receiver) } catch (_: Exception) {} }
    }

    // Battery notifications + on-connect read both feed batteryUpdates;
    // mirror to the top-bar state and append to local history.
    LaunchedEffect(device) {
        device.batteryUpdates.collect { pct ->
            batteryPercent = pct
            batteryHistory.append(pct)
        }
    }

    val btAdapter = remember {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    }
    val enableBtLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { /* outcome surfaced via BT state broadcast */ }

    // Tracks the currently-displayed "Bluetooth is off" snackbar so we can
    // dismiss it the moment BT comes back on.
    var btOffSnackbarJob by remember { mutableStateOf<Job?>(null) }

    suspend fun tryReconnect(reason: String): Boolean {
        val lastMac = prefs.getString("last_mac", null) ?: return false
        if (prefs.getBoolean("user_disconnected", false)) return false
        if (device.connectionState.value is ConnectionState.Connected) return true
        val lastName = prefs.getString("last_name", null) ?: "device"
        // Give the BLE stack a moment to settle after a state change.
        delay(800)
        val ok = try { device.connectByAddress(lastMac) } catch (_: Exception) { false }
        uk.hairyfred.libreshock.ble.EventLog.log("Reconnect ($reason): ${if (ok) "ok" else "failed"}")
        snackbarHostState.showSnackbar(
            if (ok) "Reconnected to $lastName" else "Could not reconnect — tap Scan",
            duration = SnackbarDuration.Short,
        )
        if (ok) try { device.readBattery() } catch (_: Exception) {}
        return ok
    }

    // The BroadcastReceiver is the single source of truth for BT-state messages.
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                when (state) {
                    BluetoothAdapter.STATE_OFF -> {
                        uk.hairyfred.libreshock.ble.EventLog.log("Phone Bluetooth turned off")
                        btOffSnackbarJob?.cancel()
                        btOffSnackbarJob = rootScope.launch {
                            val result = snackbarHostState.showSnackbar(
                                message = "Bluetooth is off",
                                actionLabel = "Turn on",
                                duration = SnackbarDuration.Indefinite,
                            )
                            if (result == SnackbarResult.ActionPerformed) {
                                enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                            }
                        }
                    }
                    BluetoothAdapter.STATE_ON -> {
                        uk.hairyfred.libreshock.ble.EventLog.log("Phone Bluetooth turned on")
                        btOffSnackbarJob?.cancel()
                        btOffSnackbarJob = null
                        rootScope.launch { tryReconnect("BT enabled") }
                    }
                }
            }
        }
        context.registerReceiver(receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        onDispose { try { context.unregisterReceiver(receiver) } catch (_: Exception) {} }
    }

    // Ask for POST_NOTIFICATIONS once (Android 13+). Soft-requested: declined
    // doesn't break anything except the system-notification side of alarm
    // firing — the in-app dialog still works.
    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* outcome doesn't gate any UI; rely on whatever the user picked */ }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            // Only ask on its own once Bluetooth is sorted; otherwise the
            // Bluetooth request (which includes notifications) asks for it.
            val btGranted = ShockDevice.Permissions.required().all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
            if (!granted && btGranted) notifPermLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        AlarmNotifier.ensureChannel(context)
        // If any background feature was on when the app last ran, restart
        // the foreground service. Android kills services on app reinstall /
        // reboot / process death; the user prefs persist, so without this
        // the toggles would show "on" while nothing was actually running.
        if (uk.hairyfred.libreshock.server.ApiAuth.shouldRunService(prefs) &&
            !uk.hairyfred.libreshock.server.RemoteApiService.running) {
            uk.hairyfred.libreshock.server.RemoteApiService.start(context)
        }
    }

    // On launch, if BT is off, surface the enable-Bluetooth prompt up front.
    LaunchedEffect(Unit) {
        if (btAdapter?.isEnabled == false) {
            btOffSnackbarJob?.cancel()
            btOffSnackbarJob = rootScope.launch {
                val result = snackbarHostState.showSnackbar(
                    message = "Bluetooth is off",
                    actionLabel = "Turn on",
                    duration = SnackbarDuration.Indefinite,
                )
                if (result == SnackbarResult.ActionPerformed) {
                    enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                }
            }
        }
    }

    // First open: ask once whether to check for updates automatically. The
    // answer sets the same pref as the Settings toggle.
    var askUpdateCheck by remember {
        mutableStateOf(uk.hairyfred.libreshock.ui.UpdateChecker.shouldAsk(prefs))
    }
    // Bumped when the user opts in, so the check below runs straight away.
    var updateCheckTrigger by remember { mutableStateOf(0) }
    if (askUpdateCheck) {
        AlertDialog(
            // Tapping outside = "not now": ask again next time.
            onDismissRequest = { askUpdateCheck = false },
            title = { Text("Check for updates?") },
            text = {
                Text(
                    "LibreShock can check GitHub once a day for a new version and " +
                        "tell you when one is out. It only asks GitHub for the latest " +
                        "version number; nothing about you or your watch is sent.\n\n" +
                        "You can change this any time in Settings.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    uk.hairyfred.libreshock.ui.UpdateChecker.recordChoice(prefs, autoCheck = true)
                    askUpdateCheck = false
                    updateCheckTrigger++
                }) { Text("Check automatically") }
            },
            dismissButton = {
                TextButton(onClick = {
                    uk.hairyfred.libreshock.ui.UpdateChecker.recordChoice(prefs, autoCheck = false)
                    askUpdateCheck = false
                }) { Text("No thanks") }
            },
        )
    }

    // Background check for newer GitHub releases. Rate-limited to once per
    // 24h via SharedPreferences, opt-in (first-open question or Settings →
    // "Check for updates automatically"). Tapping the snackbar action opens
    // the releases page.
    LaunchedEffect(updateCheckTrigger) {
        if (uk.hairyfred.libreshock.ui.UpdateChecker.shouldAutoCheck(prefs)) {
            val res = uk.hairyfred.libreshock.ui.UpdateChecker.check(
                currentVersion = uk.hairyfred.libreshock.BuildConfig.VERSION_NAME,
                prefs = prefs,
            )
            if (res is uk.hairyfred.libreshock.ui.UpdateCheckResult.Ok && res.info.isNewer) {
                val result = snackbarHostState.showSnackbar(
                    message = "Update available: ${res.info.latestTag}",
                    actionLabel = "Open",
                    duration = SnackbarDuration.Long,
                )
                if (result == SnackbarResult.ActionPerformed) {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, android.net.Uri.parse(res.info.htmlUrl))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
            }
        }
    }

    // When the watch drops out from under us while BT is on (e.g. out of range
    // or watch reboot), try to reconnect. If BT is off we let the broadcast
    // receiver above handle it once BT comes back.
    LaunchedEffect(device) {
        device.connectionState.collect { state ->
            when (state) {
                ConnectionState.Connected -> {
                    lastStatsRefreshMs = System.currentTimeMillis()
                    refreshAlarms()
                }
                ConnectionState.Lost -> {
                    nextAlarmLabel = null
                    if (btAdapter?.isEnabled == true) {
                        snackbarHostState.showSnackbar(
                            "Lost connection — reconnecting...",
                            duration = SnackbarDuration.Short,
                        )
                        tryReconnect("lost while BT on")
                    }
                    // else: BroadcastReceiver will reconnect when BT returns
                }
                ConnectionState.Disconnected -> {
                    batteryPercent = null
                    nextAlarmLabel = null
                }
                is ConnectionState.Unsupported -> {
                    batteryPercent = null
                    nextAlarmLabel = null
                    // Pavlok-4 / Shock Clock Max (or anything else that
                    // doesn't expose the Pavlok-3 Action Settings service).
                    // Connect succeeded at the BLE layer but nothing else
                    // will work — surface that clearly so the user doesn't
                    // think the app is broken.
                    val model = state.model?.takeIf { it.isNotBlank() }
                        ?: "this device"
                    snackbarHostState.showSnackbar(
                        message = "Connected to $model, but its BLE protocol " +
                            "isn't supported yet (Pavlok 4 / Shock Clock Max " +
                            "uses a different protocol). See the project " +
                            "README for details.",
                        duration = SnackbarDuration.Long,
                    )
                }
                else -> {}
            }
        }
    }

    val title = when (screen) {
        "settings" -> "Settings"
        "alarms" -> "Alarms"
        "alarm_edit" -> if (editingIndex == null) "New alarm" else "Edit alarm"
        "device_info" -> "Device info"
        "battery_usage" -> "Battery usage"
        "hand_raise" -> "Hand raise detection"
        "buttons" -> "Configure device buttons"
        "tns" -> "Timer & Stopwatch"
        "sleep_history" -> "Sleep history"
        "sleep_night" -> "Sleep details"
        "api_settings" -> "Remote API"
        "puzzle_solve" -> "Solve to dismiss"
        else -> "LibreShock"
    }

    // Shared by system back / swipe-back and the top-bar arrow. Leaving the
    // alarm editor with unsaved changes asks first instead of discarding.
    fun navigateBack() {
        if (screen == "alarm_edit" && alarmEditDirty) {
            showDiscardEditDialog = true
            return
        }
        screen = when (screen) {
            "alarm_edit" -> "alarms"
            "sleep_night" -> "sleep_history"
            "api_settings" -> "settings"
            else -> "main"
        }
    }

    // puzzle_solve traps back (user shouldn't be able to escape without
    // solving / snoozing).
    BackHandler(enabled = screen != "main" && screen != "puzzle_solve") { navigateBack() }

    fun timesOf(list: List<AlarmConfig>): String =
        if (list.isEmpty()) "none"
        else list.take(8).joinToString(", ") { "%02d:%02d".format(it.hour, it.minute) } +
            if (list.size > 8) ", …" else ""

    alarmsChangedPrompt?.let { (backup, current) ->
        AlertDialog(
            onDismissRequest = {
                changePromptHandledFor = current
                alarmsChangedPrompt = null
            },
            title = { Text("Alarms changed on the watch") },
            text = {
                Text(
                    "The watch now has ${current.size} alarm" + (if (current.size == 1) "" else "s") +
                        ", but LibreShock last saved ${backup.size}: ${timesOf(backup)}.\n\n" +
                        "Another app (like the vendor app) may have replaced them.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    alarmsChangedPrompt = null
                    restoreAlarms(backup)
                }) { Text("Restore ${backup.size}") }
            },
            dismissButton = {
                TextButton(onClick = {
                    // Accept the watch's list as the new baseline.
                    device.connectedAddress?.let { alarmBackup.save(it, current) }
                    alarmsChangedPrompt = null
                }) { Text("Keep watch's") }
            },
        )
    }

    watchStuckPrompt?.let { backup ->
        AlertDialog(
            onDismissRequest = { watchStuckPrompt = null },
            title = { Text("Watch isn't answering") },
            text = {
                Text(
                    "The watch didn't return its alarm list. This usually means a save " +
                        "was interrupted, and the watch ignores reads until one complete " +
                        "save goes through.\n\nRe-send the ${backup.size} alarm" +
                        (if (backup.size == 1) "" else "s") +
                        " LibreShock last saved (${timesOf(backup)}) to fix it?",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    watchStuckPrompt = null
                    restoreAlarms(backup)
                }) { Text("Re-send") }
            },
            dismissButton = {
                TextButton(onClick = { watchStuckPrompt = null }) { Text("Not now") }
            },
        )
    }

    if (showDiscardEditDialog) {
        AlertDialog(
            onDismissRequest = { showDiscardEditDialog = false },
            title = { Text("Discard changes?") },
            text = { Text("You've changed this alarm but haven't saved it. Unsaved changes will be lost.") },
            confirmButton = {
                TextButton(onClick = {
                    showDiscardEditDialog = false
                    alarmEditDirty = false
                    if (screen == "alarm_edit") screen = "alarms"
                }) { Text("Discard") }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardEditDialog = false }) { Text("Keep editing") }
            },
        )
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    if (screen != "main") {
                        IconButton(onClick = { navigateBack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    }
                },
                actions = {
                    if (screen == "main") {
                        IconButton(onClick = { screen = "settings" }) {
                            Icon(Icons.Filled.Settings, contentDescription = "Settings")
                        }
                    }
                },
            )
        },
    ) { padding ->
        when (screen) {
            "settings" -> SettingsScreen(
                prefs = prefs,
                device = device,
                padding = padding,
                statsRefreshSec = statsRefreshSec,
                onStatsRefreshChange = { seconds ->
                    statsRefreshSec = seconds
                    prefs.edit { putInt(PREF_STATS_REFRESH_SEC, seconds) }
                },
                onConfettiPreview = {
                    confettiParties = celebrationParties(0.5f, 0.5f)
                    rootScope.launch {
                        delay(2000)
                        confettiParties = emptyList()
                    }
                },
                onOpenApiSettings = { screen = "api_settings" },
            )
            "api_settings" -> ApiSettingsScreen(padding = padding)
            "alarms" -> AlarmsScreen(
                alarms = alarms,
                padding = padding,
                sort = alarmSort,
                onSortChange = {
                    alarmSort = it
                    prefs.edit { putString(PREF_ALARM_SORT, it.name) }
                },
                loading = alarmLoadsInFlight > 0,
                loadFailed = alarmsLoadFailed,
                onRefresh = { rootScope.launch { refreshAlarms() } },
                onEdit = { alarm, index ->
                    editingAlarm = alarm
                    editingIndex = index
                    alarmEditDirty = false
                    screen = "alarm_edit"
                },
                onToggleEnabled = { index, newEnabled ->
                    rootScope.launch {
                        val current = alarms?.toMutableList() ?: return@launch
                        if (index !in current.indices) return@launch
                        if (current[index].enabled == newEnabled) return@launch
                        current[index] = current[index].copy(enabled = newEnabled)
                        // Optimistic update so the Switch animates immediately.
                        alarms = current
                        val ok = try { device.setAlarms(current) } catch (_: Exception) { false }
                        if (ok) refreshAlarms() else refreshAlarms()  // re-sync either way
                    }
                },
                onClearAll = {
                    rootScope.launch {
                        // Optimistic local clear so the list empties immediately.
                        alarms = emptyList()
                        nextAlarmLabel = null
                        try { device.setAlarms(emptyList()) } catch (_: Exception) {}
                        refreshAlarms()
                    }
                },
                onValidate = {
                    try { device.validateAlarms() } catch (_: Exception) { null }
                },
                onBulkSetEnabled = { indices, wantOn ->
                    rootScope.launch {
                        val current = alarms?.toMutableList() ?: return@launch
                        // Mutate each selected index in place. The full
                        // list is then written to the watch once — the
                        // protocol replaces the entire alarm table per
                        // write, so bulk = one BLE transaction.
                        var changed = false
                        for (i in indices) {
                            if (i !in current.indices) continue
                            if (current[i].enabled == wantOn) continue
                            current[i] = current[i].copy(enabled = wantOn)
                            changed = true
                        }
                        if (!changed) return@launch
                        alarms = current  // optimistic
                        try { device.setAlarms(current) } catch (_: Exception) {}
                        refreshAlarms()
                    }
                },
                onDuplicateSeries = { index, copies, minutesApart ->
                    rootScope.launch {
                        val current = alarms ?: return@launch
                        val src = current.getOrNull(index) ?: return@launch
                        val series = try {
                            uk.hairyfred.libreshock.ble.duplicateAlarmSeries(src, copies, minutesApart)
                        } catch (_: IllegalArgumentException) { return@launch }
                        // Insert right after the original so the series stays together.
                        val updated = current.take(index + 1) + series + current.drop(index + 1)
                        alarms = updated  // optimistic
                        val ok = try { device.setAlarms(updated) } catch (_: Exception) { false }
                        if (!ok) snackbarHostState.showSnackbar("Couldn't add the copies to the watch")
                        refreshAlarms()
                    }
                },
                onBulkDelete = { indices ->
                    rootScope.launch {
                        val current = alarms ?: return@launch
                        val kept = current.filterIndexed { i, _ -> i !in indices }
                        if (kept.size == current.size) return@launch
                        alarms = kept  // optimistic
                        try { device.setAlarms(kept) } catch (_: Exception) {}
                        refreshAlarms()
                    }
                },
            )
            "alarm_edit" -> AlarmEditScreen(
                device = device,
                initial = editingAlarm,
                index = editingIndex,
                padding = padding,
                onDone = {
                    alarmEditDirty = false
                    screen = "alarms"
                    rootScope.launch { refreshAlarms() }
                },
                onDirtyChange = { alarmEditDirty = it },
            )
            "device_info" -> DeviceInfoScreen(
                device = device,
                deviceName = prefs.getString("last_name", null),
                padding = padding,
            )
            "battery_usage" -> BatteryUsageScreen(device, batteryHistory, padding)
            "hand_raise" -> HandRaiseScreen(
                device = device,
                padding = padding,
                onSaved = { screen = "main" },
            )
            "buttons" -> ButtonsScreen(
                device = device,
                prefs = prefs,
                padding = padding,
            )
            "tns" -> TimerStopwatchScreen(
                device = device,
                padding = padding,
                onSaved = { msg ->
                    screen = "main"
                    rootScope.launch { snackbarHostState.showSnackbar(msg) }
                },
            )
            "sleep_history" -> SleepHistoryScreen(
                device = device,
                padding = padding,
                sleepTrackingEnabled = prefs.getBoolean("sleep_tracking", false),
                onSleepTrackingToggle = { wantOn ->
                    rootScope.launch {
                        val ok = try { device.setSleepTracking(wantOn) } catch (_: Exception) { false }
                        if (ok) prefs.edit { putBoolean("sleep_tracking", wantOn) }
                        snackbarHostState.showSnackbar(
                            if (ok) "Sleep tracking ${if (wantOn) "enabled" else "disabled"}"
                            else "Failed to toggle sleep tracking"
                        )
                    }
                },
                onViewNight = { night, sid, body ->
                    viewingNight = night
                    viewingNightSid = sid
                    viewingNightBody = body
                    screen = "sleep_night"
                },
            )
            "sleep_night" -> viewingNight?.let { n ->
                SleepNightDetailScreen(
                    night = n,
                    sessionId = viewingNightSid,
                    rawBody = viewingNightBody,
                    padding = padding,
                )
            } ?: run { screen = "sleep_history" }
            "puzzle_solve" -> {
                val allowMem = prefs.getBoolean("puzzle_memory_enabled", true)
                val allowEq = prefs.getBoolean("puzzle_equation_enabled", true)
                val keep = prefs.getBoolean("puzzle_keep_on_wrong", false)
                // Both off would break the picker; force-enable both as a fallback.
                val s = if (!allowMem && !allowEq) PuzzleSettings(true, true, keep)
                        else PuzzleSettings(memory = allowMem, equation = allowEq, keepOnWrong = keep)
                AlarmPuzzleScreen(
                    settings = s,
                    alarmId = firingAlarmId ?: 0,
                    padding = padding,
                    onSolved = {
                        rootScope.launch {
                            val ok = device.stopAlarm()
                            firingAlarmId = null
                            firingRequiresPuzzle = false
                            AlarmNotifier.cancel(context)
                            if (ok) celebrate(0.5f, 0.5f)
                            screen = "main"
                            snackbarHostState.showSnackbar(
                                if (ok) "Alarm dismissed" else "Failed to stop alarm"
                            )
                        }
                    },
                    onSnooze = {
                        rootScope.launch {
                            val ok = device.snoozeAlarm()
                            firingAlarmId = null
                            firingRequiresPuzzle = false
                            AlarmNotifier.cancel(context)
                            screen = "main"
                            snackbarHostState.showSnackbar(
                                if (ok) "Alarm snoozed" else "Failed to snooze alarm"
                            )
                        }
                    },
                )
            }
            else -> ConnectionFlow(
                prefs = prefs,
                device = device,
                padding = padding,
                batteryPercent = batteryPercent,
                nextAlarmLabel = nextAlarmLabel,
                onOpenAlarms = { screen = "alarms" },
                onOpenDeviceInfo = { screen = "device_info" },
                onOpenBatteryUsage = { screen = "battery_usage" },
                onOpenHandRaise = { screen = "hand_raise" },
                onOpenButtons = { screen = "buttons" },
                onOpenTns = { screen = "tns" },
                onOpenSleepHistory = { screen = "sleep_history" },
            )
        }
    }

    // Hide the dialog while the puzzle screen is up — the puzzle replaces it.
    if (firingAlarmId != null && screen != "puzzle_solve") {
        val id = firingAlarmId!!
        AlarmFiringDialog(
            alarmId = id,
            requiresQrScan = firingRequiresQrScan,
            requiresPuzzle = firingRequiresPuzzle,
            snoozeAllowed = firingSnoozeAllowed,
            onStop = { origin ->
                rootScope.launch {
                    val ok = device.stopAlarm()
                    firingAlarmId = null
                    firingRequiresQrScan = false
                    firingRequiresPuzzle = false
                    if (ok) {
                        // Stop button sits in the dialog's bottom action row,
                        // roughly centered horizontally and ~2/3 down vertically.
                        // Scan / puzzle paths return to a now-empty screen, so
                        // fire from dead center.
                        when (origin) {
                            StopOrigin.BUTTON -> celebrate(0.5f, 0.66f)
                            StopOrigin.QR_SCAN, StopOrigin.PUZZLE -> celebrate(0.5f, 0.5f)
                        }
                    }
                    snackbarHostState.showSnackbar(
                        if (ok) "Alarm dismissed" else "Failed to stop alarm"
                    )
                }
            },
            onSnooze = {
                rootScope.launch {
                    val ok = device.snoozeAlarm()
                    firingAlarmId = null
                    firingRequiresQrScan = false
                    firingRequiresPuzzle = false
                    snackbarHostState.showSnackbar(
                        if (ok) "Alarm snoozed" else "Failed to snooze alarm"
                    )
                }
            },
            onOpenPuzzle = { screen = "puzzle_solve" },
        )
    }

    ConfettiOverlay(parties = confettiParties)
}

@SuppressLint("MissingPermission")
@Composable
fun ConnectionFlow(
    prefs: SharedPreferences,
    device: ShockDevice,
    padding: PaddingValues,
    batteryPercent: Int?,
    nextAlarmLabel: String?,
    onOpenAlarms: () -> Unit,
    onOpenDeviceInfo: () -> Unit,
    onOpenBatteryUsage: () -> Unit,
    onOpenHandRaise: () -> Unit,
    onOpenButtons: () -> Unit,
    onOpenTns: () -> Unit,
    onOpenSleepHistory: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var permissionsGranted by remember { mutableStateOf(false) }
    var isScanning by remember { mutableStateOf(false) }
    var isConnected by remember { mutableStateOf(false) }
    var connectingName by remember { mutableStateOf<String?>(null) }
    val foundDevices = remember { mutableStateListOf<ScanResult>() }
    var status by remember { mutableStateOf("Starting...") }

    // Keep isConnected in sync with the device's StateFlow (e.g., when auto-reconnect
    // finishes from outside this composable, or the watch drops the connection).
    LaunchedEffect(device) {
        device.connectionState.collect { state ->
            isConnected = state is ConnectionState.Connected
        }
    }

    suspend fun runScan() {
        if (!permissionsGranted) return
        foundDevices.clear()
        isScanning = true
        status = "Scanning for Pavlok devices..."
        try {
            device.scan().takeWhile { isScanning }.collect { result ->
                if (foundDevices.none { it.device.address == result.device.address }) {
                    foundDevices.add(result)
                }
            }
        } catch (e: Exception) {
            status = "Scan error: ${e.message}"
            isScanning = false
        }
    }

    suspend fun runConnect(target: BluetoothDevice, displayName: String) {
        connectingName = target.address
        status = "Connecting to $displayName..."
        val ok = device.connect(target)
        connectingName = null
        if (ok) {
            isConnected = true
            isScanning = false
            status = "Connected to $displayName"
            prefs.edit {
                putString("last_mac", target.address)
                putString("last_name", displayName)
                putBoolean("user_disconnected", false)
            }
            // Read battery once after connecting; subsequent updates arrive via notifications.
            try { device.readBattery() } catch (_: Exception) {}
        } else {
            status = "Failed to connect to $displayName"
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        // Re-check the real state instead of trusting the result map: if the
        // request was cancelled (e.g. another permission dialog was already
        // showing) the map is empty, and "all granted" of an empty map is
        // true, so the app claimed "Permissions granted" with Bluetooth
        // denied and never showed the Bluetooth prompt (Dec 14 2026).
        permissionsGranted = ShockDevice.Permissions.required().all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        status = if (permissionsGranted) "Permissions granted" else "Bluetooth permission needed to find the watch — tap Scan"
    }

    LaunchedEffect(Unit) {
        val required = ShockDevice.Permissions.required()
        permissionsGranted = required.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        if (!permissionsGranted) {
            // One request for everything: Android shows one permission dialog
            // at a time and cancels a second request made meanwhile, which is
            // how the separate notification request used to swallow this one.
            val withNotifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                required + android.Manifest.permission.POST_NOTIFICATIONS else required
            permLauncher.launch(withNotifications)
            return@LaunchedEffect
        }

        // CRUCIAL: this LaunchedEffect re-runs every time we navigate back to the
        // main screen (the composable is destroyed when we leave). If we're
        // already connected, do not call connect() again — that would tear down
        // the live GATT and break ongoing notifications (which is why navigating
        // in/out of Manage alarms was wiping the alarm cache).
        if (device.connectionState.value is ConnectionState.Connected) {
            val name = prefs.getString("last_name", null) ?: "device"
            status = "Connected to $name"
            return@LaunchedEffect
        }

        val autoConnect = prefs.getBoolean("auto_connect", true)
        val autoScan = prefs.getBoolean("auto_scan", true)
        val lastMac = prefs.getString("last_mac", null)
        val lastName = prefs.getString("last_name", null) ?: lastMac.orEmpty()
        val userDisconnected = prefs.getBoolean("user_disconnected", false)

        if (autoConnect && lastMac != null && !userDisconnected) {
            status = "Reconnecting to $lastName..."
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val target = try { bm.adapter?.getRemoteDevice(lastMac) } catch (_: Exception) { null }
            if (target != null) {
                runConnect(target, lastName)
                if (isConnected) return@LaunchedEffect
            }
        }
        if (autoScan) runScan()
        else status = "Tap Scan to find your device"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Low battery (< 10%): only the "Battery X%" part turns a strong red.
        val lowBattery = isConnected && batteryPercent != null && batteryPercent < LOW_BATTERY_PERCENT
        val displayStatus = androidx.compose.ui.text.buildAnnotatedString {
            append(status)
            if (isConnected && batteryPercent != null) {
                append("  •  ")
                if (lowBattery) {
                    pushStyle(androidx.compose.ui.text.SpanStyle(
                        color = LOW_BATTERY_RED,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                    ))
                    append("Battery $batteryPercent%")
                    pop()
                } else {
                    append("Battery $batteryPercent%")
                }
            }
        }
        Text(displayStatus, style = MaterialTheme.typography.bodyMedium)
        if (isConnected && nextAlarmLabel != null) {
            Text(
                "Next alarm: $nextAlarmLabel",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (!isConnected) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        if (!permissionsGranted) {
                            permLauncher.launch(ShockDevice.Permissions.required()); return@Button
                        }
                        // Manual scan clears the user-disconnected flag — they want to reconnect.
                        prefs.edit { putBoolean("user_disconnected", false) }
                        scope.launch { runScan() }
                    },
                    enabled = !isScanning,
                ) { Text(if (isScanning) "Scanning..." else "Scan") }

                if (isScanning) {
                    Button(onClick = { isScanning = false; status = "Scan stopped" }) {
                        Text("Stop")
                    }
                }
            }

            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(foundDevices, key = { it.device.address }) { result ->
                    DeviceCard(
                        name = result.device.name ?: "(unknown)",
                        address = result.device.address,
                        rssi = result.rssi,
                        connecting = connectingName == result.device.address,
                        onClick = {
                            isScanning = false
                            scope.launch { runConnect(result.device, result.device.name ?: result.device.address) }
                        },
                    )
                }
            }
        } else {
            ActionButtons(
                onVibe = { i -> scope.launch {
                    val ok = device.vibrate(intensity = i, count = 3); status = if (ok) "Vibrate sent" else "Vibrate failed"
                } },
                onBeep = { i -> scope.launch {
                    val ok = device.beep(intensity = i, count = 2); status = if (ok) "Beep sent" else "Beep failed"
                } },
                onZap = { i -> scope.launch {
                    val ok = device.zap(intensity = i); status = if (ok) "Zap sent" else "Zap failed"
                } },
                onAlarms = onOpenAlarms,
                onDeviceInfo = onOpenDeviceInfo,
                onBatteryUsage = onOpenBatteryUsage,
                onHandRaise = onOpenHandRaise,
                onButtons = onOpenButtons,
                onTns = onOpenTns,
                onSleepHistory = onOpenSleepHistory,
                onDisconnect = {
                    device.disconnect()
                    isConnected = false
                    // Remember the user manually disconnected so we don't auto-reconnect next launch.
                    prefs.edit { putBoolean("user_disconnected", true) }
                    status = "Disconnected"
                },
            )
        }
    }
}


/** Below this the main-screen battery line turns red. */
private const val LOW_BATTERY_PERCENT = 10
/** Strong red for the low-battery text (brighter than the theme's error colour). */
private val LOW_BATTERY_RED = androidx.compose.ui.graphics.Color(0xFFFF3B30)

/** Alarm list sort order (AlarmSort name). */
private const val PREF_ALARM_SORT = "alarm_sort"

/** While-open battery refresh interval in seconds. */
private const val PREF_STATS_REFRESH_SEC = "stats_refresh_sec"
private const val STATS_REFRESH_DEFAULT_SEC = 30
private val STATS_REFRESH_OPTIONS = listOf(10, 20, 30, 60, 300)

@Composable
private fun SettingsScreen(
    prefs: SharedPreferences,
    device: ShockDevice,
    padding: PaddingValues,
    statsRefreshSec: Int,
    onStatsRefreshChange: (Int) -> Unit,
    onConfettiPreview: () -> Unit,
    onOpenApiSettings: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var autoScan by remember { mutableStateOf(prefs.getBoolean("auto_scan", true)) }
    var autoConnect by remember { mutableStateOf(prefs.getBoolean("auto_connect", true)) }
    var bgAlarmsEnabled by remember {
        mutableStateOf(prefs.getBoolean(
            uk.hairyfred.libreshock.server.ApiAuth.PREF_BG_ALARMS, false))
    }
    var updateCheckEnabled by remember {
        mutableStateOf(prefs.getBoolean(
            uk.hairyfred.libreshock.ui.UpdateChecker.PREF_AUTO_CHECK,
            uk.hairyfred.libreshock.ui.UpdateChecker.AUTO_CHECK_DEFAULT))
    }
    var checkingUpdate by remember { mutableStateOf(false) }
    var updateStatus by remember { mutableStateOf<String?>(null) }
    var updateNeedsAppSettings by remember { mutableStateOf(false) }
    var debugLogging by remember { mutableStateOf(prefs.getBoolean("debug_logging", false)) }
    var bothButtonActions by remember { mutableStateOf(prefs.getBoolean(PREF_BUTTON_BOTH_ACTIONS, false)) }
    var confetti by remember { mutableStateOf(prefs.getBoolean("confetti_enabled", false)) }
    var puzzleMemory by remember { mutableStateOf(prefs.getBoolean("puzzle_memory_enabled", true)) }
    var puzzleEquation by remember { mutableStateOf(prefs.getBoolean("puzzle_equation_enabled", true)) }
    var puzzleKeepOnWrong by remember { mutableStateOf(prefs.getBoolean("puzzle_keep_on_wrong", false)) }
    var showExportDialog by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    val lastName = prefs.getString("last_name", null)
    val lastMac = prefs.getString("last_mac", null)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SettingRow(
            label = "Auto-scan on launch",
            description = "Start scanning automatically when the app opens",
            checked = autoScan,
            onCheckedChange = {
                autoScan = it
                prefs.edit { putBoolean("auto_scan", it) }
            },
        )
        SettingRow(
            label = "Auto-reconnect to last device",
            description = "Reconnect to the most recently used device on launch (unless you tapped Disconnect)",
            checked = autoConnect,
            onCheckedChange = {
                autoConnect = it
                prefs.edit { putBoolean("auto_connect", it) }
            },
        )
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                Text("Refresh battery", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Battery and alarms always refresh when you reopen the " +
                        "app or go back to the main screen. While the app " +
                        "stays open, re-read the battery every:",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (seconds in STATS_REFRESH_OPTIONS) {
                        androidx.compose.material3.FilterChip(
                            selected = statsRefreshSec == seconds,
                            onClick = { onStatsRefreshChange(seconds) },
                            label = { Text(if (seconds < 60) "${seconds}s" else "${seconds / 60}m") },
                        )
                    }
                }
            }
        }
        // Background alarm notifications — keeps the BLE alarm-fire
        // listener alive via the foreground service so notifications work
        // when the app is swiped away. Shares the service with Remote API.
        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Run in the background",
                        style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Keep the watch connected while the app is closed, so " +
                            "alarm notifications and button phone actions " +
                            "(play/pause etc.) keep working, and reconnect if " +
                            "the watch drops. Adds a silent notification. Off " +
                            "by default.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(checked = bgAlarmsEnabled, onCheckedChange = { wantOn ->
                    bgAlarmsEnabled = wantOn
                    prefs.edit { putBoolean(
                        uk.hairyfred.libreshock.server.ApiAuth.PREF_BG_ALARMS, wantOn) }
                    if (uk.hairyfred.libreshock.server.ApiAuth.shouldRunService(prefs)) {
                        // Either restart so the service re-reads prefs and
                        // wires up the alarm listener if newly enabled.
                        uk.hairyfred.libreshock.server.RemoteApiService.stop(context)
                        uk.hairyfred.libreshock.server.RemoteApiService.start(context)
                    } else {
                        uk.hairyfred.libreshock.server.RemoteApiService.stop(context)
                    }
                })
            }
        }
        // Remote API entry point — opens a dedicated sub-screen with toggle,
        // port, token, etc. Kept here so the user can find it from main
        // Settings; the actual server controls live in [ApiSettingsScreen].
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpenApiSettings),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Remote API", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "HTTP server for triggering actions from other devices. " +
                            "Off by default; needs a persistent notification while on.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = "Open",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Check for updates automatically",
                            style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Once per day on launch, ping GitHub for a newer " +
                                "LibreShock release. If found, a snackbar appears " +
                                "with a link to the Releases page. Off by default — " +
                                "turning it on opens system app info so you can " +
                                "confirm LibreShock is allowed to use the network.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(checked = updateCheckEnabled, onCheckedChange = { wantOn ->
                        updateCheckEnabled = wantOn
                        // Counts as answering the first-open question too.
                        uk.hairyfred.libreshock.ui.UpdateChecker.recordChoice(prefs, wantOn)
                        // When the user opts in, deep-link to the app's
                        // system Settings page so they can confirm network
                        // access is allowed — the most common reason an
                        // update check silently fails.
                        if (wantOn) {
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        android.net.Uri.fromParts("package", context.packageName, null),
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                    })
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "Current version: ${uk.hairyfred.libreshock.BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (updateStatus != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(updateStatus!!, style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = !checkingUpdate,
                        onClick = {
                            scope.launch {
                                checkingUpdate = true
                                updateStatus = "Checking GitHub…"
                                uk.hairyfred.libreshock.ui.UpdateChecker.resetLastCheck(prefs)
                                val res = uk.hairyfred.libreshock.ui.UpdateChecker.check(
                                    currentVersion = uk.hairyfred.libreshock.BuildConfig.VERSION_NAME,
                                    prefs = prefs,
                                )
                                updateStatus = when (res) {
                                    is uk.hairyfred.libreshock.ui.UpdateCheckResult.Ok -> {
                                        updateNeedsAppSettings = false
                                        if (res.info.isNewer)
                                            "Update available: ${res.info.latestTag}"
                                        else "You're on the latest release (${res.info.latestTag})."
                                    }
                                    is uk.hairyfred.libreshock.ui.UpdateCheckResult.Failed ->
                                        when (res.error) {
                                            uk.hairyfred.libreshock.ui.UpdateCheckError.NoNetwork -> {
                                                updateNeedsAppSettings = true
                                                "Couldn't reach GitHub. If you have a connection, " +
                                                    "LibreShock may be blocked from using mobile " +
                                                    "data or Wi-Fi — open app info to re-enable."
                                            }
                                            uk.hairyfred.libreshock.ui.UpdateCheckError.Other -> {
                                                updateNeedsAppSettings = false
                                                "GitHub didn't respond as expected. Try again later."
                                            }
                                        }
                                }
                                checkingUpdate = false
                            }
                        },
                    ) {
                        if (checkingUpdate) {
                            CircularProgressIndicator(
                                modifier = Modifier.height(16.dp).width(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        Text("Check now")
                    }
                    OutlinedButton(onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW,
                                    android.net.Uri.parse(
                                        uk.hairyfred.libreshock.ui.UpdateChecker.RELEASES_PAGE_URL))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }) { Text("Open Releases") }
                }
                if (updateNeedsAppSettings) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    android.net.Uri.fromParts("package", context.packageName, null),
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }) { Text("Open app info") }
                }
            }
        }
        SettingRow(
            label = "Confetti on alarm dismiss",
            description = "Tiny celebration when an alarm is stopped (not snoozed). Off by default.",
            checked = confetti,
            onCheckedChange = {
                confetti = it
                prefs.edit { putBoolean("confetti_enabled", it) }
                // Preview the effect when the user turns it on.
                if (it) onConfettiPreview()
            },
        )
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text("Alarm puzzle types", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Which puzzles can a Puzzle-guarded alarm pick from. At least one " +
                        "must stay on — disabling both falls back to both enabled.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Memory puzzle", modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyLarge)
                    Switch(checked = puzzleMemory, onCheckedChange = {
                        // Refuse to disable if it's the last one on.
                        if (!it && !puzzleEquation) return@Switch
                        puzzleMemory = it
                        prefs.edit { putBoolean("puzzle_memory_enabled", it) }
                    })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Equation puzzle", modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyLarge)
                    Switch(checked = puzzleEquation, onCheckedChange = {
                        if (!it && !puzzleMemory) return@Switch
                        puzzleEquation = it
                        prefs.edit { putBoolean("puzzle_equation_enabled", it) }
                    })
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Keep same puzzle on wrong answer",
                            style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "By default a wrong answer rolls a fresh puzzle. Turn this on " +
                                "to keep retrying the same one.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(checked = puzzleKeepOnWrong, onCheckedChange = {
                        puzzleKeepOnWrong = it
                        prefs.edit { putBoolean("puzzle_keep_on_wrong", it) }
                    })
                }
            }
        }

        if (lastName != null) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text("Last connected device", style = MaterialTheme.typography.titleSmall)
                    Text(lastName, style = MaterialTheme.typography.bodyMedium)
                    Text(lastMac ?: "", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = {
                        prefs.edit {
                            remove("last_mac"); remove("last_name"); remove("user_disconnected")
                        }
                    }) { Text("Forget device") }
                }
            }
        }

        SettingRow(
            label = "Watch and phone actions on one button",
            description = "Advanced. Lets one button press do something on the watch " +
                "and on your phone at once (e.g. vibrate and pause music). Off: each " +
                "button does one or the other.",
            checked = bothButtonActions,
            onCheckedChange = {
                bothButtonActions = it
                prefs.edit { putBoolean(PREF_BUTTON_BOTH_ACTIONS, it) }
            },
        )

        SettingRow(
            label = "Enable debug logging",
            description = "Keep a 14-day log of connects, alarm saves and reads, alarms going off and button presses, included in Export debug log. Also writes verbose BLE traces to logcat (`adb logcat -s ShockDevice`). Off by default.",
            checked = debugLogging,
            onCheckedChange = {
                debugLogging = it
                prefs.edit { putBoolean("debug_logging", it) }
                uk.hairyfred.libreshock.ble.DebugLog.enabled = it
            },
        )
        if (debugLogging) {
            var keepHours by remember { mutableStateOf(uk.hairyfred.libreshock.ble.EventLog.keepHours) }
            var keepMenu by remember { mutableStateOf(false) }
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("Keep event log for", style = MaterialTheme.typography.titleMedium)
                        Text("Older events are deleted. Unlimited never deletes.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Box {
                        OutlinedButton(onClick = { keepMenu = true }) {
                            Text((uk.hairyfred.libreshock.ble.EventLog.KEEP_OPTIONS
                                .firstOrNull { it.first == keepHours }?.second ?: "14 days") + "  ▾")
                        }
                        DropdownMenu(expanded = keepMenu, onDismissRequest = { keepMenu = false }) {
                            uk.hairyfred.libreshock.ble.EventLog.KEEP_OPTIONS.forEach { (hours, label) ->
                                DropdownMenuItem(text = { Text(label) }, onClick = {
                                    keepHours = hours
                                    keepMenu = false
                                    uk.hairyfred.libreshock.ble.EventLog.keepHours = hours
                                    prefs.edit { putInt(uk.hairyfred.libreshock.ble.EventLog.PREF_KEEP_HOURS, hours) }
                                })
                            }
                        }
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text("Export debug log", style = MaterialTheme.typography.titleSmall)
                Text(
                    "If your watch is a Pavlok model we don't support yet, export a debug log " +
                        "and attach it to a GitHub issue so we can extend the protocol.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    enabled = !exporting,
                    onClick = { showExportDialog = true },
                ) {
                    if (exporting) {
                        CircularProgressIndicator(
                            modifier = Modifier.height(16.dp).width(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Generating...")
                    } else {
                        Text("Export debug log")
                    }
                }
            }
        }
    }

    if (showExportDialog) {
        var censor by remember { mutableStateOf(true) }
        AlertDialog(
            onDismissRequest = { showExportDialog = false },
            title = { Text("Export debug log") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Generates a text file with GATT services, characteristic values, " +
                            "battery level, and device info. Watch must be connected.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = censor, onCheckedChange = { censor = it })
                        Spacer(Modifier.width(4.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Censor sensitive info", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Redacts BLE name suffix, MAC address, and serial number.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showExportDialog = false
                    exporting = true
                    scope.launch {
                        val result = exportDebugReport(
                            context = context,
                            device = device,
                            deviceName = prefs.getString("last_name", null),
                            censor = censor,
                        )
                        exporting = false
                        if (result == null) {
                            // Toast-style feedback via system; SnackbarHost belongs to AppRoot
                            android.widget.Toast.makeText(
                                context,
                                "Export failed — is the watch connected?",
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                }) { Text("Generate") }
            },
            dismissButton = {
                TextButton(onClick = { showExportDialog = false }) { Text("Cancel") }
            },
        )
    }
}

/** Generate the debug report, write to cache, fire share intent. Returns the
 *  shared URI on success or null on failure. */
private suspend fun exportDebugReport(
    context: Context,
    device: ShockDevice,
    deviceName: String?,
    censor: Boolean,
): android.net.Uri? {
    return try {
        val pkg = context.packageName
        val appVersion = try {
            context.packageManager.getPackageInfo(pkg, 0).versionName ?: "unknown"
        } catch (_: Exception) { "unknown" }
        val report = device.generateDebugReport(deviceName, appVersion, censor)
        val dir = java.io.File(context.cacheDir, "debug").apply { mkdirs() }
        val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val file = java.io.File(dir, "libreshock-debug-$ts.txt")
        file.writeText(report)
        val uri = FileProvider.getUriForFile(context, "$pkg.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "LibreShock debug log")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "Share debug log")
            .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        context.startActivity(chooser)
        uri
    } catch (_: Exception) {
        null
    }
}

@Composable
private fun SettingRow(
    label: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleMedium)
                Text(description, style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = checked, onCheckedChange = onCheckedChange)
        }
    }
}

@Composable
private fun DeviceCard(
    name: String,
    address: String,
    rssi: Int,
    connecting: Boolean,
    onClick: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            Text("$address  •  RSSI $rssi dBm", style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(4.dp))
            Button(onClick = onClick, enabled = !connecting) {
                Text(if (connecting) "Connecting..." else "Connect")
            }
        }
    }
}

@Composable
private fun ActionButtons(
    onVibe: (Int) -> Unit,
    onBeep: (Int) -> Unit,
    onZap: (Int) -> Unit,
    onAlarms: () -> Unit,
    onDeviceInfo: () -> Unit,
    onBatteryUsage: () -> Unit,
    onHandRaise: () -> Unit,
    onButtons: () -> Unit,
    onTns: () -> Unit,
    onSleepHistory: () -> Unit,
    onDisconnect: () -> Unit,
) {
    var vibeIntensity by remember { mutableStateOf(50f) }
    var beepIntensity by remember { mutableStateOf(50f) }
    var zapIntensity by remember { mutableStateOf(30f) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(onClick = onAlarms, modifier = Modifier.fillMaxWidth()) { Text("Manage alarms") }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            FilledTonalButton(onClick = onDeviceInfo, modifier = Modifier.weight(1f)) { Text("Device info") }
            FilledTonalButton(onClick = onBatteryUsage, modifier = Modifier.weight(1f)) { Text("Battery usage") }
        }
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StimRow(
                    label = "Vibrate",
                    icon = Icons.Filled.Vibration,
                    value = vibeIntensity,
                    onValueChange = { vibeIntensity = it },
                    onTrigger = { onVibe(vibeIntensity.toInt()) },
                )
                StimRow(
                    label = "Beep",
                    icon = Icons.AutoMirrored.Filled.VolumeUp,
                    value = beepIntensity,
                    onValueChange = { beepIntensity = it },
                    onTrigger = { onBeep(beepIntensity.toInt()) },
                )
                StimRow(
                    label = "Zap",
                    icon = Icons.Filled.Bolt,
                    value = zapIntensity,
                    onValueChange = { zapIntensity = it },
                    onTrigger = { onZap(zapIntensity.toInt()) },
                )
            }
        }
        FilledTonalButton(onClick = onTns, modifier = Modifier.fillMaxWidth()) {
            Text("Timer & Stopwatch")
        }
        FilledTonalButton(onClick = onSleepHistory, modifier = Modifier.fillMaxWidth()) {
            Text("Sleep history")
        }
        FilledTonalButton(onClick = onButtons, modifier = Modifier.fillMaxWidth()) {
            Text("Configure device buttons")
        }
        FilledTonalButton(onClick = onHandRaise, modifier = Modifier.fillMaxWidth()) {
            Text("Hand raise detection")
        }
        TextButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) {
            Text("Disconnect")
        }
    }
}

/** One row per stim: label · slider · % · icon trigger button. */
@Composable
private fun StimRow(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    value: Float,
    onValueChange: (Float) -> Unit,
    onTrigger: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            modifier = Modifier.width(56.dp),
            style = MaterialTheme.typography.titleSmall,
        )
        uk.hairyfred.libreshock.ui.IntensitySlider(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.weight(1f),
        )
        Text(
            "${value.toInt()}%",
            modifier = Modifier.width(40.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.width(8.dp))
        FilledIconButton(onClick = onTrigger) {
            Icon(icon, contentDescription = "Trigger $label")
        }
    }
}
