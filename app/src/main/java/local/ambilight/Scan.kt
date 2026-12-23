package local.ambilight

/**
 * When the panel's scan-out passes each line, and which pixel a GetPixelInfo call returned.
 *
 * What one call does (the HAL's MI_RENDER_GetPixelInfo -> DRM ioctl MTK_TV_GET_VIDEO_PXM_REPORT_SIZE, read from
 * the binaries): it sets the pixel monitor (PXM) to the asked position and fires it, sleeps in
 * usleep_range(0, 1000), then reads the monitor's report. The hardware captures the pixel at the set position each
 * time the scan passes that line, and the report is the last capture. So a call returns the pixel of an earlier
 * position: the one held when the scan last passed its line.
 *
 * Two ways of reading build on this (see PixelDaemon):
 *  - one point per panel frame ([askTime], [trusted]), with wide margins: ~120 points a second;
 *  - in scan order ([captured], [risky], [startAfter]), several points per frame, each asked shortly before the scan
 *    reaches its line. Measured on a picture whose colour tells the line (and the daemon's own call log, ~50000
 *    calls): the fire comes at least ~80 us after the call starts (typically 120-160), and the report is read as late
 *    as ~40 us before the call returns (typically 140-180); line 0 is scanned [LINE0] of a frame after the HAL's vsync
 *    time. With [FIRE_NS] and [REPORT_NS] less [MARGIN_NS], an answer [captured] and not [risky] belongs to the point
 *    asked before: the previous point's line passed at least 10 us before this call started, and this point's line
 *    not between 10 us before the start and the report. (An earlier report bound of 95 us let 1.3 % wrong answers
 *    through once the schedule put many lines just after it.)
 *
 * Times are System.nanoTime, the clock the HAL stamps vsync with. A line's time is the frame's vsync plus [LINE0]
 * plus its share of the active picture, [ACTIVE] of the frame (fitted per line over the whole height: 0.9636; about
 * 2160 of 2250 lines at 4K 120 Hz). Off by 30 us at the bottom, the earlier 0.96 gave 0.3 % wrong answers.
 */
internal class Scan(private val height: Int) {
    /** See [FIRE_NS]. */
    val fire = FIRE_NS

    /** A vsync time, smoothed (see [sync]); 0 until the first sync. */
    var vsyncAt = 0L
    var period = 0L

    /** The first vsync of the current measurement, and the period the HAL reports (the nominal one). */
    private var refAt = 0L
    private var nominal = 0L
    private var outliers = 0
    /** The last stamp given to [sync]: after a long gap without any, the timing is measured afresh. */
    private var lastAt = 0L

    /** Whether the period has been measured: until then the timing drifts (up to ~0.4 ms in 0.5 s at 59.94 Hz). */
    val ready get() = period > 0 && refAt != 0L && vsyncAt - refAt >= MIN_FRAMES * period

    /** Whether the period has been measured over a long baseline: then the timing drifts by only a few us a second. */
    val settled get() = ready && vsyncAt - refAt >= SETTLED_FRAMES * period

    /**
     * Takes a vsync time [at] and the HAL's [reported] period. The reported period is the nominal one: with a
     * 59.94 Hz source the panel runs at 119.88 Hz (8.3407 ms) while the HAL still says 8.3333 ms, and the scan
     * timing drifts by ~0.9 ms a second, a tenth of a frame. So the real period is measured from the vsync times
     * themselves, over a baseline that grows for as long as the timing stays put.
     *
     * The stamps themselves jitter (measured: 11 us median, 18 us at the 90th percentile, rarely over 100 us), so the
     * phase follows them only partly, and a stamp far from the expected time is ignored; three in a row mean the
     * timing itself moved (another source, 60 <-> 59.94 Hz with the same reported period), and it is measured afresh.
     * (Taking 30 % of each, an earlier version stayed up to 0.8 ms off for minutes after such a change.) So is it
     * after [MAX_GAP_NS] without stamps (the HAL gave no usable vsync time meanwhile).
     */
    fun sync(at: Long, reported: Long) {
        val gap = at - lastAt
        lastAt = at
        if (refAt == 0L || reported != nominal || period <= 0L || gap > MAX_GAP_NS) {
            restart(at, reported)
            return
        }
        val span = at - refAt
        val frames = Math.round(span.toDouble() / period)
        val residual = span - frames * period
        if (frames < 0 || kotlin.math.abs(residual) > period / 4) {
            restart(at, reported) // the timing changed (a new source or mode): measure again
            return
        }
        if (frames >= MIN_FRAMES) period = span / frames
        val expected = vsyncAt + Math.round((at - vsyncAt).toDouble() / period) * period
        val off = at - expected
        if (kotlin.math.abs(off) > OUTLIER_NS) {
            if (++outliers <= 2) return
            restart(at, reported)
            return
        }
        outliers = 0
        vsyncAt = expected + off * 3 / 10
    }

    private fun restart(at: Long, reported: Long) {
        refAt = at
        nominal = reported
        period = reported
        vsyncAt = at
        outliers = 0
    }

    /** Where in the frame [t] is, 0 (vsync) to 1. */
    fun phase(t: Long): Double = Math.floorMod(t - vsyncAt, period).toDouble() / period

