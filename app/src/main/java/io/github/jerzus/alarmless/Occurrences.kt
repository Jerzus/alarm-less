package io.github.jerzus.alarmless

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import androidx.core.content.ContextCompat

/** One firing of an Alarm, from Ringing until Dismissed. Stored per alarm id
 * in [AlarmStore]; an entry exists exactly while the Occurrence is in progress. */
data class Occurrence(
    /** Wall-clock re-ring time, for display and boot recovery; null while Ringing. */
    val snoozedUntil: Long? = null,
    /** Snoozes the user asked for. */
    val snoozes: Int = 0,
    /** Snoozes the app applied itself. */
    val autoSnoozes: Int = 0,
    /** Set while the Dismiss Challenge is solved but the Wake Check is not
     * answered yet; `snoozedUntil` is then the next step's time. */
    val wakeCheck: WakeCheck? = null,
)

/** The two steps of a Wake Check: an Alarm with [Alarm.wakeCheck] whose
 * Dismiss Challenge was solved keeps its Occurrence until "I'm awake". */
enum class WakeCheck {
    /** Silent, until "Wake check after" minutes have passed. */
    WAITING,
    /** The Wake Check is on screen; no answer in time rings again. */
    SHOWN,
}

/**
 * The only code that starts or stops [RingtoneService], arms or cancels the
 * snooze alarm, and writes Occurrences. The alarm screen and the notification
 * actions both call in here, so Snooze and Dismiss behave the same from either.
 *
 * Invariant: while an Occurrence exists, a future wake-up for it (the snooze
 * PendingIntent) is armed in AlarmManager. Ringing included: the re-ring is
 * armed when Ringing starts, so a dead process cannot end an Occurrence.
 */
object Occurrences {

    private const val BRIDGE_LOCK_TIMEOUT_MS = 30_000L

    /** How long one Ringing lasts before it is Auto-snoozed. */
    const val RING_DURATION_MS = 5 * 60 * 1000L

    /** The unanswered ring that would be Auto-snooze number 10 logs MISSED instead. */
    const val MAX_AUTO_SNOOZES = 10

    /** Wake-up delay after a reboot for an Occurrence that was Ringing or is overdue. */
    const val BOOT_REARM_DELAY_MS = 15_000L

    /** How long an Alarm waits while another one is Ringing before it tries again. */
    const val WAIT_RETRY_MS = 60_000L

    /** Called by [AlarmReceiver] once a fire has passed its checks. Never
     * refuses to ring because state is missing. */
    fun ring(context: Context, alarm: Alarm, isSnooze: Boolean) {
        val store = AlarmStore(context)
        val existing = store.occurrence(alarm.id)
        if (store.occurrences().any { (id, o) -> id != alarm.id && o.snoozedUntil == null }) {
            return wait(context, alarm, existing)
        }
        if (isSnooze && existing?.wakeCheck == WakeCheck.WAITING) {
            val minutes = AlarmStore(context).wakeCheckAnswerMinutes()
            setWakeCheck(context, alarm, existing, WakeCheck.SHOWN, minutes, "Shown, $minutes min to answer")
            AlarmNotifier.postWakeCheck(context, alarm)
            return
        }
        var occurrence = existing ?: Occurrence()
        if (isSnooze && existing?.wakeCheck == WakeCheck.SHOWN) {
            // Not answered: back asleep. Ring again and use up one Snooze.
            occurrence = occurrence.copy(snoozes = occurrence.snoozes + 1)
            EventLog.log(context, EventType.WAKE_CHECK, alarm.id, alarm.label, "No answer")
        }
        if (isSnooze && existing != null && existing.snoozedUntil == null) {
            // Still Ringing at the re-ring: the service never reached its
            // timeout (process death), so this is the Auto-snooze it missed.
            if (existing.autoSnoozes + 1 >= MAX_AUTO_SNOOZES) {
                missed(context, alarm)
                return
            }
            occurrence = occurrence.copy(autoSnoozes = occurrence.autoSnoozes + 1)
            EventLog.log(context, EventType.AUTO_SNOOZED, alarm.id, alarm.label, "Still ringing")
        }
        // Ringing ends any Wake Check: the next Dismiss starts a new one.
        store.setOccurrence(alarm.id, occurrence.copy(snoozedUntil = null, wakeCheck = null))
        AlarmScheduler(context).scheduleSnooze(alarm, RING_DURATION_MS + store.snoozeMinutes() * 60_000L)

        AlarmNotifier.ensureChannel(context)
        // Keep the CPU awake while the full-screen intent is being shown.
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${context.packageName}:bridge")
            .acquire(BRIDGE_LOCK_TIMEOUT_MS)

        if (AlarmScheduler(context).canScheduleExact()) {
            startService(context, alarm)
        } else {
            postNotification(context, alarm)
        }
        // After the ring has started: the Upcoming Notification is over.
        AlarmNotifier.cancelUpcoming(context, alarm.id)
        AlarmNotifier.cancelWakeCheck(context, alarm.id)
    }

