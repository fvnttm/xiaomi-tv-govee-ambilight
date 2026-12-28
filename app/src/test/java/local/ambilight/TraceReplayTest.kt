package local.ambilight

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs

/**
 * Replays a reading trace recorded on the TV (PixelDaemon ... trace, see the README) through the ColourEngine like
 * the service does, and writes a picture of the readings and of what the strip would show (one row per zone, time
 * to the right, 60 px a second), plus flicker numbers. Runs only with TRACE=<file>; OUT=<dir>, SMOOTHING=<profile>.
 */
class TraceReplayTest {
    private class Reading(val t: Long, val zone: Int, val colours: IntArray)

    private interface Engine {
        fun reading(zone: Int, colour: Int, now: Long)
        /** Returns whether anything is still moving. */
        fun current(now: Long, out: Array<FloatArray>): Boolean
    }

    /** Zone colours of one output frame, and whether they were still moving. */
    private class Frame(val zones: Array<FloatArray>, val moving: Boolean)

    private fun load(file: File): List<Reading> {
        val rows = file.readLines().filter { it.startsWith("F ") }.map { it.split(' ') }
        val t0 = rows.first()[16].substring(1).toLong()
        return rows.map { p -> Reading((p[16].substring(1).toLong() - t0) / 1000, p[1].toInt(), IntArray(14) { p[it + 2].toInt(16) }) }
    }

    /** Zone colours at every output frame (8.33 ms), as the service would compute them. */
    private fun replay(readings: List<Reading>, engine: Engine): List<Frame> {
        val frames = ArrayList<Frame>()
        val end = readings.last().t + 500
        var i = 0
        var frameNs = 0L
        while (frameNs / 1_000_000 < end) {
            val now = frameNs / 1_000_000
            while (i < readings.size && readings[i].t <= now) {
                val r = readings[i++]
                if (r.zone !in 0 until 14) continue
                val raw = r.colours.copyOf()
                Picture.filterSubtitles(raw)
                engine.reading(r.zone, Picture.enhance(raw[r.zone]), r.t)
            }
            val out = Array(14) { FloatArray(3) }
            frames += Frame(out, engine.current(now, out))
            frameNs += 8_333_333L
        }
        return frames
    }

    private fun light(c: FloatArray) = (c[0] * c[0] + c[1] * c[1] + c[2] * c[2]) / (3f * 255f * 255f)

    /** Mean per zone of the summed light change per second, and the count of flashes (peaks of >= 5 % light). */
    private fun flicker(frames: List<Frame>): Pair<Float, Int> {
        var tv = 0.0
        var peaks = 0
        val w = 36 // ±300 ms
        for (z in 0 until 14) {
            val l = frames.map { light(it.zones[z]) }
            for (i in 1 until l.size) tv += abs(l[i] - l[i - 1])
            var i = w
            while (i < l.size - w) {
                val win = l.subList(i - w, i + w + 1)
                if (l[i] == win.max() && l[i] > 0f) {
                    val prominence = l[i] - maxOf(l.subList(i - w, i + 1).min(), l.subList(i, i + w + 1).min())
                    if (prominence >= 0.05f) { peaks++; i += w; continue }
                }
                i++
            }
        }
        val seconds = frames.size / 120.0
        return Pair((tv / 14 / seconds).toFloat(), peaks)
    }

