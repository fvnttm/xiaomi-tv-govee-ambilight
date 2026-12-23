package local.ambilight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimingTest {
    private val ms = 1_000_000L
    private val quiet = "S reads=116.0 failed=2 bars=0,0 sync=1 gap=25 call=1.3 late=0.2 drop=2"

    /** One second of normal traffic: a line every 8 ms (written 2 ms earlier), a frame every 8.3 ms, 4 fast pings. */
    private fun normalSecond(t: Timing, start: Long) {
        for (i in 0 until 120) t.line(start + i * 8 * ms, (start + i * 8 * ms - 2 * ms) / 1000)
        for (i in 0 until 120) t.frame(start + i * 8_333_333L, start + i * 8_333_333L + ms)
        repeat(4) { t.ping(3 * ms, true) }
    }

    @Test
    fun aQuietSecondLogsNothing() {
        val t = Timing()
        normalSecond(t, 0)
        assertTrue(t.second(quiet, 1_000 * ms).isEmpty())
    }

    @Test
    fun aWifiStallIsLogged() {
        val t = Timing()
        normalSecond(t, 0)
        t.ping(260 * ms, true)
        val out = t.second(quiet, 1_000 * ms)
        assertEquals(1, out.size)
        assertTrue(out[0], out[0].startsWith("stall: ") && out[0].contains("wifi 260 ms"))
    }

    @Test
    fun aRenderStallAndLateLinesAreLogged() {
        val t = Timing()
        normalSecond(t, 0)
        t.frame(1_200 * ms, 1_201 * ms) // 200 ms after the last frame
        t.line(1_300 * ms, (1_300 * ms - 80 * ms) / 1000) // written 80 ms before it arrived
        val out = t.second(quiet, 1_400 * ms)
        assertTrue(out[0], out[0].contains("out gap 208 ms") && out[0].contains("lag 80 ms"))
    }

    @Test
    fun aMinuteSummaryComesOnceAMinute() {
        val t = Timing()
        var logged = 0
        for (s in 0..60) {
            normalSecond(t, s * 1_000 * ms)
            logged += t.second(quiet, (s + 1) * 1_000 * ms).count { it.startsWith("timing 60 s") }
        }
        assertEquals(1, logged)
    }

    @Test
    fun gapsAcrossASessionBreakDoNotCount() {
        val t = Timing()
        normalSecond(t, 0)
        t.second(quiet, 1_000 * ms)
        t.reset()
        normalSecond(t, 10_000 * ms) // 9 s after the last line of the old session
        assertTrue(t.second(quiet, 11_000 * ms).isEmpty())
    }

    @Test
    fun aNewSessionStartsItsOwnMinute() {
        val t = Timing()
        for (s in 0 until 30) {
            normalSecond(t, s * 1_000 * ms)
            if (s == 20) t.ping(200 * ms, true)
            t.second(quiet, (s + 1) * 1_000 * ms)
        }
        t.reset() // standby for hours
        val wake = 8 * 3_600_000 * ms
        normalSecond(t, wake)
        assertTrue(t.second(quiet, wake + 1_000 * ms).isEmpty()) // no stale "timing 60 s" with the old stall
        var summary = ""
        for (s in 1..60) {
            normalSecond(t, wake + s * 1_000 * ms)
            summary = t.second(quiet, wake + (s + 1) * 1_000 * ms).firstOrNull { it.startsWith("timing") } ?: summary
        }
        assertTrue(summary, summary.endsWith("seconds with a stall: 0"))
    }

    @Test
    fun stallLinesAreSpacedButEveryStalledSecondIsCounted() {
        val t = Timing()
        var lines = 0
        var summary = ""
        for (s in 0..60) { // a slow WLED: every second has a slow ping, for a minute (61 stats lines)
            normalSecond(t, s * 1_000 * ms)
            t.ping(900 * ms, true)
            val out = t.second(quiet, (s + 1) * 1_000 * ms)
            lines += out.count { it.startsWith("stall") }
            summary = out.firstOrNull { it.startsWith("timing") } ?: summary
        }
        assertEquals(13, lines) // at 1, 6, 11 ... 61 s: one per 5 s
        assertTrue(summary, summary.endsWith("seconds with a stall: 61"))
    }

    @Test
    fun aLostPingAloneIsCountedButNotAStall() {
        val t = Timing()
        normalSecond(t, 0)
        t.ping(0, false)
        assertTrue(t.second(quiet, 1_000 * ms).isEmpty())
    }
}
