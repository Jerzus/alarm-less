package io.github.jerzus.alarmless

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // A clock, timezone or 12/24-hour change redraws the widgets' times.
        Widgets.refresh(context)
        val store = AlarmStore(context)
        val bootCount = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        when (intent.action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            -> {
                // One boot sends both (LOCKED_ before the first unlock). The second
                // has nothing to add, and re-arming again would move a Ringing
                // Occurrence's re-ring (see Occurrences.rearm).
                if (bootCount >= 0 && bootCount == store.handledBoot()) return
                val locked = intent.action == Intent.ACTION_LOCKED_BOOT_COMPLETED
                EventLog.log(context, EventType.BOOT_COMPLETED, details = if (locked) "Locked" else null)
            }
            Intent.ACTION_MY_PACKAGE_REPLACED,
            -> EventLog.log(context, EventType.BOOT_COMPLETED)
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            -> EventLog.log(context, EventType.TIMEZONE_CHANGED)
            else -> return
        }
        val scheduler = AlarmScheduler(context)
        val boot = intent.action != Intent.ACTION_TIME_CHANGED &&
            intent.action != Intent.ACTION_TIMEZONE_CHANGED
        val reason = if (boot) "Boot" else "Time change"
        for (alarm in store.all()) {
            if (boot) {
                // Boot wipes AlarmManager (and the elapsed clock resets), so drop everything.
                scheduler.cancel(alarm, reason)
            } else {
                // Clock jump: re-anchor wall-clock mains only; an active snooze is
                // elapsed-based and survives untouched.
                scheduler.cancelMain(alarm, reason)
            }
            if (scheduler.isExpiredDateAlarm(alarm)) {
                store.save(alarm.copy(enabled = false))
                EventLog.log(context, EventType.DISABLED, alarm.id, alarm.label, "Will never ring")
            } else if (alarm.enabled) {
                scheduler.schedule(alarm)
            }
        }
        // Every Occurrence in progress gets its wake-up back (see Occurrences).
        if (boot) Occurrences.rearm(context, boot = true)
        if (boot) Timers.rearm(context)
        scheduler.schedulePeriodicReschedule()
        store.setClockCalibration(SystemClock.elapsedRealtime(), System.currentTimeMillis())
        // Last, so a boot that failed part-way is handled again by the next broadcast.
        if (intent.action == Intent.ACTION_LOCKED_BOOT_COMPLETED || intent.action == Intent.ACTION_BOOT_COMPLETED) {
            store.setHandledBoot(bootCount)
        }
    }
}
