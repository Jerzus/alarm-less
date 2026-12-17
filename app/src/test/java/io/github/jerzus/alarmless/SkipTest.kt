package io.github.jerzus.alarmless

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.shadows.ShadowDialog
import java.util.Calendar

/** Skip cancels one Occurrence, stays visible and reversible until
 * the skipped time, and expires by itself so the next Occurrence rings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SkipTest {

    private lateinit var context: Application
    private lateinit var store: AlarmStore
    private lateinit var scheduler: AlarmScheduler

    private val alarmManager
        get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private val daily = Alarm(1, 8, 0, label = "Morning", repeatDays = AlarmFormatter.DAY_NAMES.toSet(),
        ringtone = RingtoneService.RINGTONE_SILENT)
    private val oneShot = Alarm(2, 9, 30, label = "Once", ringtone = RingtoneService.RINGTONE_SILENT)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        store = AlarmStore(context)
        scheduler = AlarmScheduler(context)
        AlarmReceiver.resetForTest()
        context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { EventLog.clear(context) }
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }
        while (shadowOf(context).nextStartedService != null) Unit
    }

    // ListAdapter diffs on a background thread, then posts to the main looper.
    private fun idle() = repeat(5) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }

    private fun save(alarm: Alarm): Long {
        store.save(alarm)
        scheduler.schedule(alarm)
        return scheduler.nextTrigger(alarm)!!
    }

    /** Main (non-snooze) wake-ups armed for [id]. */
    private fun mains(id: Long) = shadowOf(alarmManager).scheduledAlarms.filter {
        val intent = shadowOf(it.operation).savedIntent
        intent.action == AlarmScheduler.ACTION_ALARM &&
            intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1) == id &&
            !intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, true)
    }.map { it.triggerAtMs }

    private fun dayAfter(millis: Long) =
        Calendar.getInstance().apply { timeInMillis = millis; add(Calendar.DAY_OF_YEAR, 1) }.timeInMillis

    private fun events(type: EventType): List<AlarmEvent> {
        repeat(50) {
            val hits = runBlocking { EventLog.getAll(context) }.filter { it.type == type }
            if (hits.isNotEmpty()) return hits
            Thread.sleep(20)
        }
        return emptyList()
    }

    private fun fireMain(id: Long) {
        AlarmReceiver.resetForTest()
        AlarmReceiver().onReceive(
            context,
            Intent(context, AlarmReceiver::class.java)
                .setAction(AlarmScheduler.ACTION_ALARM)
                .putExtra(AlarmScheduler.EXTRA_ALARM_ID, id)
                .putExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false),
        )
        idle()
        assertInvariant(context)
    }

    @Test
    fun skipArmsTheFollowingTriggerAndUndoRestoresTheOriginal() {
        val first = save(daily)
        assertEquals(listOf(first), mains(daily.id))

        assertTrue(scheduler.skip(daily.id))
        val second = dayAfter(first)
        assertEquals(first, store.get(daily.id)!!.skippedTrigger)
        assertTrue(store.get(daily.id)!!.enabled)
        assertEquals(listOf(second), mains(daily.id))
        // The watchdog expects the following trigger, never the skipped one.
        assertEquals(second, store.expectedTriggers()[daily.id])
        assertEquals(1, events(EventType.SKIPPED).size)

        assertTrue(scheduler.undoSkip(daily.id))
        assertNull(store.get(daily.id)!!.skippedTrigger)
        assertEquals(listOf(first), mains(daily.id))
        assertEquals(first, store.expectedTriggers()[daily.id])
        assertEquals(1, events(EventType.UNSKIPPED).size)
    }

    @Test
    fun oneSkipNeverCoversTwoOccurrences() {
        val first = save(daily)
        assertTrue(scheduler.skip(daily.id))
        assertFalse(scheduler.skip(daily.id))
        assertEquals(first, store.get(daily.id)!!.skippedTrigger)
        assertEquals(listOf(dayAfter(first)), mains(daily.id))
    }

    @Test
    fun skipOnAOneShotDisablesItAndUndoBeforeItsTimeReEnablesIt() {
        val trigger = save(oneShot)
        assertTrue(scheduler.skip(oneShot.id))
        val skipped = store.get(oneShot.id)!!
        assertFalse(skipped.enabled)
        assertEquals(trigger, skipped.skippedTrigger)
        assertTrue(mains(oneShot.id).isEmpty())
        assertNull(store.expectedTriggers()[oneShot.id])

        assertTrue(scheduler.undoSkip(oneShot.id))
        val restored = store.get(oneShot.id)!!
        assertTrue(restored.enabled)
        assertNull(restored.skippedTrigger)
        assertEquals(listOf(trigger), mains(oneShot.id))
        assertEquals(trigger, store.expectedTriggers()[oneShot.id])
    }

    /** Robolectric runs on the real wall clock, so "the skipped time has
     * passed" is built as state: the trigger 10 minutes ago, as a Skip of it
     * (made before it) left it. */
    private fun tenMinutesAgo(): Calendar = Calendar.getInstance().apply {
        add(Calendar.MINUTE, -10)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }

    @Test
    fun undoAfterTheSkippedTimeDoesNothing() {
        val past = tenMinutesAgo()
        store.save(oneShot.copy(hour = past.get(Calendar.HOUR_OF_DAY), minute = past.get(Calendar.MINUTE),
            enabled = false, skippedTrigger = past.timeInMillis))
        assertFalse(scheduler.undoSkip(oneShot.id))
        assertFalse(store.get(oneShot.id)!!.enabled)
        assertTrue(mains(oneShot.id).isEmpty())
    }

    @Test
    fun skipIsRefusedDuringTheOccurrenceAndForADisabledAlarm() {
        val first = save(daily)
        Occurrences.ring(context, daily, isSnooze = false)
        assertFalse(scheduler.skip(daily.id))
        assertNull(store.get(daily.id)!!.skippedTrigger)
        assertEquals(listOf(first), mains(daily.id))
        assertInvariant(context)

        store.save(oneShot.copy(enabled = false))
        assertFalse(scheduler.skip(oneShot.id))
        assertNull(store.get(oneShot.id)!!.skippedTrigger)
    }

    @Test
    fun theSkipExpiresAndTheNextOccurrenceRings() {
        val past = tenMinutesAgo()
        val skipped = past.timeInMillis
        val next = dayAfter(skipped)
        val alarm = daily.copy(hour = past.get(Calendar.HOUR_OF_DAY), minute = past.get(Calendar.MINUTE),
            skippedTrigger = skipped)
        assertEquals(next, save(alarm))

        // Nothing was armed for the skipped trigger and the watchdog, well past
        // its grace, reports no MISSED: it expects the following one.
        assertEquals(next, store.expectedTriggers()[alarm.id])
        runBlocking { MissedAlarmWatchdog.check(context, MissedAlarmWatchdog.snapshot(context)) }
        assertEquals(next, store.expectedTriggers()[alarm.id])
        assertFalse(store.get(alarm.id)!!.isSkipped(System.currentTimeMillis()))

        // The expired Skip no longer shows, and Undo has nothing to restore.
        val activity = main()
        assertEquals("Skip next", row(activity).findViewById<Button>(R.id.skip).text.toString())
        assertEquals(View.GONE, row(activity).findViewById<TextView>(R.id.status).visibility)
        assertFalse(scheduler.undoSkip(alarm.id))

        // A fire is never refused because of a Skip: it rings and the next
        // trigger is armed as usual, through Dismiss too.
        fireMain(alarm.id)
        assertEquals(Occurrence(), store.occurrence(alarm.id))
        assertEquals(listOf(next), mains(alarm.id))
        Occurrences.dismiss(context, alarm.id)
        assertEquals(listOf(next), mains(alarm.id))
        assertEquals(next, store.expectedTriggers()[alarm.id])
        assertTrue(events(EventType.MISSED).isEmpty())

        // An expired Skip does not block the next one.
        assertTrue(scheduler.skip(alarm.id))
        assertEquals(next, store.get(alarm.id)!!.skippedTrigger)
        assertEquals(listOf(dayAfter(next)), mains(alarm.id))
    }

    @Test
    fun bootAndAppStartKeepTheSkip() {
        val first = save(daily)
        scheduler.skip(daily.id)
        BootReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertEquals(listOf(dayAfter(first)), mains(daily.id))
        Robolectric.buildActivity(MainActivity::class.java, Intent()).setup()
        assertEquals(listOf(dayAfter(first)), mains(daily.id))
    }

    @Test
    fun importKeepsTheSkip() {
        val first = scheduler.nextTrigger(daily)!!
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        activity.applyImport(listOf(daily.copy(skippedTrigger = first)))
        val imported = store.all().single()
        assertEquals(first, imported.skippedTrigger)
        assertEquals(listOf(dayAfter(first)), mains(imported.id))
    }

    // List row

    private fun row(activity: MainActivity): View {
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        recycler.measure(0, 0)
        recycler.layout(0, 0, 1000, 2000)
        return recycler.findViewHolderForAdapterPosition(0)!!.itemView
    }

    private fun main() = Robolectric.buildActivity(MainActivity::class.java, Intent()).setup().get().also { idle() }

    @Test
    fun rowOffersSkipAndShowsWhichOccurrenceIsSkipped() {
        val first = save(daily)
        val activity = main()
        val skip = row(activity).findViewById<Button>(R.id.skip)
        assertEquals(View.VISIBLE, skip.visibility)
        assertEquals("Skip next", skip.text.toString())
        assertEquals(View.GONE, row(activity).findViewById<TextView>(R.id.status).visibility)

        skip.performClick()
        idle()
        assertEquals(first, store.get(daily.id)!!.skippedTrigger)
        val status = row(activity).findViewById<TextView>(R.id.status)
        assertEquals("Skips ${AlarmFormatter.day(context, first)}", status.text.toString())
        assertEquals(View.VISIBLE, status.visibility)
        assertEquals("Undo skip", row(activity).findViewById<Button>(R.id.skip).text.toString())

        row(activity).findViewById<Button>(R.id.skip).performClick()
        idle()
        assertNull(store.get(daily.id)!!.skippedTrigger)
        assertEquals(listOf(first), mains(daily.id))
        assertEquals("Skip next", row(activity).findViewById<Button>(R.id.skip).text.toString())
    }

    @Test
    fun aStaleUndoNeverSkips() {
        save(daily)
        scheduler.skip(daily.id)
        val activity = main()
        val undo = row(activity).findViewById<Button>(R.id.skip)
        scheduler.undoSkip(daily.id)
        undo.performClick()
        idle()
        assertNull(store.get(daily.id)!!.skippedTrigger)
    }

    @Test
    fun oneShotAndDisabledRowsHaveNoSkipButton() {
        save(oneShot)
        assertEquals(View.GONE, row(main()).findViewById<Button>(R.id.skip).visibility)
        store.save(oneShot.copy(enabled = false, repeatDays = setOf(Calendar.MONDAY)))
        assertEquals(View.GONE, row(main()).findViewById<Button>(R.id.skip).visibility)
    }

    @Test
    fun skipFromARowDrawnBeforeTheRingOpensTheAlarmScreen() {
        val first = save(daily)
        val activity = main()
        val skip = row(activity).findViewById<Button>(R.id.skip)
        Occurrences.ring(context, daily, isSnooze = false)
        skip.performClick()
        idle()
        assertNull(store.get(daily.id)!!.skippedTrigger)
        assertEquals(listOf(first), mains(daily.id))
        val started = generateSequence { shadowOf(activity).nextStartedActivity }.toList()
        assertTrue(started.any { it.component?.className == AlarmActivity::class.java.name })
        assertEquals(View.GONE, row(activity).findViewById<Button>(R.id.skip).visibility)
    }

    @Test
    fun changingTheTimeClearsTheSkipAndSavingUnchangedKeepsIt() {
        val first = save(daily)
        scheduler.skip(daily.id)
        val activity = main()

        row(activity).performClick()
        idle()
        ShadowDialog.getLatestDialog()!!.findViewById<Button>(R.id.dialog_save).performClick()
        idle()
        assertEquals(first, store.get(daily.id)!!.skippedTrigger)
        assertEquals(listOf(dayAfter(first)), mains(daily.id))

        row(activity).performClick()
        idle()
        val dialog = ShadowDialog.getLatestDialog()!!
        dialog.findViewById<Button>(R.id.dialog_plus5).performClick()
        dialog.findViewById<Button>(R.id.dialog_save).performClick()
        idle()
        val edited = store.get(daily.id)!!
        assertNull(edited.skippedTrigger)
        assertEquals(listOf(scheduler.nextTrigger(edited)), mains(daily.id))
    }

    @Test
    fun switchingOffAndOnClearsTheSkip() {
        val first = save(daily)
        scheduler.skip(daily.id)
        val activity = main()
        val switch = row(activity).findViewById<View>(R.id.enabled)
        switch.performClick()
        idle()
        row(activity).findViewById<View>(R.id.enabled).performClick()
        idle()
        assertNull(store.get(daily.id)!!.skippedTrigger)
        assertEquals(listOf(first), mains(daily.id))
    }
}
