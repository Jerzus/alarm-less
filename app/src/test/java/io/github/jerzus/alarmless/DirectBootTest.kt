package io.github.jerzus.alarmless

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import java.util.Calendar

/** Before the first unlock after a reboot only device-protected storage is
 * readable, and LOCKED_BOOT_COMPLETED is the boot broadcast that arrives. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DirectBootTest {

    private lateinit var context: Context
    private lateinit var store: AlarmStore
    private val deviceProtected get() = context.createDeviceProtectedStorageContext()

    private val alarmManager
        get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        deviceProtected.getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { EventLog.clear(context) }
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }
        store = AlarmStore(context)
    }

    @Test
    fun storeOpensOnDeviceProtectedContext() {
        store.save(Alarm(1, 8, 0))
        assertTrue(deviceProtected.getSharedPreferences("alarmless", Context.MODE_PRIVATE).contains("alarms"))
        assertFalse(context.getSharedPreferences("alarmless", Context.MODE_PRIVATE).contains("alarms"))
    }

    @Test
    fun eventLogOpensOnDeviceProtectedContext() {
        val path = File(EventLog.getDb(context).openHelper.writableDatabase.path!!)
        assertEquals("alarm-events", path.name)
        // The database is built once per JVM, under an earlier test's temp root,
        // so compare which data directory it is in, not the full path.
        val dataDir = path.parentFile!!.parentFile!!.name
        assertEquals(deviceProtected.dataDir.name, dataDir)
        assertNotEquals(context.dataDir.name, dataDir)
    }

    private fun send(action: String) {
        BootReceiver().onReceive(context, Intent(action))
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Every armed AlarmManager entry, as comparable values. */
    private fun armed() = shadowOf(alarmManager).scheduledAlarms.map {
        val intent = shadowOf(it.operation).savedIntent
        listOf(it.type, it.triggerAtMs, intent.action, intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1),
            intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false))
    }.sortedBy { it.toString() }

    private fun mains() = shadowOf(alarmManager).scheduledAlarms
        .map { shadowOf(it.operation).savedIntent }
        .filter { it.action == AlarmScheduler.ACTION_ALARM && !it.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false) }
        .map { it.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1) }
        .toSet()

    @Test
    fun lockedBootRearmsEveryEnabledAlarm() {
        store.save(Alarm(1, 8, 0, repeatDays = setOf(Calendar.MONDAY)))
        store.save(Alarm(2, 9, 0))
        store.save(Alarm(3, 10, 0, enabled = false))
        send(Intent.ACTION_LOCKED_BOOT_COMPLETED)
        assertEquals(setOf(1L, 2L), mains())
    }

    @Test
    fun followingBootCompletedLeavesTheSameEntries() {
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
        store.save(Alarm(1, 8, 0, repeatDays = setOf(Calendar.MONDAY)))
        store.save(Alarm(2, 9, 0))
        // Ringing when the phone is unlocked: its re-ring must not move.
        store.setOccurrence(2, Occurrence())
        send(Intent.ACTION_LOCKED_BOOT_COMPLETED)
        val afterLocked = armed()
        assertInvariant(context)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        send(Intent.ACTION_BOOT_COMPLETED)

        assertEquals(afterLocked, armed())
        assertInvariant(context)
    }

    @Test
    fun nextBootIsHandledAgain() {
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
        store.save(Alarm(1, 8, 0, repeatDays = setOf(Calendar.MONDAY)))
        send(Intent.ACTION_LOCKED_BOOT_COMPLETED)
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }

        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 8)
        send(Intent.ACTION_BOOT_COMPLETED)

        assertEquals(setOf(1L), mains())
    }
}