    /** Another Alarm is Ringing (one slot, one notification): this one waits
     * as a snoozed Occurrence. Waiting changes neither `snoozes` nor
     * `autoSnoozes`, so it never counts toward the Snooze Limit or MISSED. */
    // Retries every 60 s; could ring the waiting Alarm as
    // soon as the Ringing one is Snoozed or Dismissed.
    private fun wait(context: Context, alarm: Alarm, existing: Occurrence?) {
        AlarmScheduler(context).scheduleSnooze(alarm, WAIT_RETRY_MS)
        AlarmStore(context).setOccurrence(
            alarm.id,
            (existing ?: Occurrence()).copy(snoozedUntil = System.currentTimeMillis() + WAIT_RETRY_MS),
        )
        EventLog.log(context, EventType.DEFERRED, alarm.id, alarm.label, "Another alarm is ringing")
        AlarmNotifier.cancelUpcoming(context, alarm.id)
    }

    /** The alarm id of the Occurrence that is Ringing, or null. */
    fun ringing(context: Context): Long? =
        AlarmStore(context).occurrences().entries.firstOrNull { it.value.snoozedUntil == null }?.key

    /** The user swiped the Ringing notification away: on an unlocked phone it
     * was the only control, so post it again while still Ringing. */
    fun notificationDeleted(context: Context, alarmId: Long) {
        val store = AlarmStore(context)
        val occurrence = store.occurrence(alarmId) ?: return
        if (occurrence.snoozedUntil != null) return
        postNotification(context, store.get(alarmId) ?: return)
    }

