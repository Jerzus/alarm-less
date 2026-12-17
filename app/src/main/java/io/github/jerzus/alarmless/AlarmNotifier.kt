package io.github.jerzus.alarmless

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

object AlarmNotifier {

    const val CHANNEL_ID = "alarm_ringing"
    const val NOTIFICATION_ID = 1001

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.alarm_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
    }

    fun build(context: Context, alarm: Alarm, testRing: Boolean = false): android.app.Notification {
        // The Test Ring intent has its own action, so it is a distinct
        // PendingIntent under the same request code.
        val fullScreen = PendingIntent.getActivity(
            context,
            AlarmScheduler.requestCode(alarm.id, AlarmScheduler.ROLE_FULL_SCREEN),
            if (testRing) AlarmActivity.testIntent(context, alarm) else AlarmActivity.intent(context, alarm.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_alarm_small)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(
                if (alarm.label.isBlank()) AlarmFormatter.time(alarm) else alarm.label,
            )
            .setContentIntent(fullScreen)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setAutoCancel(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
        // A Test Ring belongs to no Occurrence: no actions, nothing to post
        // again, and its screen was opened by hand.
        if (testRing) return builder.build()

        val snooze = PendingIntent.getBroadcast(
            context,
            AlarmScheduler.requestCode(alarm.id, AlarmScheduler.ROLE_ACTION_SNOOZE),
            Intent(context, AlarmReceiver::class.java)
                .setAction(AlarmScheduler.ACTION_SNOOZE)
                .putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val dismiss = PendingIntent.getBroadcast(
            context,
            AlarmScheduler.requestCode(alarm.id, AlarmScheduler.ROLE_ACTION_DISMISS),
            Intent(context, AlarmReceiver::class.java)
                .setAction(AlarmScheduler.ACTION_DISMISS)
                .putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // Swiping the notification away posts it again while still Ringing
        // (Occurrences.notificationDeleted). Shares the full-screen request
        // code: a broadcast with its own action is a distinct PendingIntent,
        // and ROLE_STRIDE must not change (armed alarms survive app updates).
        val deleted = PendingIntent.getBroadcast(
            context,
            AlarmScheduler.requestCode(alarm.id, AlarmScheduler.ROLE_FULL_SCREEN),
            Intent(context, AlarmReceiver::class.java)
                .setAction(AlarmScheduler.ACTION_NOTIFICATION_DELETED)
                .putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        builder
            .setFullScreenIntent(fullScreen, true)
            .setDeleteIntent(deleted)
        // Any other Dismiss Challenge is only on the alarm screen, and so is
        // its Snooze, which is held there: tapping the notification opens it.
        if (alarm.challenge == ChallengeKind.TAP) {
            // Built at every ring, so the Snooze Limit is always current.
            if (Occurrences.snoozesLeft(context, alarm.id) > 0) {
                builder.addAction(0, context.getString(R.string.snooze), snooze)
            }
            builder.addAction(0, context.getString(R.string.dismiss), dismiss)
        }
        return builder.build()
    }

    fun cancel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(NOTIFICATION_ID)
    }

    // Wake Check: shown "Wake check after" minutes after a solved Dismiss Challenge.

    const val WAKE_CHECK_CHANNEL_ID = "wake_check"

    /** One id per alarm. ROLE_FULL_SCREEN codes are 2 mod 5, so never the
     * Ringing (1001), Stopwatch (2001), Timer (3001) or Upcoming (0 mod 5) ids. */
    fun wakeCheckId(alarmId: Long): Int = AlarmScheduler.requestCode(alarmId, AlarmScheduler.ROLE_FULL_SCREEN)

    /** "Still awake?" with one action, "I'm awake". The channel keeps the
     * default notification sound: one short sound, as for a message, played
     * as the phone is set (sound, vibrate or silent). The full-screen intent
     * turns the screen on over the lock screen. */
    fun postWakeCheck(context: Context, alarm: Alarm) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                WAKE_CHECK_CHANNEL_ID,
                context.getString(R.string.wake_check),
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
        // The same intent as the Ringing notification's: the alarm screen
        // reads the Occurrence and draws the Wake Check.
        val open = PendingIntent.getActivity(
            context,
            AlarmScheduler.requestCode(alarm.id, AlarmScheduler.ROLE_FULL_SCREEN),
            AlarmActivity.intent(context, alarm.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // Own action: a distinct PendingIntent under the Dismiss request code.
        val awake = PendingIntent.getBroadcast(
            context,
            AlarmScheduler.requestCode(alarm.id, AlarmScheduler.ROLE_ACTION_DISMISS),
            Intent(context, AlarmReceiver::class.java)
                .setAction(AlarmScheduler.ACTION_AWAKE)
                .putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, WAKE_CHECK_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_alarm_small)
            .setContentTitle(context.getString(R.string.still_awake))
            .setContentText(alarm.label.ifBlank { AlarmFormatter.time(alarm) })
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, context.getString(R.string.im_awake), awake)
            .build()
        manager.notify(wakeCheckId(alarm.id), notification)
    }

    fun cancelWakeCheck(context: Context, alarmId: Long) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(wakeCheckId(alarmId))
    }

    // Upcoming Notification: from UPCOMING_LEAD_MS before a trigger until it rings.

    const val UPCOMING_CHANNEL_ID = "alarm_upcoming"

    /** How long before a trigger the Upcoming Notification shows. */
    const val UPCOMING_LEAD_MS = 60 * 60_000L

    /** One id per alarm. A main request code is a multiple of ROLE_STRIDE (5),
     * so it is never [NOTIFICATION_ID] (1001). */
    fun upcomingId(alarmId: Long): Int = AlarmScheduler.requestCode(alarmId, AlarmScheduler.ROLE_MAIN)

    /** "Alarm at 8:00 FRI" with Skip, or after a Skip "Skipped 8:00 FRI" with
     * Undo. Silent and ongoing; it times out at [trigger], so it never
     * outlives the Occurrence it is about. */
    fun postUpcoming(context: Context, alarm: Alarm, trigger: Long, skipped: Boolean = false) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                UPCOMING_CHANNEL_ID,
                context.getString(R.string.upcoming_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        // Same main request code as the wake-up: each action is a distinct PendingIntent.
        val code = AlarmScheduler.requestCode(alarm.id, AlarmScheduler.ROLE_MAIN)
        val action = PendingIntent.getBroadcast(
            context,
            code,
            Intent(context, AlarmReceiver::class.java)
                .setAction(if (skipped) AlarmScheduler.ACTION_UNDO_SKIP else AlarmScheduler.ACTION_SKIP)
                .putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val open = PendingIntent.getActivity(
            context,
            code,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val day = AlarmFormatter.day(context, trigger)
        val notification = NotificationCompat.Builder(context, UPCOMING_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_alarm_small)
            .setContentTitle(context.getString(if (skipped) R.string.skipped_at else R.string.alarm_at, day))
            .setContentText(alarm.label.ifBlank { null })
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setTimeoutAfter(trigger - System.currentTimeMillis())
            .addAction(
                NotificationCompat.Action.Builder(
                    0,
                    context.getString(if (skipped) R.string.undo else R.string.skip),
                    action,
                )
                    // A Skip from the lock screen needs an unlock first, so it
                    // is never a half-asleep tap. Undo only adds ringing.
                    .setAuthenticationRequired(!skipped)
                    .build(),
            )
            .build()
        manager.notify(upcomingId(alarm.id), notification)
    }

    fun cancelUpcoming(context: Context, alarmId: Long) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(upcomingId(alarmId))
    }
}
