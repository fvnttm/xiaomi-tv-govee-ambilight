package local.ambilight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanTest {
    private val period = 8_333_333L
    private val scan = Scan(2160).apply { vsyncAt = 1_000 * period; period = this@ScanTest.period }
    /** The time line [y] is scanned in frame [f]. */
    private fun line(y: Int, f: Long) = scan.vsyncAt + f * period + (y / 2160.0 * Scan.ACTIVE * period).toLong()
    private val call = period * 18 / 100 // a 1.5 ms call

    @Test
    fun lineTimesFollowTheScan() {
        val t = scan.vsyncAt + 3 * period + 1
        assertEquals(line(0, 4), scan.lineTime(0, t))
        assertEquals(line(2159, 3), scan.lineTime(2159, t))
        assertEquals("exactly on time", line(1080, 3), scan.lineTime(1080, line(1080, 3)))
    }

    @Test
    fun theNewPointsLineIsNeverPassedDuringTheCall() {
        // Every pair of lines and start time: the planned call must not cross the new point's line, and must start
        // after the previous point was captured.
        for (prevY in 0 until 2160 step 90) for (y in 0 until 2160 step 90) for (phase in 0 until 100 step 7) {
            val prevEnd = scan.vsyncAt + 5 * period + period * phase / 100
            val t0 = scan.askTime(prevEnd, y, prevY, prevEnd)
            assertTrue("$prevY -> $y at $phase %", scan.trusted(t0, t0 + call, y, prevY, prevEnd))
            assertTrue("within two frames", t0 - prevEnd <= 2 * period)
        }
    }

    @Test
    fun aCallCrossingTheNewLineIsNotTrusted() {
        val prevEnd = line(400, 5) + 1
        val t0 = line(1640, 6) - call / 2 // the scan reaches 1640 half way through the call
        assertFalse(scan.trusted(t0, t0 + call, 1640, 400, prevEnd))
    }

    @Test
    fun anAnswerBeforeThePreviousPointWasCapturedIsNotTrusted() {
        val prevEnd = line(1500, 5) + period / 20 // asked just after the scan passed line 1500
        val t0 = line(300, 6) // the scan hasn't reached 1500 again yet
        assertFalse(scan.trusted(t0, t0 + call, 300, 1500, prevEnd))
    }

    @Test
    fun aboutOneAskPerFrame() {
        // A round of the zone points' lines, in the daemon's order: left (bottom->top), top, right, bottom.
        val ys = listOf(1706, 922, 340, 340, 340, 340, 340, 453, 1237, 1881, 1881, 1881, 1881, 1881)
        var prevY = -1
        var end = scan.vsyncAt
        val start = end
        repeat(100) { for (y in ys) { val t0 = scan.askTime(end, y, prevY, end); end = t0 + call; prevY = y } }
        val perSecond = 1400 * 1e9 / (end - start)
        assertTrue("$perSecond asks a second", perSecond > 100)
    }

    @Test
    fun theRealPeriodIsMeasuredFromVsyncTimes() {
        val real = 8_340_744L // 119.893 Hz: a 59.94 Hz HDMI source
        val s = Scan(2160)
        var at = 5_000_000_000L
        val jitter = longArrayOf(0, 25_000, -30_000, 10_000, -5_000)
        for (i in 0 until 40) { // every 0.5 s, as the daemon asks
            at += 60 * real
            s.sync(at + jitter[i % jitter.size], 8_333_333L)
        }
        assertEquals(real.toFloat(), s.period.toFloat(), 50f)
        // Extrapolated half a second ahead, the scan is still within a few microseconds.
        val ahead = 60 * s.period - 60 * real
        assertTrue("$ahead ns off after 0.5 s", kotlin.math.abs(ahead) < 20_000)
    }

    @Test
    fun aNewTimingStartsAgain() {
        val s = Scan(2160)
        var at = 1_000_000_000L
        repeat(10) { at += 60 * 8_340_744L; s.sync(at, 8_333_333L) }
        // A 50 Hz source: the panel goes to 100 Hz and the HAL reports it.
        at += 3_000_000L
        s.sync(at, 10_000_000L)
        assertEquals(10_000_000L, s.period)
        assertEquals(at, s.vsyncAt)
    }
}
