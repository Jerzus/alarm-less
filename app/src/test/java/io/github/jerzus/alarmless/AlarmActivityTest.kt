package io.github.jerzus.alarmless

import android.app.AlarmManager
import android.content.Context
import android.os.Looper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlarmActivityTest {

    private lateinit var context: Context
    private lateinit var store: AlarmStore

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        store = AlarmStore(context)
        context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { EventLog.clear(context) }
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        shadowOf(alarmManager).scheduledAlarms.forEach { alarmManager.cancel(it.operation!!) }
        // Alarm 1 is Ringing: the screen only acts on an Occurrence in progress.
        store.setOccurrence(1, Occurrence())
    }

    private val alarmManager
        get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private fun scheduledSnoozes() =
        shadowOf(alarmManager).scheduledAlarms.filter {
            val saved = shadowOf(it.operation).savedIntent
            saved?.action == AlarmScheduler.ACTION_ALARM &&
                saved.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false)
        }

    private fun awaitEvent(type: EventType): AlarmEvent {
        repeat(50) {
            val events = runBlocking { EventLog.getAll(context) }
            events.firstOrNull { it.type == type }?.let { return it }
            Thread.sleep(20)
        }
        throw AssertionError("event $type never appeared in the log")
    }

    private fun assertDefaultSnoozeArmed() {
        // Default snooze is 5 min (prefs cleared in setUp).
        val before = android.os.SystemClock.elapsedRealtime()
        val snooze = scheduledSnoozes().single()
        val after = android.os.SystemClock.elapsedRealtime()
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, snooze.type)
        assertTrue(snooze.triggerAtMs in before + 5 * 60_000L..after + 5 * 60_000L)
    }

    @Test
    fun missingAlarmFinishesImmediately() {
        val controller = Robolectric.buildActivity(
            AlarmActivity::class.java,
            AlarmActivity.intent(context, 999L),
        ).setup()
        assertTrue(controller.get().isFinishing)
    }

    @Test
    fun alarmWithoutOccurrenceFinishesAndStartsNoService() {
        store.save(Alarm(1, 8, 0))
        store.removeOccurrence(1)
        while (shadowOf(RuntimeEnvironment.getApplication()).nextStartedService != null) Unit
        val controller = Robolectric.buildActivity(
            AlarmActivity::class.java,
            AlarmActivity.intent(context, 1L),
        ).setup()
        assertTrue(controller.get().isFinishing)
        assertEquals(null, shadowOf(RuntimeEnvironment.getApplication()).nextStartedService)
    }

    @Test
    fun snoozeButtonArmsSnoozeAndFinishes() {
        // Manual 5.2 logic: full-screen Snooze arms the default snooze
        // directly (no broadcast round-trip) and logs SNOOZED.
        store.save(Alarm(1, 8, 0, label = "Morning"))
        val controller = Robolectric.buildActivity(
            AlarmActivity::class.java,
            AlarmActivity.intent(context, 1L),
        ).setup()
        hold(controller.get().findViewById(R.id.snooze))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(controller.get().isFinishing)
        assertDefaultSnoozeArmed()
        val event = awaitEvent(EventType.SNOOZED)
        assertEquals("5 min", event.details)
    }

    @Test
    fun snoozeIgnoresATapAndAnEarlyRelease() {
        store.save(Alarm(1, 8, 0))
        val activity = Robolectric.buildActivity(AlarmActivity::class.java, AlarmActivity.intent(context, 1L))
            .setup().get()
        val snooze = activity.findViewById<android.widget.Button>(R.id.snooze)
        assertEquals("Hold to snooze (3 left)", snooze.text.toString())
        assertEquals(android.view.View.VISIBLE, activity.findViewById<android.view.View>(R.id.snooze_progress).visibility)
        snooze.performClick()
        hold(snooze, AlarmActivity.HOLD_MS - 100)
        touch(snooze, android.view.MotionEvent.ACTION_UP)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5))
        assertEquals(Occurrence(), store.occurrence(1))
        assertTrue(scheduledSnoozes().isEmpty())
        assertTrue(!activity.isFinishing)
    }

    @Test
    fun dismissButtonOnFiredOneShotStaysDisarmedAndFinishes() {
        // Manual 5.4 logic: full-screen Dismiss cancels directly and logs
        // DISMISSED with the alarm id + label. Post-fire one-shot state:
        // the receiver already disabled it, so nothing is re-armed.
        store.save(Alarm(1, 8, 0, label = "Morning", enabled = false))
        val controller = Robolectric.buildActivity(
            AlarmActivity::class.java,
            AlarmActivity.intent(context, 1L),
        ).setup()
        controller.get().findViewById<android.widget.Button>(R.id.dismiss).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(controller.get().isFinishing)
        assertTrue(shadowOf(alarmManager).scheduledAlarms.isEmpty())
        val event = awaitEvent(EventType.DISMISSED)
        assertEquals(1L, event.alarmId)
        assertEquals("Morning", event.label)
        assertEquals(null, event.details)
    }

    @Test
    fun dismissButtonRearmsRepeatingAlarmAndFinishes() {
        // Dismiss ends this instance, not the series: tomorrow's main
        // (armed at fire time) is cancelled by the dismiss and re-armed.
        store.save(Alarm(1, 8, 0, label = "Morning", repeatDays = setOf(java.util.Calendar.MONDAY)))
        AlarmScheduler(context).schedule(store.get(1)!!)
        val controller = Robolectric.buildActivity(
            AlarmActivity::class.java,
            AlarmActivity.intent(context, 1L),
        ).setup()
        controller.get().findViewById<android.widget.Button>(R.id.dismiss).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(controller.get().isFinishing)
        val scheduled = shadowOf(alarmManager).scheduledAlarms
            .filter { shadowOf(it.operation).savedIntent.action == AlarmScheduler.ACTION_ALARM }
        assertEquals(1, scheduled.size)
        assertEquals(AlarmManager.RTC_WAKEUP, scheduled.single().type)
        val event = awaitEvent(EventType.DISMISSED)
        assertEquals(1L, event.alarmId)
        assertEquals("Morning", event.label)
        assertEquals("Re-armed", event.details)
    }

    @Test
    fun snoozeButtonUsesSnoozeDurationFromSettings() {
        store.save(Alarm(1, 8, 0))
        store.setSnoozeMinutes(17)
        val controller = Robolectric.buildActivity(
            AlarmActivity::class.java,
            AlarmActivity.intent(context, 1L),
        ).setup()
        val before = android.os.SystemClock.elapsedRealtime()
        hold(controller.get().findViewById(R.id.snooze))
        shadowOf(Looper.getMainLooper()).idle()
        val after = android.os.SystemClock.elapsedRealtime()
        val snooze = scheduledSnoozes().single()
        assertTrue(snooze.triggerAtMs in before + 17 * 60_000L..after + 17 * 60_000L)
        assertEquals("17 min", awaitEvent(EventType.SNOOZED).details)
    }

    @Test
    fun alarmScreenOffersOnlySnoozeAndDismiss() {
        store.save(Alarm(1, 8, 0))
        val activity = Robolectric.buildActivity(
            AlarmActivity::class.java,
            AlarmActivity.intent(context, 1L),
        ).setup().get()
        val buttons = mutableListOf<String>()
        fun collect(view: android.view.View) {
            if (view is android.widget.Button && view.visibility == android.view.View.VISIBLE) {
                buttons += view.text.toString()
            }
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount) collect(view.getChildAt(i))
        }
        collect(activity.window.decorView)
        assertEquals(listOf(context.getString(R.string.snooze_left, 3), context.getString(R.string.dismiss)), buttons)
    }
}
