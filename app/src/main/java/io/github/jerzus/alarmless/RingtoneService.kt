package io.github.jerzus.alarmless

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.ServiceCompat
import androidx.core.net.toUri
import org.json.JSONObject

class RingtoneService : Service() {

    private var player: MediaPlayer? = null
    private var tone: ToneGenerator? = null
    private var vibrator: Vibrator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var autoSnoozeHandler: Handler? = null
    private var quiet = false
    /** The ring's first quiet request has started the [QUIET_LIMIT_MS] clock. */
    private var quietStarted = false
    /** [QUIET_LIMIT_MS] has passed: this ring plays to the end, whatever is touched. */
    private var quietSpent = false
    /** The current ring is a Test Ring: no Occurrence behind it. */
    private var testing = false

    override fun onCreate() {
        super.onCreate()
        AlarmNotifier.ensureChannel(this)
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:ringing")
            // Acquired again at each ring start, which renews the timeout.
            .apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_QUIET) {
            // Only a Ringing service goes quiet; a quiet request never starts one.
            if (autoSnoozeHandler == null) stopSelf(startId) else goQuiet()
            return START_NOT_STICKY
        }
        val test = testAlarm(intent)
        val id = intent?.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1) ?: -1
        val alarm = test ?: if (id < 0) null else AlarmStore(this).get(id)
        if (alarm == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        // A Test Ring gives way to whatever starts next: a real Alarm firing
        // (it takes over) or another Test Ring.
        if (testing) {
            autoSnoozeHandler?.removeCallbacksAndMessages(null)
            autoSnoozeHandler = null
            stopSound()
        }

        // Started once per ring; the alarm screen starting it again is a no-op.
        if (autoSnoozeHandler == null) {
            testing = test != null
            quiet = false
            quietStarted = false
            quietSpent = false
            ServiceCompat.startForeground(
                this,
                AlarmNotifier.NOTIFICATION_ID,
                AlarmNotifier.build(this, alarm, testRing = testing),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
            wakeLock?.acquire(Occurrences.RING_DURATION_MS + WAKE_LOCK_SLACK_MS)
            startRinging(alarm)
            // No response: Auto-snooze. The re-ring was armed at ring start, so a
            // process death before this point still rings again (see Occurrences).
            // A Test Ring has no Occurrence to snooze: it just stops.
            autoSnoozeHandler = Handler(Looper.getMainLooper())
            val timeout = if (testing) Runnable { stopSelf() } else Runnable { Occurrences.autoSnooze(this, alarm.id) }
            autoSnoozeHandler?.postDelayed(timeout, Occurrences.RING_DURATION_MS)
            guardVolume()
        }
        return START_NOT_STICKY
    }

    /** A half-asleep press of volume down must not silence the alarm: put the
     * alarm stream back to its level at ring start, never higher. */
    // Polls once per second on the ring's Handler; could be a
    // volume observer (AudioManager.VOLUME_CHANGED_ACTION receiver) if a
    // second of quiet ever matters.
    private fun guardVolume() {
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val start = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        val check = object : Runnable {
            override fun run() {
                if (audio.getStreamVolume(AudioManager.STREAM_ALARM) < start) {
                    // Never let a refused volume change take the ringing down with it.
                    runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, start, 0) }
                }
                autoSnoozeHandler?.postDelayed(this, VOLUME_CHECK_MS)
            }
        }
        autoSnoozeHandler?.postDelayed(check, VOLUME_CHECK_MS)
    }

    /** Quiet while solving: silence whichever sound plays, and the vibration,
     * until [QUIET_MS] pass without another request, and never past
     * [QUIET_LIMIT_MS] after the ring's first request. Nothing is stopped, the
     * player only goes to volume 0, so the alarm-stream volume guard and the
     * Auto-snooze timeout carry on untouched. */
    private fun goQuiet() {
        if (quietSpent) return
        if (!quietStarted) {
            quietStarted = true
            autoSnoozeHandler?.postDelayed(endQuietForGood, QUIET_LIMIT_MS)
        }
        if (!quiet) setQuiet(true)
        autoSnoozeHandler?.removeCallbacks(endQuiet)
        autoSnoozeHandler?.postDelayed(endQuiet, QUIET_MS)
    }

    private val endQuiet = Runnable { setQuiet(false) }

    private val endQuietForGood = Runnable {
        quietSpent = true
        autoSnoozeHandler?.removeCallbacks(endQuiet)
        if (quiet) setQuiet(false)
    }

    private fun setQuiet(on: Boolean) {
        quiet = on
        val volume = if (on) 0f else 1f
        player?.setVolume(volume, volume)
        if (on) tone?.stopTone() else tone?.startTone(TONE)
        if (on) vibrator?.cancel() else vibrate()
    }

    override fun onDestroy() {
        autoSnoozeHandler?.removeCallbacksAndMessages(null)
        autoSnoozeHandler = null
        stopSound()
        runCatching { wakeLock?.release() }
        AlarmNotifier.cancel(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startRinging(alarm: Alarm) {
        // Silent is a choice, not a failure: no player, no tone, no log.
        if (alarm.ringtone != RINGTONE_SILENT) {
            val chosen = alarm.ringtone
                .takeIf { it.isNotBlank() }
                ?.let { runCatching { it.toUri() }.getOrNull() }
                ?.takeIf { it != Uri.EMPTY }
            val default = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            play(alarm, listOfNotNull(chosen, default).distinct())
        }
        vibrate()
    }

    /** Plays the first of [sounds] that works. Each failure, thrown or a later
     * MediaPlayer error, logs SOUND_FAILED and moves on; after the last one, a
     * tone that needs no file. */
    private fun play(alarm: Alarm, sounds: List<Uri>) {
        val uri = sounds.firstOrNull() ?: return startTone()
        val mp = MediaPlayer()
        player = mp
        fun fail(reason: String) {
            mp.release()
            player = null
            EventLog.log(this, EventType.SOUND_FAILED, alarm.id, alarm.label, "$uri: $reason")
            play(alarm, sounds.drop(1))
        }
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            mp.isLooping = true
            mp.setOnErrorListener { _, what, extra ->
                if (player === mp) fail("MediaPlayer error $what/$extra")
                true
            }
            mp.setDataSource(this, uri)
            mp.prepare()
            if (quiet) mp.setVolume(0f, 0f) // a fallback while quiet stays quiet
            mp.start()
        } catch (e: Exception) {
            fail(e.javaClass.simpleName)
        }
    }

    private fun startTone() {
        tone = runCatching {
            ToneGenerator(AudioManager.STREAM_ALARM, ToneGenerator.MAX_VOLUME)
                .apply { if (!quiet) startTone(TONE) }
        }.getOrNull()
    }

    private fun vibrate() {
        vibrator = (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        val pattern = longArrayOf(0, 500, 500, 500, 500)
        vibrator?.vibrate(VibrationEffect.createWaveform(pattern, 0))
    }

    private fun stopSound() {
        runCatching { player?.stop() }
        player?.release()
        player = null
        tone?.release()
        tone = null
        vibrator?.cancel()
    }

    companion object {
        // Outlasts the Auto-snooze Handler so the CPU is awake when it runs.
        private const val WAKE_LOCK_SLACK_MS = 30_000L
        private const val VOLUME_CHECK_MS = 1_000L
        const val RINGTONE_SILENT = "silent://"
        private const val TONE = ToneGenerator.TONE_SUP_CONGESTION
        const val ACTION_QUIET = "io.github.jerzus.alarmless.ACTION_QUIET"
        /** How long a typed Dismiss Challenge keeps the Ringing quiet after a touch or keystroke. */
        const val QUIET_MS = 20_000L
        /** After this long from a ring's first quiet request it rings on, touched or not. */
        const val QUIET_LIMIT_MS = 120_000L

        /** A Test Ring's Alarm, as edited, travels whole in the intent: not through the store. */
        const val EXTRA_TEST_ALARM = "io.github.jerzus.alarmless.EXTRA_TEST_ALARM"

        fun intent(context: Context, alarm: Alarm): Intent =
            Intent(context, RingtoneService::class.java)
                .putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarm.id)

        fun testIntent(context: Context, alarm: Alarm): Intent =
            Intent(context, RingtoneService::class.java)
                .putExtra(EXTRA_TEST_ALARM, alarm.toJson().toString())

        /** The Test Ring's Alarm carried by [intent], or null for a real ring. */
        fun testAlarm(intent: Intent?): Alarm? =
            intent?.getStringExtra(EXTRA_TEST_ALARM)
                ?.let { runCatching { Alarm.fromJson(JSONObject(it)) }.getOrNull() }
    }
}
