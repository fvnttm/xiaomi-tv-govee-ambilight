package local.ambilight

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Compares reading speeds on real content. TRACE=<file> is a daemon trace taken in scan order on the TV
 * (PixelDaemon ... speed=max trace, see the README): every reading of every point, with its time. The same content is
 * replayed twice through the service's path (subtitle filter, saturation, ColourEngine) at 120 frames a second:
 *  - fast: every reading of the trace, as the daemon made it;
 *  - one point per frame: what the standard reader would have seen, emulated from the trace (a reading every
 *    ~8.5 ms, the zones in turn with one point each round, two bar probes per round, each point's value the trace's
 *    latest reading of it).
 * Prints per edge how much earlier the fast strip follows the picture (the shift that best lines up the two), and how
 * smooth each is: the light's ripple round its own 100 ms mean, and its jerk (summed change of the change over the
 * summed change), the measures of the earlier stutter work.
 */
class SpeedReplayTest {
    private val zones = 14

    private class Reading(val t: Double, val zone: Int, val k: Int, val px: Int)

    private fun load(file: File): List<Reading> {
        val out = ArrayList<Reading>()
        var t0 = -1L
        for (line in file.readLines()) {
            if (!line.startsWith("F ")) continue
            val p = line.split(' ')
            if (p.size < zones + 5) continue
            val us = p[zones + 2].substring(1).toLong()
            if (t0 < 0) t0 = us
            out += Reading((us - t0) / 1000.0, p[1].toInt(), p[zones + 3].toInt(), p[zones + 4].toInt(16))
        }
        return out
    }

    /** The standard reader's readings, emulated from [fast]: (time, zone, point, pixel). */
    private fun emulateStandard(fast: List<Reading>, points: Int): List<Reading> {
        val latest = HashMap<Int, Reading>()
        var i = 0
        val out = ArrayList<Reading>()
        var t = 50.0
        var round = 0
        val end = fast.last().t
        while (t < end) {
            val k = round % points
            for (slot in 0 until zones + 2) { // 14 zones and 2 bar probes a round
                while (i < fast.size && fast[i].t <= t - 8.5) { val r = fast[i++]; latest[r.zone * 8 + r.k] = r }
                if (slot < zones) latest[slot * 8 + k]?.let { out += Reading(t, slot, k, it.px) }
                t += 8.53
            }
            round++
        }
        return out
    }

    /** Light of every zone at every output frame (8.33 ms) for [reads] through the service's path. */
    private var lastCuts = 0
    private fun replay(reads: List<Reading>, points: Int, until: Double): Array<FloatArray> {
        val engine = ColourEngine(zones).apply { setSmoothing(Smoothing.STANDARD) }
        val recent = Array(zones) { IntArray(points) }
        val seen = IntArray(zones)
        val colours = IntArray(zones)
        val frames = (until / 8.333).toInt()
        val light = Array(zones) { FloatArray(frames) }
        val out = Array(zones) { FloatArray(3) }
        var i = 0
        for (f in 0 until frames) {
            val now = f * 8.333
            while (i < reads.size && reads[i].t <= now) {
                val r = reads[i++]
                if (r.zone !in 0 until zones || r.k >= points) continue
                colours[r.zone] = PixelDaemon.remember(recent[r.zone], seen, r.zone, r.k, r.px)
                val raw = colours.copyOf()
                Picture.filterSubtitles(raw)
                engine.onReading(r.zone, Picture.enhance(raw[r.zone]), r.t.toLong())
            }
            engine.current(now.toLong(), out)
            lastCuts = engine.cutsFound
            for (z in 0 until zones) {
                val c = out[z]
                light[z][f] = (c[0] * c[0] + c[1] * c[1] + c[2] * c[2]) / (3f * 255f * 255f)
            }
        }
        return light
    }

    /** The shift (ms, positive: [a] earlier) that best lines up [a] with [b], by correlation of their changes. */
    private fun lead(a: FloatArray, b: FloatArray): Double {
        var best = 0; var bestC = -1.0
        for (s in -10..40) { // frames
            var c = 0.0; var na = 0.0; var nb = 0.0
            for (f in 50 + maxOf(0, s) until a.size - maxOf(0, -s)) {
                val da = (a[f - s] - a[f - s - 1]).toDouble()
                val db = (b[f] - b[f - 1]).toDouble()
                c += da * db; na += da * da; nb += db * db
            }
            val r = if (na > 0 && nb > 0) c / sqrt(na * nb) else 0.0
            if (r > bestC) { bestC = r; best = s }
        }
        return best * 8.333
    }

    private fun ripple(l: FloatArray): Double {
        var dev = 0.0; var sum = 0.0
        for (f in 60 until l.size - 6) {
            var m = 0f
            for (j in f - 6..f + 6) m += l[j]
            m /= 13
            dev += abs(l[f] - m); sum += m
        }
        return if (sum > 0) 100 * dev / sum else 0.0
    }

    private fun jerk(l: FloatArray): Double {
        var d1 = 0.0; var d2 = 0.0
        for (f in 62 until l.size) {
            d1 += abs(l[f] - l[f - 1])
            d2 += abs(l[f] - 2 * l[f - 1] + l[f - 2])
        }
        return if (d1 > 0) d2 / d1 else 0.0
    }

    @Test
    fun compare() {
        val path = System.getenv("TRACE")
        assumeTrue("set TRACE=<file>", path != null)
        val fast = load(File(path!!))
        val points = (fast.maxOf { it.k } + 1).coerceAtMost(4)
        val standard = emulateStandard(fast, points)
        val until = fast.last().t
        val a = replay(fast, points, until); val cutsA = lastCuts
        val b = replay(standard, points, until); val cutsB = lastCuts
        val groups = listOf("sides" to listOf(0, 1, 7, 8), "corners" to listOf(2, 9), "top" to listOf(3, 4, 5, 6),
            "bottom" to listOf(10, 11, 12, 13))
        println(String.format(Locale.ROOT, "%d fast readings (%.0f/s), %d emulated standard (%.0f/s), %.0f s",
            fast.size, fast.size / until * 1000, standard.size, standard.size / until * 1000, until / 1000))
        println("cuts found: fast $cutsA, one point per frame $cutsB")
        for ((name, zs) in groups) {
            val leadMs = zs.map { lead(a[it], b[it]) }.average()
            println(String.format(Locale.ROOT,
                "%-8s fast leads by %5.1f ms | ripple fast %.2f %% / standard %.2f %% | jerk fast %.3f / standard %.3f",
                name, leadMs, zs.map { ripple(a[it]) }.average(), zs.map { ripple(b[it]) }.average(),
                zs.map { jerk(a[it]) }.average(), zs.map { jerk(b[it]) }.average()))
        }
    }
}
