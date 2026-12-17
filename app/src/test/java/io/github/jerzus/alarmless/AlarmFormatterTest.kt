package io.github.jerzus.alarmless

import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlarmFormatterTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private fun withLocale(locale: Locale, block: () -> Unit) {
        val original = Locale.getDefault()
        Locale.setDefault(locale)
        try {
            block()
        } finally {
            Locale.setDefault(original)
        }
    }

    private fun millis(day: Int, hour: Int, minute: Int = 0): Long = Calendar.getInstance().apply {
        clear()
        set(2026, Calendar.NOVEMBER, day, hour, minute)
    }.timeInMillis

    // Tuesday 2026-11-10 12:00
    private val now get() = millis(10, 12)

    @Test
    fun dayIn24HourFormat() {
        assertEquals("8:00 FRI", AlarmFormatter.day(millis(13, 8), now, is24Hour = true, Locale.US))
        assertEquals("20:05 FRI", AlarmFormatter.day(millis(13, 20, 5), now, is24Hour = true, Locale.US))
    }

    @Test
    fun dayIn12HourFormat() {
        assertEquals("8:00 AM FRI", AlarmFormatter.day(millis(13, 8), now, is24Hour = false, Locale.US))
        assertEquals("8:05 PM FRI", AlarmFormatter.day(millis(13, 20, 5), now, is24Hour = false, Locale.US))
    }

    @Test
    fun dayMoreThanSixDaysAheadShowsDayAndMonth() {
        assertEquals("12:00 MON", AlarmFormatter.day(millis(16, 12), now, is24Hour = true, Locale.US))
        assertEquals("12:01 16 NOV", AlarmFormatter.day(millis(16, 12, 1), now, is24Hour = true, Locale.US))
        assertEquals("8:00 AM 12 DEC", AlarmFormatter.day(millis(42, 8), now, is24Hour = false, Locale.US))
    }

    @Test
    fun oneShotIsOnce() {
        withLocale(Locale.US) {
            assertEquals("Once", AlarmFormatter.repeat(context, Alarm(1, 8, 0)))
        }
    }

    @Test
    fun allDaysIsDaily() {
        withLocale(Locale.US) {
            val alarm = Alarm(1, 8, 0, repeatDays = AlarmFormatter.DAY_NAMES.toSet())
            assertEquals("Daily", AlarmFormatter.repeat(context, alarm))
        }
    }

    @Test
    fun monToFriIsWeekdays() {
        withLocale(Locale.US) {
            val alarm = Alarm(1, 8, 0, repeatDays = AlarmFormatter.DAY_NAMES.take(5).toSet())
            assertEquals("Weekdays", AlarmFormatter.repeat(context, alarm))
        }
    }

    @Test
    fun satAndSunIsWeekends() {
        withLocale(Locale.US) {
            val alarm = Alarm(1, 8, 0, repeatDays = setOf(Calendar.SATURDAY, Calendar.SUNDAY))
            assertEquals("Weekends", AlarmFormatter.repeat(context, alarm))
        }
    }

    @Test
    fun specificDaysAreJoinedInOrder() {
        withLocale(Locale.US) {
            val alarm = Alarm(
                1, 8, 0,
                repeatDays = setOf(Calendar.SATURDAY, Calendar.MONDAY, Calendar.WEDNESDAY),
            )
            assertEquals("Mon, Wed, Sat", AlarmFormatter.repeat(context, alarm))
        }
    }

    @Test
    fun monthlyShowsDay() {
        withLocale(Locale.US) {
            assertEquals("Monthly on day 12", AlarmFormatter.repeat(context, Alarm(1, 8, 0, monthlyDay = 12)))
            assertEquals("Monthly on day 21", AlarmFormatter.repeat(context, Alarm(1, 8, 0, monthlyDay = 21)))
            assertEquals("Monthly on day 2", AlarmFormatter.repeat(context, Alarm(1, 8, 0, monthlyDay = 2)))
            assertEquals("Monthly on day 3", AlarmFormatter.repeat(context, Alarm(1, 8, 0, monthlyDay = 3)))
            assertEquals("Monthly on day 13", AlarmFormatter.repeat(context, Alarm(1, 8, 0, monthlyDay = 13)))
        }
    }

    @Test
    fun dateAlarmShowsItsDate() {
        val millis = 1786518000000L
        val expected = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(millis))
        assertEquals(expected, AlarmFormatter.repeat(context, Alarm(1, 8, 0, dateMillis = millis)))
    }

    @Test
    fun dateMatchesMediumInstance() {
        val millis = 1786518000000L
        assertEquals(
            DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(millis)),
            AlarmFormatter.date(millis),
        )
    }

    @Test
    fun timestampUsesFixedPattern() {
        val original = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val millis = Calendar.getInstance(Locale.US).apply {
                set(2026, Calendar.SEPTEMBER, 3, 19, 20, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            assertEquals("2026-09-03 19:20:00", AlarmFormatter.timestamp(millis))
        } finally {
            Locale.setDefault(original)
        }
    }
}
