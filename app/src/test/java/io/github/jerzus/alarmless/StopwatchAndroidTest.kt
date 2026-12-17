package io.github.jerzus.alarmless

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.widget.Button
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
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StopwatchAndroidTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    @Before
    fun clear() {
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        manager.cancelAll()
    }

    private fun notification(): Notification? = shadowOf(manager).getNotification(Stopwatches.NOTIFICATION_ID)

    private fun actionTitles() = notification()!!.actions.map { it.title.toString() }

    @Test
    fun startPostsARunningNotificationWithPauseAndLap() {
        Stopwatches.act(context, Stopwatches.ACTION_START)
        assertTrue(AlarmStore(context).stopwatch().running)
        assertTrue(notification()!!.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
        assertEquals(listOf("Pause", "Lap"), actionTitles())
    }

    @Test
    fun pauseSwitchesToResumeAndResetAndResetCancels() {
        Stopwatches.act(context, Stopwatches.ACTION_START)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
        Stopwatches.act(context, Stopwatches.ACTION_PAUSE)
        assertEquals(listOf("Resume", "Reset"), actionTitles())
        assertFalse(notification()!!.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
        assertEquals("00:03.00", notification()!!.extras.getCharSequence(Notification.EXTRA_TEXT).toString())

        Stopwatches.act(context, Stopwatches.ACTION_RESET)
        assertNull(notification())
        assertTrue(AlarmStore(context).stopwatch().isReset)
    }

    @Test
    fun notificationActionsReachTheReceiverAndChangeTheStore() {
        Stopwatches.act(context, Stopwatches.ACTION_START)
        val lap = shadowOf(notification()!!.actions[1].actionIntent).savedIntent
        assertEquals(StopwatchReceiver::class.java.name, lap.component?.className)

        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        StopwatchReceiver().onReceive(context, lap)
        // A fresh store, as after process death.
        assertEquals(listOf(2_000L), AlarmStore(context).stopwatch().laps)
    }

    @Test
    fun screenButtonsFollowTheState() {
        val activity = Robolectric.buildActivity(StopwatchActivity::class.java).setup().get()
        val primary = activity.findViewById<Button>(R.id.primary)
        val secondary = activity.findViewById<Button>(R.id.secondary)
        assertEquals("Start", primary.text)

        primary.performClick()
        assertEquals("Pause", primary.text)
        assertEquals("Lap", secondary.text)
        secondary.performClick()
        assertEquals(1, AlarmStore(context).stopwatch().laps.size)

        primary.performClick()
        assertEquals("Resume", primary.text)
        assertEquals("Reset", secondary.text)
        secondary.performClick()
        assertTrue(AlarmStore(context).stopwatch().isReset)
        assertEquals("Start", primary.text)
    }

    @Test
    fun toolbarIconOpensTheStopwatch() {
        val activity = Robolectric.buildActivity(MainActivity::class.java, Intent()).setup().get()
        activity.findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar)
            .menu.performIdentifierAction(R.id.action_stopwatch, 0)
        assertEquals(
            StopwatchActivity::class.java.name,
            shadowOf(activity).nextStartedActivity.component?.className,
        )
    }
}
