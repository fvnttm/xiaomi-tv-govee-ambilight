package local.ambilight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanTest {
    private val period = 8_340_000L
    private val scan = Scan(2160).apply { vsyncAt = 1_000 * period; period = this@ScanTest.period }
    /** The time line [y] is scanned in frame [f]. */
    private fun line(y: Int, f: Long) =
        scan.vsyncAt + f * period + ((Scan.LINE0 + y / 2160.0 * Scan.ACTIVE) * period).toLong()

    @Test
    fun lineTimesFollowTheScan() {
        val t = scan.vsyncAt + 3 * period + period / 2
        assertEquals(line(0, 4), scan.lineTime(0, t))
        assertEquals(line(2159, 3), scan.lineTime(2159, t))
        assertEquals("exactly on time", line(1080, 3), scan.lineTime(1080, line(1080, 3)))
        assertTrue("line 0 comes a little after vsync", line(0, 4) > scan.vsyncAt + 4 * period)
    }

    /** One point per frame: a call of up to 1.5 ms. */
    private val call = period * 18 / 100

    @Test
    fun onePointPerFrameNeverPassesTheNewPointsLineDuringTheCall() {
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
    fun onePointPerFrameDoesNotTrustACallCrossingTheNewLine() {
        val prevEnd = line(400, 5) + 1
        val t0 = line(1640, 6) - call / 2 // the scan reaches 1640 half way through the call
        assertFalse(scan.trusted(t0, t0 + call, 1640, 400, prevEnd))
    }

    @Test
    fun onePointPerFrameDoesNotTrustAnAnswerBeforeThePreviousPointWasCaptured() {
        val prevEnd = line(1500, 5) + period / 20 // asked just after the scan passed line 1500
        val t0 = line(300, 6) // the scan hasn't reached 1500 again yet
        assertFalse(scan.trusted(t0, t0 + call, 300, 1500, prevEnd))
    }

    @Test
    fun onePointPerFrameAsksAboutOncePerFrame() {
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
    fun aPointScannedBetweenTwoCallsIsCaptured() {
        // The call for line 1000 ended 0.2 ms before its line; the next call starts just after the line.
        val prevEnd = line(1000, 5) - 200_000
        assertTrue(scan.captured(1000, prevEnd, line(1000, 5) + 10_000))
        assertTrue(scan.captured(1000, prevEnd, line(1000, 5) - Scan.FIRE_NS + Scan.MARGIN_NS))
        // On the line itself is too early: the line times can be off by tens of microseconds.
        assertFalse("started too early", scan.captured(1000, prevEnd, line(1000, 5)))
    }

    @Test
    fun aPointScannedBeforeItsCallReturnedNeedsAnotherFrame() {
        // The line passed during the call (before the report): not captured until the next frame.
        val prevEnd = line(1000, 5) + Scan.REPORT_NS + 50_000
        assertFalse(scan.captured(1000, prevEnd, prevEnd + 500_000))
        assertTrue(scan.captured(1000, prevEnd, line(1000, 6) + 10_000))
        assertEquals(line(1000, 6) - Scan.FIRE_NS + Scan.MARGIN_NS, scan.startAfter(1000, prevEnd))
    }

    @Test
    fun aLineScannedBetweenFireAndReportMakesTheCallRisky() {
        val t0 = line(1500, 7) - 200_000
        assertTrue("passed half way through a 0.4 ms call", scan.risky(1500, t0, t0 + 400_000))
        assertFalse("passes after the call", scan.risky(1500, t0, t0 + 150_000))
        assertTrue("passes just before the call returns: the report may come that late", scan.risky(1500, t0, t0 + 240_000))
        assertFalse("passed before the call", scan.risky(1500, line(1500, 7) + 20_000, line(1500, 7) + 400_000))
    }

    @Test
    fun theScheduleLeavesTheNextCallItsGap() {
        // A point whose line comes 0.32 ms after its call starts: a call of typical length leaves it unread...
        val t0 = line(300, 9) - 320_000
        assertFalse(scan.risky(300, t0, t0 + 300_000))
        // ...and the next call starts just after the scan has passed it.
        val next = scan.startAfter(300, t0 + 300_000)
        assertTrue(next in line(300, 9) until line(300, 9) + 20_000)
        assertTrue(scan.captured(300, t0 + 300_000, next))
    }

    @Test
    fun theRealPeriodIsMeasuredFromVsyncTimes() {
        val real = 8_340_744L // 119.893 Hz: a 59.94 Hz source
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
    fun jitterAndOutliersInVsyncStampsAreSmoothedOut() {
        val real = 8_340_744L
        val s = Scan(2160)
        var at = 5_000_000_000L
        for (i in 0 until 40) { at += 60 * real; s.sync(at + (if (i % 2 == 0) 15_000 else -15_000), 8_333_333L) }
        assertTrue("phase within the jitter", kotlin.math.abs(s.vsyncAt - at) < 15_000)
        // One stamp 110 us late (seen on the TV): ignored.
        at += 60 * real
        s.sync(at + 110_000, 8_333_333L)
        assertTrue("an outlier is not followed", kotlin.math.abs(s.lineTime(0, at) - (at + (Scan.LINE0 * s.period).toLong())) < 20_000)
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

    @Test
    fun aMovedTimingIsFollowedAfterThreeStamps() {
        val s = Scan(2160)
        var at = 5_000_000_000L
        repeat(60) { at += 12 * 8_340_744L; s.sync(at, 8_333_333L) } // 100 ms apart, as at speed=scan
        // The source re-locks: from now on vsync comes 1 ms later than the timing says.
        val shift = 1_000_000L
        repeat(3) { at += 12 * 8_340_744L; s.sync(at + shift, 8_333_333L) }
        assertEquals("measured afresh from the third", at + shift, s.vsyncAt)
        assertFalse("and not trusted for scan order until measured", s.ready)
    }

    @Test
    fun oneOddStampIsIgnored() {
        val s = Scan(2160)
        var at = 5_000_000_000L
        repeat(60) { at += 12 * 8_340_744L; s.sync(at, 8_333_333L) }
        val before = s.vsyncAt
        s.sync(at + 12 * 8_340_744L + 110_000, 8_333_333L) // 110 us late, then back on time
        assertEquals(before, s.vsyncAt)
        at += 24 * 8_340_744L
        s.sync(at, 8_333_333L)
        assertTrue(s.ready)
        assertTrue(kotlin.math.abs(s.vsyncAt - at) < 20_000)
    }

    @Test
    fun aLongGapWithoutStampsStartsAfresh() {
        val s = Scan(2160)
        var at = 5_000_000_000L
        repeat(60) { at += 12 * 8_340_744L; s.sync(at, 8_333_333L) }
        at += 3_000_000_000L + 400_000L // 3 s without usable vsync times, and the phase moved meanwhile
        s.sync(at, 8_333_333L)
        assertEquals(at, s.vsyncAt)
        assertFalse(s.ready)
    }
}
