package local.ambilight

/**
 * When to ask the render HAL for a pixel, from the panel's scan-out timing.
 *
 * Measured on the TV (HalProbe sched): the hardware does not latch the asked position once per frame. It captures
 * the pixel at the asked position when the scan-out passes that position's line, and a GetPixelInfo call returns
 * the last capture. So the answer to a call is the pixel of the point asked before it, provided that
 *  - the scan has passed that previous point's line since it was asked, and
 *  - the scan does not pass the new point's line while the call runs (~0.2 of a frame): otherwise the call already
 *    returns the new point's own pixel.
 * A point on a line the scan reaches during the call (e.g. the middle of the side edges, asked half way through the
 * frame) gave the wrong pixel in up to ~90 % of asks; with both rules kept, none.
 *
 * Times are System.nanoTime, the clock the HAL stamps vsync with. A line's time is the frame's vsync plus its
 * share of the active picture ([ACTIVE] of the frame: 2160 of 2250 lines at 4K 120 Hz).
 */
internal class Scan(private val height: Int) {
    var vsyncAt = 0L
    var period = 0L

    /** The first vsync of the current measurement, and the period the HAL reports (the nominal one). */
    private var refAt = 0L
    private var nominal = 0L

    /**
     * Takes a vsync time [at] and the HAL's [reported] period. The reported period is the nominal one: with a
     * 59.94 Hz HDMI source the panel runs at 119.88 Hz (8.3408 ms) while the HAL still says 8.3333 ms, and the
     * scan timing drifts by ~0.9 ms a second, a tenth of a frame. So the real period is measured from the vsync
     * times themselves, over a baseline that grows for as long as the timing stays put.
     */
    fun sync(at: Long, reported: Long) {
        if (refAt == 0L || reported != nominal || period <= 0L) {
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
        vsyncAt = at
    }

    private fun restart(at: Long, reported: Long) {
        refAt = at
        nominal = reported
        period = reported
        vsyncAt = at
    }

    /** The first time at or after [after] when the scan is at line [y]. */
    fun lineTime(y: Int, after: Long): Long {
        val offset = (y.toDouble() / height * ACTIVE * period).toLong()
        val f = Math.floorDiv(after - vsyncAt - offset + period - 1, period)
        return vsyncAt + f * period + offset
    }

    /**
     * When to ask for point at line [y], no earlier than [now], given the previous point at line [prevY] (-1: none)
     * whose ask ended at [prevEnd].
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

    companion object {
        const val ACTIVE = 2160.0 / 2250.0
        /** Margin round a line's time, percent of a frame (0.33 ms at 120 Hz). */
        const val MARGIN_PCT = 4L
        /** How long a call is expected to take, percent of a frame (2 ms at 120 Hz; measured 1-1.5 ms). */
        const val WINDOW_PCT = 24L
        /** Frames of baseline before the measured period replaces the reported one. */
        const val MIN_FRAMES = 30L
    }
}