    /**
     * What single LEDs do, for each way of picking 8-bit levels: how often an LED goes back to the level it just
     * left within 150 ms (a toggle, seen as flicker when looking at the LED), weighted by the step's share of its
     * light; with every frame shown, and with WLED showing a frame only 15 ms or more after the last one.
     */
    private fun ledFlicker(frames: List<Frame>): String {
        val n = 72
        val gains = floatArrayOf(1f, 1f, 1f)
        val pickers = listOf<Pair<String, () -> (Array<FloatArray>, IntArray, Boolean) -> Unit>>(
            "round" to { { z, out, _ -> Picture.leds(z, out, false, 0, gains) } },
            "levels" to { val l = Picture.Levels(); { z, out, _ -> Picture.leds(z, out, false, 0, gains, levels = l) } },
        )
        val rnd = kotlin.random.Random(1)
        // Arrival of each frame at WLED: every 8.33 ms plus up to 4 ms of Wi-Fi delay.
        val arrival = DoubleArray(frames.size) { it * 8.333 + rnd.nextDouble(0.0, 4.0) }
        return pickers.joinToString("\n") { (name, make) ->
            val pick = make()
            val shown = frames.map { f -> IntArray(n).also { pick(f.zones, it, f.moving) } }
            fun stats(show: List<Int>): String {
                var toggles = 0.0
                var weighted = 0.0
                var changes = 0
                for (led in 0 until n) for (c in 0 until 3) {
                    val shift = 16 - 8 * c
                    var prev = shown[show[0]][led] shr shift and 0xff
                    var lastChangeAt = -1.0
                    var lastFrom = -1
                    for (i in show.drop(1)) {
                        val q = shown[i][led] shr shift and 0xff
                        if (q == prev) continue
                        changes++
                        val t = i * 8.333
                        if (q == lastFrom && t - lastChangeAt <= 150.0) {
                            toggles++
                            weighted += abs(q - prev).toDouble() / maxOf(q, prev)
                        }
                        lastFrom = prev
                        lastChangeAt = t
                        prev = q
                    }
                }
                val seconds = frames.size / 120.0
                return String.format(
                    java.util.Locale.ROOT, "toggles %.2f/s per LED (weighted %.3f), level changes %.1f/s per LED",
                    toggles / n / seconds, weighted / n / seconds, changes.toDouble() / n / seconds,
                )
            }
            val all = frames.indices.toList()
            val wled = ArrayList<Int>()
            var lastShow = -100.0
            for (i in frames.indices) if (arrival[i] - lastShow >= 15.0) { wled += i; lastShow = arrival[i] }
            String.format(java.util.Locale.ROOT, "%-7s every frame: %s\n%-7s WLED ~60/s: %s", name, stats(all), "", stats(wled))
        }
    }

    private fun rgb(c: FloatArray) =
        (c[0].toInt().coerceIn(0, 255) shl 16) or (c[1].toInt().coerceIn(0, 255) shl 8) or c[2].toInt().coerceIn(0, 255)

    @Test
    fun replay() {
        val trace = System.getenv("TRACE")
        assumeTrue("set TRACE to a recorded trace", trace != null)
        val out = File(System.getenv("OUT") ?: ".")
        val smoothing = System.getenv("SMOOTHING")?.let { Smoothing.valueOf(it) } ?: Smoothing.STANDARD
        val readings = load(File(trace))

        val engine = ColourEngine(14).apply { setSmoothing(smoothing) }
        val strip = object : Engine {
            override fun reading(zone: Int, colour: Int, now: Long) = engine.onReading(zone, colour, now)
            override fun current(now: Long, out: Array<FloatArray>) = engine.current(now, out)
        }
        // The readings themselves, held: what a strip without any smoothing would show.
        val held = object : Engine {
            val last = IntArray(14)
            override fun reading(zone: Int, colour: Int, now: Long) { last[zone] = colour }
            override fun current(now: Long, out: Array<FloatArray>): Boolean {
                for (z in 0 until 14) for (c in 0 until 3) out[z][c] = (last[z] shr (16 - 8 * c) and 0xff).toFloat()
                return true
            }
        }
        val bands = listOf("readings" to replay(readings, held), "strip" to replay(readings, strip))
        val report = bands.joinToString("\n") { (name, frames) ->
            val (tv, peaks) = flicker(frames)
            String.format(java.util.Locale.ROOT, "%-8s light change %.3f/s per zone, flashes %d", name, tv, peaks)
        } + "\n" + ledFlicker(bands[1].second)

        val step = 2
        val zh = 8
        val gap = 6
        val width = bands[0].second.size / step
        val img = BufferedImage(width, bands.size * (14 * zh + gap), BufferedImage.TYPE_INT_RGB)
        bands.forEachIndexed { b, (_, frames) ->
            for (x in 0 until width) {
                val f = frames[x * step].zones
                for (z in 0 until 14) for (y in 0 until zh) img.setRGB(x, b * (14 * zh + gap) + z * zh + y, rgb(f[z]))
            }
            for (x in 0 until width) if (x % 60 == 0) for (y in 0 until gap) img.setRGB(x, b * (14 * zh + gap) + 14 * zh + y, 0x808080)
        }
        out.mkdirs()
        val base = File(trace).nameWithoutExtension + "-" + smoothing.name.lowercase()
        ImageIO.write(img, "png", File(out, "$base.png"))
        File(out, "$base.txt").writeText(report + "\n")
    }
}
