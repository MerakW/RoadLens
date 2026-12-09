package dev.roadlens.dashcam.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.roadlens.dashcam.MainActivity
import dev.roadlens.dashcam.R
import dev.roadlens.dashcam.settings.AppSettings

class CarModeRecovery : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) notifyIfPending(context)
    }

    companion object {
        private const val CHANNEL_ID = "roadlens_car_rearm"
        private const val NOTIFICATION_ID = 102

        internal fun notifyIfPending(context: Context) {
            if (!AppSettings(context).carRearmPending ||
                !NotificationManagerCompat.from(context).areNotificationsEnabled()
            ) return
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.car_mode_title),
                NotificationManager.IMPORTANCE_DEFAULT,
            ))
            val openApp = PendingIntent.getActivity(
                context,
                NOTIFICATION_ID,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle(context.getString(R.string.car_rearm_title))
                .setContentText(context.getString(R.string.car_rearm_open_app))
                .setContentIntent(openApp)
                .setAutoCancel(true)
                .addAction(0, context.getString(R.string.car_rearm_open_action), openApp)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
        }

        internal fun cancel(context: Context) {
            context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        }
    }
}
