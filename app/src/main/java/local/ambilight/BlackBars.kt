package local.ambilight

/**
 * Finds letterbox (top/bottom) and pillarbox (left/right) bars of any size, all the time, from single pixel reads.
 *
 * A sweep walks each edge from the panel border inwards in steps of [Y_STEP_PCT] % (top and bottom) or
 * [X_STEP_PCT] % (left and right), reading two points per step, until one of them shows picture. The bar then ends
 * half way between the last dark step and the first bright one. An edge that stays dark all the way in (a dark
 * scene) gives no answer, and an axis with no answer on both sides keeps its bars.
 *
 *  - Top and bottom are read at 12 % and 88 % of the width: subtitles shown in the bottom bar sit in the middle and
 *    don't count as picture. The bars are taken as the smaller of the two sides, so a dark sky or floor in the
 *    picture can't make them bigger.
 *  - Bars that get smaller (picture where the bar was) are taken at once, so the strip never loses picture. Bars
 *    that get bigger must be seen in two sweeps in a row, so a dark moment doesn't move the sampling inwards.
 *
 * One read per call of [next]; [answer] takes its result. With two probes per round of 14 zones (~15 a second),
 * a sweep takes 0.3 s for a full picture and up to ~2 s for 2.39:1 or 4:3, so new bars are taken within ~4 s. Not thread-safe: the daemon's loop only.
 */
internal class BlackBars(private val w: Int, private val h: Int) {
    /** Width of pillarbox bars (x) and height of letterbox bars (y), in panel pixels. */
    data class Bars(val x: Int, val y: Int)

    private enum class Edge { TOP, BOTTOM, LEFT, RIGHT }

    var bars = Bars(0, 0)
        private set
    /** Sweeps finished so far. */
    var sweeps = 0
        private set

    private val yStep = h * Y_STEP_PCT / 100
    private val xStep = w * X_STEP_PCT / 100
    private val yLevels = Y_MAX_PCT / Y_STEP_PCT
    private val xLevels = X_MAX_PCT / X_STEP_PCT

    private var edge = 0
    private var level = 0
    private var cross = 0
    private var brightHere = false
    /** Bar size seen per edge in this sweep; -1: no answer (dark all the way in). */
    private val seen = IntArray(4) { -1 }
    /** Bars seen in the last sweep that wanted them bigger, waiting for a second look. */
    private var growY = -1
    private var growX = -1

    /** Starts over (the area being read changed). */
    fun restart() {
        edge = 0; level = 0; cross = 0; brightHere = false
        seen.fill(-1)
    }

    /** The next point to read, as (x, y). */
    fun next(): Pair<Int, Int> {
        val e = Edge.entries[edge]
        return when (e) {
            Edge.TOP, Edge.BOTTOM -> {
                val x = bars.x + (w - 2 * bars.x) * (if (cross == 0) 12 else 88) / 100
                val d = level * yStep + yStep / 2
                Pair(x.coerceIn(0, w - 1), (if (e == Edge.TOP) d else h - 1 - d).coerceIn(0, h - 1))
            }
            Edge.LEFT, Edge.RIGHT -> {
                val y = bars.y + (h - 2 * bars.y) * (if (cross == 0) 30 else 70) / 100
                val d = level * xStep + xStep / 2
                Pair((if (e == Edge.LEFT) d else w - 1 - d).coerceIn(0, w - 1), y.coerceIn(0, h - 1))
            }
        }
    }

    /**
     * The colour at the point [next] gave; null (the read failed or was unclear): that point is read again.
     * Returns true when a sweep ended and [bars] changed.
     */
    fun answer(px: Int?): Boolean {
        if (px == null) return false
        if (maxChannel(px) > BLACK) brightHere = true
        if (++cross < 2) return false
        cross = 0
        val e = edge
        val levels = if (e < 2) yLevels else xLevels
        val step = if (e < 2) yStep else xStep
        if (brightHere) {
            seen[e] = level * step
        } else if (level + 1 < levels) {
            level++
            return false
        } else {
            seen[e] = -1 // dark all the way in: no answer
        }
        brightHere = false
        level = 0
        if (++edge < 4) return false
        edge = 0
        sweeps++
        val changed = decide()
        seen.fill(-1)
        return changed
    }

    private fun decide(): Boolean {
        val y = pick(seen[0], seen[1], bars.y, yStep, growY).also { growY = it.second }.first
        val x = pick(seen[2], seen[3], bars.x, xStep, growX).also { growX = it.second }.first
        val new = Bars(x, y)
        if (new == bars) return false
        bars = new
        return true
    }

    /** New bar size for one axis from its two sides, and the size waiting for a second look (-1: none). */
    private fun pick(a: Int, b: Int, current: Int, step: Int, waiting: Int): Pair<Int, Int> {
        val measured = when {
            a < 0 && b < 0 -> return Pair(current, -1) // dark: keep
            a < 0 -> b
            b < 0 -> a
            else -> minOf(a, b)
        }
        return when {
            measured < current -> Pair(measured, -1) // picture where the bar was: at once
            measured == current -> Pair(current, -1)
            waiting >= 0 && kotlin.math.abs(measured - waiting) <= step -> Pair(minOf(measured, waiting), -1)
            else -> Pair(current, measured) // bigger: wait for the next sweep to agree
        }
    }

    companion object {
        /**
         * A point counts as black when no channel is above this. Bars are true black (0 on this TV), while dark
         * pictures and dark app backgrounds rarely are: the home screen's navy (01 0f 13) has a luma of only ~12.
         */
        const val BLACK = 10
        const val Y_STEP_PCT = 2
        /** 2.76:1 on 16:9 leaves bars of 17.8 % each. */
        const val Y_MAX_PCT = 20
        const val X_STEP_PCT = 2
        /** 4:3 on 16:9 leaves bars of 12.5 % each. */
        const val X_MAX_PCT = 16

        fun maxChannel(px: Int) = maxOf(px shr 16 and 0xff, px shr 8 and 0xff, px and 0xff)
    }
}
