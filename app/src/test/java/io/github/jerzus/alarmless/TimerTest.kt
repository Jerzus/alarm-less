package io.github.jerzus.alarmless

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TimerTest {

    @Test
    fun durationFromHoursMinutesSeconds() {
        assertEquals(3_723_000L, Timer.duration(1, 2, 3))
        assertEquals(0L, Timer.duration(0, 0, 0))
    }

    @Test
    fun leftCountsDownAndStopsAtZero() {
        assertEquals(1_500L, Timer.left(end = 10_000, now = 8_500))
        assertEquals(0L, Timer.left(end = 10_000, now = 12_000))
    }

    @Test
    fun formatRoundsUpToWholeSeconds() {
        assertEquals("0:00:00", Timer.format(0))
        assertEquals("0:00:01", Timer.format(1))
        assertEquals("0:01:00", Timer.format(60_000))
        assertEquals("1:02:03", Timer.format(3_722_001))
    }

    @Test
    fun idNeverSharesARequestCodeWithAnAlarm() {
        val timerCodes = (0..4).map { AlarmScheduler.requestCode(Timer.ID, it) }.toSet()
        for (id in 1L..100_000L) {
            for (role in 0..4) {
                assertFalse(AlarmScheduler.requestCode(id, role) in timerCodes)
            }
        }
    }
}
