package local.ambilight

import java.util.Locale

/**
 * Watches every step from the picture to the strip for stalls, which show as stutter: the longest time without a new
 * reading in the daemon (read) and at the service (in), how late reading lines got to the service (lag), the longest
 * time without a frame sent to WLED (out) and the slowest frame to compute and send (busy), and the round trip of
 * pings to WLED (wifi; lost: no answer within a second, counted but not a stall by itself). Collected all the time at
 * almost no cost; a second with a stall is logged at once (at most one such line per 5 s), and a summary once a
 * minute (adb logcat -s Ambilight).
 *
 * The maxima are written by the session, render and probe threads and read and cleared by the session thread at each
 * stats line from the daemon (about once a second); a sample lost to a race is fine for this.
 */
class Timing {
    @Volatile private var lineAt = 0L
    @Volatile private var inGap = 0L
    @Volatile private var lag = 0L
    @Volatile private var frameAt = 0L
    @Volatile private var outGap = 0L
    @Volatile private var busy = 0L
    @Volatile private var rtt = 0L
    @Volatile private var lost = 0

    /** Per-minute maxima, in the order of [NAMES]; lost pings and seconds with a stall are counted. */
    private val minute = LongArray(NAMES.size)
    private var minuteLost = 0
    private var minuteStalls = 0
    private var minuteStart = 0L
    /** When the last stall line was returned (System.nanoTime). */
    private var lastStallLine = Long.MIN_VALUE / 2

    /** A reading line reached the service at [now] (System.nanoTime); the daemon wrote it at [writtenUs] (µs, 0: unknown). */
    fun line(now: Long, writtenUs: Long) {
        val last = lineAt
        if (last != 0L) inGap = maxOf(inGap, now - last)
        lineAt = now
        if (writtenUs > 0) lag = maxOf(lag, now - writtenUs * 1000)
    }

    /** The render thread computed and sent a frame from [start] to [end] (System.nanoTime). */
    fun frame(start: Long, end: Long) {
        val last = frameAt
        if (last != 0L) outGap = maxOf(outGap, start - last)
        frameAt = start
        busy = maxOf(busy, end - start)
    }

    /** A ping to WLED took [ns], or got no answer. */
    fun ping(ns: Long, answered: Boolean) {
        if (answered) rtt = maxOf(rtt, ns) else lost++
    }

    /** Starts over (a new session): gaps across the break don't count, and the minute starts afresh. */
    fun reset() {
        lineAt = 0; frameAt = 0
        clearSecond()
        minute.fill(0)
        minuteLost = 0
        minuteStalls = 0
        minuteStart = 0
    }

    /**
     * Called with each stats line of the daemon ("S reads=… gap=… call=… late=… drop=…") at [now] (System.nanoTime).
     * Returns the lines to log: this second's numbers if anything in it stalled, and the minute's summary when one
     * is complete.
     */
    fun second(stats: String, now: Long): List<String> {
        val f = stats.removePrefix("S ").split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }
        val values = longArrayOf(
            f["gap"]?.toLongOrNull() ?: 0, inGap / MS, lag.coerceAtLeast(0) / MS, outGap / MS, busy / MS, rtt / MS,
        )
        val lostNow = lost
        clearSecond()
        val out = ArrayList<String>(2)
        // A lost ping alone is most likely one lost packet: counted, not a stall.
        val stalled = values.indices.any { values[it] > LIMITS[it] }
        // At most one line per STALL_LOG_GAP_NS (WLED switched off would stall every second); the summary counts all.
        if (stalled && now - lastStallLine >= STALL_LOG_GAP_NS) {
            lastStallLine = now
            out += "stall: " + describe(values, lostNow) +
                " (call=${f["call"]} late=${f["late"]} drop=${f["drop"]} failed=${f["failed"]} reads=${f["reads"]})"
        }
        if (minuteStart == 0L) minuteStart = now
        for (i in values.indices) minute[i] = maxOf(minute[i], values[i])
        minuteLost += lostNow
        if (stalled) minuteStalls++
        if (now - minuteStart >= 60_000_000_000L) {
            out += "timing 60 s: " + describe(minute, minuteLost) + ", seconds with a stall: $minuteStalls"
            minute.fill(0)
            minuteLost = 0
            minuteStalls = 0
            minuteStart = now
        }
        return out
    }

    private fun clearSecond() {
        inGap = 0; lag = 0; outGap = 0; busy = 0; rtt = 0; lost = 0
    }

    private fun describe(v: LongArray, lostPings: Int) = String.format(
        Locale.ROOT, "read gap %d ms, in gap %d ms, lag %d ms, out gap %d ms, busy %d ms, wifi %d ms, lost %d",
        v[0], v[1], v[2], v[3], v[4], v[5], lostPings,
    )

    companion object {
        private const val MS = 1_000_000L
        private const val STALL_LOG_GAP_NS = 5_000_000_000L
        val NAMES = listOf("read gap", "in gap", "lag", "out gap", "busy", "wifi")
        /**
         * Above these (ms) a second counts as stalled. Normal on the TV: a reading every 8-25 ms (some answers are
         * dropped), lines a few ms late, a frame every 8.3 ms, pings to WLED 1-10 ms.
         */
        val LIMITS = longArrayOf(100, 100, 50, 50, 20, 50)
    }
}
