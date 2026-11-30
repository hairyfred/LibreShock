package uk.hairyfred.libreshock

import android.app.Application
import android.content.Context
import uk.hairyfred.libreshock.ble.AlarmBackup
import uk.hairyfred.libreshock.ble.ShockDevice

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
    /** Local copy of the last alarm list saved to each watch. */
    val alarmBackup: AlarmBackup by lazy {
        AlarmBackup(getSharedPreferences("libreshock", Context.MODE_PRIVATE))
    }

    val device: ShockDevice by lazy {
        ShockDevice(applicationContext).also { d ->
            // Every successful save, from any screen or the Remote API
            // service, becomes the new backup.
            d.onAlarmsSaved = { mac, alarms -> alarmBackup.save(mac, alarms) }
        }
    }
}

/** Read the process-scoped [AlarmBackup] from anywhere with a Context. */
fun android.content.Context.alarmBackup(): AlarmBackup =
    (applicationContext as LibreShockApp).alarmBackup

/** Read the process-scoped [ShockDevice] from anywhere with a Context. */
fun android.content.Context.shockDevice(): ShockDevice =
    (applicationContext as LibreShockApp).device
