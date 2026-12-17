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
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.runBlocking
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.util.Calendar

/** From Ringing until Dismissed the only way out is the alarm screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OccurrenceLockTest {

    private lateinit var context: Application
    private lateinit var store: AlarmStore

    private val alarm = Alarm(1, 8, 0, label = "Morning", repeatDays = setOf(Calendar.MONDAY),
        ringtone = RingtoneService.RINGTONE_SILENT)

    private val alarmManager
        get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        store = AlarmStore(context)
        AlarmReceiver.resetForTest()
        context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { EventLog.clear(context) }
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }
        while (shadowOf(context).nextStartedService != null) Unit
        store.save(alarm)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun ring() {
        Occurrences.ring(context, alarm, isSnooze = false)
        idle()
    }

    private fun main(): ActivityController<MainActivity> =
        Robolectric.buildActivity(MainActivity::class.java, Intent()).setup().also { idle() }

    private fun row(activity: MainActivity): View {
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        recycler.measure(0, 0)
        recycler.layout(0, 0, 1000, 2000)
        return recycler.findViewHolderForAdapterPosition(0)!!.itemView
    }

    private fun startedAlarmScreens(activity: MainActivity) =
        generateSequence { shadowOf(activity).nextStartedActivity }
            .filter { it.component?.className == AlarmActivity::class.java.name }
            .map { it.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1) }
            .toList()

    private fun assertLocked(row: View, status: String) {
        assertEquals(View.VISIBLE, row.findViewById<TextView>(R.id.status).visibility)
        assertEquals(status, row.findViewById<TextView>(R.id.status).text.toString())
        assertFalse(row.findViewById<MaterialSwitch>(R.id.enabled).isEnabled)
        assertEquals(View.INVISIBLE, row.findViewById<View>(R.id.delete).visibility)
    }

    private fun assertTapOpensAlarmScreen(activity: MainActivity) {
        startedAlarmScreens(activity)
        val dialogsBefore = ShadowDialog.getShownDialogs().size
        row(activity).performClick()
        idle()
        assertEquals(listOf(alarm.id), startedAlarmScreens(activity))
        assertEquals(dialogsBefore, ShadowDialog.getShownDialogs().size)
    }

    @Test
    fun ringingRowIsLockedAndOpensAlarmScreen() {
        ring()
        val activity = main().get()
        assertLocked(row(activity), "Ringing")
        assertTapOpensAlarmScreen(activity)
    }

    @Test
    fun snoozedRowIsLockedAndOpensAlarmScreen() {
        ring()
        Occurrences.snooze(context, alarm.id)
        val activity = main().get()
        val until = store.occurrence(alarm.id)!!.snoozedUntil!!
        assertLocked(row(activity), "Snoozed until ${AlarmFormatter.time(until)}")
        assertTapOpensAlarmScreen(activity)
    }

    @Test
    fun rowIsBackToNormalAfterDismiss() {
        ring()
        val controller = main()
        Occurrences.dismiss(context, alarm.id)
        controller.pause().resume()
        idle()
        // submitList diffs on a background thread: wait for the new list.
        val adapter = controller.get().findViewById<RecyclerView>(R.id.recycler).adapter as AlarmAdapter
        var tries = 0
        while (adapter.currentList.single().second != null && tries++ < 100) {
            Thread.sleep(20)
            idle()
        }
        val row = row(controller.get())
        assertEquals(View.GONE, row.findViewById<TextView>(R.id.status).visibility)
        assertTrue(row.findViewById<MaterialSwitch>(R.id.enabled).isEnabled)
        assertEquals(View.VISIBLE, row.findViewById<View>(R.id.delete).visibility)
        row.performClick()
        idle()
        assertNotNull("edit dialog", ShadowDialog.getLatestDialog()?.findViewById<View>(R.id.dialog_save))
    }

    @Test
    fun stalePressesOnDeleteAndSwitchChangeNothing() {
        // The row was drawn before the Alarm started Ringing.
        val activity = main().get()
        val row = row(activity)
        ring()
        row.findViewById<View>(R.id.delete).performClick()
        row.findViewById<MaterialSwitch>(R.id.enabled).performClick()
        idle()
        assertEquals(alarm, store.get(alarm.id))
        assertEquals(Occurrence(), store.occurrence(alarm.id))
        assertTrue(startedAlarmScreens(activity).isNotEmpty())
    }

    /** Opens the edit dialog, then the Alarm starts Ringing, then [button] is pressed. */
    private fun pressInDialogOpenedBeforeTheRing(button: Int) {
        val activity = main().get()
        row(activity).performClick()
        idle()
        val dialog = ShadowDialog.getLatestDialog()!!
        ring()
        dialog.findViewById<Button>(button).performClick()
        idle()
        assertEquals(alarm, store.get(alarm.id))
        assertEquals(Occurrence(), store.occurrence(alarm.id))
        assertEquals(listOf(alarm.id), startedAlarmScreens(activity).distinct())
    }

    @Test
    fun editDialogOpenedBeforeTheRingCannotSave() = pressInDialogOpenedBeforeTheRing(R.id.dialog_save)

    @Test
    fun editDialogOpenedBeforeTheRingCannotDelete() = pressInDialogOpenedBeforeTheRing(R.id.dialog_delete)

    private fun settings() = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()

    private val refused get() = context.getString(R.string.refused_during_occurrence)

    @Test
    fun importAndRemoveInactiveAreRefusedDuringAnOccurrence() {
        val inactive = Alarm(2, 9, 0, enabled = false)
        store.save(inactive)
        ring()
        Occurrences.snooze(context, alarm.id)
        val before = store.all()
        val activity = settings()

        activity.findViewById<View>(R.id.importRow).performClick()
        idle()
        assertNull(shadowOf(activity).nextStartedActivity)
        assertEquals(refused, ShadowToast.getTextOfLatestToast())

        activity.findViewById<View>(R.id.removeInactiveRow).performClick()
        idle()
        assertNull(ShadowDialog.getLatestDialog())

        activity.applyImport(listOf(Alarm(9, 6, 30)))
        activity.removeInactive(listOf(inactive))
        idle()
        assertEquals(before, store.all())
        assertNotNull(store.occurrence(alarm.id))
    }

    @Test
    fun removeInactiveWorksWithoutAnOccurrence() {
        val inactive = Alarm(2, 9, 0, enabled = false)
        store.save(inactive)
        settings().removeInactive(listOf(inactive))
        assertNull(store.get(inactive.id))
    }

    @Test
    fun alarmScreenOnSnoozedOccurrencePlaysNothingAndDismissEndsIt() {
        ring()
        Occurrences.snooze(context, alarm.id)
        while (shadowOf(context).nextStartedService != null) Unit
        val until = store.occurrence(alarm.id)!!.snoozedUntil!!

        val activity = Robolectric.buildActivity(AlarmActivity::class.java, AlarmActivity.intent(context, alarm.id))
            .setup().get()
        assertNull("no service for a snoozed Occurrence", shadowOf(context).nextStartedService)
        assertEquals(View.GONE, activity.findViewById<Button>(R.id.snooze).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<Button>(R.id.dismiss).visibility)
        assertEquals("Snoozed until ${AlarmFormatter.time(until)}",
            activity.findViewById<TextView>(R.id.status).text.toString())

        activity.findViewById<Button>(R.id.dismiss).performClick()
        idle()
        assertNull(store.occurrence(alarm.id))
        assertTrue(shadowOf(alarmManager).scheduledAlarms.none {
            shadowOf(it.operation).savedIntent.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false)
        })
    }

    @Test
    fun ringWhileSnoozedScreenIsOpenSwitchesItToRinging() {
        ring()
        Occurrences.snooze(context, alarm.id)
        val controller = Robolectric.buildActivity(AlarmActivity::class.java, AlarmActivity.intent(context, alarm.id))
            .setup()
        Occurrences.ring(context, alarm, isSnooze = true)
        // The full-screen intent reaches the open singleTask screen.
        controller.newIntent(AlarmActivity.intent(context, alarm.id))
        idle()
        assertEquals(View.VISIBLE, controller.get().findViewById<Button>(R.id.snooze).visibility)
        assertEquals(View.GONE, controller.get().findViewById<TextView>(R.id.status).visibility)
    }

    @Test
    fun ringWhileSnoozedScreenIsInFrontSwitchesItWithoutAnIntent() {
        ring()
        Occurrences.snooze(context, alarm.id)
        val controller = Robolectric.buildActivity(AlarmActivity::class.java, AlarmActivity.intent(context, alarm.id))
            .setup()
        // Android shows the ring as a heads-up: nothing reaches the open screen.
        Occurrences.ring(context, alarm, isSnooze = true)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        assertEquals(View.VISIBLE, controller.get().findViewById<Button>(R.id.snooze).visibility)
        assertEquals(View.GONE, controller.get().findViewById<TextView>(R.id.status).visibility)
    }

    @Test
    fun alarmScreenOnRingingOccurrenceStartsTheService() {
        ring()
        while (shadowOf(context).nextStartedService != null) Unit
        Robolectric.buildActivity(AlarmActivity::class.java, AlarmActivity.intent(context, alarm.id)).setup()
        assertEquals(RingtoneService::class.java.name, shadowOf(context).nextStartedService?.component?.className)
    }
}
