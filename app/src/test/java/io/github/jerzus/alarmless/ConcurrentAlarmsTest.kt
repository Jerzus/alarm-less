package io.github.jerzus.alarmless

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.runBlocking
import org.junit.After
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
import org.robolectric.shadows.ShadowAlarmManager
import java.time.Duration
import java.util.Calendar

/** An Alarm that fires while another is Ringing waits its turn. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConcurrentAlarmsTest {

    private lateinit var context: Application
    private lateinit var store: AlarmStore

    private val alarmManager
        get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    // Same minute; both repeating, so each main fire re-arms next Monday.
    private val first = Alarm(1, 8, 0, label = "First", repeatDays = setOf(Calendar.MONDAY),
        ringtone = RingtoneService.RINGTONE_SILENT)
    private val second = Alarm(2, 8, 0, label = "Second", repeatDays = setOf(Calendar.MONDAY),
        ringtone = RingtoneService.RINGTONE_SILENT)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        store = AlarmStore(context)
        context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { EventLog.clear(context) }
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }
        drainServices()
        store.save(first)
        store.save(second)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
    }

    @After
    fun tearDown() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
    }

    private fun drainServices() {
        while (shadowOf(context).nextStoppedService != null) Unit
        while (shadowOf(context).nextStartedService != null) Unit
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun deliver(intent: Intent) {
        AlarmReceiver.resetForTest()
        AlarmReceiver().onReceive(context, intent)
        idle()
        assertInvariant(context)
    }

    private fun fireMain(alarm: Alarm) = deliver(
        Intent(context, AlarmReceiver::class.java)
            .setAction(AlarmScheduler.ACTION_ALARM)
            .putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            .putExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false),
    )

    private fun reRing(alarm: Alarm) = shadowOf(alarmManager).scheduledAlarms.single {
        val intent = shadowOf(it.operation).savedIntent
        intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1) == alarm.id &&
            intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false)
    }

    /** Move the clock to [alarm]'s armed wake-up and deliver it. */
    private fun fireReRing(alarm: Alarm) {
        val pending = reRing(alarm)
        shadowOf(Looper.getMainLooper()).idleFor(
            Duration.ofMillis(pending.triggerAtMs - SystemClock.elapsedRealtime()),
        )
        deliver(shadowOf(pending.operation).savedIntent)
    }

    private fun startedServiceIds() = generateSequence { shadowOf(context).nextStartedService }
        .filter { it.component?.className == RingtoneService::class.java.name }
        .map { it.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1) }
        .toList()

    private fun settledLog(): List<AlarmEvent> {
        var last = emptyList<AlarmEvent>()
        repeat(100) {
            val now = runBlocking { EventLog.getAll(context) }
            if (now.isNotEmpty() && now.size == last.size) return now
            last = now
            Thread.sleep(30)
        }
        throw AssertionError("event log never settled")
    }

    private fun deferred(alarm: Alarm) =
        settledLog().count { it.type == EventType.DEFERRED && it.alarmId == alarm.id }

    private fun assertWaiting(alarm: Alarm) {
        val occurrence = store.occurrence(alarm.id)!!
        assertNotNull("waits as a snoozed Occurrence", occurrence.snoozedUntil)
        assertEquals(0, occurrence.snoozes)
        assertEquals(0, occurrence.autoSnoozes)
    }

    /** Both fire in the same minute: the first rings, the second waits. */
    private fun bothFire() {
        fireMain(first)
        fireMain(second)
        assertEquals(listOf(first.id), startedServiceIds())
        assertNull(store.occurrence(first.id)!!.snoozedUntil)
        assertWaiting(second)
        assertEquals(1, deferred(second))
        // Fire-time work still happened for the waiting Alarm.
        val log = settledLog()
        assertTrue(log.any { it.type == EventType.FIRED && it.alarmId == second.id && it.details == "Alarm" })
        assertTrue(log.any { it.type == EventType.SCHEDULED && it.alarmId == second.id })
    }

    /** The second's next try is within 60 s; it then rings as itself. */
    private fun secondRingsWithinAMinute() {
        val wait = reRing(second).triggerAtMs - SystemClock.elapsedRealtime()
        assertTrue("next try in $wait ms", wait in 1..Occurrences.WAIT_RETRY_MS)
        drainServices()
        fireReRing(second)
        assertEquals(listOf(second.id), startedServiceIds())
        assertNull(store.occurrence(second.id)!!.snoozedUntil)

        val service = Robolectric.buildService(RingtoneService::class.java, RingtoneService.intent(context, second))
            .create().startCommand(0, 1).get()
        val notification = shadowOf(service).lastForegroundNotification
        assertEquals("Second", notification.extras.getString(android.app.Notification.EXTRA_TEXT))
    }

    @Test
    fun secondRingsAfterTheFirstIsDismissed() {
        bothFire()
        Occurrences.dismiss(context, first.id)
        assertInvariant(context)
        secondRingsWithinAMinute()
    }

    @Test
    fun secondRingsAfterTheFirstIsSnoozed() {
        bothFire()
        Occurrences.snooze(context, first.id)
        assertInvariant(context)
        secondRingsWithinAMinute()

        // The first's snooze ends while the second rings: now the first waits.
        drainServices()
        fireReRing(first)
        assertTrue(startedServiceIds().isEmpty())
        val occurrence = store.occurrence(first.id)!!
        assertNotNull(occurrence.snoozedUntil)
        assertEquals(1, occurrence.snoozes)
        assertEquals(0, occurrence.autoSnoozes)
        assertEquals(1, deferred(first))
    }

    @Test
    fun waitingFiveMinutesLeavesCountersAtZero() {
        bothFire()
        repeat(5) { fireReRing(second) }
        assertWaiting(second)
        assertEquals(6, deferred(second))
        assertNull(store.occurrence(first.id)!!.snoozedUntil)
        assertTrue(settledLog().none { it.type == EventType.AUTO_SNOOZED || it.type == EventType.MISSED })
    }
}
