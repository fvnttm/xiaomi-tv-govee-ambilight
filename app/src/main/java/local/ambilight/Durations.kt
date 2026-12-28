package local.ambilight

/**
 * How long GetPixelInfo calls take, learnt from the calls themselves, for each part of the panel frame the call
 * starts in. Measured on the TV: half the calls take under ~0.32 ms, but ~1 in 5 sleeps up to 1 ms longer in the
 * driver (see [Ticks]), and more of them near the frame boundary (~40 %) than mid-frame (~18 %).
 *
 * The slow ones also follow the scheduler tick, every 4 ms of the monotonic clock (CONFIG_HZ=250): a call whose
 * sleep would span a tick waits for it, so calls starting 2.75-3.5 ms into the 4 ms are slow about twice as often,
 * and slow calls end right after a tick. So the durations are kept per frame phase and per tick phase.
 *
 * The daemon asks: if a call starts at time t, how likely is it to be over within some time? That decides how far
 * ahead the next point's line may be scanned without the scan passing it during the call.
 */
internal class Durations(typicalNs: Long) {
    private val counts = Array(CELLS) { FloatArray(BINS) }
    private val totals = FloatArray(CELLS)
    private val cumulative = Array(CELLS) { FloatArray(BINS) }
    private var added = 0

    init {
        // A light start, so the calls themselves take over within a second: most calls about [typicalNs], a fifth
        // spread up to 1 ms longer. With the wrong start (0.3 ms when calls take 1.1 ms) and a heavy one, nearly every
        // answer was dropped for the first 5-8 s.
        val typicalUs = (typicalNs / 1000).toInt()
        for (p in 0 until CELLS) {
            for (b in 0 until BINS) {
                val us = b * BIN_US + BIN_US / 2
                counts[p][b] = when {
                    us in typicalUs - 100..typicalUs + 100 -> 1.2f
                    us in typicalUs + 100..typicalUs + 1100 -> 0.1f
                    else -> 0.01f
                }
            }
        }
        refresh()
    }

    /** A call that started at [t] (System.nanoTime), at frame phase [phase] (0..1), took [ns]. */
    fun add(t: Long, phase: Double, ns: Long) {
        val p = cell(t, phase)
        counts[p][bin(ns)] += 1f
        if (++added % REFRESH == 0) refresh()
        if (added % DECAY == 0) {
            for (row in counts) for (b in row.indices) row[b] *= 0.5f
            refresh()
        }
    }

    /** The durations for calls starting at [t], at frame phase [phase]: for [within]. */
    fun row(t: Long, phase: Double): Int = cell(t, phase)

    /** Probability that a call of [row] is over within [ns]. */
    fun within(row: Int, ns: Long): Float {
        if (ns < 0) return 0f
        val b = bin(ns)
        return if (b >= BINS - 1) 1f else cumulative[row][b] / totals[row]
    }

    private fun refresh() {
        for (p in 0 until CELLS) {
            var sum = 0f
            for (b in 0 until BINS) { sum += counts[p][b]; cumulative[p][b] = sum }
            totals[p] = sum
        }
    }

    private fun cell(t: Long, phase: Double): Int {
        val f = ((phase - Math.floor(phase)) * PHASES).toInt().coerceIn(0, PHASES - 1)
        val k = (Math.floorMod(t, TICK_NS) * TICKS / TICK_NS).toInt()
        return f * TICKS + k
    }
    private fun bin(ns: Long) = (ns / 1000 / BIN_US).toInt().coerceIn(0, BINS - 1)

    companion object {
        const val PHASES = 8
        /** The scheduler tick (HZ=250) and the parts of it the durations are kept for. */
        const val TICK_NS = 4_000_000L
        const val TICKS = 8
        const val CELLS = PHASES * TICKS
        const val BIN_US = 50
        const val BINS = 120 // up to 6 ms: under a 4K film's load ~18 % of the calls take over 2.5 ms
        private const val REFRESH = 16
        private const val DECAY = 8192
    }
}
