package io.github.jerzus.alarmless

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.ArrayAdapter
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import io.github.jerzus.alarmless.databinding.ActivityStopwatchBinding

/** The only code that changes the stored Stopwatch: the screen's buttons and
 * the notification's actions both come here, then the notification follows. */
object Stopwatches {
    const val ACTION_START = "io.github.jerzus.alarmless.STOPWATCH_START"
    const val ACTION_PAUSE = "io.github.jerzus.alarmless.STOPWATCH_PAUSE"
    const val ACTION_LAP = "io.github.jerzus.alarmless.STOPWATCH_LAP"
    const val ACTION_RESET = "io.github.jerzus.alarmless.STOPWATCH_RESET"

    const val CHANNEL_ID = "stopwatch"

    /** Not 1001 (Ringing) and not a multiple of 5 (Upcoming). */
    const val NOTIFICATION_ID = 2001

    fun act(context: Context, action: String): Stopwatch {
        val store = AlarmStore(context)
        val now = SystemClock.elapsedRealtime()
        val old = store.stopwatch()
        val new = when (action) {
            ACTION_START -> old.start(now)
            ACTION_PAUSE -> old.pause(now)
            ACTION_LAP -> old.lap(now)
            ACTION_RESET -> old.reset()
            else -> old
        }
        store.setStopwatch(new)
        notify(context, new, now)
        return new
    }

    /** Ongoing while running or paused; gone once reset. Swiped away, it
     * stays gone until the next change. */
    private fun notify(context: Context, stopwatch: Stopwatch, now: Long) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (stopwatch.isReset) {
            manager.cancel(NOTIFICATION_ID)
            return
        }
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.stopwatch_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, StopwatchActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stopwatch)
            .setContentTitle(context.getString(R.string.stopwatch))
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
        if (stopwatch.running) {
            // The system draws the running time from this base.
            builder.setUsesChronometer(true)
                .setShowWhen(true)
                .setWhen(System.currentTimeMillis() - stopwatch.elapsed(now))
                .addAction(action(context, ACTION_PAUSE, R.string.pause))
                .addAction(action(context, ACTION_LAP, R.string.lap))
        } else {
            builder.setShowWhen(false)
                .setContentText(Stopwatch.format(stopwatch.elapsed(now)))
                .addAction(action(context, ACTION_START, R.string.resume))
                .addAction(action(context, ACTION_RESET, R.string.reset))
        }
        manager.notify(NOTIFICATION_ID, builder.build())
    }

    // Each action is a distinct PendingIntent under the same request code.
    private fun action(context: Context, action: String, title: Int) = NotificationCompat.Action(
        0,
        context.getString(title),
        PendingIntent.getBroadcast(
            context,
            NOTIFICATION_ID,
            Intent(context, StopwatchReceiver::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        ),
    )
}

class StopwatchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Stopwatches.act(context, intent.action ?: return)
    }
}

class StopwatchActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStopwatchBinding
    private lateinit var store: AlarmStore
    private lateinit var laps: ArrayAdapter<String>
    private var shown: Stopwatch? = null

    // Reads the store on every frame-ish tick, so a notification action taken
    // while the screen is open shows up here too.
    private val tick = object : Runnable {
        override fun run() {
            render(store.stopwatch())
            binding.time.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyAppAccent()
        super.onCreate(savedInstanceState)
        binding = ActivityStopwatchBinding.inflate(layoutInflater)
        setContentView(binding.root)
        store = AlarmStore(this)
        binding.toolbar.setNavigationOnClickListener { finish() }

        laps = ArrayAdapter(this, R.layout.item_lap)
        binding.laps.adapter = laps
        binding.primary.setOnClickListener {
            act(if (store.stopwatch().running) Stopwatches.ACTION_PAUSE else Stopwatches.ACTION_START)
        }
        binding.secondary.setOnClickListener {
            act(if (store.stopwatch().running) Stopwatches.ACTION_LAP else Stopwatches.ACTION_RESET)
        }
    }

    override fun onResume() {
        super.onResume()
        tick.run()
    }

    override fun onPause() {
        binding.time.removeCallbacks(tick)
        super.onPause()
    }

    private fun act(action: String) = render(Stopwatches.act(this, action))

    private fun render(stopwatch: Stopwatch) {
        binding.time.text = Stopwatch.format(stopwatch.elapsed(SystemClock.elapsedRealtime()))
        if (stopwatch == shown) return
        shown = stopwatch
        binding.primary.setText(
            when {
                stopwatch.running -> R.string.pause
                stopwatch.isReset -> R.string.start
                else -> R.string.resume
            },
        )
        binding.secondary.setText(if (stopwatch.running) R.string.lap else R.string.reset)
        binding.secondary.visibility = if (stopwatch.isReset) View.INVISIBLE else View.VISIBLE
        laps.clear()
        laps.addAll(
            stopwatch.lapRows().map { (number, own, total) ->
                "${number.toString().padStart(3)}   ${Stopwatch.format(own).padStart(11)}   ${Stopwatch.format(total).padStart(11)}"
            },
        )
    }

    private companion object {
        const val TICK_MS = 30L
    }
}
