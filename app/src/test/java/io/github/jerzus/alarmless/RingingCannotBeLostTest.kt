package io.github.jerzus.alarmless

import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Looper
import android.view.KeyEvent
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
import java.time.Duration
import java.util.Calendar

/** A swiped notification, Back, volume keys and the launcher cannot
 * lose a Ringing alarm. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RingingCannotBeLostTest {

    private lateinit var context: Application
    private lateinit var store: AlarmStore

    private val alarm = Alarm(1, 8, 0, label = "Morning", repeatDays = setOf(Calendar.MONDAY),
        ringtone = RingtoneService.RINGTONE_SILENT)

    private val alarmManager
        get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private val notificationManager
        get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private val audio
        get() = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        store = AlarmStore(context)
        AlarmReceiver.resetForTest()
        context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { EventLog.clear(context) }
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }
        notificationManager.cancelAll()
        while (shadowOf(context).nextStoppedService != null) Unit
        store.save(alarm)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
    }

    @After
    fun tearDown() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun ring() {
        Occurrences.ring(context, alarm, isSnooze = false)
        idle()
    }

    /** The system sends the notification's own delete intent on a swipe. */
    private fun swipeAway() {
        val deleteIntent = AlarmNotifier.build(context, alarm).deleteIntent
        notificationManager.cancelAll()
        AlarmReceiver().onReceive(context, shadowOf(deleteIntent).savedIntent)
        idle()
    }

    private fun posted() = notificationManager.activeNotifications.map { it.id }

    @Test
    fun swipedNotificationIsPostedAgainWhileRinging() {
        ring()
        swipeAway()
        assertEquals(listOf(AlarmNotifier.NOTIFICATION_ID), posted())
        val again = notificationManager.activeNotifications.single().notification
        assertTrue(again.flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    @Test
    fun swipeAfterDismissOrSnoozePostsNothing() {
        ring()
        Occurrences.snooze(context, alarm.id)
        swipeAway()
        assertTrue(posted().isEmpty())

        Occurrences.ring(context, alarm, isSnooze = true)
        Occurrences.dismiss(context, alarm.id)
        swipeAway()
        assertTrue(posted().isEmpty())
    }

    @Test
    fun backOnAlarmScreenDoesNothing() {
        ring()
        val armed = shadowOf(alarmManager).scheduledAlarms.map { it.triggerAtMs }
        val activity = Robolectric.buildActivity(AlarmActivity::class.java, AlarmActivity.intent(context, alarm.id))
            .setup().get()
        activity.onBackPressedDispatcher.onBackPressed()
        idle()

        assertFalse(activity.isFinishing)
        assertNull("service was stopped", shadowOf(context).nextStoppedService)
        assertEquals(Occurrence(), store.occurrence(alarm.id))
        assertEquals(armed, shadowOf(alarmManager).scheduledAlarms.map { it.triggerAtMs })
        Thread.sleep(300)
        assertTrue(runBlocking { EventLog.getAll(context) }.none { it.type == EventType.SNOOZED })
    }

    @Test
    fun volumeKeysAreConsumedOnAlarmScreen() {
        ring()
        val activity = Robolectric.buildActivity(AlarmActivity::class.java, AlarmActivity.intent(context, alarm.id))
            .setup().get()
        for (key in listOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE)) {
            assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key)))
            assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key)))
        }
    }

    @Test
    fun resumingMainActivityDuringRingOpensAlarmScreen() {
        ring()
        val main = Robolectric.buildActivity(MainActivity::class.java, Intent()).setup().get()
        val started = generateSequence { shadowOf(main).nextStartedActivity }.toList()
        val alarmScreen = started.single { it.component?.className == AlarmActivity::class.java.name }
        assertEquals(alarm.id, alarmScreen.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1))
    }

    @Test
    fun resumingMainActivityWhileSnoozedOpensNothing() {
        ring()
        Occurrences.snooze(context, alarm.id)
        val main = Robolectric.buildActivity(MainActivity::class.java, Intent()).setup().get()
        val started = generateSequence { shadowOf(main).nextStartedActivity }.toList()
        assertTrue(started.none { it.component?.className == AlarmActivity::class.java.name })
    }

    private fun startService() =
        Robolectric.buildService(RingtoneService::class.java, RingtoneService.intent(context, alarm))
            .create().startCommand(0, 1)

    @Test
    fun loweredAlarmVolumeIsPutBackWithinASecond() {
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 5, 0)
        startService()
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 1, 0)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000))
        assertEquals(5, audio.getStreamVolume(AudioManager.STREAM_ALARM))
    }

    @Test
    fun raisedAlarmVolumeIsLeftAlone() {
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 3, 0)
        startService()
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 6, 0)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3_000))
        assertEquals(6, audio.getStreamVolume(AudioManager.STREAM_ALARM))
    }
}