    private fun postNotification(context: Context, alarm: Alarm) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(AlarmNotifier.NOTIFICATION_ID, AlarmNotifier.build(context, alarm))
    }

    /** Snoozes the user may still request in this Occurrence (Snooze Limit). */
    fun snoozesLeft(context: Context, alarmId: Long): Int {
        // A Timer has no Snooze; Auto-snooze still applies.
        if (alarmId == Timer.ID) return 0
        val store = AlarmStore(context)
        val used = store.occurrence(alarmId)?.snoozes ?: 0
        return (store.snoozeLimit() - used).coerceAtLeast(0)
    }

    /** Returns false, changing nothing, when no Snooze is left: the alarm keeps Ringing. */
    fun snooze(context: Context, alarmId: Long): Boolean {
        val store = AlarmStore(context)
        val alarm = store.get(alarmId) ?: return false
        if (snoozesLeft(context, alarmId) == 0) return false
        val minutes = store.snoozeMinutes()
        AlarmScheduler(context).scheduleSnooze(alarm, minutes * 60_000L)
        val occurrence = store.occurrence(alarmId) ?: Occurrence()
        store.setOccurrence(
            alarmId,
            occurrence.copy(
                snoozedUntil = System.currentTimeMillis() + minutes * 60_000L,
                snoozes = occurrence.snoozes + 1,
            ),
        )
        EventLog.log(context, EventType.SNOOZED, alarmId, alarm.label, "$minutes min")
        stopRinging(context)
        return true
    }

    /** Called by [RingtoneService] after [RING_DURATION_MS] with no response. */
    fun autoSnooze(context: Context, alarmId: Long) {
        val store = AlarmStore(context)
        val alarm = store.get(alarmId) ?: return stopRinging(context)
        // A missing entry still gets its re-ring: never end an Occurrence silently.
        val occurrence = store.occurrence(alarmId) ?: Occurrence()
        if (occurrence.autoSnoozes + 1 >= MAX_AUTO_SNOOZES) return missed(context, alarm)
        // Re-arm rather than trust the wake-up armed at ring start: same time
        // give or take the Handler's delay, and the invariant holds on its own.
        val minutes = store.snoozeMinutes()
        AlarmScheduler(context).scheduleSnooze(alarm, minutes * 60_000L)
        store.setOccurrence(
            alarmId,
            occurrence.copy(
                snoozedUntil = System.currentTimeMillis() + minutes * 60_000L,
                autoSnoozes = occurrence.autoSnoozes + 1,
            ),
        )
        EventLog.log(context, EventType.AUTO_SNOOZED, alarmId, alarm.label, "$minutes min")
        stopRinging(context)
    }

    /** Re-arms every Occurrence's wake-up. A reboot, an app update and a
     * force-stop all empty AlarmManager while the store keeps the
     * Occurrences, and a force-stopped app hears nothing until it is opened,
     * so [MainActivity] calls this on every start as well. Each keeps its
     * state and is armed at `snoozedUntil`, or 15 s from now if that has
     * passed. A Ringing one: after a boot its ring is gone, so 15 s; at app
     * start it rings on (the alarm screen restarts a ring the force-stop
     * killed), so its re-ring is armed as at ring start, never sooner. */
    fun rearm(context: Context, boot: Boolean) {
        val store = AlarmStore(context)
        val scheduler = AlarmScheduler(context)
        val now = System.currentTimeMillis()
        for ((alarmId, occurrence) in store.occurrences()) {
            val alarm = store.get(alarmId)
            if (alarm == null) {
                store.removeOccurrence(alarmId)
                continue
            }
            val until = occurrence.snoozedUntil
            val delay = when {
                until == null && !boot -> RING_DURATION_MS + store.snoozeMinutes() * 60_000L
                until == null || until - now < BOOT_REARM_DELAY_MS -> BOOT_REARM_DELAY_MS
                else -> until - now
            }
            scheduler.scheduleSnooze(alarm, delay)
        }
    }

    /** Ten unanswered rings: give up on this Occurrence. The next trigger of a
     * repeating Alarm was armed at fire time and is untouched. */
    private fun missed(context: Context, alarm: Alarm) {
        AlarmStore(context).removeOccurrence(alarm.id)
        AlarmScheduler(context).cancelSnooze(alarm.id)
        EventLog.log(context, EventType.MISSED, alarm.id, alarm.label, "No response")
        stopRinging(context)
    }

    /** The Dismiss Challenge was solved. [alarmId] may be -1 (a dismiss
     * broadcast without an id): ringing still stops. An Alarm with a Wake
     * Check keeps its Occurrence until "I'm awake" ([awake]). */
    fun dismiss(context: Context, alarmId: Long) {
        val store = AlarmStore(context)
        val alarm = if (alarmId >= 0) store.get(alarmId) else null
        val occurrence = store.occurrence(alarmId)
        if (alarm != null && alarm.wakeCheck && occurrence != null) {
            // A Dismiss during the Wake Check (a second tap on a stale
            // notification) changes nothing: only "I'm awake" ends it.
            if (occurrence.wakeCheck != null) return
            val minutes = store.wakeCheckDelayMinutes()
            setWakeCheck(context, alarm, occurrence, WakeCheck.WAITING, minutes, "In $minutes min")
            if (occurrence.snoozedUntil == null) stopRinging(context)
            return
        }
        dismissed(context, alarm, alarmId)
    }

    /** "I'm awake" on the Wake Check: Dismisses. False, changing nothing,
     * unless the Wake Check is shown (it rings again by then, or never was). */
    fun awake(context: Context, alarmId: Long): Boolean {
        val store = AlarmStore(context)
        if (store.occurrence(alarmId)?.wakeCheck != WakeCheck.SHOWN) return false
        dismissed(context, store.get(alarmId), alarmId)
        return true
    }

    /** Moves the Occurrence to [step] for [minutes]; its wake-up is armed for
     * then, so the re-ring invariant holds through the Wake Check. */
    private fun setWakeCheck(context: Context, alarm: Alarm, occurrence: Occurrence, step: WakeCheck, minutes: Int, details: String) {
        AlarmScheduler(context).scheduleSnooze(alarm, minutes * 60_000L)
        AlarmStore(context).setOccurrence(
            alarm.id,
            occurrence.copy(snoozedUntil = System.currentTimeMillis() + minutes * 60_000L, wakeCheck = step),
        )
        EventLog.log(context, EventType.WAKE_CHECK, alarm.id, alarm.label, details)
    }

    private fun dismissed(context: Context, alarm: Alarm?, alarmId: Long) {
        val store = AlarmStore(context)
        val scheduler = AlarmScheduler(context)
        // Dismiss ends this Occurrence, not the series: cancel() below also
        // clears tomorrow's main (armed at fire time). Compute up front
        // whether there is a next trigger so the DISMISSED row records it.
        val reArms = alarm != null && alarm.enabled && scheduler.nextTrigger(alarm) != null
        if (alarm != null) scheduler.cancel(alarm, "Dismiss")
        store.removeOccurrence(alarmId)
        EventLog.log(
            context, EventType.DISMISSED, alarmId.takeIf { it >= 0 }, alarm?.label,
            "Re-armed".takeIf { reArms },
        )
        stopRinging(context)
        AlarmNotifier.cancelWakeCheck(context, alarmId)
        // No-op for disabled/deleted one-shots (nextTrigger null).
        if (reArms) scheduler.schedule(alarm!!)
    }

    /** Ends the Occurrence without a Dismiss: the Alarm was deleted, Disabled,
     * edited, imported over or removed as inactive. */
    fun end(context: Context, alarmId: Long) {
        val store = AlarmStore(context)
        AlarmScheduler(context).cancelSnooze(alarmId)
        AlarmNotifier.cancelWakeCheck(context, alarmId)
        val occurrence = store.occurrence(alarmId) ?: return
        store.removeOccurrence(alarmId)
        if (occurrence.snoozedUntil == null) stopRinging(context)
    }

    /** The alarm screen also starts the service: a no-op when it already rings. */
    fun startService(context: Context, alarm: Alarm) {
        ContextCompat.startForegroundService(context, RingtoneService.intent(context, alarm))
    }

    /** Test Ring: the real sound, vibration and notification for [alarm] as
     * edited, saved or not. It belongs to no Occurrence, so nothing is
     * stored or armed; it stops by itself after [RING_DURATION_MS]. Refused
     * (false) while an Alarm is Ringing; a real Alarm firing during it takes
     * over (see [RingtoneService]). The caller opens the alarm screen. */
    fun testRing(context: Context, alarm: Alarm): Boolean {
        if (ringing(context) != null) return false
        EventLog.log(context, EventType.TEST, alarm.id.takeIf { it > 0 }, alarm.label, alarm.challenge.title)
        ContextCompat.startForegroundService(context, RingtoneService.testIntent(context, alarm))
        return true
    }

    /** The Test Ring's challenge was completed or its screen left. Leaves a
     * real Alarm that took over Ringing. */
    fun stopTestRing(context: Context) {
        if (ringing(context) == null) stopRinging(context)
    }

    /** Quiet while solving: a typed Dismiss Challenge was touched or typed in,
     * so the Ringing goes silent for [RingtoneService.QUIET_MS]. */
    fun quiet(context: Context) {
        context.startService(Intent(context, RingtoneService::class.java).setAction(RingtoneService.ACTION_QUIET))
    }

    private fun stopRinging(context: Context) {
        context.stopService(Intent(context, RingtoneService::class.java))
        AlarmNotifier.cancel(context)
    }
}
