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
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import com.example.mywatchtimerv2application.R

// Posts the recurring "add your smokings" reminder, and reschedules it after
// a reboot or exact-alarm permission change.
class ReminderReceiver : BroadcastReceiver() {

    companion object {
        // Channel settings (vibration pattern etc.) are frozen at creation,
        // so the id must be bumped whenever they change.
        private const val CHANNEL_ID = "SmokingReminderChannelV5"
        private const val NOTIFICATION_ID = 202
        private const val REQUEST_CODE = 2020
        private const val PREFS_NAME = "reminder_prefs"
        private const val KEY_NEXT_TRIGGER_ELAPSED = "next_trigger_elapsed"
        private const val REMINDER_INTERVAL_MS = AlarmManager.INTERVAL_HOUR

        // Long, intense buzz: three strong 800ms pulses with short gaps.
        private val VIBRATION_PATTERN = longArrayOf(0, 800, 250, 800, 250, 800)
        private val VIBRATION_AMPLITUDES = intArrayOf(0, 255, 0, 255, 0, 255)

        // Ensures an hourly reminder is queued without pushing back an already
        // scheduled one whenever MainActivity is recreated.
        fun schedule(context: Context) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedTrigger = prefs.getLong(KEY_NEXT_TRIGGER_ELAPSED, 0L)
            val now = SystemClock.elapsedRealtime()
            val hasPending = PendingIntent.getBroadcast(
                context,
                REQUEST_CODE,
                Intent(context, ReminderReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE
            ) != null

            if (hasPending && savedTrigger > now && savedTrigger <= now + REMINDER_INTERVAL_MS) {
                return
            }
            scheduleNext(context)
        }

        // Schedules the next reminder one hour from now using an alarm API that
        // still fires during Doze (unlike setInexactRepeating, which Wear OS
        // defers into rare maintenance windows).
        fun scheduleNext(context: Context) {
            scheduleAt(context, SystemClock.elapsedRealtime() + REMINDER_INTERVAL_MS)
        }

        private fun rescheduleWithCurrentTrigger(context: Context) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedTrigger = prefs.getLong(KEY_NEXT_TRIGGER_ELAPSED, 0L)
            val now = SystemClock.elapsedRealtime()
            val triggerAt = if (savedTrigger > now && savedTrigger <= now + REMINDER_INTERVAL_MS) {
                savedTrigger
            } else {
                now + REMINDER_INTERVAL_MS
            }
            scheduleAt(context, triggerAt)
        }

        private fun scheduleAt(context: Context, triggerAtElapsed: Long) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pendingIntent = reminderPendingIntent(context)
            val canScheduleExact =
                Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()

            if (canScheduleExact) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAtElapsed,
                    pendingIntent
                )
            } else {
                // Still wakes during Doze without requiring special permission.
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAtElapsed,
                    pendingIntent
                )
            }

            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_NEXT_TRIGGER_ELAPSED, triggerAtElapsed)
                .apply()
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
            scheduleNext(context)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            intent.action == AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        ) {
            rescheduleWithCurrentTrigger(context)
            return
        }
        scheduleNext(context)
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
