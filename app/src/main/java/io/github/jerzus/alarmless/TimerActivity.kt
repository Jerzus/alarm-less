package io.github.jerzus.alarmless

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.NumberPicker
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import io.github.jerzus.alarmless.databinding.ActivityTimerBinding

/** Starting and cancelling the Timer. Once it fires it is an Occurrence and
 * [Occurrences] owns it, like any Alarm's. */
object Timers {
    const val ACTION_CANCEL = "io.github.jerzus.alarmless.TIMER_CANCEL"
    const val CHANNEL_ID = "timer"

    /** Not 1001 (Ringing), not 2001 (Stopwatch), not a multiple of 5 (Upcoming). */
    const val NOTIFICATION_ID = 3001

    /** Refused (false) for a zero duration, while a Timer counts, or while
     * the Timer's Occurrence is in progress. */
    fun start(context: Context, duration: Long): Boolean {
        val store = AlarmStore(context)
        if (duration <= 0 || store.timerEnd() != null || store.occurrence(Timer.ID) != null) return false
        val end = System.currentTimeMillis() + duration
        store.setTimerDuration(duration)
        store.setTimerEnd(end)
        AlarmScheduler(context).scheduleTimer(end)
        notify(context, end)
        return true
    }

    /** Before it rings, Cancel needs no challenge, like Skip. Refused (false)
     * once it has fired: then only its alarm screen ends it. */
    fun cancel(context: Context): Boolean {
        val store = AlarmStore(context)
        if (store.timerEnd() == null) return false
        AlarmScheduler(context).cancelTimer()
        store.setTimerEnd(null)
        cancelNotification(context)
        return true
    }

    /** A reboot or a force-stop wiped AlarmManager and the notification: arm
     * the counting Timer again, at once (15 s, as for Occurrences) if its end
     * has passed. Called at boot and on every app start. */
    fun rearm(context: Context) {
        val end = AlarmStore(context).timerEnd() ?: return
        val soonest = System.currentTimeMillis() + Occurrences.BOOT_REARM_DELAY_MS
        AlarmScheduler(context).scheduleTimer(maxOf(end, soonest))
        notify(context, maxOf(end, soonest))
    }

    /** Counting: the system draws the countdown. It times out at the end, when
     * the Ringing notification takes over. Swiped away, it stays gone. */
    private fun notify(context: Context, end: Long) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.timer), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, TimerActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancel = PendingIntent.getBroadcast(
            context,
            NOTIFICATION_ID,
            Intent(context, TimerReceiver::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_timer)
            .setContentTitle(context.getString(R.string.timer))
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(true)
            .setWhen(end)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setTimeoutAfter(end - System.currentTimeMillis())
            .addAction(
                NotificationCompat.Action.Builder(0, context.getString(R.string.cancel), cancel)
                    // From the lock screen it asks for an unlock first, as Skip does.
                    .setAuthenticationRequired(true)
                    .build(),
            )
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    fun cancelNotification(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }
}

class TimerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Timers.ACTION_CANCEL) Timers.cancel(context)
    }
}

class TimerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTimerBinding
    private lateinit var store: AlarmStore

    // Reads the store on each tick, so a Cancel from the notification or the
    // Timer firing shows up while the screen is open.
    private val tick = object : Runnable {
        override fun run() {
            render()
            binding.left.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyAppAccent()
        super.onCreate(savedInstanceState)
        binding = ActivityTimerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        store = AlarmStore(this)
        binding.toolbar.setNavigationOnClickListener { finish() }

        val last = store.timerDuration() / 1000
        setUp(binding.hours, 23, (last / 3600).toInt())
        setUp(binding.minutes, 59, (last / 60 % 60).toInt())
        setUp(binding.seconds, 59, (last % 60).toInt())

        binding.button.setOnClickListener {
            when {
                store.occurrence(Timer.ID) != null -> startActivity(AlarmActivity.intent(this, Timer.ID))
                store.timerEnd() != null -> Timers.cancel(this)
                else -> Timers.start(this, Timer.duration(binding.hours.value, binding.minutes.value, binding.seconds.value))
            }
            render()
        }
    }

    private fun setUp(picker: NumberPicker, max: Int, value: Int) {
        picker.minValue = 0
        picker.maxValue = max
        picker.value = value
        picker.setFormatter { "%02d".format(java.util.Locale.ROOT, it) }
        picker.setOnValueChangedListener { _, _, _ -> render() }
    }

    override fun onResume() {
        super.onResume()
        tick.run()
    }

    override fun onPause() {
        binding.left.removeCallbacks(tick)
        super.onPause()
    }

    private fun render() {
        val end = store.timerEnd()
        val occurrence = store.occurrence(Timer.ID)
        val idle = end == null && occurrence == null
        binding.pickers.visibility = if (idle) View.VISIBLE else View.GONE
        binding.left.visibility = if (idle) View.GONE else View.VISIBLE
        binding.left.text = when {
            occurrence != null -> AlarmFormatter.status(this, occurrence)
            end != null -> Timer.format(Timer.left(end, System.currentTimeMillis()))
            else -> ""
        }
        binding.button.setText(
            when {
                occurrence != null -> R.string.open
                end != null -> R.string.cancel
                else -> R.string.start
            },
        )
        binding.button.isEnabled = !idle ||
            Timer.duration(binding.hours.value, binding.minutes.value, binding.seconds.value) > 0
    }

    private companion object {
        const val TICK_MS = 200L
    }
}
