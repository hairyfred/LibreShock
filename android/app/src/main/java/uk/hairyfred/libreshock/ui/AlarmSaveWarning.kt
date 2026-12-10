package uk.hairyfred.libreshock.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import uk.hairyfred.libreshock.MainActivity

/**
 * Warns when an alarm save started but never completed. That leaves the
 * watch with a half-written alarm table: it ignores alarm reads and
 * doesn't ring (Dec 10 2026: three failed attempts before bed, no alarms
 * next morning). Tapping opens the app, whose alarm read then gets no reply
 * and offers to re-send the last saved list. Cleared on the next good save.
 */
object AlarmSaveWarning {
    private const val CHANNEL_ID = "alarm_save_failed"
    private const val NOTIFICATION_ID = 1002

    fun show(context: Context) {
        val nm = context.getSystemService<NotificationManager>() ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, "Alarm save failed", NotificationManager.IMPORTANCE_HIGH,
            ).apply { description = "Warns when alarms didn't save, so the watch may not ring." })
        }
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = "The save was cut off, so your watch may not ring. Open LibreShock " +
            "with the watch nearby and tap Re-send."
        nm.notify(NOTIFICATION_ID, NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Alarms didn't save")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build())
    }

    fun clear(context: Context) {
        context.getSystemService<NotificationManager>()?.cancel(NOTIFICATION_ID)
    }
}
