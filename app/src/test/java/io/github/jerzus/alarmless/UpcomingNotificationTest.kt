package io.github.jerzus.alarmless

import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.Button
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import java.util.Calendar

/** From an hour before a trigger until it rings, an ongoing
 * notification offers Skip; a Skip there shows "Skipped … Undo". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpcomingNotificationTest {

    private lateinit var context: Application
    private lateinit var store: AlarmStore
    private lateinit var scheduler: AlarmScheduler

    private val alarmManager
        get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val notificationManager
        get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        store = AlarmStore(context)
        scheduler = AlarmScheduler(context)
        AlarmReceiver.resetForTest()
        context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { EventLog.clear(context) }
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }
        notificationManager.cancelAll()
        while (shadowOf(context).nextStartedService != null) Unit
        // No exact alarms: a ring posts the Ringing notification itself
        // instead of starting the service (which Robolectric does not run).
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
    }

    @After
    fun tearDown() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
    }

    private fun idle() = repeat(5) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }

    /** An Alarm at the minute [minutes] from now: its trigger is a little under that. */
    private fun alarmIn(minutes: Int, id: Long = 1, repeating: Boolean = false): Alarm {
        val at = Calendar.getInstance().apply { add(Calendar.MINUTE, minutes) }
        return Alarm(id, at.get(Calendar.HOUR_OF_DAY), at.get(Calendar.MINUTE), label = "Gym",
            repeatDays = if (repeating) AlarmFormatter.DAY_NAMES.toSet() else emptySet(),
            ringtone = RingtoneService.RINGTONE_SILENT)
    }

    private fun save(alarm: Alarm): Long {
        store.save(alarm)
        scheduler.schedule(alarm)
        return scheduler.nextTrigger(alarm)!!
    }

    private fun armed(action: String, id: Long) = shadowOf(alarmManager).scheduledAlarms.filter {
        val intent = shadowOf(it.operation).savedIntent
        intent.action == action && intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1) == id
    }

    private fun wakeUps(id: Long) = armed(AlarmScheduler.ACTION_UPCOMING, id)

    private fun mains(id: Long) = armed(AlarmScheduler.ACTION_ALARM, id)
        .filter { !shadowOf(it.operation).savedIntent.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, true) }
        .map { it.triggerAtMs }

    private fun upcoming(id: Long): Notification? =
        notificationManager.activeNotifications.firstOrNull { it.id == AlarmNotifier.upcomingId(id) }?.notification

    private fun title(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TITLE).toString()

    private fun tapAction(n: Notification) {
        AlarmReceiver().onReceive(context, shadowOf(n.actions.single().actionIntent).savedIntent)
        idle()
    }

    private fun assertUpcoming(id: Long, trigger: Long) {
        val n = upcoming(id) ?: throw AssertionError("no Upcoming Notification")
        assertEquals("Alarm at ${AlarmFormatter.day(context, trigger)}", title(n))
        assertEquals("Gym", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("Skip", n.actions.single().title.toString())
        assertTrue("Skip needs an unlock", n.actions.single().isAuthenticationRequired)
        assertTrue(n.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(AlarmNotifier.UPCOMING_CHANNEL_ID, n.channelId)
        val left = trigger - System.currentTimeMillis()
        assertTrue("times out at the trigger: ${n.timeoutAfter} vs $left", n.timeoutAfter in left..(left + 5_000))
    }

    private fun assertSkipped(id: Long, trigger: Long) {
        val n = upcoming(id) ?: throw AssertionError("no Skipped notification")
        assertEquals("Skipped ${AlarmFormatter.day(context, trigger)}", title(n))
        assertEquals("Undo", n.actions.single().title.toString())
        assertFalse(n.actions.single().isAuthenticationRequired)
        val left = trigger - System.currentTimeMillis()
        assertTrue("times out at the skipped trigger: ${n.timeoutAfter} vs $left", n.timeoutAfter in left..(left + 5_000))
    }

    @Test
    fun threeHoursAheadArmsAWakeUpAnHourBeforeAndPostsNothing() {
        val trigger = save(alarmIn(180))
        val wakeUp = wakeUps(1).single()
        assertEquals(trigger - AlarmNotifier.UPCOMING_LEAD_MS, wakeUp.triggerAtMs)
        assertEquals(AlarmManager.RTC_WAKEUP, wakeUp.type)
        assertNull(upcoming(1))
        assertEquals(listOf(trigger), mains(1))
    }

    @Test
    fun twentyMinutesAheadPostsAtOnce() {
        val trigger = save(alarmIn(20))
        assertUpcoming(1, trigger)
        assertTrue(wakeUps(1).isEmpty())
        assertEquals(NotificationManager.IMPORTANCE_LOW,
            notificationManager.getNotificationChannel(AlarmNotifier.UPCOMING_CHANNEL_ID).importance)
    }

    @Test
    fun theWakeUpPostsTheNotificationForTheArmedTrigger() {
        val trigger = save(alarmIn(180))
        AlarmReceiver().onReceive(context, shadowOf(wakeUps(1).single().operation).savedIntent)
        assertUpcoming(1, trigger)
    }

    @Test
    fun aWakeUpAfterDisablePostsNothing() {
        val alarm = alarmIn(180)
        save(alarm)
        val intent = shadowOf(wakeUps(1).single().operation).savedIntent
        store.save(alarm.copy(enabled = false))
        scheduler.cancel(alarm)
        assertTrue(wakeUps(1).isEmpty())
        AlarmReceiver().onReceive(context, intent)
        assertNull(upcoming(1))
    }

    private fun row(activity: MainActivity): View {
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        recycler.measure(0, 0)
        recycler.layout(0, 0, 1000, 2000)
        return recycler.findViewHolderForAdapterPosition(0)!!.itemView
    }

    private fun main() = Robolectric.buildActivity(MainActivity::class.java, Intent()).setup().get().also { idle() }

    @Test
    fun disableRemovesTheNotification() {
        save(alarmIn(20))
        row(main()).findViewById<View>(R.id.enabled).performClick()
        idle()
        assertNull(upcoming(1))
        assertTrue(mains(1).isEmpty())
    }

    @Test
    fun disableRemovesTheWakeUp() {
        save(alarmIn(180))
        row(main()).findViewById<View>(R.id.enabled).performClick()
        idle()
        assertTrue(wakeUps(1).isEmpty())
        assertTrue(mains(1).isEmpty())
    }

    @Test
    fun deleteRemovesTheWakeUpAndTheNotification() {
        save(alarmIn(20))
        row(main()).findViewById<View>(R.id.delete).performClick()
        idle()
        assertNull(upcoming(1))
        assertNull(store.get(1))
        assertTrue(armed(AlarmScheduler.ACTION_ALARM, 1).isEmpty())
    }

    @Test
    fun editMovingItPastTheHourRemovesTheNotificationAndArmsTheWakeUp() {
        save(alarmIn(20))
        val activity = main()
        row(activity).performClick()
        idle()
        val dialog = ShadowDialog.getLatestDialog()!!
        repeat(3) { dialog.findViewById<Button>(R.id.dialog_plus15).performClick() }
        dialog.findViewById<Button>(R.id.dialog_save).performClick()
        idle()
        val trigger = scheduler.nextTrigger(store.get(1)!!)!!
        assertNull(upcoming(1))
        assertEquals(listOf(trigger - AlarmNotifier.UPCOMING_LEAD_MS), wakeUps(1).map { it.triggerAtMs })
    }

    @Test
    fun skipOnARepeatingAlarmShowsUndoAndUndoRestoresIt() {
        val first = save(alarmIn(20, repeating = true))
        tapAction(upcoming(1)!!)
        val alarm = store.get(1)!!
        assertEquals(first, alarm.skippedTrigger)
        assertTrue(alarm.enabled)
        assertSkipped(1, first)
        val second = scheduler.nextTrigger(alarm)!!
        assertEquals(listOf(second), mains(1))
        assertEquals(listOf(second - AlarmNotifier.UPCOMING_LEAD_MS), wakeUps(1).map { it.triggerAtMs })

        tapAction(upcoming(1)!!)
        assertNull(store.get(1)!!.skippedTrigger)
        assertUpcoming(1, first)
        assertEquals(listOf(first), mains(1))
        assertTrue(wakeUps(1).isEmpty())
    }

    @Test
    fun skipOnAOneShotDisablesItAndUndoReEnablesIt() {
        val trigger = save(alarmIn(20))
        tapAction(upcoming(1)!!)
        assertFalse(store.get(1)!!.enabled)
        assertSkipped(1, trigger)
        assertTrue(armed(AlarmScheduler.ACTION_ALARM, 1).isEmpty())

        tapAction(upcoming(1)!!)
        assertTrue(store.get(1)!!.enabled)
        assertUpcoming(1, trigger)
        assertEquals(listOf(trigger), mains(1))
    }

    @Test
    fun skipFromTheListInsideTheHourAlsoShowsUndo() {
        val trigger = save(alarmIn(20, repeating = true))
        row(main()).findViewById<Button>(R.id.skip).performClick()
        idle()
        assertSkipped(1, trigger)
    }

    @Test
    fun skipFromTheListDaysAheadPostsNothing() {
        save(alarmIn(180, repeating = true))
        assertTrue(scheduler.skip(1))
        assertNull(upcoming(1))
    }

    @Test
    fun whenTheAlarmFiresOnlyTheRingingNotificationRemains() {
        save(alarmIn(20, repeating = true))
        assertUpcoming(1, scheduler.nextTrigger(store.get(1)!!)!!)
        AlarmReceiver().onReceive(
            context,
            Intent(context, AlarmReceiver::class.java)
                .setAction(AlarmScheduler.ACTION_ALARM)
                .putExtra(AlarmScheduler.EXTRA_ALARM_ID, 1L)
                .putExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false),
        )
        idle()
        assertEquals(listOf(AlarmNotifier.NOTIFICATION_ID), notificationManager.activeNotifications.map { it.id })
        assertInvariant(context)

        // Snooze and the re-ring: still no Upcoming Notification.
        Occurrences.snooze(context, 1)
        AlarmReceiver.resetForTest()
        Occurrences.ring(context, store.get(1)!!, isSnooze = true)
        assertNull(upcoming(1))
        assertInvariant(context)
    }

    @Test
    fun aBootInsideTheLastHourPostsTheNotificationAgain() {
        val trigger = save(alarmIn(20))
        notificationManager.cancelAll() // a reboot clears notifications
        BootReceiver().onReceive(context, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertUpcoming(1, trigger)
    }

    @Test
    fun upcomingIdsNeverCollideWithTheRingingNotification() {
        for (id in 0L..1_000_000L) assertNotEquals(AlarmNotifier.NOTIFICATION_ID, AlarmNotifier.upcomingId(id))
    }
}
