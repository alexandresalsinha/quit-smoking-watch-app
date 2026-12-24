package com.example.mywatchtimerv2application.presentation

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.example.mywatchtimerv2application.R

// Posts the recurring "add your smokings" reminder, and reschedules the
// repeating alarm after a reboot (repeating alarms don't survive restarts
// on their own).
class ReminderReceiver : BroadcastReceiver() {

    companion object {
        // Channel settings (vibration pattern etc.) are frozen at creation,
        // so the id must be bumped whenever they change.
        private const val CHANNEL_ID = "SmokingReminderChannelV4"
        private const val NOTIFICATION_ID = 202
        private const val REQUEST_CODE = 2020

        // Long, intense buzz: three strong 800ms pulses with short gaps.
        private val VIBRATION_PATTERN = longArrayOf(0, 800, 250, 800, 250, 800)

        // Schedules (or re-schedules) the reminder every 15 minutes. Inexact
        // repeating alarms are battery-friendly and need no special alarm
        // permission; FLAG_UPDATE_CURRENT makes this idempotent across app
        // launches.
        fun schedule(context: Context) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarmManager.setInexactRepeating(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + AlarmManager.INTERVAL_FIFTEEN_MINUTES,
                AlarmManager.INTERVAL_FIFTEEN_MINUTES,
                reminderPendingIntent(context)
            )
        }

        private fun reminderPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, ReminderReceiver::class.java)
            return PendingIntent.getBroadcast(
                context,
                REQUEST_CODE,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            schedule(context)
            return
        }
        showReminder(context)
    }

    private fun showReminder(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val channel = NotificationChannel(
            CHANNEL_ID,
            "Smoking Log Reminder",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Reminder to add your smokings"
            // Silent alarm: vibration only, no sound.
            setSound(null, null)
            enableVibration(true)
            vibrationPattern = VIBRATION_PATTERN
        }
        manager.createNotificationChannel(channel)

        val openAppIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle("Smoking Log")
            .setContentText("Don't forget to add your smokings")
            .setSmallIcon(R.drawable.cigarette_icon)
            .setContentIntent(openAppIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVibrate(VIBRATION_PATTERN)
            .build()

        // Silent-alarm behavior: keep repeating the vibration pattern until
        // the notification is tapped or swiped away.
        notification.flags = notification.flags or Notification.FLAG_INSISTENT

        manager.notify(NOTIFICATION_ID, notification)
    }
}
