package io.github.jerzus.alarmless

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import androidx.core.net.toUri
import androidx.recyclerview.widget.RecyclerView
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.ShadowMediaPlayer.MediaInfo
import org.robolectric.shadows.ShadowToast
import org.robolectric.shadows.util.DataSource
import java.time.Duration

/** A Test Ring plays the real thing for the Alarm as edited, and stores and arms nothing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TestRingTest {

    private lateinit var context: Application
    private lateinit var store: AlarmStore
    private val players = mutableListOf<MediaPlayer>()
    private val testSound = "content://media/internal/audio/media/1".toUri()
    private val realSound = "content://media/internal/audio/media/2".toUri()

    private val alarmManager
        get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private val saved = Alarm(1, 8, 0, label = "Morning", enabled = false, ringtone = testSound.toString())

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        store = AlarmStore(context)
        AlarmReceiver.resetForTest()
        context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { EventLog.clear(context) }
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }
        drainServices()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        // Longer than any idle below: a looping 0 ms sound would spin the shadow looper forever.
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, testSound), MediaInfo(10 * 60_000, 0))
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, realSound), MediaInfo(10 * 60_000, 0))
        ShadowMediaPlayer.setCreateListener { player, _ -> players += player }
    }

    @After
    fun tearDown() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun drainServices() {
        while (shadowOf(context).nextStoppedService != null) Unit
        while (shadowOf(context).nextStartedService != null) Unit
    }

    private fun prefsSnapshot() =
        context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE).all.toString()

    private fun testRows() = runBlocking { EventLog.getAll(context) }.filter { it.type == EventType.TEST }

    /** Opens the saved Alarm's edit dialog, changes label and kind without saving, presses Test. */
    private fun pressTestInEditDialog(): MainActivity {
        store.save(saved)
        val activity = Robolectric.buildActivity(MainActivity::class.java, Intent()).setup().get()
        idle()
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        recycler.measure(0, 0)
        recycler.layout(0, 0, 1000, 2000)
        recycler.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
        idle()
        val dialog = ShadowDialog.getLatestDialog()!!
        dialog.findViewById<EditText>(R.id.dialog_label).setText("Edited")
        dialog.findViewById<Button>(R.id.dialog_challenge).performClick()
        idle()
        val list = ShadowDialog.getLatestDialog()!!.findViewById<ListView>(androidx.appcompat.R.id.select_dialog_listview)
        shadowOf(list).performItemClick(ChallengeKind.MATH.ordinal)
        idle()
        drainServices()
        while (shadowOf(activity).nextStartedActivity != null) Unit
        prefsBeforeTest = prefsSnapshot()
        armedBeforeTest = shadowOf(alarmManager).scheduledAlarms.size
        dialog.findViewById<Button>(R.id.dialog_test).performClick()
        idle()
        return activity
    }

    private var prefsBeforeTest = ""
    private var armedBeforeTest = 0

    @Test
    fun testButtonStartsServiceAndScreenForTheAlarmAsEditedAndTouchesNothing() {
        val activity = pressTestInEditDialog()

        val service = shadowOf(context).nextStartedService
        val screen = shadowOf(activity).nextStartedActivity
        for (intent in listOf(service, screen)) {
            val alarm = RingtoneService.testAlarm(intent)!!
            assertEquals("Edited", alarm.label)
            assertEquals(ChallengeKind.MATH, alarm.challenge)
            assertEquals(testSound.toString(), alarm.ringtone)
        }
        assertEquals(RingtoneService::class.java.name, service.component?.className)
        assertEquals(AlarmActivity::class.java.name, screen.component?.className)
        assertEquals("store untouched", prefsBeforeTest, prefsSnapshot())
        assertEquals("nothing armed", armedBeforeTest, shadowOf(alarmManager).scheduledAlarms.size)
        assertTrue(store.occurrences().isEmpty())
        assertEquals("Math", testRows().single().details)
    }

    @Test
    fun serviceRingsTheEditedSoundAndStopsByItselfAfterFiveMinutes() {
        val alarm = saved.copy(label = "Edited")
        val controller = Robolectric.buildService(RingtoneService::class.java, RingtoneService.testIntent(context, alarm))
            .create().startCommand(0, 1)
        assertEquals(DataSource.toDataSource(context, testSound), shadowOf(players.single()).dataSource)
        val notification = shadowOf(controller.get()).lastForegroundNotification
        assertTrue("no Snooze or Dismiss on a Test Ring", notification.actions.isNullOrEmpty())
        assertNull(notification.fullScreenIntent)

        idleFor(Occurrences.RING_DURATION_MS)
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        assertTrue(store.occurrences().isEmpty())
        assertTrue(shadowOf(alarmManager).scheduledAlarms.isEmpty())
    }

    private fun testScreen(challenge: ChallengeKind): AlarmActivity {
        val alarm = saved.copy(challenge = challenge)
        assertTrue(Occurrences.testRing(context, alarm))
        return Robolectric.buildActivity(AlarmActivity::class.java, AlarmActivity.testIntent(context, alarm)).setup().get()
    }

    private fun assertEndedCleanly(activity: AlarmActivity) {
        assertTrue(activity.isFinishing)
        assertEquals(RingtoneService::class.java.name, shadowOf(context).nextStoppedService?.component?.className)
        assertTrue(store.occurrences().isEmpty())
        assertTrue(shadowOf(alarmManager).scheduledAlarms.isEmpty())
    }

    @Test
    fun screenHasNoSnoozeAndCompletingTheChallengeStopsIt() {
        val activity = testScreen(ChallengeKind.TAP)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.snooze).visibility)
        assertEquals(context.getString(R.string.test_ring),
            activity.findViewById<android.widget.TextView>(R.id.status).text.toString())
        activity.findViewById<Button>(R.id.dismiss).performClick()
        idle()
        assertEndedCleanly(activity)
        assertTrue(runBlocking { EventLog.getAll(context) }.none { it.type == EventType.DISMISSED })
    }

    @Test
    fun backClosesIt() {
        val activity = testScreen(ChallengeKind.HOLD)
        activity.onBackPressedDispatcher.onBackPressed()
        idle()
        assertEndedCleanly(activity)
    }

    @Test
    fun realFireDuringATestRingTakesOverAsANormalOccurrence() {
        val real = Alarm(2, 8, 0, label = "Real", ringtone = realSound.toString())
        store.save(real)
        val activity = testScreen(ChallengeKind.TAP)
        val service = Robolectric.buildService(RingtoneService::class.java, RingtoneService.testIntent(context, saved))
            .create().startCommand(0, 1)
        drainServices()

        // The real Alarm fires: AlarmReceiver -> Occurrences.ring -> the service.
        AlarmReceiver().onReceive(context, Intent(AlarmScheduler.ACTION_ALARM).putExtra(AlarmScheduler.EXTRA_ALARM_ID, 2L))
        assertEquals(Occurrence(), store.occurrence(2))
        assertInvariant(context)
        service.withIntent(shadowOf(context).nextStartedService).startCommand(0, 2)
        assertEquals(DataSource.toDataSource(context, realSound), shadowOf(players.last()).dataSource)
        assertEquals(ShadowMediaPlayer.State.END, shadowOf(players.first()).state)

        // Finishing the test screen leaves the real ring alone.
        activity.findViewById<Button>(R.id.dismiss).performClick()
        idle()
        assertNull(shadowOf(context).nextStoppedService)

        // Unanswered, it Auto-snoozes like any Occurrence, not the Test Ring's plain stop.
        idleFor(Occurrences.RING_DURATION_MS)
        assertNotNull(store.occurrence(2)!!.snoozedUntil)
        assertEquals(1, store.occurrence(2)!!.autoSnoozes)
        assertInvariant(context)
    }

    @Test
    fun testButtonOnlyExplainsItselfWhileAnAlarmIsRinging() {
        val real = Alarm(2, 9, 0, label = "Real", ringtone = RingtoneService.RINGTONE_SILENT) // row 1, after "Morning"
        store.save(real)
        Occurrences.ring(context, real, isSnooze = false)
        val activity = pressTestInEditDialog()

        assertEquals(context.getString(R.string.test_refused), ShadowToast.getTextOfLatestToast())
        assertNull(RingtoneService.testAlarm(shadowOf(context).nextStartedService))
        assertTrue(generateSequence { shadowOf(activity).nextStartedActivity }
            .none { RingtoneService.testAlarm(it) != null })
        assertTrue(testRows().isEmpty())
    }
}