    /** When in a frame line [y] is scanned, as a share of the frame after vsync. */
    fun share(y: Int): Double = LINE0 + y.toDouble() / height * ACTIVE

    /** The first time at or after [after] when the scan is at line [y]. */
    fun lineTime(y: Int, after: Long): Long {
        val offset = (share(y) * period).toLong()
        val f = Math.floorDiv(after - vsyncAt - offset + period - 1, period)
        return vsyncAt + f * period + offset
    }

    // ---- One point per frame ----

    /**
     * When to ask for point at line [y], no earlier than [now], given the previous point at line [prevY] (-1: none)
     * whose ask ended at [prevEnd]: after the scan passed the previous point's line, and not so that the scan reaches
     * the new point's line during the call (expected to take up to [WINDOW_PCT] of a frame).
     */
    fun askTime(now: Long, y: Int, prevY: Int, prevEnd: Long): Long {
        var t = now
        if (prevY >= 0) t = maxOf(t, lineTime(prevY, prevEnd) + margin())
        // Keep the new point's line out of the call: if the scan reaches it during the call, ask just after it.
        val line = lineTime(y, t - margin())
        if (line <= t + window()) t = line + margin()
        return t
    }

    /**
     * Whether a call that ran from [t0] to [t1] for the point at line [y] returned the previous point's pixel
     * (previous point at line [prevY], asked until [prevEnd]).
     */
    fun trusted(t0: Long, t1: Long, y: Int, prevY: Int, prevEnd: Long): Boolean {
        if (prevY < 0) return false
        if (lineTime(prevY, prevEnd) > t0) return false // the previous point wasn't captured yet
        val line = lineTime(y, t0 - margin() / 2)
        return line > t1 + margin() / 2 // the new point's line was not passed during the call
    }

    private fun margin() = period * MARGIN_PCT / 100
    private fun window() = period * WINDOW_PCT / 100

    // ---- Scan order ----

    /**
     * Whether the point at line [prevY], asked in a call that returned at [prevEnd], was captured before the fire
     * of the next call, started at [t0]: the scan passed its line after that call's report and before the next fire.
     */
    fun captured(prevY: Int, prevEnd: Long, t0: Long): Boolean =
        lineTime(prevY, prevEnd - REPORT_NS + MARGIN_NS) <= t0 + fire - MARGIN_NS

    /**
     * Whether the scan may have passed line [y] between the fire and the report of a call from [t0] to [t1]. Then
     * the call may have returned that point's own pixel, and whether it was captured at all is unclear: the answer
     * of this call and of the next are both dropped (unless the next one tells, see PixelDaemon).
     */
    fun risky(y: Int, t0: Long, t1: Long): Boolean =
        lineTime(y, t0 + fire - MARGIN_NS) <= t1 - REPORT_NS + MARGIN_NS

    /**
     * The earliest start for the next call so that the point at line [prevY] (asked until [prevEnd]) is captured
     * before that call's fire: the fire may come [FIRE_NS] after the start.
     */
    fun startAfter(prevY: Int, prevEnd: Long): Long =
        lineTime(prevY, prevEnd - REPORT_NS + MARGIN_NS) - fire + MARGIN_NS

    companion object {
        const val ACTIVE = 0.9636
        /** Line 0 comes this share of a frame after the HAL's vsync time (measured: 105 us at 8.34 ms). */
        const val LINE0 = 0.0126
        /** One point per frame: margin round a line's time, percent of a frame (0.33 ms at 120 Hz). */
        const val MARGIN_PCT = 4L
        /** One point per frame: how long a call may take, percent of a frame (2 ms at 120 Hz; measured 1-1.5 ms). */
        const val WINDOW_PCT = 24L
        /**
         * How long after a call starts the fire can be counted on: the point asked before must have been scanned
         * by then. The fire itself comes ~80-160 us after the start, but the line times can be off by tens of us
         * for a while (the vsync stamps jitter), so the line must have passed 10 us before the call starts.
         * Measured on a picture whose colour tells the line: allowing the line 35 us after the start gave 18 wrong
         * answers in ~12000 such calls at speed=max, in bursts (and ~2 % at speed=scan); with 10 us before, 0 in
         * ~25000 at both speeds, for ~2 % fewer answers.
         */
        const val FIRE_NS = 20_000L
        /**
         * The report may be read as late as this before a call returns (measured ~40 us, typically 140-180; 50 us let
         * ~1 in 10000 answers through wrong in a simulation with line times off by the margin).
         */
        const val REPORT_NS = 40_000L
        /**
         * For errors in the line times: vsync jitter left after smoothing, and the model. Measured on the daemon's
         * log: its line times were within ~30 us of a fit over all the vsync stamps; with 15 us, 0.6 % of the answers
         * whose point was scanned 60-100 us after the next call started were wrong.
         */
        const val MARGIN_NS = 30_000L
        /** A vsync stamp this far from the expected time is ignored (twice; the third in a row starts afresh). */
        const val OUTLIER_NS = 60_000L
        /** Longer than this without a vsync stamp, the timing is measured afresh. */
        const val MAX_GAP_NS = 2_000_000_000L
        /** Frames of baseline before the measured period replaces the reported one. */
        const val MIN_FRAMES = 30L
        /** Frames of baseline (3 s) after which the vsync time may be asked less often. */
        const val SETTLED_FRAMES = 360L
    }
}
