package io.github.jerzus.alarmless

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StopwatchTest {

    @Test
    fun elapsedGrowsWhileRunningAndStopsWhilePaused() {
        val running = Stopwatch().start(1_000)
        assertEquals(500, running.elapsed(1_500))
        val paused = running.pause(3_000)
        assertEquals(2_000, paused.elapsed(9_000))
        assertFalse(paused.running)
    }

    @Test
    fun pauseAndResumeAddUp() {
        val s = Stopwatch().start(0).pause(1_000).start(5_000).pause(7_000)
        assertEquals(3_000, s.elapsed(100_000))
    }

    @Test
    fun startWhileRunningKeepsTheRun() {
        val s = Stopwatch().start(0)
        assertEquals(s, s.start(500))
    }

    @Test
    fun lapsRecordOwnTimeAndTotalNewestFirst() {
        val s = Stopwatch().start(0).lap(1_000).lap(2_500).pause(3_000).start(10_000).lap(10_500)
        assertEquals(
            listOf(Triple(3, 1_000L, 3_500L), Triple(2, 1_500L, 2_500L), Triple(1, 1_000L, 1_000L)),
            s.lapRows(),
        )
    }

    @Test
    fun lapIsRefusedWhilePaused() {
        val paused = Stopwatch().start(0).pause(1_000)
        assertEquals(paused, paused.lap(2_000))
    }

    @Test
    fun resetClearsTimeAndLapsOnlyWhilePaused() {
        val running = Stopwatch().start(0).lap(1_000)
        assertEquals(running, running.reset())
        val reset = running.pause(2_000).reset()
        assertTrue(reset.isReset)
        assertEquals(0, reset.elapsed(5_000))
    }

    @Test
    fun survivesJsonRoundTripInTheSameBoot() {
        val s = Stopwatch(boot = 4).start(100).lap(600).pause(900).start(2_000)
        assertEquals(s, Stopwatch.fromJson(s.toJson(), boot = 4))
    }

    @Test
    fun readsAsResetAfterAReboot() {
        val s = Stopwatch(boot = 4).start(100).lap(600)
        val after = Stopwatch.fromJson(s.toJson(), boot = 5)
        assertTrue(after.isReset)
        assertEquals(5, after.boot)
    }

    @Test
    fun formatsMinutesAndHours() {
        assertEquals("00:00.00", Stopwatch.format(0))
        assertEquals("01:02.34", Stopwatch.format(62_345))
        assertEquals("1:01:02.34", Stopwatch.format(3_662_345))
    }
}
