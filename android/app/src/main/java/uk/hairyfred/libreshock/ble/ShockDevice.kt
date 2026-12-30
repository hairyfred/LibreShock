@file:Suppress("DEPRECATION")

package uk.hairyfred.libreshock.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * BLE wrapper around the shock device. Mirrors libreshock.py's ShockDevice.
 *
 * GATT operations are serialized with a mutex because Android only allows one
 * outstanding GATT op at a time per connection. Notifications are surfaced via
 * channels (for one-shot request/response flows like setAlarms) and via a
 * SharedFlow (for the persistent alarm-fire/stop/snooze stream).
 */
class ShockDevice(private val context: Context) {

    companion object {
        private const val TAG = "ShockDevice"

        // Vendor BLE advertisement names seen in the wild:
        //   "Pavlok-3-XXXX"  — Pavlok 3 (Device Info model reads "Pavlok-S")
        //   "Pav4-8cbf"      — Pavlok 4 (shorter "Pav<model>-<id>" scheme)
        // Both start with "Pav" followed by either "lok" or the model digit.
        // [isDeviceName] matches that shape so new models pick up
        // automatically without matching unrelated devices that merely
        // contain "Pav". Protocol verified on Pavlok-3 only.
        fun isDeviceName(name: String?): Boolean {
            if (name == null) return false
            val low = name.lowercase()
            if (!low.startsWith("pav")) return false
            val rest = low.substring(3)
            return rest.startsWith("lok") || (rest.isNotEmpty() && rest[0].isDigit())
        }

        // The Pavlok-3 "Action Settings" service. Documented here for
        // reference; we previously used "this is absent" to detect a
        // Pavlok-4 but Android service discovery is flaky enough on first
        // connect (returns an incomplete service list sometimes) that the
        // absence check caused false positives. We now check for the
        // Pavlok-4 service affirmatively instead — see [SERVICE_PAVLOK4].
        val SERVICE_ACTIONS: UUID = UUID.fromString("156e1000-a300-4fea-897b-86f698d74461")

        // Pavlok-4 / Shock Clock Max command service. Confirmed present
        // on a user-supplied debug scan (May 2026). If we see THIS UUID
        // we know we're talking to a Pavlok 4 (or a future model sharing
        // the same scheme) — none of LibreShock's writes will work, so we
        // surface a clear "unsupported" state instead of silently failing.
        val SERVICE_PAVLOK4: UUID = UUID.fromString("66651000-39f4-11ed-92bd-832abac11ab4")

        // Action characteristics (service 156e1000)
        val CHAR_VIBE: UUID = UUID.fromString("00001001-0000-1000-8000-00805f9b34fb")
        val CHAR_BEEP: UUID = UUID.fromString("00001002-0000-1000-8000-00805f9b34fb")
        val CHAR_ZAP: UUID = UUID.fromString("00001003-0000-1000-8000-00805f9b34fb")
        val CHAR_LED: UUID = UUID.fromString("00001004-0000-1000-8000-00805f9b34fb")

        // Alarm control (service 156e5000)
        val CHAR_CTRL: UUID = UUID.fromString("00005001-0000-1000-8000-00805f9b34fb")
        val CHAR_DATA: UUID = UUID.fromString("00005002-0000-1000-8000-00805f9b34fb")
        val CHAR_NOTIFY: UUID = UUID.fromString("00005003-0000-1000-8000-00805f9b34fb")

        // Standard battery service
        val CHAR_BATTERY: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")

        // Sleep tracking control (service 156e0000, char 0008). The vendor app
        // writes [0x02, 0x01/0x00] to a vendor descriptor at handle+1, but Pavlok
        // firmware also accepts the same payload at the characteristic value.
        val CHAR_SLEEP_TRACKING: UUID = UUID.fromString("00000008-0000-1000-8000-00805f9b34fb")

        // Hand-raise detection (service 156e1000, char 1006, user-desc "HD").
        // 4-byte payload: [flags, 0x70, stim_type, intensity]
        // flags: bit0=enabled, bits1+2 always set, bit3=inside-wrist, bit4=left-hand
        // stim_type: 0=vibrate, 1=beep, 2=zap, 3=countdown
        val CHAR_HAND_RAISE: UUID = UUID.fromString("00001006-0000-1000-8000-00805f9b34fb")

        // Hardware button rebinding (service 156e7000, char 7001).
        // Payload: [0x02, slot, action_class, ...params]
        val CHAR_BUTTON_CONFIG: UUID = UUID.fromString("00007001-0000-1000-8000-00805f9b34fb")

        // Sleep-history request/response endpoint (service 156e2000, char 2009).
        // Confirmed via handle 0x004A in the watch's GATT tree — char 2002 at
        // handle 0x002E is a *different* events characteristic. See
        // SleepHistory.kt for the request/response protocol.
        val CHAR_EVENTS: UUID = UUID.fromString("00002009-0000-1000-8000-00805f9b34fb")

        // Live events (char 2002): every button press arrives as `05 xx`
        // (see parseButtonPress). While subscribed the watch also sends a
        // small status record every ~3 s, so we only subscribe while a
        // button has a phone action (buttonEventsWanted).
        val CHAR_LIVE_EVENTS: UUID = UUID.fromString("00002002-0000-1000-8000-00805f9b34fb")

        // Standard Device Information Service (0x180A)
        val CHAR_MANUFACTURER: UUID = UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb")
        val CHAR_MODEL: UUID = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")
        val CHAR_SERIAL: UUID = UUID.fromString("00002a25-0000-1000-8000-00805f9b34fb")
        val CHAR_HARDWARE_REV: UUID = UUID.fromString("00002a27-0000-1000-8000-00805f9b34fb")
        val CHAR_FIRMWARE_REV: UUID = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb")
        val CHAR_SOFTWARE_REV: UUID = UUID.fromString("00002a28-0000-1000-8000-00805f9b34fb")  // timezone

        // Device clock: 8-byte BCD timestamp in the action-settings service (char 1005).
        val CHAR_TIME: UUID = UUID.fromString("00001005-0000-1000-8000-00805f9b34fb")

        // Client Characteristic Configuration Descriptor — same for all chars
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val TRIGGER_ENABLED: Byte = 0x81.toByte()
        private const val MTU_PAYLOAD = 20  // bytes per write chunk

        // Upper bound on a single GATT read/write/descriptor op. If the stack
        // drops a callback, we must not wait forever: the op runs under
        // gattMutex, so one lost callback would freeze every later BLE call
        // (alarm list included) until the app was killed.
        private const val GATT_OP_TIMEOUT_MS = 5_000L

        // Alarm query retry tuning (mirrors libreshock.py). The watch
        // sometimes ignores a 0x06 query (seen in vendor-app captures too),
        // so we re-send it rather than give up on the first silence.
        private const val ALARM_QUERY_ATTEMPTS = 3
        private const val ALARM_SAVE_ATTEMPTS = 3
        private const val ALARM_QUERY_FIRST_CHUNK_MS = 3_000L
        private const val ALARM_QUERY_CHUNK_GAP_MS = 1_000L
    }

    private val bluetoothManager: BluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

    private var gatt: BluetoothGatt? = null
    private val gattMutex = Mutex()

    // Continuations for awaiting GATT callback completions
    private var connectCont: Continuation<Boolean>? = null
    private var writeCont: CancellableContinuation<Boolean>? = null
    private var descCont: CancellableContinuation<Boolean>? = null
    private var readCont: CancellableContinuation<ByteArray?>? = null

