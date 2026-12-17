package io.github.jerzus.alarmless

import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.ListView
import android.widget.TextView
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
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.util.Calendar

/** Wake Check: after the Dismiss Challenge of an Alarm with it, a silent
 * wait, then "Still awake?"; no answer rings again and uses one Snooze. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WakeCheckTest {

    private lateinit var context: Application
    private lateinit var store: AlarmStore

    private val alarmManager
        get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val notificationManager
        get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val notifications
        get() = shadowOf(notificationManager)

    private val alarm = Alarm(1, 8, 0, label = "Morning", repeatDays = setOf(Calendar.MONDAY),
        ringtone = RingtoneService.RINGTONE_SILENT, challenge = ChallengeKind.HOLD, wakeCheck = true)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        store = AlarmStore(context)
        AlarmReceiver.resetForTest()
        context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { EventLog.clear(context) }
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }
        notificationManager.cancelAll()
        drainServices()
        store.save(alarm)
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

    private fun wakeUp(id: Long = alarm.id) = shadowOf(alarmManager).scheduledAlarms.single {
        val intent = shadowOf(it.operation).savedIntent
        intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1) == id &&
            intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false)
    }

    private fun hasWakeUp() = shadowOf(alarmManager).scheduledAlarms.any {
        shadowOf(it.operation).savedIntent.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false)
    }

    private fun send(intent: Intent) {
        AlarmReceiver.resetForTest()
        AlarmReceiver().onReceive(context, intent)
        idle()
        assertInvariant(context)
    }

    private fun fireMain() = send(
        Intent(context, AlarmReceiver::class.java)
            .setAction(AlarmScheduler.ACTION_ALARM)
            .putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)
            .putExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false),
    )

    /** Deliver the armed wake-up: move the clock to it and send its intent. */
    private fun fireWakeUp() {
        val pending = wakeUp()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(pending.triggerAtMs - SystemClock.elapsedRealtime()))
        send(shadowOf(pending.operation).savedIntent)
    }

    private fun dismiss() {
        Occurrences.dismiss(context, alarm.id)
        idle()
        assertInvariant(context)
    }

    /** Ringing, Dismiss Challenge solved, then the wait: the Wake Check shows. */
    private fun shown() {
        fireMain()
        dismiss()
        drainServices()
        fireWakeUp()
    }

    private fun wakeCheckNotification() = notifications.getNotification(AlarmNotifier.wakeCheckId(alarm.id))

    private fun events(type: EventType): List<AlarmEvent> {
        Thread.sleep(200) // EventLog writes on a background coroutine
        return runBlocking { EventLog.getAll(context) }.filter { it.type == type }
    }

    private fun armedMains() = shadowOf(alarmManager).scheduledAlarms.count {
        shadowOf(it.operation).savedIntent.action == AlarmScheduler.ACTION_ALARM && it.type == AlarmManager.RTC_WAKEUP
    }

    // --- The field ---

    @Test
    fun fieldRoundTripsThroughJsonAndMissingReadsOff() {
        assertTrue(Alarm.fromJson(alarm.toJson()).wakeCheck)
        assertFalse(Alarm.fromJson(alarm.copy(wakeCheck = false).toJson()).wakeCheck)
        assertFalse(Alarm.fromJson(org.json.JSONObject("""{"id":1,"hour":7,"minute":30}""")).wakeCheck)
        assertEquals(listOf(alarm), AlarmExport.import(AlarmExport.export(listOf(alarm)).toString()))
    }

    // --- Dismiss starts it ---

    @Test
    fun dismissKeepsTheOccurrenceAndWaitsTheDelay() {
        fireMain()
        drainServices()
        val start = SystemClock.elapsedRealtime()

        dismiss()

        val occurrence = store.occurrence(alarm.id)!!
        assertEquals(WakeCheck.WAITING, occurrence.wakeCheck)
        assertNotNull(occurrence.snoozedUntil)
        assertEquals(start + 2 * 60_000L, wakeUp().triggerAtMs)
        assertEquals(RingtoneService::class.java.name, shadowOf(context).nextStoppedService?.component?.className)
        assertNull(wakeCheckNotification())
        assertTrue(events(EventType.DISMISSED).isEmpty())
        assertEquals("In 2 min", events(EventType.WAKE_CHECK).single().details)
        assertEquals("Wake check at ${AlarmFormatter.time(occurrence.snoozedUntil!!)}", AlarmFormatter.status(context, occurrence))
    }

    @Test
    fun delayAndAnswerTimeComeFromSettings() {
        store.setWakeCheckDelayMinutes(7)
        store.setWakeCheckAnswerMinutes(4)
        fireMain()
        var start = SystemClock.elapsedRealtime()
        dismiss()
        assertEquals(start + 7 * 60_000L, wakeUp().triggerAtMs)
        fireWakeUp()
        start = SystemClock.elapsedRealtime()
        assertEquals(start + 4 * 60_000L, wakeUp().triggerAtMs)
    }

    @Test
    fun withoutWakeCheckDismissEndsTheOccurrence() {
        store.save(alarm.copy(wakeCheck = false))
        fireMain()
        dismiss()
        assertNull(store.occurrence(alarm.id))
        assertFalse(hasWakeUp())
        assertEquals("Re-armed", events(EventType.DISMISSED).single().details)
    }

    @Test
    fun aSecondDismissDuringTheWakeCheckChangesNothing() {
        fireMain()
        dismiss()
        val armed = wakeUp().triggerAtMs
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))

        dismiss()

        assertEquals(WakeCheck.WAITING, store.occurrence(alarm.id)!!.wakeCheck)
        assertEquals(armed, wakeUp().triggerAtMs)
        assertTrue(events(EventType.DISMISSED).isEmpty())
    }

    // --- It shows ---

    @Test
    fun wakeUpShowsTheWakeCheckWithItsOwnSoundAndNoRinging() {
        fireMain()
        dismiss()
        drainServices()
        val shownAt = wakeUp().triggerAtMs

        fireWakeUp()

        val occurrence = store.occurrence(alarm.id)!!
        assertEquals(WakeCheck.SHOWN, occurrence.wakeCheck)
        assertEquals(shownAt + 3 * 60_000L, wakeUp().triggerAtMs)
        assertNull("no Ringing", shadowOf(context).nextStartedService)
        val notification = wakeCheckNotification()!!
        assertEquals(AlarmNotifier.WAKE_CHECK_CHANNEL_ID, notification.channelId)
        assertNotNull(notification.fullScreenIntent)
        assertEquals(listOf("I'm awake"), notification.actions.map { it.title.toString() })
        val channel = notificationManager.getNotificationChannel(AlarmNotifier.WAKE_CHECK_CHANNEL_ID)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertNotNull("one notification sound, as the phone is set", channel.sound)
        assertTrue(events(EventType.WAKE_CHECK).any { it.details == "Shown, 3 min to answer" })
        assertEquals("Still awake?", AlarmFormatter.status(context, occurrence))
    }

    @Test
    fun imAwakeOnTheNotificationDismisses() {
        shown()
        val action = wakeCheckNotification()!!.actions.single().actionIntent

        send(shadowOf(action).savedIntent)

        assertNull(store.occurrence(alarm.id))
        assertFalse(hasWakeUp())
        assertNull(wakeCheckNotification())
        assertEquals("Re-armed", events(EventType.DISMISSED).single().details)
        assertEquals(1, armedMains())
    }

    @Test
    fun imAwakeBeforeTheWakeCheckShowsDoesNothing() {
        fireMain()
        dismiss()
        assertFalse(Occurrences.awake(context, alarm.id))
        assertEquals(WakeCheck.WAITING, store.occurrence(alarm.id)!!.wakeCheck)
    }

    // --- No answer ---

    @Test
    fun noAnswerRingsAgainAndUsesOneSnooze() {
        shown()
        drainServices()

        fireWakeUp()

        val occurrence = store.occurrence(alarm.id)!!
        assertNull(occurrence.snoozedUntil)
        assertNull(occurrence.wakeCheck)
        assertEquals(1, occurrence.snoozes)
        assertEquals(2, Occurrences.snoozesLeft(context, alarm.id))
        assertEquals(RingtoneService::class.java.name, shadowOf(context).nextStartedService?.component?.className)
        assertNull(wakeCheckNotification())
        assertTrue(events(EventType.WAKE_CHECK).any { it.details == "No answer" })
        // Too late: "I'm awake" no longer ends it; the Dismiss Challenge does,
        // and starts a new Wake Check.
        assertFalse(Occurrences.awake(context, alarm.id))
        assertNull(store.occurrence(alarm.id)!!.snoozedUntil)
        dismiss()
        assertEquals(WakeCheck.WAITING, store.occurrence(alarm.id)!!.wakeCheck)
    }

    @Test
    fun noAnswerWithNoSnoozeLeftStillRings() {
        store.setSnoozeLimit(0)
        shown()
        drainServices()
        fireWakeUp()
        assertNull(store.occurrence(alarm.id)!!.snoozedUntil)
        assertEquals(0, Occurrences.snoozesLeft(context, alarm.id))
        assertEquals(RingtoneService::class.java.name, shadowOf(context).nextStartedService?.component?.className)
    }

    // --- With the rest of the ringing path ---

    @Test
    fun wakeCheckWaitsWhileAnotherAlarmRings() {
        val other = Alarm(2, 8, 1, ringtone = RingtoneService.RINGTONE_SILENT)
        store.save(other)
        fireMain()
        dismiss()
        store.setOccurrence(other.id, Occurrence())
        AlarmScheduler(context).scheduleSnooze(other, 60 * 60_000L)

        fireWakeUp()

        assertEquals(WakeCheck.WAITING, store.occurrence(alarm.id)!!.wakeCheck)
        assertNull(wakeCheckNotification())
        assertEquals("Another alarm is ringing", events(EventType.DEFERRED).single().details)
    }

    @Test
    fun bootKeepsTheWakeCheckAndRearmsItsWakeUp() {
        fireMain()
        dismiss()
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }

        Occurrences.rearm(context, boot = true)

        assertInvariant(context)
        assertEquals(WakeCheck.WAITING, store.occurrence(alarm.id)!!.wakeCheck)
        fireWakeUp()
        assertEquals(WakeCheck.SHOWN, store.occurrence(alarm.id)!!.wakeCheck)
    }

    // --- Force-stop: AlarmManager and the shade emptied, the store kept ---

    private fun forceStop() {
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }
        notificationManager.cancelAll()
        drainServices()
    }

    private fun appStart() {
        Robolectric.buildActivity(MainActivity::class.java, Intent()).setup()
        idle()
        assertInvariant(context)
    }

    @Test
    fun appStartAfterAForceStopShowsAnOverdueWakeCheck() {
        fireMain()
        dismiss()
        forceStop()
        // An hour later the app is opened again.
        val waiting = store.occurrence(alarm.id)!!
        store.setOccurrence(alarm.id, waiting.copy(snoozedUntil = System.currentTimeMillis() - 60 * 60_000L))

        appStart()

        val delay = wakeUp().triggerAtMs - SystemClock.elapsedRealtime()
        assertTrue("armed in $delay ms", delay in 0..Occurrences.BOOT_REARM_DELAY_MS)
        fireWakeUp()
        assertEquals(WakeCheck.SHOWN, store.occurrence(alarm.id)!!.wakeCheck)
        assertNotNull(wakeCheckNotification())
        assertTrue(Occurrences.awake(context, alarm.id))
        assertNull(store.occurrence(alarm.id))
        assertFalse(hasWakeUp())
    }

    @Test
    fun appStartAfterAForceStopKeepsTheWakeCheckTime() {
        fireMain()
        val start = SystemClock.elapsedRealtime()
        dismiss()
        forceStop()

        appStart()

        val delay = wakeUp().triggerAtMs - start
        assertTrue("armed in $delay ms", delay in 2 * 60_000L - 2_000L..2 * 60_000L + 2_000L)
        assertEquals(WakeCheck.WAITING, store.occurrence(alarm.id)!!.wakeCheck)
    }

    // --- Alarm screen ---

    private fun alarmScreen() =
        Robolectric.buildActivity(AlarmActivity::class.java, AlarmActivity.intent(context, alarm.id)).setup().get()

    @Test
    fun alarmScreenWhileWaitingShowsOnlyTheTime() {
        fireMain()
        dismiss()
        drainServices()

        val activity = alarmScreen()

        val status = activity.findViewById<TextView>(R.id.status)
        assertEquals(View.VISIBLE, status.visibility)
        assertEquals(AlarmFormatter.status(context, store.occurrence(alarm.id)!!), status.text.toString())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.dismiss).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.snooze).visibility)
        assertNull(shadowOf(context).nextStartedService)
    }

    @Test
    fun alarmScreenWhileShownHasOneButtonThatDismisses() {
        shown()

        val activity = alarmScreen()

        assertEquals("Still awake?", activity.findViewById<TextView>(R.id.status).text.toString())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.snooze).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.hold_progress).visibility)
        assertNull(shadowOf(context).nextStartedService)
        val button = activity.findViewById<Button>(R.id.dismiss)
        assertEquals("I'm awake", button.text.toString())
        button.performClick()
        idle()
        assertTrue(activity.isFinishing)
        assertNull(store.occurrence(alarm.id))
    }

    @Test
    fun openScreenFollowsTheNextStep() {
        fireMain()
        dismiss()
        val controller = Robolectric.buildActivity(AlarmActivity::class.java, AlarmActivity.intent(context, alarm.id)).setup()

        // The Wake Check shows while the waiting screen is open: no new intent
        // reaches it (Android posts a heads-up), it redraws by itself.
        fireWakeUp()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals("I'm awake", controller.get().findViewById<Button>(R.id.dismiss).text.toString())
        assertEquals(View.VISIBLE, controller.get().findViewById<View>(R.id.dismiss).visibility)

        // No answer: it rings again and the screen becomes the Ringing one.
        fireWakeUp()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals("Hold to dismiss", controller.get().findViewById<Button>(R.id.dismiss).text.toString())
        assertEquals(View.VISIBLE, controller.get().findViewById<View>(R.id.snooze).visibility)
        assertEquals(View.GONE, controller.get().findViewById<View>(R.id.status).visibility)
    }

    // --- Edit dialog ---

    @Test
    fun checkboxUnderTheDismissListSetsTheWakeCheck() {
        store.save(Alarm(1, 8, 0, enabled = false, challenge = ChallengeKind.HOLD))
        val activity = Robolectric.buildActivity(MainActivity::class.java, Intent()).setup().get()
        val recycler = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.recycler)
        recycler.measure(0, 0)
        recycler.layout(0, 0, 1000, 2000)
        recycler.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
        idle()
        val editDialog = ShadowDialog.getLatestDialog()!!
        val row = editDialog.findViewById<Button>(R.id.dialog_challenge)
        row.performClick()
        idle()

        val choice = ShadowDialog.getLatestDialog()!!
        val checkbox = choice.findViewById<CheckBox>(R.id.wake_check)
        assertFalse(checkbox.isChecked)
        checkbox.performClick()
        assertEquals("Dismiss: Hold + wake check", row.text.toString())
        // Picking a kind afterwards keeps it.
        val list = choice.findViewById<ListView>(androidx.appcompat.R.id.select_dialog_listview)
        shadowOf(list).performItemClick(ChallengeKind.MATH.ordinal)
        idle()
        assertEquals("Dismiss: Math + wake check", row.text.toString())
        editDialog.findViewById<Button>(R.id.dialog_save).performClick()
        idle()

        assertTrue(store.get(1)!!.wakeCheck)
        assertEquals(ChallengeKind.MATH, store.get(1)!!.challenge)
    }

    @Test
    fun settingsShowTheDefaults() {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        assertEquals("2 min", activity.findViewById<TextView>(R.id.wakeCheckDelayValue).text.toString())
        assertEquals("3 min", activity.findViewById<TextView>(R.id.wakeCheckAnswerValue).text.toString())
    }
}
