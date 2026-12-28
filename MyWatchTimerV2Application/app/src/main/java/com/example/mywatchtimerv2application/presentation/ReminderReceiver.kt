package com.example.mywatchtimerv2application.presentation

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import com.example.mywatchtimerv2application.R

// Posts the recurring "add your smokings" reminder, and reschedules the
// repeating alarm after a reboot (repeating alarms don't survive restarts
// on their own).
class ReminderReceiver : BroadcastReceiver() {

    companion object {
        // Channel settings (vibration pattern etc.) are frozen at creation,
        // so the id must be bumped whenever they change.
        private const val CHANNEL_ID = "SmokingReminderChannelV5"
        private const val NOTIFICATION_ID = 202
        private const val REQUEST_CODE = 2020

        // Long, intense buzz: three strong 800ms pulses with short gaps.
        private val VIBRATION_PATTERN = longArrayOf(0, 800, 250, 800, 250, 800)
        private val VIBRATION_AMPLITUDES = intArrayOf(0, 255, 0, 255, 0, 255)

        // Schedules (or re-schedules) the reminder every hour. Inexact
        // repeating alarms are battery-friendly and need no special alarm
        // permission; FLAG_UPDATE_CURRENT makes this idempotent across app
        // launches.
        fun schedule(context: Context) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarmManager.setInexactRepeating(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + AlarmManager.INTERVAL_HOUR,
                AlarmManager.INTERVAL_HOUR,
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
        val alarmAudioAttributes = AudioAttributes.Builder()
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .setUsage(AudioAttributes.USAGE_ALARM)
            .build()

        val channel = NotificationChannel(
            CHANNEL_ID,
            "Smoking Log Reminder",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Reminder to add your smokings"
            // Silent alarm: sound off and vibration handled directly via Vibrator
            // with USAGE_ALARM so Wear OS doesn't suppress it on silent channels.
            setSound(null, alarmAudioAttributes)
            enableVibration(false)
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
            .build()

        // Cancel any previous unread reminder so Wear OS treats this as a fresh alert.
        manager.cancel(NOTIFICATION_ID)
        manager.notify(NOTIFICATION_ID, notification)

        triggerAlarmVibration(context, alarmAudioAttributes)
    }

    private fun triggerAlarmVibration(context: Context, alarmAudioAttributes: AudioAttributes) {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vibratorManager =
                context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vibratorManager.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }

        if (!vibrator.hasVibrator()) return

        val effect = if (vibrator.hasAmplitudeControl()) {
            VibrationEffect.createWaveform(VIBRATION_PATTERN, VIBRATION_AMPLITUDES, -1)
        } else {
            VibrationEffect.createWaveform(VIBRATION_PATTERN, -1)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Required on Android 13+ so background BroadcastReceivers are allowed to vibrate.
            val attributes = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM)
            vibrator.vibrate(effect, attributes)
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(effect, alarmAudioAttributes)
        }
    }
}
