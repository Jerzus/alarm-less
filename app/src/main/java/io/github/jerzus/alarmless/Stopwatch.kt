package io.github.jerzus.alarmless

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * The Stopwatch, as pure state. Times are `SystemClock.elapsedRealtime()`
 * milliseconds passed in as `now`; that clock restarts at zero on reboot, so
 * the state remembers the boot it belongs to and reads as reset after another.
 */
data class Stopwatch(
    /** Time from finished runs. */
    val accumulated: Long = 0,
    /** Start of the current run; null while paused or reset. */
    val runningSince: Long? = null,
    /** Total elapsed time at the end of each Lap, oldest first. */
    val laps: List<Long> = emptyList(),
    val boot: Int = -1,
) {
    val running: Boolean get() = runningSince != null
    val isReset: Boolean get() = !running && accumulated == 0L && laps.isEmpty()

    fun elapsed(now: Long): Long = accumulated + (runningSince?.let { now - it } ?: 0)

    /** Start, or Resume after a pause. */
    fun start(now: Long): Stopwatch = if (running) this else copy(runningSince = now)

    fun pause(now: Long): Stopwatch = if (running) copy(accumulated = elapsed(now), runningSince = null) else this

    fun lap(now: Long): Stopwatch = if (running) copy(laps = laps + elapsed(now)) else this

    /** Only while paused, so a running measurement is never zeroed by one tap. */
    fun reset(): Stopwatch = if (running) this else Stopwatch(boot = boot)

    /** (number, own time, total), newest first. */
    fun lapRows(): List<Triple<Int, Long, Long>> =
        laps.mapIndexed { i, total -> Triple(i + 1, total - (laps.getOrNull(i - 1) ?: 0), total) }.reversed()

    fun toJson(): JSONObject = JSONObject()
        .put("accumulated", accumulated)
        .put("laps", JSONArray(laps))
        .put("boot", boot)
        .apply { runningSince?.let { put("runningSince", it) } }

    companion object {
        /** A Stopwatch stored during another boot reads as reset. */
        fun fromJson(json: JSONObject?, boot: Int): Stopwatch {
            if (json == null || json.optInt("boot", -1) != boot) return Stopwatch(boot = boot)
            // An unreadable boot count (-1 on both sides) is not detected; elapsed then counts from the old base.
            val laps = json.optJSONArray("laps") ?: JSONArray()
            return Stopwatch(
                accumulated = json.optLong("accumulated", 0),
                runningSince = json.optLong("runningSince", -1).takeIf { it >= 0 },
                laps = List(laps.length()) { laps.getLong(it) },
                boot = boot,
            )
        }

        /** "01:02.34", or "1:01:02.34" from an hour on. */
        fun format(ms: Long): String {
            val centis = ms / 10 % 100
            val seconds = ms / 1000 % 60
            val minutes = ms / 60_000 % 60
            val hours = ms / 3_600_000
            return if (hours > 0) {
                "%d:%02d:%02d.%02d".format(Locale.ROOT, hours, minutes, seconds, centis)
            } else {
                "%02d:%02d.%02d".format(Locale.ROOT, minutes, seconds, centis)
            }
        }
    }
}
