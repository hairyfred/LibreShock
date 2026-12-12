package uk.hairyfred.libreshock

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import uk.hairyfred.libreshock.ble.AlarmBackup
import uk.hairyfred.libreshock.ble.ShockDevice
import uk.hairyfred.libreshock.ui.PhoneActions

/**
 *  Process-scoped application class. Owns the single [ShockDevice]
 *  instance shared between [MainActivity] and the optional Remote API
 *  [uk.hairyfred.libreshock.server.RemoteApiService] — they need to
 *  share the BLE connection rather than each opening their own.
 *
 *  Activity/service code reads the device via the helper
 *  [Context.shockDevice] below.
 */
class LibreShockApp : Application() {
    /** Lives as long as the process: the activity or the background service. */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val prefs by lazy { getSharedPreferences("libreshock", Context.MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()
        uk.hairyfred.libreshock.ble.EventLog.init(this)
        // Set before anything logs: the service can start without the activity.
        uk.hairyfred.libreshock.ble.DebugLog.enabled = prefs.getBoolean("debug_logging", false)
        uk.hairyfred.libreshock.ble.EventLog.keepHours = prefs.getInt(
            uk.hairyfred.libreshock.ble.EventLog.PREF_KEEP_HOURS,
            uk.hairyfred.libreshock.ble.EventLog.DEFAULT_KEEP_HOURS)
        uk.hairyfred.libreshock.ble.EventLog.log("App started")
        // Watch button -> phone action (play/pause etc.). Handled here, not
        // in an activity, so it keeps working while only the background
        // service is alive.
        appScope.launch {
            device.buttonPresses.collect { slot ->
                PhoneActions.perform(this@LibreShockApp, slot, PhoneActions.load(prefs, slot))
            }
        }
        updateButtonListening()
    }

    /** Listen for watch button presses only while some button has a phone
     *  action: the subscription also brings a status record every ~3 s. */
    fun updateButtonListening() {
        appScope.launch { device.setButtonEventsWanted(PhoneActions.anyAssigned(prefs)) }
    }

    /** Local copy of the last alarm list saved to each watch. */
    val alarmBackup: AlarmBackup by lazy {
        AlarmBackup(getSharedPreferences("libreshock", Context.MODE_PRIVATE))
    }

    val device: ShockDevice by lazy {
        ShockDevice(applicationContext).also { d ->
            // Every successful save, from any screen or the Remote API
            // service, becomes the new backup.
            d.onAlarmsSaved = { mac, alarms ->
                alarmBackup.save(mac, alarms)
                uk.hairyfred.libreshock.ui.AlarmSaveWarning.clear(this)
            }
            d.onAlarmSaveFailed = { uk.hairyfred.libreshock.ui.AlarmSaveWarning.show(this) }
            d.onSaveActive = { active ->
                if (active) uk.hairyfred.libreshock.ui.AlarmSaveService.saveStarted(this)
                else uk.hairyfred.libreshock.ui.AlarmSaveService.saveFinished(this)
            }
        }
    }
}

/** Read the process-scoped [AlarmBackup] from anywhere with a Context. */
fun android.content.Context.alarmBackup(): AlarmBackup =
    (applicationContext as LibreShockApp).alarmBackup

/** Read the process-scoped [ShockDevice] from anywhere with a Context. */
fun android.content.Context.shockDevice(): ShockDevice =
    (applicationContext as LibreShockApp).device
