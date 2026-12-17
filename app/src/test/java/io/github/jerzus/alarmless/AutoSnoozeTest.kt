package io.github.jerzus.alarmless

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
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

/** The re-ring invariant, checked after every step of the Occurrence tests:
 * while an Occurrence exists, a future wake-up for it is armed. */
internal fun assertInvariant(context: Context) {
    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    val now = SystemClock.elapsedRealtime()
    for (id in AlarmStore(context).occurrences().keys) {
        val armed = shadowOf(alarmManager).scheduledAlarms.filter {
            val intent = shadowOf(it.operation).savedIntent
            intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1) == id &&
                intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false) &&
                it.triggerAtMs > now
        }
        assertEquals("Occurrence $id has no future wake-up", 1, armed.size)
    }
}

/** Auto-snooze, MISSED after ten unanswered rings, boot recovery, and the
 * invariant: while an Occurrence exists, a future wake-up for it is armed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AutoSnoozeTest {

    private lateinit var context: Application
    private lateinit var store: AlarmStore

    private val alarmManager
        get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private val alarm = Alarm(1, 8, 0, label = "Morning", repeatDays = setOf(Calendar.MONDAY),
        ringtone = RingtoneService.RINGTONE_SILENT)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        store = AlarmStore(context)
        AlarmReceiver.resetForTest()
        context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { EventLog.clear(context) }
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }
        drainServices()
        store.save(alarm)
        // Exact alarms granted, as on the phone: ring starts the service.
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

    private fun reRings() = shadowOf(alarmManager).scheduledAlarms.filter {
        val intent = shadowOf(it.operation).savedIntent
        intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1) == alarm.id &&
            intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false)
    }

    private fun reRing() = reRings().single()

    private fun assertInvariant() = assertInvariant(context)

    /** A main fire through the receiver, as AlarmManager delivers it. */
    private fun fireMain() {
        AlarmReceiver.resetForTest()
        AlarmReceiver().onReceive(
            context,
            Intent(context, AlarmReceiver::class.java)
                .setAction(AlarmScheduler.ACTION_ALARM)
                .putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
                .putExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false),
        )
        idle()
        assertInvariant()
    }

    /** Deliver the armed re-ring: move the clock to it and send its intent. */
    private fun fireReRing() {
        val pending = reRing()
        shadowOf(Looper.getMainLooper()).idleFor(
            Duration.ofMillis(pending.triggerAtMs - SystemClock.elapsedRealtime()),
        )
        AlarmReceiver.resetForTest()
        AlarmReceiver().onReceive(context, shadowOf(pending.operation).savedIntent)
        idle()
        assertInvariant()
    }

    /** Run the real service for one full unanswered ring. */
    private fun ringUnanswered() {
        val service = Robolectric.buildService(RingtoneService::class.java, RingtoneService.intent(context, alarm))
            .create().startCommand(0, 1)
        // The alarm screen starting it again must not add a second timeout.
        service.startCommand(0, 2)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(Occurrences.RING_DURATION_MS))
        service.destroy()
        assertInvariant()
    }

    private fun awaitEvent(type: EventType): AlarmEvent {
        repeat(50) {
            runBlocking { EventLog.getAll(context) }.firstOrNull { it.type == type }?.let { return it }
            Thread.sleep(20)
        }
        throw AssertionError("event $type never appeared in the log")
    }

    @Test
    fun ringArmsReRingAtRingDurationPlusSnooze() {
        val start = SystemClock.elapsedRealtime()
        fireMain()
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, reRing().type)
        assertEquals(start + Occurrences.RING_DURATION_MS + 5 * 60_000L, reRing().triggerAtMs)
    }

    @Test
    fun unansweredRingIsAutoSnoozedAndRingsAgainAtArmedTime() {
        fireMain()
        val armedAtStart = reRing().triggerAtMs
        drainServices()

        ringUnanswered()

        assertEquals(RingtoneService::class.java.name, shadowOf(context).nextStoppedService?.component?.className)
        val occurrence = store.occurrence(alarm.id)!!
        assertEquals(1, occurrence.autoSnoozes)
        assertEquals(0, occurrence.snoozes)
        assertNotNull(occurrence.snoozedUntil)
        assertEquals(armedAtStart, reRing().triggerAtMs)
        assertEquals("5 min", awaitEvent(EventType.AUTO_SNOOZED).details)

        drainServices()
        fireReRing()
        assertEquals(RingtoneService::class.java.name, shadowOf(context).nextStartedService?.component?.className)
        assertNull(store.occurrence(alarm.id)!!.snoozedUntil)
    }

    @Test
    fun tenthUnansweredRingLogsMissedAndLeavesNothingArmedForIt() {
        fireMain()
        ringUnanswered()
        repeat(Occurrences.MAX_AUTO_SNOOZES - 2) {
            fireReRing()
            ringUnanswered()
        }
        assertEquals(Occurrences.MAX_AUTO_SNOOZES - 1, store.occurrence(alarm.id)!!.autoSnoozes)
        fireReRing()
        drainServices()

        ringUnanswered() // the tenth

        assertNull(store.occurrence(alarm.id))
        assertTrue(reRings().isEmpty())
        assertEquals(RingtoneService::class.java.name, shadowOf(context).nextStoppedService?.component?.className)
        val missed = awaitEvent(EventType.MISSED)
        assertEquals(alarm.id, missed.alarmId)
        assertEquals("No response", missed.details)
        // Next Monday's main, armed at fire time, is untouched.
        assertEquals(1, shadowOf(alarmManager).scheduledAlarms.count { shadowOf(it.operation).savedIntent.action == AlarmScheduler.ACTION_ALARM && it.type == AlarmManager.RTC_WAKEUP })
    }

    @Test
    fun reRingWhileStillRingingCountsAsAutoSnoozeAndRings() {
        fireMain()
        drainServices()
        // The process died mid-ring: no timeout ran, the armed re-ring fires.
        fireReRing()
        val occurrence = store.occurrence(alarm.id)!!
        assertEquals(1, occurrence.autoSnoozes)
        assertEquals(0, occurrence.snoozes)
        assertNull(occurrence.snoozedUntil)
        assertEquals(RingtoneService::class.java.name, shadowOf(context).nextStartedService?.component?.className)
        assertEquals(alarm.id, awaitEvent(EventType.AUTO_SNOOZED).alarmId)
    }

    @Test
    fun userSnoozeAndDismissKeepTheInvariant() {
        fireMain()
        Occurrences.snooze(context, alarm.id)
        assertInvariant()
        assertEquals(1, store.occurrence(alarm.id)!!.snoozes)
        fireReRing()
        assertEquals(0, store.occurrence(alarm.id)!!.autoSnoozes)
        Occurrences.dismiss(context, alarm.id)
        assertNull(store.occurrence(alarm.id))
        assertTrue(reRings().isEmpty())
    }

    private fun boot() {
        BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        idle()
        assertInvariant()
    }

    private fun assertReRingIn(expectedMs: Long) {
        val delay = reRing().triggerAtMs - SystemClock.elapsedRealtime()
        assertTrue("re-ring in $delay ms, expected ~$expectedMs", delay in expectedMs - 2_000L..expectedMs + 2_000L)
    }

    @Test
    fun bootRearmsSnoozedOccurrenceAtSnoozedUntil() {
        store.setOccurrence(alarm.id, Occurrence(snoozedUntil = System.currentTimeMillis() + 7 * 60_000L, snoozes = 1))
        boot()
        assertReRingIn(7 * 60_000L)
    }

    @Test
    fun bootRearmsRingingOccurrenceInFifteenSeconds() {
        store.setOccurrence(alarm.id, Occurrence())
        boot()
        assertReRingIn(Occurrences.BOOT_REARM_DELAY_MS)
    }

    @Test
    fun bootRearmsOverdueOccurrenceInFifteenSeconds() {
        store.setOccurrence(alarm.id, Occurrence(snoozedUntil = System.currentTimeMillis() - 60_000L))
        boot()
        assertReRingIn(Occurrences.BOOT_REARM_DELAY_MS)
    }

    /** After a force-stop (AlarmManager emptied, the store kept) the app is
     * opened again: it re-arms what boot re-arms. */
    private fun appStart() {
        Robolectric.buildActivity(MainActivity::class.java, Intent()).setup()
        idle()
        assertInvariant()
    }

    @Test
    fun appStartRearmsSnoozedOccurrenceAtSnoozedUntil() {
        store.setOccurrence(alarm.id, Occurrence(snoozedUntil = System.currentTimeMillis() + 7 * 60_000L, snoozes = 1))
        appStart()
        assertReRingIn(7 * 60_000L)
    }

    @Test
    fun appStartRearmsOverdueOccurrenceInFifteenSeconds() {
        store.setOccurrence(alarm.id, Occurrence(snoozedUntil = System.currentTimeMillis() - 60_000L))
        appStart()
        assertReRingIn(Occurrences.BOOT_REARM_DELAY_MS)
    }

    @Test
    fun appStartDuringARingArmsItsReRingAsAtRingStart() {
        fireMain()
        alarmManager.cancel(reRing().operation!!)

        appStart()

        // Not 15 s: that would count an Auto-snooze on every app start during a ring.
        assertReRingIn(Occurrences.RING_DURATION_MS + store.snoozeMinutes() * 60_000L)
        assertEquals(0, store.occurrence(alarm.id)!!.autoSnoozes)
    }

    @Test
    fun bootDropsOccurrenceOfDeletedAlarm() {
        store.setOccurrence(alarm.id, Occurrence())
        store.delete(alarm.id)
        boot()
        assertNull(store.occurrence(alarm.id))
        assertTrue(reRings().isEmpty())
    }
}
