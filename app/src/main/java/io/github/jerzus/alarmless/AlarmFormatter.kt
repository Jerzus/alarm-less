package io.github.jerzus.alarmless

import android.content.Context
import android.media.RingtoneManager
import androidx.core.net.toUri
import java.text.DateFormat
import java.text.DateFormatSymbols
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

object AlarmFormatter {

    /** Medium-style date, e.g. "Aug 12, 2026". Single home for date rendering. */
    fun date(millis: Long): String =
        DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(millis))

    /** Fixed-pattern timestamp for the event log and its export. */
    fun timestamp(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))

    val DAY_NAMES = intArrayOf(
        Calendar.MONDAY,
        Calendar.TUESDAY,
        Calendar.WEDNESDAY,
        Calendar.THURSDAY,
        Calendar.FRIDAY,
        Calendar.SATURDAY,
        Calendar.SUNDAY,
    )
    val DAY_SHORT: Array<String>
        get() {
            val symbols = DateFormatSymbols.getInstance()
            return DAY_NAMES.map { symbols.shortWeekdays[it] }.toTypedArray()
        }

    fun time(alarm: Alarm): String {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, alarm.hour)
            set(Calendar.MINUTE, alarm.minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return time(cal.timeInMillis)
    }

    /** Short clock time, e.g. "7:10 AM". */
    fun time(millis: Long): String =
        DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(millis))

    /** A trigger with its day, e.g. "8:00 FRI", or "8:00 12 NOV" when it is
     * more than 6 days ahead, so the weekday alone could mislead. Used by the
     * alarm list, the Upcoming Notification and the widgets. */
    fun day(millis: Long, now: Long, is24Hour: Boolean, locale: Locale = Locale.getDefault()): String {
        val time = if (is24Hour) "H:mm" else "h:mm a"
        val day = if (millis - now > 6 * 24 * 60 * 60_000L) "d MMM" else "EEE"
        return SimpleDateFormat("$time $day", locale).format(Date(millis)).uppercase(locale)
    }

    fun day(context: Context, millis: Long): String =
        day(millis, System.currentTimeMillis(), android.text.format.DateFormat.is24HourFormat(context))

    /** "Ringing" or "Snoozed until 7:10" for an Occurrence. */
    /** The sound's name: Silent, the default, or the ringtone's own title. */
    fun ringtoneTitle(context: Context, uriString: String): String {
        if (uriString == RingtoneService.RINGTONE_SILENT) return context.getString(R.string.silent)
        if (uriString.isBlank()) return context.getString(R.string.ringtone_default)
        val uri = runCatching { uriString.toUri() }.getOrNull() ?: return context.getString(R.string.ringtone_default)
        return RingtoneManager.getRingtone(context, uri)?.getTitle(context) ?: context.getString(R.string.ringtone_default)
    }

    fun status(context: Context, occurrence: Occurrence): String {
        val until = occurrence.snoozedUntil ?: return context.getString(R.string.ringing)
        return when (occurrence.wakeCheck) {
            WakeCheck.WAITING -> context.getString(R.string.wake_check_at, time(until))
            WakeCheck.SHOWN -> context.getString(R.string.still_awake)
            null -> context.getString(R.string.snoozed_until, time(until))
        }
    }

    fun repeat(context: Context, alarm: Alarm): String {
        if (alarm.dateMillis != null) {
            return date(alarm.dateMillis)
        }
        alarm.monthlyDay?.let { return context.getString(R.string.repeat_monthly_on_day, it) }
        if (!alarm.isRepeating) return context.getString(R.string.once)
        if (alarm.repeatDays.containsAll(DAY_NAMES.toList())) return context.getString(R.string.daily)
        if (alarm.repeatDays == DAY_NAMES.take(5).toSet()) return context.getString(R.string.weekdays)
        if (alarm.repeatDays == setOf(Calendar.SATURDAY, Calendar.SUNDAY)) return context.getString(R.string.weekends)
        return DAY_SHORT
            .filterIndexed { index, _ -> DAY_NAMES[index] in alarm.repeatDays }
            .joinToString(", ")
    }
}
