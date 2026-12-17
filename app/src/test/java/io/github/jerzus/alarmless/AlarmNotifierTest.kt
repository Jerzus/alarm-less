package io.github.jerzus.alarmless

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Manual S11/11.5 (notification buttons fit): assert the ringing
 * notification actually carries the two expected actions. Layout
 * truncation itself stays a manual eyeball check.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlarmNotifierTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun ringingNotificationHasSnoozeAndDismissActions() {
        val notification = AlarmNotifier.build(context, Alarm(1, 8, 0, label = "Morning"))
        val actions = notification.actions
        assertNotNull(actions)
        assertEquals(2, actions!!.size)
        assertEquals(context.getString(R.string.snooze), actions[0].title.toString())
        assertEquals(context.getString(R.string.dismiss), actions[1].title.toString())
    }

    @Test
    fun notificationActionsGoToTheReceiver() {
        // The receiver's ACTION_SNOOZE uses AlarmStore.snoozeMinutes()
        // (AlarmReceiverTest.snoozeUsesConfiguredDuration).
        val actions = AlarmNotifier.build(context, Alarm(7, 8, 0)).actions
        val snooze = shadowOf(actions[0].actionIntent).savedIntent
        val dismiss = shadowOf(actions[1].actionIntent).savedIntent
        assertEquals(AlarmReceiver::class.java.name, snooze.component?.className)
        assertEquals(AlarmScheduler.ACTION_SNOOZE, snooze.action)
        assertEquals(7L, snooze.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1))
        assertEquals(AlarmReceiver::class.java.name, dismiss.component?.className)
        assertEquals(AlarmScheduler.ACTION_DISMISS, dismiss.action)
        assertEquals(7L, dismiss.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1))
    }

    @Test
    fun ringingNotificationCarriesFullScreenContentIntent() {
        val notification = AlarmNotifier.build(context, Alarm(1, 8, 0))
        assertNotNull(notification.contentIntent)
    }
}
