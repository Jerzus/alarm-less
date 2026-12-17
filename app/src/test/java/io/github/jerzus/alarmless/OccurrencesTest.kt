package io.github.jerzus.alarmless

import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Calendar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OccurrencesTest {

    private lateinit var context: Application
    private lateinit var store: AlarmStore

    private val alarmManager
        get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private val notificationManager
        get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        store = AlarmStore(context)
        reset()
    }

    private fun reset() {
        AlarmReceiver.resetForTest()
        context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { EventLog.clear(context) }
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }
        notificationManager.cancelAll()
        while (shadowOf(context).nextStoppedService != null) Unit
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun broadcast(action: String, alarmId: Long, snooze: Boolean = false) {
        AlarmReceiver().onReceive(
            context,
            Intent(context, AlarmReceiver::class.java)
                .setAction(action)
                .putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)
                .putExtra(AlarmScheduler.EXTRA_IS_SNOOZE, snooze),
        )
        idle()
    }

    private fun ring(alarmId: Long) = broadcast(AlarmScheduler.ACTION_ALARM, alarmId)

    /** The event log writes on Dispatchers.IO: wait until [type] has landed
     * and no further rows arrive. */
    private fun settledLog(type: EventType): List<AlarmEvent> {
        var last = emptyList<AlarmEvent>()
        repeat(100) {
            val now = runBlocking { EventLog.getAll(context) }
            if (now.any { it.type == type } && now.size == last.size) return now
            last = now
            Thread.sleep(30)
        }
        throw AssertionError("event $type never settled in the log")
    }

    @Test
    fun ringCreatesOccurrence_snoozeCountsIt_dismissRemovesIt() {
        store.save(Alarm(1, 8, 0, repeatDays = setOf(Calendar.MONDAY)))
        ring(1)
        assertEquals(Occurrence(), store.occurrence(1))

        val before = System.currentTimeMillis()
        broadcast(AlarmScheduler.ACTION_SNOOZE, 1)
        val snoozed = store.occurrence(1)!!
        assertEquals(1, snoozed.snoozes)
        assertTrue(snoozed.snoozedUntil!! >= before + 5 * 60_000L)

        broadcast(AlarmScheduler.ACTION_DISMISS, 1)
        assertNull(store.occurrence(1))
    }

    @Test
    fun ringOfSnoozedOccurrenceClearsSnoozedUntilAndKeepsCount() {
        store.save(Alarm(1, 8, 0, repeatDays = setOf(Calendar.MONDAY)))
        ring(1)
        broadcast(AlarmScheduler.ACTION_SNOOZE, 1)
        broadcast(AlarmScheduler.ACTION_ALARM, 1, snooze = true)
        assertEquals(Occurrence(snoozedUntil = null, snoozes = 1), store.occurrence(1))
    }

    /** Store, event log and AlarmManager after ring + [action], taken either
     * from the alarm screen or from the notification action. */
    private fun stateAfter(action: String, fromScreen: Boolean): String {
        reset()
        store.save(Alarm(1, 8, 0, label = "Morning", repeatDays = setOf(Calendar.MONDAY)))
        ring(1)
        if (fromScreen) {
            val activity = Robolectric.buildActivity(
                AlarmActivity::class.java,
                AlarmActivity.intent(context, 1L),
            ).setup().get()
            if (action == AlarmScheduler.ACTION_SNOOZE) {
                hold(activity.findViewById(R.id.snooze))
            } else {
                activity.findViewById<android.widget.Button>(R.id.dismiss).performClick()
            }
            idle()
        } else {
            broadcast(action, 1)
        }
        val last = if (action == AlarmScheduler.ACTION_SNOOZE) EventType.SNOOZED else EventType.DISMISSED
        val log = settledLog(last).map { "${it.type}|${it.alarmId}|${it.label}|${it.details}" }.sorted()
        val armed = shadowOf(alarmManager).scheduledAlarms.map {
            val intent = shadowOf(it.operation).savedIntent
            "${it.type}|${it.triggerAtMs}|${intent.action}|" +
                "${intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1)}|" +
                "${intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false)}"
        }.sorted()
        // The shadow wall clock keeps running: compare snoozedUntil in whole minutes from now.
        val occurrences = store.occurrences().mapValues { (_, o) ->
            o.copy(snoozedUntil = o.snoozedUntil?.let { (it - System.currentTimeMillis() + 30_000L) / 60_000L })
        }
        return "alarms=${store.all()}\noccurrences=$occurrences\nlog=$log\narmed=$armed\n" +
            "notifications=${notificationManager.activeNotifications.size}"
    }

    @Test
    fun snoozeAndDismissLeaveSameStateFromScreenAndNotification() {
        for (action in listOf(AlarmScheduler.ACTION_SNOOZE, AlarmScheduler.ACTION_DISMISS)) {
            assertEquals(action, stateAfter(action, fromScreen = true), stateAfter(action, fromScreen = false))
        }
    }

    /** `end` is still the safety net behind edit, import and remove inactive
     * (all refused during an Occurrence, see OccurrenceLockTest). */
    @Test
    fun endOfRingingOccurrenceStopsRinging() {
        store.save(Alarm(1, 8, 0, repeatDays = setOf(Calendar.MONDAY)))
        ring(1)
        notificationManager.notify(AlarmNotifier.NOTIFICATION_ID, AlarmNotifier.build(context, store.get(1)!!))
        Occurrences.end(context, 1)
        val stopped = shadowOf(context).nextStoppedService
        assertNotNull("RingtoneService was not stopped", stopped)
        assertEquals(RingtoneService::class.java.name, stopped!!.component?.className)
        assertTrue(notificationManager.activeNotifications.isEmpty())
        assertNull(store.occurrence(1))
    }

    @Test
    fun endOfSnoozedOccurrenceCancelsSnoozeAndLeavesOtherRingingAlone() {
        store.save(Alarm(1, 8, 0, repeatDays = setOf(Calendar.MONDAY)))
        ring(1)
        broadcast(AlarmScheduler.ACTION_SNOOZE, 1)
        while (shadowOf(context).nextStoppedService != null) Unit
        Occurrences.end(context, 1)
        assertNull(store.occurrence(1))
        assertNull(shadowOf(context).nextStoppedService)
        assertTrue(
            shadowOf(alarmManager).scheduledAlarms.none {
                shadowOf(it.operation).savedIntent.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false)
            },
        )
    }
}
