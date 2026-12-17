package io.github.jerzus.alarmless

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import java.util.TimeZone

class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            AlarmScheduler.ACTION_SNOOZE -> Occurrences.snooze(context, alarmId(intent))
            AlarmScheduler.ACTION_DISMISS -> Occurrences.dismiss(context, alarmId(intent))
            AlarmScheduler.ACTION_AWAKE -> Occurrences.awake(context, alarmId(intent))
            AlarmScheduler.ACTION_NOTIFICATION_DELETED -> Occurrences.notificationDeleted(context, alarmId(intent))
            AlarmScheduler.ACTION_ALARM -> handleAlarm(context, intent)
            AlarmScheduler.ACTION_RESCHEDULE_ALL -> handleRescheduleAll(context)
            AlarmScheduler.ACTION_UPCOMING -> AlarmScheduler(context).upcoming(alarmId(intent))
            AlarmScheduler.ACTION_SKIP -> AlarmScheduler(context).skip(alarmId(intent))
            AlarmScheduler.ACTION_UNDO_SKIP -> AlarmScheduler(context).undoSkip(alarmId(intent))
        }
    }

    private fun alarmId(intent: Intent): Long =
        intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1)

    private fun handleRescheduleAll(context: Context) {
        // Watchdog runs on every periodic tick, including the "No change"
        // path below — a missed fire must surface even when the clock is fine.
        MissedAlarmWatchdog.checkAsync(context, MissedAlarmWatchdog.snapshot(context))
        val store = AlarmStore(context)
        val current = TimeZone.getDefault().id
        val timezoneChanged = current != store.timeZoneId()
        val clockJumped = clockJumped(store)
        if (!timezoneChanged && !clockJumped) {
            EventLog.log(context, EventType.PERIODIC_CHECK, details = "No change")
            return
        }
        EventLog.log(context, EventType.PERIODIC_CHECK, details = "Rescheduling")
        val scheduler = AlarmScheduler(context)
        for (alarm in store.all()) {
            scheduler.cancelMain(alarm, "Reschedule")
            if (alarm.enabled) scheduler.schedule(alarm)
        }
        store.setTimeZoneId(current)
        store.setClockCalibration(SystemClock.elapsedRealtime(), System.currentTimeMillis())
    }

    private fun clockJumped(store: AlarmStore): Boolean {
        val calib = store.clockCalibration() ?: return true
        return AlarmScheduler.clockJumped(
            calibElapsed = calib.first,
            calibWall = calib.second,
            nowElapsed = SystemClock.elapsedRealtime(),
            nowWall = System.currentTimeMillis(),
        )
    }

    private fun handleAlarm(context: Context, intent: Intent) {
        val id = alarmId(intent)
        if (id < 0) return

        val isSnooze = intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false)
        // AlarmManager can redeliver the same broadcast; ignore
        // repeats inside the delivery window so an alarm never rings twice.
        if (isDuplicateDelivery(id, isSnooze)) return
        val store = AlarmStore(context)
        val alarm = store.get(id) ?: return
        if (!alarm.enabled && !isSnooze) return

        val timer = id == Timer.ID
        EventLog.log(context, EventType.FIRED, id, alarm.label, if (isSnooze) "Snooze" else if (timer) "Timer" else "Alarm")

        if (!isSnooze && timer) {
            // The Timer is over; what is left is its Occurrence.
            store.setTimerEnd(null)
            Timers.cancelNotification(context)
        } else if (!isSnooze) {
            // Date wins over repeat (matches nextTrigger/formatter/fromJson):
            // a date alarm is a one-shot even if stale repeat flags slipped
            // through in memory. The stored copy is stripped so the illegal
            // combo cannot resurface.
            if (alarm.dateMillis == null && alarm.isRepeating) {
                AlarmScheduler(context).schedule(alarm)
            } else {
                store.save(alarm.copy(enabled = false, repeatDays = emptySet(), monthlyDay = null))
            }
        }

        Occurrences.ring(context, alarm, isSnooze)
    }

    companion object {
        // Duplicate-delivery window: redelivered
        // broadcasts for the same (alarm, snooze) pair inside it are dropped.
        internal const val DUPLICATE_DELIVERY_WINDOW_MS = 30_000L
        @Volatile private var lastDeliveryKey: String? = null
        @Volatile private var lastDeliveryTime: Long = 0L

        @Synchronized
        internal fun isDuplicateDelivery(alarmId: Long, isSnooze: Boolean): Boolean {
            val key = "$alarmId:$isSnooze"
            val now = System.currentTimeMillis()
            if (key == lastDeliveryKey && now - lastDeliveryTime < DUPLICATE_DELIVERY_WINDOW_MS) {
                return true
            }
            lastDeliveryKey = key
            lastDeliveryTime = now
            return false
        }

        /** Test hook so Robolectric tests stay independent. */
        internal fun resetForTest() {
            lastDeliveryKey = null
            lastDeliveryTime = 0L
        }
    }
}
