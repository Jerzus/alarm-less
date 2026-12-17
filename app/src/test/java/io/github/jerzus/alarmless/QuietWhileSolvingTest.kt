package io.github.jerzus.alarmless

import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Looper
import android.os.VibratorManager
import androidx.core.net.toUri
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.ShadowMediaPlayer.MediaInfo
import org.robolectric.shadows.ShadowToneGenerator
import org.robolectric.shadows.util.DataSource
import java.io.IOException
import java.time.Duration

/** A typed Dismiss Challenge silences the Ringing for QUIET_MS after each interaction. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QuietWhileSolvingTest {

    private lateinit var context: Application
    private val players = mutableListOf<MediaPlayer>()
    private val chosen = "content://media/internal/audio/media/999".toUri()
    // Longer than any idle below: a looping 0 ms sound would spin the shadow looper forever.
    private val longSound = MediaInfo(10 * 60_000, 0)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { EventLog.clear(context) }
        ShadowMediaPlayer.setCreateListener { player, _ -> players += player }
    }

    private val vibrator
        get() = shadowOf(context.getSystemService(VibratorManager::class.java).defaultVibrator)

    private fun ring(): ServiceController<RingtoneService> {
        val alarm = Alarm(1, 8, 0, label = "Morning", ringtone = chosen.toString())
        AlarmStore(context).save(alarm)
        return Robolectric.buildService(RingtoneService::class.java, RingtoneService.intent(context, alarm))
            .create().startCommand(0, 1)
    }

    private fun ServiceController<RingtoneService>.quiet(startId: Int) =
        withIntent(Intent(context, RingtoneService::class.java).setAction(RingtoneService.ACTION_QUIET))
            .startCommand(0, startId)

    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun assertSilent() {
        assertEquals(0f, shadowOf(players.last()).leftVolume)
        assertFalse(vibrator.isVibrating)
    }

    private fun assertAudible() {
        assertEquals(1f, shadowOf(players.last()).leftVolume)
        assertTrue(vibrator.isVibrating)
    }

    @Test
    fun interactionSilencesUntil20sPass() {
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, chosen), longSound)
        val service = ring()
        assertTrue(vibrator.isVibrating)

        service.quiet(2)
        assertSilent()
        idleFor(RingtoneService.QUIET_MS - 1)
        assertSilent()
        idleFor(1)
        assertAudible()
        assertEquals("still the same player", 1, players.size)
    }

    @Test
    fun secondInteractionAt15sKeepsQuietUntil35s() {
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, chosen), longSound)
        val service = ring()
        service.quiet(2)
        idleFor(15_000)
        service.quiet(3)
        idleFor(19_999) // 34.999 s
        assertSilent()
        idleFor(1) // 35 s
        assertAudible()
    }

    @Test
    fun toneStopsWhileQuietAndStartsAgain() {
        ShadowMediaPlayer.addException(DataSource.toDataSource(context, chosen), IOException("gone"))
        ShadowMediaPlayer.addException(
            DataSource.toDataSource(context, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)),
            IOException("gone"),
        )
        val service = ring()
        assertEquals(1, ShadowToneGenerator.getPlayedTones().size)
        service.quiet(2)
        assertFalse(vibrator.isVibrating)
        idleFor(RingtoneService.QUIET_MS)
        assertEquals(2, ShadowToneGenerator.getPlayedTones().size)
        assertTrue(vibrator.isVibrating)
    }

    @Test
    fun quietLeavesTheVolumeGuardAndTheTimeoutAlone() {
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, chosen), longSound)
        val audio = context.getSystemService(AudioManager::class.java)
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 5, 0)
        val service = ring()
        service.quiet(2)
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 1, 0)
        idleFor(1_000)
        assertEquals(5, audio.getStreamVolume(AudioManager.STREAM_ALARM))

        // Touched the whole time: the 5-minute timeout still Auto-snoozes.
        var startId = 3
        repeat((Occurrences.RING_DURATION_MS / 10_000).toInt()) {
            service.quiet(startId++)
            idleFor(10_000)
        }
        assertTrue(AlarmStore(context).occurrence(1)!!.snoozedUntil != null)
    }

    /** Quiet lasts at most QUIET_LIMIT_MS from the ring's first request. */
    @Test
    fun quietEndsForGoodTwoMinutesAfterTheFirstInteraction() {
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, chosen), longSound)
        val service = ring()
        var startId = 2
        repeat(11) { // a touch every 10 s up to 110 s
            service.quiet(startId++)
            idleFor(10_000)
        }
        idleFor(9_999) // 119.999 s
        assertSilent()
        idleFor(1) // 120 s
        assertAudible()

        service.quiet(startId++)
        assertAudible()
        idleFor(RingtoneService.QUIET_MS)
        service.quiet(startId)
        assertAudible()
    }

    @Test
    fun aRealRingTakingOverATestRingGetsItsOwnTwoMinutes() {
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(context, chosen), longSound)
        val alarm = Alarm(1, 8, 0, label = "Morning", ringtone = chosen.toString())
        AlarmStore(context).save(alarm)
        val service = Robolectric.buildService(RingtoneService::class.java, RingtoneService.testIntent(context, alarm))
            .create().startCommand(0, 1)
        service.quiet(2)
        idleFor(RingtoneService.QUIET_LIMIT_MS)

        service.withIntent(RingtoneService.intent(context, alarm)).startCommand(0, 3)
        service.quiet(4)
        assertSilent()
    }

    @Test
    fun quietRequestNeverStartsARinging() {
        val service = Robolectric.buildService(RingtoneService::class.java).create()
        service.quiet(1)
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
        assertTrue(players.isEmpty())
    }
}
