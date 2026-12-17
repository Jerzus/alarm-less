package io.github.jerzus.alarmless

import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Looper
import android.widget.Button
import androidx.core.net.toUri
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.ShadowMediaPlayer.MediaInfo
import org.robolectric.shadows.ShadowMediaPlayer.State
import org.robolectric.shadows.ShadowToast
import org.robolectric.shadows.ShadowToneGenerator
import org.robolectric.shadows.util.DataSource
import java.io.IOException

/** The chosen sound, then the default alarm sound, then a tone; Silent stays
 * silent; saving at alarm volume 0 warns. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SoundFallbackTest {

    private lateinit var context: Application
    private val players = mutableListOf<MediaPlayer>()
    private val chosen = "content://media/internal/audio/media/999".toUri()
    private val default = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { EventLog.clear(context) }
        ShadowMediaPlayer.setCreateListener { player, _ -> players += player }
    }

    private fun works(uri: Uri) = ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, uri), MediaInfo())
    private fun fails(uri: Uri) = ShadowMediaPlayer.addException(DataSource.toDataSource(context, uri), IOException("gone"))

    private fun ring(ringtone: String) {
        val alarm = Alarm(1, 8, 0, label = "Morning", ringtone = ringtone)
        AlarmStore(context).save(alarm)
        Robolectric.buildService(RingtoneService::class.java, RingtoneService.intent(context, alarm))
            .create().startCommand(0, 1)
    }

    private fun soundFailures(expected: Int): List<AlarmEvent> {
        repeat(50) {
            val rows = runBlocking { EventLog.getAll(context) }.filter { it.type == EventType.SOUND_FAILED }
            if (rows.size >= expected) return rows
            Thread.sleep(20)
        }
        throw AssertionError("expected $expected SOUND_FAILED rows")
    }

    @Test
    fun chosenSoundFailsThenDefaultPlays() {
        fails(chosen)
        works(default)
        ring(chosen.toString())

        assertEquals(2, players.size)
        assertEquals(State.END, shadowOf(players[0]).state)
        assertEquals(State.STARTED, shadowOf(players[1]).state)
        assertEquals(DataSource.toDataSource(context, default), shadowOf(players[1]).dataSource)
        val row = soundFailures(1).single()
        assertTrue(row.details!!, row.details!!.startsWith("$chosen: IOException"))
        assertTrue(ShadowToneGenerator.getPlayedTones().isEmpty())
    }

    @Test
    fun laterPlayerErrorMovesOnToDefault() {
        works(chosen)
        works(default)
        ring(chosen.toString())
        assertEquals(State.STARTED, shadowOf(players[0]).state)

        shadowOf(players[0]).invokeErrorListener(MediaPlayer.MEDIA_ERROR_UNKNOWN, 0)

        assertEquals(State.END, shadowOf(players[0]).state)
        assertEquals(State.STARTED, shadowOf(players[1]).state)
        assertTrue(soundFailures(1).single().details!!.startsWith("$chosen: MediaPlayer error"))
    }

    @Test
    fun bothFailThenToneStarts() {
        fails(chosen)
        fails(default)
        ring(chosen.toString())

        assertTrue(players.all { shadowOf(it).state == State.END })
        assertEquals(1, ShadowToneGenerator.getPlayedTones().size)
        val rows = soundFailures(2)
        assertEquals(2, rows.size)
        assertEquals(setOf(chosen.toString(), default.toString()), rows.map { it.details!!.substringBefore(": ") }.toSet())
    }

    @Test
    fun silentAlarmStartsNothingAndLogsNothing() {
        ring(RingtoneService.RINGTONE_SILENT)

        assertTrue(players.isEmpty())
        assertTrue(ShadowToneGenerator.getPlayedTones().isEmpty())
        Thread.sleep(200)
        assertTrue(runBlocking { EventLog.getAll(context) }.none { it.type == EventType.SOUND_FAILED })
    }

    private fun saveNewAlarmAtAlarmVolume(volume: Int): CharSequence? {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.setStreamVolume(AudioManager.STREAM_ALARM, volume, 0)
        val activity = Robolectric.buildActivity(MainActivity::class.java, Intent()).setup().get()
        activity.findViewById<android.view.View>(R.id.fab).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        ShadowDialog.getLatestDialog()!!.findViewById<Button>(R.id.dialog_save).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        return ShadowToast.getTextOfLatestToast()
    }

    @Test
    fun savingAtAlarmVolumeZeroWarns() {
        assertEquals(context.getString(R.string.alarm_volume_zero), saveNewAlarmAtAlarmVolume(0))
    }

    @Test
    fun savingAtAlarmVolumeAboveZeroDoesNotWarn() {
        assertNotEquals(context.getString(R.string.alarm_volume_zero), saveNewAlarmAtAlarmVolume(3))
    }
}
