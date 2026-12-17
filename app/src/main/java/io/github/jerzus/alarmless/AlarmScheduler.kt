package io.github.jerzus.alarmless

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import java.util.Calendar

class AlarmScheduler(private val context: Context) {

    private val alarmManager =
        context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    fun schedule(alarm: Alarm, log: Boolean = true) {
        val trigger = nextTrigger(alarm) ?: return
        scheduleAt(alarm, trigger, log)
    }

    /** Schedule at an exact wall-clock time, bypassing [nextTrigger].
     * Debug-only entry point for sub-minute test delays: the alarm model has
     * minute precision, so [nextTrigger] truncates to second 0 and anything
     * under a minute would roll to tomorrow. Production paths must use
     * [schedule]. */
    fun scheduleAt(alarm: Alarm, triggerAtMillis: Long, log: Boolean = true) {
        setExact(triggerAtMillis, alarmPendingIntent(alarm.id, ROLE_MAIN, isSnooze = false))
        // Record the armed trigger for the missed-fire watchdog (cleared on
        // cancel; the watchdog drops stale entries for disabled alarms).
        AlarmStore(context).setExpectedTrigger(alarm.id, triggerAtMillis)
        if (log) {
            EventLog.log(
                context,
                EventType.SCHEDULED,
                alarm.id,
                alarm.label,
                "Next: ${AlarmFormatter.timestamp(triggerAtMillis)}; Exact: ${canScheduleExact()}",
            )
        }
        // Upcoming Notification, after the main alarm and never able to stop
        // it or the next Alarm in a scheduling loop from being armed.
        runCatching {
            val upcomingAt = triggerAtMillis - AlarmNotifier.UPCOMING_LEAD_MS
            if (upcomingAt > System.currentTimeMillis()) {
                setExactWhileIdle(AlarmManager.RTC_WAKEUP, upcomingAt, upcomingPendingIntent(alarm.id))
            } else {
                alarmManager.cancel(upcomingPendingIntent(alarm.id))
                AlarmNotifier.postUpcoming(context, alarm, triggerAtMillis)
            }
        }
    }

    /** The Upcoming wake-up: post the notification for the armed trigger,
     * if it is still armed and ahead. */
    fun upcoming(alarmId: Long) {
        val store = AlarmStore(context)
        val alarm = store.get(alarmId) ?: return
        val trigger = store.expectedTriggers()[alarmId] ?: return
        if (alarm.enabled && trigger > System.currentTimeMillis()) AlarmNotifier.postUpcoming(context, alarm, trigger)
    }

    fun cancel(alarm: Alarm, reason: String? = null) {
        cancelMain(alarm, reason)
        cancelSnooze(alarm.id)
    }

    fun cancelSnooze(alarmId: Long) {
        alarmManager.cancel(alarmPendingIntent(alarmId, ROLE_SNOOZE, isSnooze = true))
    }

    /** Cancel only the wall-clock main alarm, leaving an active elapsed-based
     * snooze untouched (snooze is immune to clock jumps). Used for
     * TIME_SET / TIMEZONE_CHANGED re-anchoring; boot still cancels both. */
    fun cancelMain(alarm: Alarm, reason: String? = null) {
        alarmManager.cancel(alarmPendingIntent(alarm.id, ROLE_MAIN, isSnooze = false))
        alarmManager.cancel(upcomingPendingIntent(alarm.id))
        AlarmNotifier.cancelUpcoming(context, alarm.id)
        AlarmStore(context).clearExpectedTrigger(alarm.id)
        EventLog.log(context, EventType.CANCELLED, alarm.id, alarm.label, reason)
    }