    /** Set to true before .disconnect() so the resulting STATE_DISCONNECTED is reported as intentional. */
    private var intentionalDisconnect = false

    // Channels for receiving notifications from specific characteristics
    private val dataNotifs = Channel<ByteArray>(Channel.UNLIMITED)
    private val ctrlNotifs = Channel<ByteArray>(Channel.UNLIMITED)
    private val eventsNotifs = Channel<ByteArray>(Channel.UNLIMITED)
    private val buttonNotifs = Channel<ByteArray>(Channel.UNLIMITED)

    private val _alarmEvents = MutableSharedFlow<NotifyEvent>(extraBufferCapacity = 16)
    /** Persistent stream of alarm-fire / stop / snooze events from the watch. */
    val alarmEvents: SharedFlow<NotifyEvent> = _alarmEvents.asSharedFlow()

    private val _batteryUpdates = MutableSharedFlow<Int>(replay = 1, extraBufferCapacity = 8)
    /** Battery percentage emitted whenever the watch sends a battery notification
     *  or [readBattery] succeeds. Replays the most recent value to new subscribers. */
    val batteryUpdates: SharedFlow<Int> = _batteryUpdates.asSharedFlow()

    private val _buttonPresses = MutableSharedFlow<ButtonSlot>(extraBufferCapacity = 8)
    /** Physical button presses on the watch, while [setButtonEventsWanted] is on. */
    val buttonPresses: SharedFlow<ButtonSlot> = _buttonPresses.asSharedFlow()

    /** Whether to listen for button presses; re-applied on every connect. */
    @Volatile private var buttonEventsWanted = false

    /** Turn button-press listening on/off now and for future connects. */
    suspend fun setButtonEventsWanted(wanted: Boolean) {
        if (buttonEventsWanted == wanted) return
        buttonEventsWanted = wanted
        if (_connectionState.value is ConnectionState.Connected) {
            val ok = gattMutex.withLock { setNotify(CHAR_LIVE_EVENTS, wanted) }
            EventLog.log("Button presses: listening=$wanted (subscribe ok=$ok)")
        } else {
            Log.i(TAG, "Button presses: listening=$wanted from next connect")
        }
    }

    /** Called with (watch MAC, alarms) after every successful [setAlarms],
     *  whichever screen or service saved them. The app uses it to keep its
     *  local [AlarmBackup] current. */
    var onAlarmsSaved: ((String, List<AlarmConfig>) -> Unit)? = null

    /** Called when a save started writing to the watch but never completed,
     *  which leaves the watch with a half-written table that doesn't ring. */
    var onAlarmSaveFailed: (() -> Unit)? = null

    /** true when an alarm save starts, false when it ends (either way). The
     *  app keeps itself alive with a short foreground service in between, so
     *  swiping it away can't cut the save off (AlarmSaveService). */
    var onSaveActive: ((Boolean) -> Unit)? = null

