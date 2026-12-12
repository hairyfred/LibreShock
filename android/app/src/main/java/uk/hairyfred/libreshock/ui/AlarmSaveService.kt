package uk.hairyfred.libreshock.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService

/**
 * Foreground service that only runs while an alarm save is in progress.
 *
 * Swiping LibreShock away from Recents kills the process, and if that
 * happens mid-save the watch is left with a half-written alarm table that
 * doesn't ring (Dec 10 and Dec 12 2026: the app was removed 2-4 s after a
 * save started). A running foreground service keeps the process alive
 * through task removal, so the save finishes. Driven by
 * ShockDevice.onSaveActive via [saveStarted] / [saveFinished].
 */
class AlarmSaveService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService<NotificationManager>()
        if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, "Saving alarms", NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "Shown for a few seconds while alarms are saved to the watch." })
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Saving alarms to watch…")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val TAG = "AlarmSaveService"
        private const val CHANNEL_ID = "alarm_saving"
        private const val NOTIFICATION_ID = 7262
        private var active = 0

        @Synchronized
        fun saveStarted(context: Context) {
            if (active++ > 0) return
            try {
                context.startForegroundService(Intent(context, AlarmSaveService::class.java))
            } catch (e: Exception) {
                // e.g. not allowed to start from the background; the save still runs.
                Log.w(TAG, "Couldn't start save guard: $e")
            }
        }

        @Synchronized
        fun saveFinished(context: Context) {
            if (active == 0 || --active > 0) return
            context.stopService(Intent(context, AlarmSaveService::class.java))
        }
    }
}
