package io.github.jerzus.alarmless

import java.util.Locale

/**
 * The Timer's pure parts. The Timer itself is just its end time in
 * [AlarmStore]; when it fires it rings as an Occurrence under [ID], through
 * the same path as an Alarm (see [Timers]).
 */
object Timer {
    /** The id the Timer's Occurrence, wake-ups and PendingIntents use. Alarm
     * ids count up from 1, and the request code (`id * 5 + role`) is a
     * bijection on Int, so no Alarm's codes can match it. */
    const val ID = Int.MAX_VALUE.toLong()

    fun duration(hours: Int, minutes: Int, seconds: Int): Long =
        ((hours * 60L + minutes) * 60 + seconds) * 1000

    /** Time left at [now], never below zero. */
    fun left(end: Long, now: Long): Long = (end - now).coerceAtLeast(0)

    /** "1:02:03", whole seconds rounded up, so it reads 0:00:00 only at the end. */
    fun format(ms: Long): String {
        val total = (ms + 999) / 1000
        return "%d:%02d:%02d".format(Locale.ROOT, total / 3600, total / 60 % 60, total % 60)
    }
}