    /** MAC of the connected watch, or null. */
    val connectedAddress: String? get() = gatt?.device?.address

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    @SuppressLint("MissingPermission")
    fun scan(): Flow<ScanResult> = callbackFlow {
        val scanner = bluetoothManager.adapter?.bluetoothLeScanner
            ?: throw IllegalStateException("Bluetooth not enabled or LE scanner unavailable")
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (isDeviceName(result.device.name)) trySend(result)
            }
            override fun onScanFailed(errorCode: Int) {
                Log.e(TAG, "Scan failed: $errorCode")
                close(IllegalStateException("BLE scan failed: $errorCode"))
            }
        }
        // A watch already connected to this phone (e.g. the vendor app is
        // holding it in the background) stops advertising, so a scan can't
        // see it. Android lets apps share that link, so list those too.
        @Suppress("DEPRECATION")
        bluetoothManager.getConnectedDevices(BluetoothProfile.GATT)
            .filter { isDeviceName(it.name) }
            .forEach { trySend(ScanResult(it, null, 0, android.os.SystemClock.elapsedRealtimeNanos())) }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, cb)
        awaitClose { scanner.stopScan(cb) }
    }

    @SuppressLint("MissingPermission")
    suspend fun connect(device: BluetoothDevice): Boolean {
        intentionalDisconnect = false
        _connectionState.value = ConnectionState.Connecting
        val ok = suspendCoroutine<Boolean> { cont ->
            connectCont = cont
            gatt = device.connectGatt(context, false, gattCallback)
        }
        if (!ok) {
            EventLog.log("Connect failed")
            _connectionState.value = ConnectionState.Disconnected
            return false
        }
        // Affirmative Pavlok-4 detection: if the watch exposes the
        // 66651000-... command service, we know it speaks the Pavlok-4
        // protocol which LibreShock doesn't support, and we surface an
        // Unsupported state instead of failing on the first read. We
        // check for presence of this service (not absence of the
        // Pavlok-3 service) because Android's GATT cache can return an
        // incomplete service list on the first connect — and a false
        // positive there had been flagging real Pavlok-3 watches as
        // Pavlok-4 incorrectly.
        val g = gatt
        if (g != null && g.getService(SERVICE_PAVLOK4) != null) {
            val modelName = runCatching {
                readChar(CHAR_MODEL)?.toString(Charsets.UTF_8)
            }.getOrNull()
            _connectionState.value = ConnectionState.Unsupported(modelName)
            g.disconnect()
            return false
        }
        val notifyOk = gattMutex.withLock {
            setupNotifications().also { ok ->
                if (ok && buttonEventsWanted) {
                    val sub = setNotify(CHAR_LIVE_EVENTS, true)
                    Log.i(TAG, "Button presses: listening on connect (subscribe ok=$sub)")
                }
            }
        }
        // Set the watch's clock on every connect, like the vendor app. The
        // watch runs alarms off it; after a flat battery it can be days out.
        if (notifyOk) syncClock()
        if (notifyOk) _connectionState.value = ConnectionState.Connected
        EventLog.log(if (notifyOk) "Connected" else "Connected but notification setup failed")
        return notifyOk
    }

    /** Connect by stored MAC address. Returns false if the device is unknown or out of range. */
    @SuppressLint("MissingPermission")
    suspend fun connectByAddress(mac: String): Boolean {
        val adapter = bluetoothManager.adapter ?: return false
        val device = try {
            adapter.getRemoteDevice(mac)
        } catch (e: IllegalArgumentException) {
            return false
        }
        return connect(device)
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        intentionalDisconnect = true
        gatt?.disconnect()
        gatt?.close()
        gatt = null
    }

    val isConnected: Boolean get() = gatt != null

    /** Set the watch's clock to the phone's local time (see [encodeDeviceTime])
     *  and tell it when the next daylight saving change is ([encodeDstInfo]). */
    suspend fun syncClock(): Boolean = gattMutex.withLock {
        val ok = writeChar(CHAR_TIME, encodeDeviceTime())
        val dstOk = encodeDstInfo()?.let { writeChar(CHAR_BUTTON_CONFIG, it) }
        EventLog.log("Clock sync: clock=${if (ok) "ok" else "FAILED"}" +
            (dstOk?.let { ", DST=${if (it) "ok" else "FAILED"}" } ?: ""))
        ok
    }

    /** Bind one of the 6 hardware-button slots to an action. */
    suspend fun setButton(slot: ButtonSlot, binding: ButtonBinding): Boolean =
        gattMutex.withLock {
            writeChar(CHAR_BUTTON_CONFIG, binding.toPayload(slot))
        }

    /** Write [payload] to char 7001 and collect its notifications until
     *  [done] is true or [timeoutMs] passes. Subscribes only for the
     *  duration, like the alarm query. */
    private suspend fun askButtonChar(
        payload: ByteArray, timeoutMs: Long = 3_000, done: (List<ByteArray>) -> Boolean,
    ): List<ByteArray> = gattMutex.withLock {
        val got = mutableListOf<ByteArray>()
        if (gatt == null) return@withLock got
        drain(buttonNotifs)
        if (!setNotify(CHAR_BUTTON_CONFIG, true)) return@withLock got
        try {
            if (writeChar(CHAR_BUTTON_CONFIG, payload)) {
                withTimeoutOrNull(timeoutMs) {
                    while (!done(got)) got += buttonNotifs.receive()
                }
            }
        } finally {
            setNotify(CHAR_BUTTON_CONFIG, false)
        }
        got
    }

    /** Read all 6 button bindings from the watch. Null if it didn't answer;
     *  slots it didn't report (or that hold a binding we can't decode) are
     *  missing from the map. Mirrors libreshock.py's read_buttons. */
    suspend fun readButtons(): Map<ButtonSlot, ButtonBinding>? {
        fun slots(got: List<ByteArray>) = got.mapNotNull { parseButtonBinding(it) }.toMap()
        val got = askButtonChar(byteArrayOf(0x01, 0x01)) { g ->
            g.count { it.size >= 2 && it[0].toInt() == 0x01 } >= ButtonSlot.entries.size
        }
        DebugLog.d(TAG, "Button read: " + got.joinToString(" ") { b -> b.joinToString("") { "%02x".format(it) } })
        return slots(got).takeIf { got.isNotEmpty() }
    }

    /** Read the Timer or Stopwatch config stored on the watch. Null if it
     *  didn't answer. Mirrors libreshock.py's read_tns_config. */
    suspend fun readTnsConfig(mode: TnsMode): TnsConfig? {
        fun joined(g: List<ByteArray>) = g.fold(ByteArray(0)) { acc, b -> acc + b }
        val got = askButtonChar(byteArrayOf(0x10, mode.byte.toByte())) { parseTnsReply(joined(it)) != null }
        return parseTnsReply(joined(got))
    }

    /** Push a Timer or Stopwatch configuration to the watch. Same
     *  characteristic as button rebinding but with the 0x22 opcode that
     *  [buildTnsConfig] emits. Watch switches to Timer/Stopwatch mode and
     *  arms the intervals; start/stop is done from the watch buttons. */
    suspend fun setTnsConfig(config: TnsConfig): Boolean =
        gattMutex.withLock {
            writeChar(CHAR_BUTTON_CONFIG, buildTnsConfig(config))
        }

    /** Pull stored sleep-session data from the watch via char 2002.
     *
     *  Defaults fetch the full index of type-0x03 records (the watch's own
     *  sleep-stage classifications). Pass a specific [sessionId] to fetch
     *  one session only, or [queryType] = 0x82 for the general event log.
     *
     *  Returns the assembled raw response (14-byte header + body) or null
     *  on timeout. Use [parseSleepSessions] to extract per-session metadata.
     *  The per-session TLV body isn't fully decoded yet — see SleepHistory.kt. */
    suspend fun readSleepIndex(
        queryType: Int = 0x03,
        sessionId: Int = 0,
        timeoutMs: Long = 30_000L,
    ): ByteArray? = gattMutex.withLock {
        drain(eventsNotifs)
        if (!writeChar(CHAR_EVENTS, buildSleepRequest(queryType, sessionId, rangeEnd = false))) {
            return@withLock null
        }
        // The first write produces a 14-byte ack notification we don't need.
        // Drain it (with a short timeout) before sending the end-of-range
        // write that actually triggers the data stream.
        withTimeoutOrNull(2000) { eventsNotifs.receive() }
        drain(eventsNotifs)

        if (!writeChar(CHAR_EVENTS, buildSleepRequest(queryType, sessionId, rangeEnd = true))) {
            return@withLock null
        }
        val buffer = ArrayList<Byte>(4096)
        var expectedTotal: Int? = null
        var firstChunk = true
        while (true) {
            val gap = if (firstChunk) timeoutMs else 1500L
            val chunk = withTimeoutOrNull(gap) { eventsNotifs.receive() } ?: break
            for (b in chunk) buffer.add(b)
            firstChunk = false
            if (expectedTotal == null && buffer.size >= 14) {
                expectedTotal = 14 +
                    ((buffer[10].toInt() and 0xFF)) +
                    ((buffer[11].toInt() and 0xFF) shl 8) +
                    ((buffer[12].toInt() and 0xFF) shl 16) +
                    ((buffer[13].toInt() and 0xFF) shl 24)
            }
            if (expectedTotal != null && buffer.size >= expectedTotal!!) break
        }
        if (buffer.isEmpty()) null else buffer.toByteArray()
    }

    /** Convenience wrapper: fetch the index and parse session metadata. */
    suspend fun listSleepSessions(): List<SleepSession> {
        val raw = readSleepIndex(queryType = 0x03, sessionId = 0) ?: return emptyList()
        return parseSleepSessions(raw)
    }

    /** Build a human-readable debug report describing this device — BLE name,
     *  manufacturer/model/serial/fw/hw, every service, char and descriptor
     *  with read values. Designed to be exported and pasted into bug reports
     *  for users with non-Pavlok-3 devices that we'd like to support.
     *
     *  When [censor] is true, redacts unique device identifiers (BLE name
     *  suffix, MAC, serial-number string). */
    @SuppressLint("MissingPermission")
    suspend fun generateDebugReport(
        deviceName: String?,
        appVersion: String,
        censor: Boolean,
    ): String {
        val sb = StringBuilder()
        sb.appendLine("# LibreShock debug report")
        sb.appendLine("Generated: ${java.time.OffsetDateTime.now()}")
        sb.appendLine("App: LibreShock for Android ($appVersion)")
        if (censor) sb.appendLine("Censored: yes (BLE MAC, name suffix, serial redacted)")
        sb.appendLine()

        // Device-level metadata
        sb.appendLine("## Device")
        val g = gatt
        val addr = g?.device?.address
        val name = deviceName ?: g?.device?.name
        sb.appendLine("  ble_name: ${if (censor) redactName(name) else name}")
        sb.appendLine("  address:  ${if (censor) redactAddress(addr) else addr}")
        val info = try { readDeviceInfo(deviceName) } catch (_: Exception) { null }
        if (info != null) {
            fun emit(label: String, raw: String?) {
                if (raw == null) return
                val redacted = if (censor && (label == "serial" || label == "name"))
                    "X".repeat(raw.length)
                else raw
                sb.appendLine("  $label: $redacted")
            }
            emit("manufacturer", info.manufacturer)
            emit("model", info.model)
            emit("serial", info.serial)
            emit("hardware_revision", info.hardwareRevision)
            emit("firmware_revision", info.firmwareRevision)
            emit("timezone", info.timezone)
            emit("date", info.date)
            emit("time", info.time)
        }
        sb.appendLine()

        // Battery
        sb.appendLine("## Battery")
        val pct = try { readBattery() } catch (_: Exception) { null }
        sb.appendLine(if (pct != null) "  level: $pct%" else "  level: (read failed)")
        sb.appendLine()

        // Full GATT tree
        sb.appendLine("## GATT services")
        if (g == null) {
            sb.appendLine("(no GATT connection)")
        } else {
            for (service in g.services) {
                sb.appendLine("SERVICE ${service.uuid}")
                for (char in service.characteristics) {
                    val props = listOf(
                        "read" to BluetoothGattCharacteristic.PROPERTY_READ,
                        "write" to BluetoothGattCharacteristic.PROPERTY_WRITE,
                        "write-no-resp" to BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                        "notify" to BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                        "indicate" to BluetoothGattCharacteristic.PROPERTY_INDICATE,
                    ).filter { (_, bit) -> (char.properties and bit) != 0 }
                        .joinToString(",") { it.first }
                    val canRead = (char.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0
                    var line = "  CHAR ${char.uuid}  handle=0x%04x  [$props]".format(char.instanceId)
                    if (canRead) {
                        val bytes = try { readChar(char.uuid) } catch (_: Exception) { null }
                        if (bytes != null) {
                            val redacted =
                                if (censor && char.uuid in REDACT_UUIDS)
                                    ByteArray(bytes.size) { 'X'.code.toByte() }
                                else bytes
                            val hex = redacted.joinToString("") { "%02x".format(it) }
                            val ascii = redacted.map {
                                val v = it.toInt() and 0xFF
                                if (v in 32..126) v.toChar() else '.'
                            }.joinToString("")
                            line += "  value=$hex ascii='$ascii'"
                        } else {
                            line += "  read_error"
                        }
                    }
                    sb.appendLine(line)
                    for (desc in char.descriptors) {
                        sb.appendLine("      DESC ${desc.uuid}")
                    }
                }
            }
        }
        sb.appendLine()

        // The watch's general event log (query 0x82 on the events char).
        // Includes copies of recent alarm-table writes, so it can help
        // diagnose (and recover from) an alarm list being overwritten.
        // Not censored: it holds alarm settings and timestamps, no IDs.
        sb.appendLine("## Event log (query 0x82)")
        val eventLog = try { readSleepIndex(queryType = 0x82, sessionId = 0) } catch (_: Exception) { null }
        if (eventLog == null) {
            sb.appendLine("  (no reply)")
        } else {
            sb.appendLine("  ${eventLog.size} bytes")
            eventLog.toList().chunked(32).forEach { row ->
                sb.appendLine("  " + row.joinToString("") { "%02x".format(it) })
            }
        }
        sb.appendLine()
        sb.appendLine("## LibreShock event log (kept: " +
            (EventLog.KEEP_OPTIONS.firstOrNull { it.first == EventLog.keepHours }?.second ?: "${EventLog.keepHours} h") + ")")
        val events = EventLog.read().lines().filter { it.isNotBlank() }
        if (events.isEmpty()) sb.appendLine("  (empty: turn on Settings → Enable debug logging to record events)")
        events.forEach { sb.appendLine("  $it") }
        sb.appendLine()
        sb.appendLine("# end of report")
        return sb.toString()
    }

    private fun redactName(name: String?): String {
        if (name == null) return "(unknown)"
        // Drop the last hyphen-segment (the unique device id). Handles both
        // "Pavlok-3-XXXX" -> "Pavlok-3-XXXX" and "Pav4-8cbf" -> "Pav4-XXXX".
        val parts = name.split("-")
        return if (parts.size >= 2) parts.dropLast(1).joinToString("-") + "-XXXX" else name
    }

    private fun redactAddress(addr: String?): String {
        if (addr == null) return "XX:XX:XX:XX:XX:XX"
        val parts = addr.split(":")
        return if (parts.size == 6)
            (parts.take(3) + listOf("XX", "XX", "XX")).joinToString(":")
        else "XX:XX:XX:XX:XX:XX"
    }


    /** Read the watch's current hand-raise configuration. Returns the raw
     *  4-byte payload (see [HandRaiseConfig.parse]) or null on read failure. */
    suspend fun readHandRaise(): ByteArray? = readChar(CHAR_HAND_RAISE)

    /** Write a new hand-raise configuration to the watch. */
    suspend fun setHandRaise(config: HandRaiseConfig): Boolean = gattMutex.withLock {
        writeChar(CHAR_HAND_RAISE, config.toBytes())
    }

    /** Enable or disable automatic sleep tracking on the watch.
     *
     *  Mirrors libreshock.py's set_sleep_tracking — writes `[0x02, on/off]` to the
     *  sleep-tracking characteristic. Vendor app uses a vendor descriptor at
     *  handle+1 but Pavlok firmware also accepts the same payload at the char
     *  value, which is what we use here for compatibility with both BLE stacks. */
    suspend fun setSleepTracking(enabled: Boolean): Boolean = gattMutex.withLock {
        writeChar(CHAR_SLEEP_TRACKING, byteArrayOf(0x02, if (enabled) 0x01 else 0x00))
    }

    /** Read the watch's battery level (0-100). Returns null if the read fails. */
    suspend fun readBattery(): Int? {
        val pct = readChar(CHAR_BATTERY)?.firstOrNull()?.toInt()?.and(0xFF)
        if (pct != null) _batteryUpdates.tryEmit(pct)
        return pct
    }

    /** Read all the standard DIS strings, timezone, and the BCD device clock.
     *  Mirrors libreshock.py's read_device_info. */
    suspend fun readDeviceInfo(deviceName: String?): DeviceInfo {
        val manufacturer = readAscii(CHAR_MANUFACTURER)
        val model = readAscii(CHAR_MODEL)
        val serial = readAscii(CHAR_SERIAL)
        val hardware = readAscii(CHAR_HARDWARE_REV)
        val firmware = readAscii(CHAR_FIRMWARE_REV)
        val timezoneRaw = readAscii(CHAR_SOFTWARE_REV)
        val timezone = timezoneRaw?.let { formatTimezone(it) }
        val timeRaw = readChar(CHAR_TIME)
        val time = timeRaw?.let { decodeDeviceTime(it) }
        return DeviceInfo(
            name = deviceName,
            manufacturer = manufacturer,
            model = model,
            serial = serial,
            hardwareRevision = hardware,
            firmwareRevision = firmware,
            timezone = timezone,
            date = time?.first,
            time = time?.second,
        )
    }

    private suspend fun readAscii(uuid: UUID): String? =
        readChar(uuid)?.toString(Charsets.UTF_8)?.trim('\u0000', ' ', '\t', '\n', '\r')

    @SuppressLint("MissingPermission")
    private suspend fun readChar(uuid: UUID): ByteArray? = gattMutex.withLock {
        val g = gatt
        if (g == null) {
            Log.w(TAG, "readChar($uuid): gatt is null"); return@withLock null
        }
        val char = findCharacteristic(g, uuid)
        if (char == null) {
            Log.w(TAG, "readChar($uuid): characteristic not found"); return@withLock null
        }
        val result = withTimeoutOrNull(GATT_OP_TIMEOUT_MS) {
            suspendCancellableCoroutine<ByteArray?> { cont ->
                readCont = cont
                val started = g.readCharacteristic(char)
                DebugLog.d(TAG, "readChar($uuid): readCharacteristic returned $started")
                if (!started) {
                    readCont = null
                    cont.resume(null)
                }
            }
        }
        if (result == null) readCont = null
        DebugLog.d(TAG, "readChar($uuid): got ${result?.size ?: -1} bytes" +
            (result?.let { r -> ": " + r.joinToString("") { "%02x".format(it) } } ?: ""))
        result
    }

    // ---- Instant actions ----

    // count is 1-7 and the watch spaces the pulses itself (see
    // encodeInstantAction). onTime/offTime are sent but ignored by the watch.
    suspend fun vibrate(
        intensity: Int = 100, count: Int = 1,
        onTime: Int = 22, offTime: Int = 22,
    ): Boolean = gattMutex.withLock {
        writeChar(CHAR_VIBE, encodeInstantAction(intensity, count, onTime, offTime))
    }

    suspend fun beep(
        intensity: Int = 80, count: Int = 1,
        onTime: Int = 22, offTime: Int = 22,
    ): Boolean = gattMutex.withLock {
        writeChar(CHAR_BEEP, encodeInstantAction(intensity, count, onTime, offTime))
    }

    suspend fun zap(intensity: Int = 50): Boolean =
        gattMutex.withLock {
            writeChar(CHAR_ZAP, byteArrayOf(TRIGGER_ENABLED, intensity.toByte()))
        }

    // ---- Alarm operations ----

    /** Write a full set of alarms. Empty list clears all alarms on the device.
     *
     *  A save cut off partway leaves the watch stuck: it ignores every alarm
     *  read until one complete save goes through (reproduced on hardware
     *  Nov 30 2026). So each attempt runs the whole enter-write / data /
     *  exit-write sequence, and a failed attempt is retried from the start
     *  up to [ALARM_SAVE_ATTEMPTS] times. Mirrors libreshock.py's set_alarms. */
    suspend fun setAlarms(
        alarms: List<AlarmConfig>,
        profile: ByteArray = "Single 1".toByteArray(Charsets.UTF_8),
    ): Boolean = withContext(NonCancellable) {
        // NonCancellable: saves are usually started from a screen's coroutine
        // scope. Leaving that screen (back, app switch) cancelled the save
        // mid-write with nothing logged, leaving a half-written table that
        // doesn't ring (reproduced Dec 12 2026). Once started, a save must
        // finish; the caller still sees its cancellation afterwards.
        onSaveActive?.invoke(true)
        try {
            gattMutex.withLock { saveLocked(alarms, profile) }
        } finally {
            onSaveActive?.invoke(false)
        }
    }

    private suspend fun saveLocked(alarms: List<AlarmConfig>, profile: ByteArray): Boolean {
        val packet = buildAlarmPacket(alarms, profile)
        // Pause the live events stream (button presses + a status record
        // every ~3 s) during the save. With it running, saves sometimes
        // failed with a GATT error and the watch dropped the link mid-write,
        // leaving a half-written table (Dec 2026: 1 of 6 test saves with it
        // on, 0 of 6 with it off; failures began when it was switched on).
        val pauseLive = buttonEventsWanted && gatt != null
        if (pauseLive) setNotify(CHAR_LIVE_EVENTS, false)
        // Ask for a short connection interval for the save: each 20-byte
        // write waits for the watch's reply, so the interval sets the pace.
        // Back to balanced (battery-friendly) afterwards.
        val fast = runCatching {
            gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) == true
        }.getOrDefault(false)
        if (fast) delay(300)  // let the connection update take effect
        try {
            var started = false
            for (attempt in 1..ALARM_SAVE_ATTEMPTS) {
                if (gatt == null) break
                started = true
                val t0 = System.currentTimeMillis()
                var ok = writeAlarmPacket(packet, profile)
                // Everything was written but the "saved" reply didn't come:
                // check what the watch actually holds before retrying.
                if (!ok && gatt != null && lastSaveFailure?.startsWith("no reply") == true) {
                    val back = queryAlarmsRawLocked(profile)
                    if (back != null && buildAlarmPacket(parseAlarms(back)).contentEquals(buildAlarmPacket(alarms))) {
                        EventLog.log("Alarm save attempt $attempt: no reply, but the watch has the new list (read back)")
                        ok = true
                    }
                }
                if (ok) {
                    EventLog.log("Alarm save attempt $attempt: OK, ${alarms.size} alarms, ${packet.size} bytes, " +
                        "%.1f s".format((System.currentTimeMillis() - t0) / 1000.0))
                    gatt?.device?.address?.let { mac -> onAlarmsSaved?.invoke(mac, alarms) }
                    return true
                }
                EventLog.log("Alarm save attempt $attempt/$ALARM_SAVE_ATTEMPTS FAILED: " +
                    (if (gatt == null) "connection lost" else (lastSaveFailure ?: "unknown")))
                delay(1_000)
            }
            // Nothing written if the watch was never connected: its old table is intact.
            if (started) {
                EventLog.log("Alarm save FAILED after retries: watch may not ring until re-sent")
                onAlarmSaveFailed?.invoke()
            }
            return false
        } finally {
            if (fast) runCatching {
                gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
            }
            if (pauseLive && gatt != null && buttonEventsWanted) setNotify(CHAR_LIVE_EVENTS, true)
        }
    }

    /** One complete save sequence. Caller must hold gattMutex. */
    private suspend fun writeAlarmPacket(packet: ByteArray, profile: ByteArray): Boolean {
        // Subscribe to the save result right before each save and drop it
        // after, like libreshock.py and the vendor app's per-query CTRL
        // subscription. Subscribed once at connect, the watch's "saved"
        // replies stopped arriving later in a connection (after an alarm
        // fired, or hours in), so good saves were retried and reported failed.
        if (!setNotify(CHAR_DATA, true)) {
            lastSaveFailure = "couldn't subscribe to save results"
            return false
        }
        val failure = try {
            writeAlarmPacketReason(packet, profile)
        } finally {
            if (gatt != null) setNotify(CHAR_DATA, false)
        }
        if (failure != null) lastSaveFailure = failure
        return failure == null
    }

    /** GATT status of the most recent characteristic write callback. */
    @Volatile private var lastWriteStatus: Int = BluetoothGatt.GATT_SUCCESS

    /** A write that failed while still connected (an occasional GATT error,
     *  seen ~1 in 10 saves in Dec 2026) is retried on its own before the
     *  whole save is abandoned: the watch didn't store a refused write, so
     *  re-sending it is safe, and restarting the save means another 5 s
     *  window in which the watch is mid-write. */
    private suspend fun writeCharRetrying(uuid: UUID, data: ByteArray, what: String): String? {
        for (attempt in 1..3) {
            lastWriteStatus = BluetoothGatt.GATT_SUCCESS
            if (writeChar(uuid, data)) {
                if (attempt > 1) EventLog.log("Alarm save: $what OK on retry $attempt")
                return null
            }
            if (gatt == null) return "$what failed (connection lost)"
            EventLog.log("Alarm save: $what failed (status $lastWriteStatus), retrying")
            delay(150)
        }
        return "$what failed 3 times (status $lastWriteStatus)"
    }

    /** Why the last failed save attempt failed, for the event log. */
    private var lastSaveFailure: String? = null

    /** One complete save sequence; null on success, else what went wrong.
     *  Caller must hold gattMutex. */
    private suspend fun writeAlarmPacketReason(packet: ByteArray, profile: ByteArray): String? {
        drain(dataNotifs)
        // Paced like libreshock.py (0.2 s / 0.05 s / 0.2 s), which never
        // failed in testing. Back-to-back writes got "refused" by the phone's
        // BLE stack ~1 in 10 saves, and with the app in the background (slower
        // connection) left the watch with a broken save (Dec 12 2026).
        writeCharRetrying(CHAR_CTRL, CtrlCommand.enterWriteMode(profile), "enter-write")?.let { return it }
        delay(200)
        val chunks = packet.chunkedBytes(MTU_PAYLOAD)
        chunks.forEachIndexed { i, chunk ->
            writeCharRetrying(CHAR_DATA, chunk, "data write ${i + 1}/${chunks.size}")?.let { return it }
            // Keep this pause. Dec 30 2026: without it, 10/10 foreground saves
            // worked (5.5 s vs ~9 s), but the first backgrounded one broke and
            // left the watch ignoring reads until the retry.
            delay(50)
        }
        // Empty finalize write
        writeCharRetrying(CHAR_DATA, ByteArray(0), "finalize write")?.let { return it }
        delay(200)
        writeCharRetrying(CHAR_CTRL, CtrlCommand.exitWriteMode(profile), "exit-write")?.let { return it }

        // Wait for the watch's success notification (00000000 or 04000000):
        // up to 3 s for the first one (it was taking > 500 ms with the app in
        // the background), then keep the last of any that follow.
        val start = System.currentTimeMillis()
        val response = withTimeoutOrNull(4000) {
            var last: ByteArray? = withTimeoutOrNull(3000) { dataNotifs.receive() }
            while (last != null) {
                last = withTimeoutOrNull(500) { dataNotifs.receive() } ?: break
            }
            last
        }
        if (response == null) return "no reply after exit-write (${System.currentTimeMillis() - start} ms)"
        if (response.contentEquals(SUCCESS_RESP_A) || response.contentEquals(SUCCESS_RESP_B)) return null
        return "watch replied ${response.joinToString("") { "%02x".format(it) }}"
    }

    /** Read the alarms currently stored on the device.
     *
     * Returns null on read failure (no complete reply after retries), an
     * empty list when the device confirms it has no alarms, or the alarm
     * list otherwise. The null/empty distinction lets callers preserve a
     * cached list across transient read failures rather than silently
     * wiping it, and stops save paths from rewriting the table from a
     * partial read.
     */
    suspend fun listAlarms(
        profile: ByteArray = "Single 1".toByteArray(Charsets.UTF_8),
    ): List<AlarmConfig>? = queryAlarmsRaw(profile)?.let { parseAlarms(it) }

    /** Like [listAlarms] but returns the raw armed-state diagnostic per
     *  alarm, so the Validate UI can flag internal-consistency bugs
     *  (e.g. an alarm with TM-byte-3 bit 0x80 set but AO = 0 — the watch
     *  will fire it despite the parser/UI saying it's disabled). */
    suspend fun validateAlarms(
        profile: ByteArray = "Single 1".toByteArray(Charsets.UTF_8),
    ): List<AlarmDiagnostic>? = queryAlarmsRaw(profile)?.let { parseAlarmDiagnostics(it) }

    /** Send the 0x06 alarm query and return the complete, CRC-checked AH
     *  reply, or null if the watch never produced one.
     *
     *  Mirrors libreshock.py's _query_alarms_raw and the vendor app: CTRL
     *  notifications are subscribed just before each query and unsubscribed
     *  after (rather than left on for the whole connection), and the query
     *  is retried because the watch sometimes ignores it outright. The reply
     *  is read until the frame's own length field says it's complete instead
     *  of guessing from a gap between notifications. */
    private suspend fun queryAlarmsRaw(profile: ByteArray): ByteArray? =
        gattMutex.withLock { queryAlarmsRawLocked(profile) }

    /** [queryAlarmsRaw] for callers already holding gattMutex. */
    private suspend fun queryAlarmsRawLocked(profile: ByteArray): ByteArray? {
        val query = CtrlCommand.queryAlarms(profile)
        for (attempt in 1..ALARM_QUERY_ATTEMPTS) {
            if (gatt == null) return null
            drain(ctrlNotifs)
            if (!setNotify(CHAR_CTRL, true)) {
                Log.w(TAG, "Alarm query attempt $attempt: CTRL subscribe failed")
            } else {
                try {
                    if (writeChar(CHAR_CTRL, query)) {
                        val buffer = java.io.ByteArrayOutputStream(512)
                        var timeout = ALARM_QUERY_FIRST_CHUNK_MS
                        while (alarmReplyFrame(buffer.toByteArray()) == null) {
                            val chunk = withTimeoutOrNull(timeout) { ctrlNotifs.receive() } ?: break
                            buffer.write(chunk)
                            timeout = ALARM_QUERY_CHUNK_GAP_MS
                        }
                        alarmReplyFrame(buffer.toByteArray())?.let {
                            EventLog.log("Alarm read attempt $attempt: OK, ${it.size} bytes")
                            return it
                        }
                        EventLog.log("Alarm read attempt $attempt: " +
                            if (buffer.size() == 0) "no reply" else "incomplete reply (${buffer.size()} bytes)")
                        if (buffer.size() > 0) Log.w(TAG, "Partial reply: " +
                            buffer.toByteArray().joinToString("") { "%02x".format(it) })
                    } else {
                        EventLog.log("Alarm read attempt $attempt: query write failed")
                    }
                } finally {
                    setNotify(CHAR_CTRL, false)
                }
            }
            delay(500)
        }
        return null
    }

    suspend fun stopAlarm(): Boolean = gattMutex.withLock {
        writeChar(CHAR_CTRL, CtrlCommand.STOP_ALARM).also { EventLog.log("Stop alarm sent: ok=$it") }
    }

    suspend fun snoozeAlarm(): Boolean = gattMutex.withLock {
        writeChar(CHAR_CTRL, CtrlCommand.SNOOZE_ALARM).also { EventLog.log("Snooze alarm sent: ok=$it") }
    }

    // ---- Internals ----

    // CHAR_CTRL is deliberately not here: it's only used for alarm-query
    // replies, and queryAlarmsRaw subscribes to it per-query like the vendor
    // app does. Caller must hold gattMutex.
    private suspend fun setupNotifications(): Boolean {
        // CHAR_DATA (save results) is subscribed per save instead, like the
        // CLI: a connect-time subscription went deaf later in long
        // connections (Dec 14 2026), so every save looked failed.
        for (uuid in listOf(CHAR_NOTIFY, CHAR_BATTERY, CHAR_EVENTS)) {
            if (!setNotify(uuid, true)) return false
        }
        return true
    }

    /** Enable/disable notifications for [uuid] (local flag + CCCD write).
     *  Caller must hold gattMutex. */
    @SuppressLint("MissingPermission")
    private suspend fun setNotify(uuid: UUID, enable: Boolean): Boolean {
        val g = gatt ?: return false
        val char = findCharacteristic(g, uuid)
        if (char == null) {
            Log.e(TAG, "Char $uuid not found for notification setup")
            return false
        }
        if (!g.setCharacteristicNotification(char, enable)) {
            Log.e(TAG, "setCharacteristicNotification($enable) failed for $uuid")
            return false
        }
        val descriptor = char.getDescriptor(CCCD_UUID)
        if (descriptor == null) {
            Log.e(TAG, "CCCD missing for $uuid")
            return false
        }
        val value = if (enable) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
        if (!writeDescriptor(descriptor, value)) {
            Log.e(TAG, "CCCD write ($enable) failed for $uuid")
            return false
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private suspend fun writeChar(uuid: UUID, data: ByteArray): Boolean =
        withTimeoutOrNull(GATT_OP_TIMEOUT_MS) { writeCharUntimed(uuid, data) }
            ?: run { Log.w(TAG, "writeChar($uuid) timed out"); writeCont = null; false }

    @SuppressLint("MissingPermission")
    private suspend fun writeCharUntimed(uuid: UUID, data: ByteArray): Boolean = suspendCancellableCoroutine { cont ->
        val g = gatt ?: run { cont.resume(false); return@suspendCancellableCoroutine }
        val char = findCharacteristic(g, uuid) ?: run {
            Log.e(TAG, "Characteristic $uuid not found"); cont.resume(false); return@suspendCancellableCoroutine
        }
        writeCont = cont
        // Check the start-of-write return value: if Android's BLE stack
        // refuses to enqueue this write (e.g. busy with a previous one
        // that's still in flight, or app paused), the onCharacteristicWrite
        // callback will NEVER fire — without handling that we'd hang the
        // coroutine forever and starve the gattMutex for every subsequent
        // request. Resume false on failure so the caller sees a clean error
        // and the lock releases.
        val started: Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(char, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                BluetoothStatusCodes.SUCCESS
        } else {
            char.value = data
            char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION") g.writeCharacteristic(char)
        }
        if (!started) {
            Log.w(TAG, "writeCharacteristic($uuid) refused by BLE stack")
            writeCont = null
            cont.resume(false)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun writeDescriptor(desc: BluetoothGattDescriptor, value: ByteArray): Boolean =
        withTimeoutOrNull(GATT_OP_TIMEOUT_MS) {
            suspendCancellableCoroutine<Boolean> { cont ->
                val g = gatt ?: run { cont.resume(false); return@suspendCancellableCoroutine }
                descCont = cont
                // Like writeChar: if the stack refuses to start the write, no
                // callback will ever arrive, so fail now instead of hanging.
                val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(desc, value) == BluetoothStatusCodes.SUCCESS
                } else {
                    desc.value = value
                    g.writeDescriptor(desc)
                }
                if (!started) {
                    Log.w(TAG, "writeDescriptor(${desc.characteristic.uuid}) refused by BLE stack")
                    descCont = null
                    cont.resume(false)
                }
            }
        } ?: run { Log.w(TAG, "writeDescriptor timed out"); descCont = null; false }

    private fun findCharacteristic(g: BluetoothGatt, uuid: UUID): BluetoothGattCharacteristic? {
        for (service in g.services) service.getCharacteristic(uuid)?.let { return it }
        return null
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> g.discoverServices()
                BluetoothProfile.STATE_DISCONNECTED -> {
                    EventLog.log(if (intentionalDisconnect) "Disconnected (user)"
                        else "Connection lost (status=$status)")
                    val wasIntentional = intentionalDisconnect
                    intentionalDisconnect = false
                    connectCont?.resume(false); connectCont = null
                    // Fail any GATT op that was waiting on this connection so
                    // it releases gattMutex now rather than at its timeout.
                    writeCont?.resume(false); writeCont = null
                    descCont?.resume(false); descCont = null
                    readCont?.resume(null); readCont = null
                    g.close()
                    if (gatt === g) gatt = null
                    _connectionState.value =
                        if (wasIntentional) ConnectionState.Disconnected else ConnectionState.Lost
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val ok = status == BluetoothGatt.GATT_SUCCESS
            DebugLog.d(TAG, "Services discovered: ok=$ok, ${g.services.size} services")
            connectCont?.resume(ok); connectCont = null
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicWrite(g: BluetoothGatt, char: BluetoothGattCharacteristic, status: Int) {
            lastWriteStatus = status
            writeCont?.resume(status == BluetoothGatt.GATT_SUCCESS); writeCont = null
        }

        @Deprecated("Deprecated in Java")
        override fun onDescriptorWrite(g: BluetoothGatt, desc: BluetoothGattDescriptor, status: Int) {
            descCont?.resume(status == BluetoothGatt.GATT_SUCCESS); descCont = null
        }

        // Pre-Tiramisu read callback
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(g: BluetoothGatt, char: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            val value = char.value
            DebugLog.d(TAG, "onCharacteristicRead(legacy) ${char.uuid} status=$status size=${value?.size ?: -1}")
            readCont?.resume(if (status == BluetoothGatt.GATT_SUCCESS) value else null); readCont = null
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            char: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            DebugLog.d(TAG, "onCharacteristicRead ${char.uuid} status=$status size=${value.size}")
            readCont?.resume(if (status == BluetoothGatt.GATT_SUCCESS) value else null); readCont = null
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, char: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = char.value ?: return
            dispatchNotification(char.uuid, value)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            char: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            dispatchNotification(char.uuid, value)
        }
    }

    private fun dispatchNotification(uuid: UUID, value: ByteArray) {
        when (uuid) {
            CHAR_DATA -> dataNotifs.trySend(value)
            CHAR_CTRL -> ctrlNotifs.trySend(value)
            CHAR_EVENTS -> eventsNotifs.trySend(value)
            CHAR_BUTTON_CONFIG -> buttonNotifs.trySend(value)
            CHAR_LIVE_EVENTS -> {
                if (value.size == 2 && value[0].toInt() == 0x05) {
                    EventLog.log("Button press event %02x%02x".format(value[0], value[1]))
                }
                parseButtonPress(value)?.let { _buttonPresses.tryEmit(it) }
            }
            CHAR_NOTIFY -> parseNotifyEvent(value)?.let {
                when {
                    it.opcode == NotifyOpcode.ALARM_FIRING -> EventLog.log("Watch: alarm #${it.alarmId} firing")
                    it.opcode == NotifyOpcode.SNOOZE_OK -> EventLog.log("Watch: alarm #${it.alarmId} snoozed")
                    it.alarmId != 0 -> EventLog.log("Watch: alarm #${it.alarmId} stopped")
                    // alarmId 0 = generic "write OK" after any write; too noisy to log
                }
                _alarmEvents.tryEmit(it)
            }
            CHAR_BATTERY -> value.firstOrNull()?.let {
                _batteryUpdates.tryEmit(it.toInt() and 0xFF)
            }
        }
    }

    private fun drain(ch: Channel<ByteArray>) {
        while (ch.tryReceive().isSuccess) { /* drop */ }
    }

    /** Permission strings that need to be granted before scanning/connecting. */
    object Permissions {
        fun required(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
    }
}

/** High-level connection state, exposed as a StateFlow for UI to observe. */
sealed class ConnectionState {
    object Disconnected : ConnectionState()
    object Connecting : ConnectionState()
    object Connected : ConnectionState()
    /** Connection dropped without a call to [ShockDevice.disconnect] — candidate for auto-reconnect. */
    object Lost : ConnectionState()
    /** Connect succeeded at the BLE layer but the device doesn't expose the
     *  Pavlok-3 protocol services — likely a Pavlok-4 or similar generation
     *  using a totally different service UUID scheme. The watch is reachable
     *  but LibreShock has nothing to say to it. [model] is whatever the
     *  Device Info service reports, if anything. */
    data class Unsupported(val model: String?) : ConnectionState()
}

/** One of the 6 hardware-button slots (3 buttons x 2 press modes). */
enum class ButtonSlot(val id: Int, val displayName: String) {
    TOP_SHORT(1, "Top short press"),
    MID_SHORT(2, "Middle short press"),
    LOWER_SHORT(3, "Lower short press"),
    TOP_LONG(4, "Top long press"),
    MID_LONG(5, "Middle long press"),
    LOWER_LONG(6, "Lower long press"),
}

/** Action that can be bound to a button slot. */
enum class ButtonAction(val displayName: String) {
    VIBRATE("Vibrate"),
    BEEP("Beep"),
    ZAP("Zap"),
    STOPWATCH("Stopwatch on/off"),
    TIMER("Timer on/off"),
    SLEEP_TRACKING("Sleep tracking on/off"),
    DISABLED("Disabled");

    val isStim: Boolean
        get() = this == VIBRATE || this == BEEP || this == ZAP
}

/** A single button slot's binding. */
data class ButtonBinding(
    val action: ButtonAction = ButtonAction.DISABLED,
    val count: Int = 1,        // 1-15, vibrate/beep/zap only
    val intensity: Int = 50,   // 0-100, vibrate/beep/zap only
) {
    /** Render the binding into the 4+ byte payload for char 7001, prefixed by the slot id. */
    fun toPayload(slot: ButtonSlot): ByteArray {
        val header = byteArrayOf(0x02, slot.id.toByte())
        val countByte = (0x40 or count.coerceIn(1, 15)).toByte()
        val i = intensity.coerceIn(0, 100).toByte()
        val params: ByteArray = when (action) {
            ButtonAction.VIBRATE -> byteArrayOf(0x01, countByte, 0x0c, i, 0x16, 0x16)
            ButtonAction.BEEP    -> byteArrayOf(0x02, countByte, 0x0c, i, 0x16, 0x16)
            ButtonAction.ZAP     -> byteArrayOf(0x03, countByte, i)
            ButtonAction.STOPWATCH -> byteArrayOf(0x11, 0x02, 0x10, 0x01)
            ButtonAction.TIMER     -> byteArrayOf(0x11, 0x02, 0x10, 0x02)
            ButtonAction.SLEEP_TRACKING -> byteArrayOf(0x13, 0x01, 0x02)
            ButtonAction.DISABLED -> byteArrayOf(0xff.toByte())
        }
        return header + params
    }

    fun summary(): String = when (action) {
        ButtonAction.VIBRATE -> "Vibrate · ${count}x @ $intensity%"
        ButtonAction.BEEP -> "Beep · ${count}x @ $intensity%"
        ButtonAction.ZAP -> "Zap · ${count}x @ $intensity%"
        else -> action.displayName
    }
}

/** Hand-raise detection settings. Mirrors libreshock.py's set_hand_raise. */
enum class HandRaiseStim(val byte: Int, val displayName: String) {
    VIBRATE(0x00, "Vibrate"),
    BEEP(0x01, "Beep"),
    ZAP(0x02, "Zap"),
    COUNTDOWN(0x03, "Countdown");

    companion object {
        fun fromByte(b: Int): HandRaiseStim =
            entries.firstOrNull { it.byte == b } ?: VIBRATE
    }
}

data class HandRaiseConfig(
    val enabled: Boolean = false,
    val leftHand: Boolean = false,    // false = right
    val insideWrist: Boolean = false, // false = outside
    val stimulus: HandRaiseStim = HandRaiseStim.VIBRATE,
    val intensity: Int = 30,          // 0-100; only meaningful for ZAP
) {
    fun toBytes(): ByteArray {
        var flags = 0x06  // bits 1+2 always set per observed protocol
        if (enabled) flags = flags or 0x01
        if (insideWrist) flags = flags or 0x08
        if (leftHand) flags = flags or 0x10
        return byteArrayOf(
            flags.toByte(),
            0x70.toByte(),
            stimulus.byte.toByte(),
            intensity.coerceIn(0, 100).toByte(),
        )
    }

    companion object {
        fun parse(bytes: ByteArray?): HandRaiseConfig {
            if (bytes == null || bytes.size < 4) return HandRaiseConfig()
            val flags = bytes[0].toInt() and 0xFF
            return HandRaiseConfig(
                enabled = (flags and 0x01) != 0,
                insideWrist = (flags and 0x08) != 0,
                leftHand = (flags and 0x10) != 0,
                stimulus = HandRaiseStim.fromByte(bytes[2].toInt() and 0xFF),
                intensity = bytes[3].toInt() and 0xFF,
            )
        }
    }
}

/** Snapshot of everything ShockDevice.readDeviceInfo() returns. */
data class DeviceInfo(
    val name: String? = null,
    val manufacturer: String? = null,
    val model: String? = null,
    val serial: String? = null,
    val hardwareRevision: String? = null,
    val firmwareRevision: String? = null,
    val timezone: String? = null,
    val date: String? = null,
    val time: String? = null,
)

private val MONTH_NAMES = arrayOf(
    "Jan", "Feb", "Mar", "Apr", "May", "Jun",
    "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
)

private fun bcd(value: Byte): Int = ((value.toInt() and 0xF0) shr 4) * 10 + (value.toInt() and 0x0F)

/** Decode the 8-byte BCD device clock to (date, time) strings, mirroring libreshock.py. */
internal fun decodeDeviceTime(buf: ByteArray): Pair<String, String>? {
    if (buf.size < 8) return null
    val sec = bcd(buf[0])
    val minute = bcd(buf[1])
    val hour = bcd(buf[2])
    val day = bcd(buf[3])
    val month = bcd(buf[5])
    val year = 2000 + bcd(buf[6])
    val monthName = MONTH_NAMES.getOrNull(month - 1) ?: "M$month"
    return "$monthName $day $year" to "%02d:%02d:%02d".format(hour, minute, sec)
}

/** "+100" → "UTC +1:00", "-0530" → "UTC -5:30". */
internal fun formatTimezone(raw: String): String {
    if (raw.isEmpty()) return raw
    val sign = if (raw.startsWith("-")) "-" else "+"
    val digits = raw.trimStart('+', '-')
    if (!digits.all { it.isDigit() }) return raw
    val padded = digits.padStart(3, '0')
    val minutes = padded.takeLast(2)
    val hours = padded.dropLast(2).trimStart('0').ifEmpty { "0" }
    return "UTC $sign$hours:$minutes"
}

private val SUCCESS_RESP_A = byteArrayOf(0, 0, 0, 0)
private val SUCCESS_RESP_B = byteArrayOf(4, 0, 0, 0)

/** Char UUIDs whose values uniquely identify the device — redacted in censored
 *  debug reports. GAP Device Name (0x2A00) + Serial Number String (0x2A25). */
private val REDACT_UUIDS = setOf(
    UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb"),
    UUID.fromString("00002a25-0000-1000-8000-00805f9b34fb"),
)

private fun ByteArray.chunkedBytes(size: Int): List<ByteArray> {
    val chunks = mutableListOf<ByteArray>()
    var pos = 0
    while (pos < this.size) {
        val end = minOf(pos + size, this.size)
        chunks.add(this.copyOfRange(pos, end))
        pos = end
    }
    return chunks
}