    fun scheduleSnooze(alarm: Alarm, delayMillis: Long) {
        // Snooze is a duration ("in N minutes"), not a wall-clock time: base it
        // on elapsed realtime so manual clock sets, timezone travel, NTP steps
        // and DST transitions during the snooze window cannot shift firing.
        setExactWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + delayMillis,
            alarmPendingIntent(alarm.id, ROLE_SNOOZE, isSnooze = true),
        )
    }

    /** The Timer's fire: exact and DND-exempt like an Alarm's main, but no
     * Upcoming Notification, no watchdog entry and no SCHEDULED row. */
    // Wall clock, so a manual clock change while it counts moves it; store an elapsed end and re-arm on TIME_SET if that matters.
    fun scheduleTimer(end: Long) = setExact(end, alarmPendingIntent(Timer.ID, ROLE_MAIN, isSnooze = false))

    fun cancelTimer() = alarmManager.cancel(alarmPendingIntent(Timer.ID, ROLE_MAIN, isSnooze = false))

    fun schedulePeriodicReschedule() {
        alarmManager.setInexactRepeating(
            AlarmManager.ELAPSED_REALTIME,
            SystemClock.elapsedRealtime() + 2 * AlarmManager.INTERVAL_HOUR,
            2 * AlarmManager.INTERVAL_HOUR,
            rescheduleAllPendingIntent(),
        )
    }

    private fun setExact(triggerAtMillis: Long, pi: PendingIntent) {
        if (!alarmManager.canScheduleExactAlarms()) {
            // Exact alarms not granted: degrade to an inexact 1-minute window so the
            // alarm still fires, and point the user to the exact-alarm settings.
            alarmManager.setWindow(AlarmManager.RTC_WAKEUP, triggerAtMillis, 60_000L, pi)
            return
        }
        alarmManager.setAlarmClock(
            AlarmManager.AlarmClockInfo(triggerAtMillis, null),
            pi,
        )
    }

    private fun setExactWhileIdle(type: Int, triggerAt: Long, pi: PendingIntent) {
        if (!alarmManager.canScheduleExactAlarms()) {
            alarmManager.setAndAllowWhileIdle(type, triggerAt, pi)
            return
        }
        alarmManager.setExactAndAllowWhileIdle(type, triggerAt, pi)
    }

    fun canScheduleExact(): Boolean =
        alarmManager.canScheduleExactAlarms()

    fun nextTrigger(alarm: Alarm): Long? = nextTrigger(alarm, Calendar.getInstance())

    /**
     * A date one-shot whose trigger is in the past can never fire again.
     * These are auto-disabled (same as the save dialog's "Will never ring"
     * path) so callers never leave dead
     * enabled alarms behind after boot / app start / time changes.
     */
    fun isExpiredDateAlarm(alarm: Alarm): Boolean =
        alarm.enabled && alarm.dateMillis != null && nextTrigger(alarm) == null

    /** Skip: cancel only the next Occurrence. A repeating Alarm moves to the
     * trigger after it; one that does not repeat has nothing later, so it is
     * Disabled (and remembers the trigger, for [undoSkip]). Returns false,
     * changing nothing, during the Alarm's Occurrence, when it is Disabled or
     * already skipped: one Skip never covers two Occurrences. */
    fun skip(alarmId: Long): Boolean {
        val store = AlarmStore(context)
        val alarm = store.get(alarmId) ?: return false
        if (!alarm.enabled || store.occurrence(alarmId) != null) return false
        if (alarm.isSkipped(System.currentTimeMillis())) return false
        val trigger = nextTrigger(alarm) ?: return false
        val skipped = alarm.copy(skippedTrigger = trigger, enabled = alarm.isRepeating)
        store.save(skipped)
        EventLog.log(
            context, EventType.SKIPPED, alarmId, alarm.label,
            AlarmFormatter.timestamp(trigger) + if (skipped.enabled) "" else "; Disabled",
        )
        if (skipped.enabled) schedule(skipped) else cancelMain(skipped, "Skip")
        // A Skip inside the last hour stays visible and reversible: the
        // Upcoming Notification becomes "Skipped 8:00 FRI" with Undo.
        if (trigger - System.currentTimeMillis() <= AlarmNotifier.UPCOMING_LEAD_MS) {
            AlarmNotifier.postUpcoming(context, skipped, trigger, skipped = true)
        } else {
            AlarmNotifier.cancelUpcoming(context, alarmId)
        }
        return true
    }

    /** Undo a Skip while the skipped trigger is still ahead: a repeating Alarm
     * gets it back, one that does not repeat is enabled again. Returns false
     * when there is nothing to undo (no Skip, or its time has passed). */
    fun undoSkip(alarmId: Long): Boolean {
        val store = AlarmStore(context)
        val alarm = store.get(alarmId) ?: return false
        if (!alarm.isSkipped(System.currentTimeMillis())) return false
        val restored = alarm.copy(skippedTrigger = null, enabled = alarm.enabled || !alarm.isRepeating)
        store.save(restored)
        EventLog.log(context, EventType.UNSKIPPED, alarmId, alarm.label, AlarmFormatter.timestamp(alarm.skippedTrigger!!))
        // Drops "Skipped … Undo"; schedule posts the Upcoming Notification again.
        AlarmNotifier.cancelUpcoming(context, alarmId)
        if (restored.enabled) schedule(restored)
        return true
    }

    companion object {
        const val ACTION_ALARM = "io.github.jerzus.alarmless.ACTION_ALARM"
        const val ACTION_SNOOZE = "io.github.jerzus.alarmless.ACTION_SNOOZE"
        const val ACTION_DISMISS = "io.github.jerzus.alarmless.ACTION_DISMISS"
        const val ACTION_NOTIFICATION_DELETED = "io.github.jerzus.alarmless.ACTION_NOTIFICATION_DELETED"
        const val ACTION_RESCHEDULE_ALL = "io.github.jerzus.alarmless.ACTION_RESCHEDULE_ALL"
        // Upcoming Notification: its wake-up and its two actions. They share the
        // main request code; the action makes each a distinct PendingIntent.
        const val ACTION_UPCOMING = "io.github.jerzus.alarmless.ACTION_UPCOMING"
        const val ACTION_SKIP = "io.github.jerzus.alarmless.ACTION_SKIP"
        const val ACTION_UNDO_SKIP = "io.github.jerzus.alarmless.ACTION_UNDO_SKIP"
        const val ACTION_AWAKE = "io.github.jerzus.alarmless.ACTION_AWAKE"
        const val EXTRA_ALARM_ID = "io.github.jerzus.alarmless.EXTRA_ALARM_ID"
        const val EXTRA_IS_SNOOZE = "io.github.jerzus.alarmless.EXTRA_IS_SNOOZE"

        // PendingIntent request codes must be unique per (alarm, role): identity
        // ignores extras, so adjacent alarm ids would otherwise collide.
        const val ROLE_MAIN = 0
        const val ROLE_SNOOZE = 1
        const val ROLE_FULL_SCREEN = 2
        const val ROLE_ACTION_SNOOZE = 3
        const val ROLE_ACTION_DISMISS = 4
        private const val ROLE_STRIDE = 5

        // App-wide (non-alarm) PendingIntents use negative request codes: alarm
        // ids are positive so requestCode() yields non-negative values for them,
        // keeping the two namespaces disjoint even if intents ever match.
        private const val REQUEST_RESCHEDULE = -1

        fun requestCode(alarmId: Long, role: Int): Int {
            val hash = (alarmId xor (alarmId ushr 32)).toInt()
            return hash * ROLE_STRIDE + role
        }

        internal const val CLOCK_JUMP_TOLERANCE_MS = 2 * 60 * 1000L

        // A manual clock change makes the wall clock diverge from the monotonic
        // clock. Compare the elapsed-realtime-based expectation against the real
        // wall clock; a difference beyond tolerance means the user set the clock.
        internal fun clockJumped(calibElapsed: Long, calibWall: Long, nowElapsed: Long, nowWall: Long): Boolean {
            val expectedWall = calibWall + (nowElapsed - calibElapsed)
            return kotlin.math.abs(nowWall - expectedWall) > CLOCK_JUMP_TOLERANCE_MS
        }

        /** The next trigger after [now]; while a Skip is ahead, the next one
         * after the skipped trigger. A Skip in the past is ignored, so it
         * expires by itself. */
        internal fun nextTrigger(alarm: Alarm, now: Calendar): Long? {
            val skipped = alarm.skippedTrigger
            if (skipped == null || skipped <= now.timeInMillis) return triggerAfter(alarm, now)
            return triggerAfter(alarm, (now.clone() as Calendar).apply { timeInMillis = skipped })
        }

        private fun triggerAfter(alarm: Alarm, now: Calendar): Long? {
            if (alarm.dateMillis != null) {
                val cal = now.clone() as Calendar
                cal.timeInMillis = alarm.dateMillis
                cal.set(Calendar.HOUR_OF_DAY, alarm.hour)
                cal.set(Calendar.MINUTE, alarm.minute)
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
                return cal.timeInMillis.takeIf { it > now.timeInMillis }
            }
            if (alarm.monthlyDay != null) {
                val day = alarm.monthlyDay
                val cal = now.clone() as Calendar
                cal.set(Calendar.DAY_OF_MONTH, 1)
                cal.set(Calendar.HOUR_OF_DAY, alarm.hour)
                cal.set(Calendar.MINUTE, alarm.minute)
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
                // Any valid day of month recurs within a year, so checking the
                // current month plus twelve more is sufficient.
                for (i in 0..12) {
                    if (day in 1..cal.getActualMaximum(Calendar.DAY_OF_MONTH)) {
                        val candidate = cal.clone() as Calendar
                        candidate.set(Calendar.DAY_OF_MONTH, day)
                        if (candidate.timeInMillis > now.timeInMillis) {
                            return candidate.timeInMillis
                        }
                    }
                    cal.add(Calendar.MONTH, 1)
                }
                return null
            }
            val cal = now.clone() as Calendar
            cal.set(Calendar.HOUR_OF_DAY, alarm.hour)
            cal.set(Calendar.MINUTE, alarm.minute)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            if (!alarm.isRepeating) {
                return if (cal.timeInMillis > now.timeInMillis) {
                    cal.timeInMillis
                } else {
                    cal.add(Calendar.DAY_OF_YEAR, 1)
                    cal.timeInMillis
                }
            }
            val days = alarm.repeatDays
            for (i in 0..7) {
                if (days.contains(cal.get(Calendar.DAY_OF_WEEK)) && cal.timeInMillis > now.timeInMillis) {
                    return cal.timeInMillis
                }
                cal.add(Calendar.DAY_OF_YEAR, 1)
            }
            return null
        }
    }

    private fun alarmPendingIntent(alarmId: Long, role: Int, isSnooze: Boolean): PendingIntent {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = ACTION_ALARM
            putExtra(EXTRA_ALARM_ID, alarmId)
            putExtra(EXTRA_IS_SNOOZE, isSnooze)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode(alarmId, role),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun upcomingPendingIntent(alarmId: Long): PendingIntent = PendingIntent.getBroadcast(
        context,
        requestCode(alarmId, ROLE_MAIN),
        Intent(context, AlarmReceiver::class.java)
            .setAction(ACTION_UPCOMING)
            .putExtra(EXTRA_ALARM_ID, alarmId),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun rescheduleAllPendingIntent(): PendingIntent {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = ACTION_RESCHEDULE_ALL
        }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_RESCHEDULE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
