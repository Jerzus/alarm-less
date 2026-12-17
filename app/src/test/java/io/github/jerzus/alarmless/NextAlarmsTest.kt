package io.github.jerzus.alarmless

import java.util.Calendar
import org.junit.Assert.assertEquals
import org.junit.Test

/** What the widgets show, on the plain JVM. */
class NextAlarmsTest {

    private fun at(day: Int, hour: Int, minute: Int = 0): Long = Calendar.getInstance().apply {
        clear()
        set(2026, Calendar.AUGUST, day, hour, minute, 0)
    }.timeInMillis

    // Thursday 2026-08-06 02:00
    private val now = at(6, 2)

    private val daily = AlarmFormatter.DAY_NAMES.toSet()

    private fun next(alarms: List<Alarm>, occurrences: Map<Long, Occurrence> = emptyMap(), count: Int = 3) =
        Widgets.nextAlarms(alarms, occurrences, now, count)

    @Test
    fun soonestFirst() {
        val alarms = listOf(
            Alarm(1, 9, 0, "late", repeatDays = daily),
            Alarm(2, 1, 0, "tomorrow"),
            Alarm(3, 7, 0, "early", repeatDays = daily),
        )
        assertEquals(
            listOf(NextAlarm(at(6, 7), "early"), NextAlarm(at(6, 9), "late"), NextAlarm(at(7, 1), "tomorrow")),
            next(alarms),
        )
    }

    @Test
    fun cutOffAtCount() {
        val alarms = (1..5).map { Alarm(it.toLong(), it + 2, 0, "a$it") }
        assertEquals(listOf("a1", "a2", "a3"), next(alarms).map { it.label })
        assertEquals(listOf("a1"), next(alarms, count = 1).map { it.label })
    }

    @Test
    fun disabledAlarmsAreLeftOut() {
        val alarms = listOf(Alarm(1, 7, 0, "off", enabled = false), Alarm(2, 8, 0, "on"))
        assertEquals(listOf(NextAlarm(at(6, 8), "on")), next(alarms))
    }

    @Test
    fun aSkippedOccurrenceIsReplacedByTheFollowingOne() {
        val alarm = Alarm(1, 7, 0, "gym", repeatDays = daily, skippedTrigger = at(6, 7))
        assertEquals(listOf(NextAlarm(at(7, 7), "gym")), next(listOf(alarm)))
    }

    @Test
    fun aSnoozedOccurrenceIsListedAtItsReRing() {
        val alarm = Alarm(1, 1, 55, "gym", repeatDays = daily)
        val snoozed = mapOf(1L to Occurrence(snoozedUntil = at(6, 2, 5)))
        assertEquals(
            listOf(NextAlarm(at(6, 2, 5), "gym"), NextAlarm(at(7, 1, 55), "gym")),
            next(listOf(alarm), snoozed),
        )
        // Ringing (no snoozedUntil) adds nothing; a fired one-shot is Disabled.
        val ringingOneShot = Alarm(2, 1, 55, enabled = false)
        assertEquals(emptyList<NextAlarm>(), next(listOf(ringingOneShot), mapOf(2L to Occurrence())))
    }

    @Test
    fun emptyInput() {
        assertEquals(emptyList<NextAlarm>(), next(emptyList()))
    }
}
