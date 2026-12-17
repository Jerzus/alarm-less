package io.github.jerzus.alarmless

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.NumberPicker
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.runBlocking
import org.junit.After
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
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.util.Calendar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SnoozeLimitTest {

    private lateinit var context: Application
    private lateinit var store: AlarmStore

    private val alarm = Alarm(1, 8, 0, repeatDays = setOf(Calendar.MONDAY), ringtone = RingtoneService.RINGTONE_SILENT)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        store = AlarmStore(context)
        context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { EventLog.clear(context) }
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }
        drainStopped()
        store.save(alarm)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
    }

    @After
    fun tearDown() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
    }

    private fun drainStopped() {
        while (shadowOf(context).nextStoppedService != null) Unit
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun ring(isSnooze: Boolean = false) {
        Occurrences.ring(context, alarm, isSnooze)
        idle()
    }

    /** User Snooze from the notification action. */
    private fun snoozeFromNotification() {
        AlarmReceiver().onReceive(
            context,
            Intent(context, AlarmReceiver::class.java)
                .setAction(AlarmScheduler.ACTION_SNOOZE)
                .putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id),
        )
        idle()
    }

    private fun alarmScreen() = Robolectric.buildActivity(
        AlarmActivity::class.java,
        AlarmActivity.intent(context, alarm.id),
    ).setup().get()

    private fun snoozedCount(): Int {
        Thread.sleep(300)
        return runBlocking { EventLog.getAll(context) }.count { it.type == EventType.SNOOZED }
    }

    @Test
    fun defaultLimitIsThree() {
        assertEquals(3, store.snoozeLimit())
        assertEquals(3, Occurrences.snoozesLeft(context, alarm.id))
    }

    @Test
    fun withLimitThreeTheFourthSnoozeIsRefusedAndRingingContinues() {
        ring()
        repeat(3) {
            assertTrue(Occurrences.snooze(context, alarm.id))
            ring(isSnooze = true)
        }
        drainStopped()

        assertFalse(Occurrences.snooze(context, alarm.id))
        snoozeFromNotification()

        assertNull("service was stopped", shadowOf(context).nextStoppedService)
        val occurrence = store.occurrence(alarm.id)!!
        assertNull(occurrence.snoozedUntil)
        assertEquals(3, occurrence.snoozes)
        assertEquals(3, snoozedCount())
    }

    @Test
    fun alarmScreenShowsSnoozesLeft() {
        ring()
        Occurrences.snooze(context, alarm.id)
        ring(isSnooze = true)
        val snooze = alarmScreen().findViewById<Button>(R.id.snooze)
        assertEquals(View.VISIBLE, snooze.visibility)
        assertEquals("Hold to snooze (2 left)", snooze.text.toString())
    }

    @Test
    fun usedUpLimitHidesSnoozeAndBackDoesNotSilence() {
        store.setSnoozeLimit(1)
        ring()
        Occurrences.snooze(context, alarm.id)
        ring(isSnooze = true)
        drainStopped()
        val activity = alarmScreen()
        assertEquals(View.GONE, activity.findViewById<Button>(R.id.snooze).visibility)
        activity.onBackPressedDispatcher.onBackPressed()
        idle()
        assertFalse(activity.isFinishing)
        assertNull(shadowOf(context).nextStoppedService)
        assertNull(store.occurrence(alarm.id)!!.snoozedUntil)
    }

    @Test
    fun withLimitZeroNoSnoozeFromTheFirstRing() {
        store.setSnoozeLimit(0)
        ring()
        assertEquals(View.GONE, alarmScreen().findViewById<Button>(R.id.snooze).visibility)
        val actions = AlarmNotifier.build(context, alarm).actions
        assertEquals(listOf(context.getString(R.string.dismiss)), actions.map { it.title.toString() })
    }

    @Test
    fun autoSnoozeStillHappensAfterTheLimitIsUsedUp() {
        store.setSnoozeLimit(1)
        ring()
        Occurrences.snooze(context, alarm.id)
        ring(isSnooze = true)
        drainStopped()
        Robolectric.buildService(RingtoneService::class.java, RingtoneService.intent(context, alarm))
            .create().startCommand(0, 1)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(Occurrences.RING_DURATION_MS))
        val occurrence = store.occurrence(alarm.id)!!
        assertEquals(1, occurrence.autoSnoozes)
        assertEquals(1, occurrence.snoozes)
        assertEquals(RingtoneService::class.java.name, shadowOf(context).nextStoppedService?.component?.className)
    }

    @Test
    fun limitAppliesPerOccurrence() {
        store.setSnoozeLimit(1)
        ring()
        assertTrue(Occurrences.snooze(context, alarm.id))
        ring(isSnooze = true)
        assertEquals(0, Occurrences.snoozesLeft(context, alarm.id))
        Occurrences.dismiss(context, alarm.id)
        // Next day's Occurrence.
        ring()
        assertEquals(1, Occurrences.snoozesLeft(context, alarm.id))
        assertTrue(Occurrences.snooze(context, alarm.id))
    }

    @Test
    fun settingsPickerSavesTheLimit() {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        activity.findViewById<View>(R.id.snoozeLimitRow).performClick()
        idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        fun picker(view: View): NumberPicker? = when (view) {
            is NumberPicker -> view
            is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { picker(view.getChildAt(it)) }
            else -> null
        }
        val numberPicker = picker(dialog.window!!.decorView)!!
        assertEquals(0, numberPicker.minValue)
        assertEquals(10, numberPicker.maxValue)
        numberPicker.value = 0
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(0, store.snoozeLimit())
        assertEquals("0", activity.findViewById<android.widget.TextView>(R.id.snoozeLimitValue).text.toString())
    }
}
