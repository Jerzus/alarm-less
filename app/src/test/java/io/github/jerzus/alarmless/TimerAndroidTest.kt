package io.github.jerzus.alarmless

import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** The Timer: start and cancel, its fire as an Occurrence on the Alarm's
 * ringing path, waiting for an Alarm, boot, and its sound setting. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TimerAndroidTest {

    private lateinit var context: Application
    private lateinit var store: AlarmStore

    private val alarmManager get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val notifications get() = context.getSystemService(NotificationManager::class.java)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        store = AlarmStore(context)
        AlarmReceiver.resetForTest()
        context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { EventLog.clear(context) }
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }
        notifications.cancelAll()
        drainServices()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        // Silent in tests: no MediaPlayer for the ring.
        store.setTimerSound(RingtoneService.RINGTONE_SILENT)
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

    private fun timerAlarms(snooze: Boolean) = shadowOf(alarmManager).scheduledAlarms.filter {
        val intent = shadowOf(it.operation).savedIntent
        intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1) == Timer.ID &&
            intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false) == snooze
    }

    private fun countingNotification(): Notification? = shadowOf(notifications).getNotification(Timers.NOTIFICATION_ID)

    /** The Timer's fire, as AlarmManager delivers it. */
    private fun fire() {
        AlarmReceiver.resetForTest()
        AlarmReceiver().onReceive(context, shadowOf(timerAlarms(snooze = false).single().operation).savedIntent)
        idle()
        assertInvariant(context)
    }

    private fun fireReRing() {
        val pending = timerAlarms(snooze = true).single()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(pending.triggerAtMs - SystemClock.elapsedRealtime()))
        AlarmReceiver.resetForTest()
        AlarmReceiver().onReceive(context, shadowOf(pending.operation).savedIntent)
        idle()
        assertInvariant(context)
    }

    private fun ringUnanswered() {
        val service = Robolectric.buildService(RingtoneService::class.java, RingtoneService.intent(context, store.get(Timer.ID)!!))
            .create().startCommand(0, 1)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(Occurrences.RING_DURATION_MS))
        service.destroy()
        assertInvariant(context)
    }

    private fun events(): List<AlarmEvent> {
        // EventLog writes off the main thread.
        Thread.sleep(200)
        return runBlocking { EventLog.getAll(context) }
    }

    @Test
    fun startArmsAnAlarmClockAtTheEndAndPostsTheCountdown() {
        val before = System.currentTimeMillis()
        assertTrue(Timers.start(context, 90_000))
        val armed = timerAlarms(snooze = false).single()
        assertEquals(AlarmManager.RTC_WAKEUP, armed.type)
        assertNotNull(armed.alarmClockInfo)
        assertTrue(armed.triggerAtMs in before + 90_000..System.currentTimeMillis() + 90_000)
        assertEquals(armed.triggerAtMs, store.timerEnd())
        assertEquals(90_000L, store.timerDuration())

        val notification = countingNotification()!!
        assertTrue(notification.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
        assertTrue(notification.extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN))
        assertEquals(listOf("Cancel"), notification.actions.map { it.title.toString() })
        // No Timer in the Alarm list, widgets or export.
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun zeroDurationAndASecondTimerAreRefused() {
        assertFalse(Timers.start(context, 0))
        assertTrue(timerAlarms(snooze = false).isEmpty())
        assertTrue(Timers.start(context, 60_000))
        assertFalse(Timers.start(context, 60_000))
    }

    @Test
    fun cancelRemovesTheTimerItsWakeUpAndItsNotification() {
        Timers.start(context, 60_000)
        val cancel = shadowOf(countingNotification()!!.actions.single().actionIntent).savedIntent
        TimerReceiver().onReceive(context, cancel)
        assertNull(store.timerEnd())
        assertTrue(timerAlarms(snooze = false).isEmpty())
        assertNull(countingNotification())
    }

    @Test
    fun itsFireRingsAsAnOccurrenceWithTheTimerSound() {
        store.setTimerSound("content://media/timer")
        Timers.start(context, 60_000)
        drainServices()
        fire()

        assertNull(store.occurrence(Timer.ID)!!.snoozedUntil)
        assertNull(store.timerEnd())
        assertNull(countingNotification())
        val started = shadowOf(context).nextStartedService
        assertEquals(RingtoneService::class.java.name, started.component?.className)
        assertEquals(Timer.ID, started.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1))
        assertEquals("content://media/timer", store.get(Timer.ID)!!.ringtone)
        // No Snooze: the Ringing notification has Dismiss only.
        assertEquals(
            listOf("Dismiss"),
            AlarmNotifier.build(context, store.get(Timer.ID)!!).actions.map { it.title.toString() },
        )
        assertFalse(Occurrences.snooze(context, Timer.ID))
        assertTrue(store.all().isEmpty())
        val fired = events().single { it.type == EventType.FIRED }
        assertEquals("Timer", fired.details)
        assertEquals("Timer", fired.label)
        // Its Occurrence is not a next ring for the widgets.
        assertTrue(Widgets.nextAlarms(store.all(), store.occurrences(), System.currentTimeMillis(), 3).isEmpty())
    }

    @Test
    fun unansweredItAutoSnoozesUntilMissedKeepingTheInvariant() {
        Timers.start(context, 60_000)
        fire()
        ringUnanswered()
        assertEquals(1, store.occurrence(Timer.ID)!!.autoSnoozes)
        repeat(Occurrences.MAX_AUTO_SNOOZES - 1) {
            fireReRing()
            ringUnanswered()
        }
        assertNull(store.occurrence(Timer.ID))
        assertTrue(timerAlarms(snooze = true).isEmpty())
        assertEquals(1, events().count { it.type == EventType.MISSED && it.alarmId == Timer.ID })
    }

    @Test
    fun timerAndAlarmWaitForEachOther() {
        val alarm = Alarm(1, 8, 0, ringtone = RingtoneService.RINGTONE_SILENT)
        store.save(alarm)
        Occurrences.ring(context, alarm, isSnooze = false)
        Timers.start(context, 60_000)
        fire()
        assertNotNull(store.occurrence(Timer.ID)!!.snoozedUntil)
        assertNull(store.occurrence(alarm.id)!!.snoozedUntil)

        Occurrences.dismiss(context, alarm.id)
        fireReRing()
        assertNull(store.occurrence(Timer.ID)!!.snoozedUntil)
        // And the reverse: the Alarm waits for the Ringing Timer.
        Occurrences.ring(context, alarm, isSnooze = false)
        assertNotNull(store.occurrence(alarm.id)!!.snoozedUntil)
        assertInvariant(context)
    }

    @Test
    fun bootReArmsACountingTimerAndRingsAtOnceWhenItsEndPassed() {
        store.setTimerEnd(System.currentTimeMillis() + 600_000)
        BootReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertEquals(store.timerEnd(), timerAlarms(snooze = false).single().triggerAtMs)
        assertNotNull(countingNotification())

        val past = System.currentTimeMillis() - 60_000
        store.setTimerEnd(past)
        BootReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        val soon = timerAlarms(snooze = false).single().triggerAtMs - System.currentTimeMillis()
        assertTrue(soon in 0..Occurrences.BOOT_REARM_DELAY_MS)
    }

    @Test
    fun appStartReArmsACountingTimerAfterAForceStop() {
        Timers.start(context, 600_000)
        // Force-stop: AlarmManager and the shade emptied, the store kept.
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }
        notifications.cancelAll()

        Robolectric.buildActivity(MainActivity::class.java, Intent()).setup()

        assertEquals(store.timerEnd(), timerAlarms(snooze = false).single().triggerAtMs)
        assertNotNull(countingNotification())
    }

    @Test
    fun oneTapOnTheAlarmScreenDismissesIt() {
        Timers.start(context, 60_000)
        fire()
        val activity = Robolectric.buildActivity(AlarmActivity::class.java, AlarmActivity.intent(context, Timer.ID)).setup().get()
        assertEquals(View.GONE, activity.findViewById<View>(R.id.snooze).visibility)
        activity.findViewById<Button>(R.id.dismiss).performClick()
        assertNull(store.occurrence(Timer.ID))
        assertTrue(timerAlarms(snooze = true).isEmpty())
        assertTrue(timerAlarms(snooze = false).isEmpty())
        assertEquals(1, events().count { it.type == EventType.DISMISSED && it.alarmId == Timer.ID })
    }

    @Test
    fun screenStartsCancelsAndIsLockedWhileItRings() {
        val activity = Robolectric.buildActivity(TimerActivity::class.java).setup().get()
        val button = activity.findViewById<Button>(R.id.button)
        assertEquals("Start", button.text)
        button.performClick()
        assertNotNull(store.timerEnd())
        assertEquals("Cancel", button.text)
        button.performClick()
        assertNull(store.timerEnd())

        button.performClick()
        fire()
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertEquals("Open", button.text)
        assertFalse(Timers.start(context, 60_000))
    }

    @Test
    fun timerSoundRowOpensThePickerWithoutSilent() {
        store.setTimerSound("")
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        activity.findViewById<View>(R.id.timerSoundRow).performClick()
        val picker = shadowOf(activity).nextStartedActivity
        assertEquals(android.media.RingtoneManager.ACTION_RINGTONE_PICKER, picker.action)
        assertFalse(picker.getBooleanExtra(android.media.RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true))
        assertEquals(
            context.getString(R.string.ringtone_default),
            activity.findViewById<android.widget.TextView>(R.id.timerSoundValue).text.toString(),
        )
    }

    @Test
    fun toolbarIconOpensTheTimer() {
        val activity = Robolectric.buildActivity(MainActivity::class.java, Intent()).setup().get()
        activity.findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar)
            .menu.performIdentifierAction(R.id.action_timer, 0)
        assertEquals(TimerActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
    }
}
