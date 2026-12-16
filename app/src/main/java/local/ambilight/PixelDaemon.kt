package local.ambilight

import java.util.Locale
import kotlin.concurrent.thread

/**
 * Runs as the shell user, started by AmbilightService over the TV's own ADB:
 *   CLASSPATH=<apk> app_process /system/bin local.ambilight.PixelDaemon <panelW> <panelH> <sides> <segments> <frameMs>
 *       [<pointsPerSegment> [trace]]
 *
 * It reads output pixels from the MediaTek render HAL (the call the TV's own ExtService uses), which sees the
 * final picture: apps, 4K video and HDMI inputs, without touching the GPU.
 *
 * The hardware captures the pixel at the asked position when the panel's scan-out passes that line, and a call
 * returns the last capture: normally the point asked in the previous call. With the HAL's vsync time the daemon
 * times each ask from the scan (see [Scan]): one ask per point, about one per panel frame (~120 a second at 120 Hz),
 * each answer belonging to the point asked before; answers the timing can't vouch for are dropped. Without vsync
 * times it asks for each point twice, a panel frame apart, and keeps the second answer. The segments are read
 * round-robin, one point each, and every new value is emitted.
 *
 * With several points per segment, each round reads the next of them, spread along the segment's edge; the
 * segment's colour is the mean of its last readings, so a small object over one point no longer recolours the
 * whole segment. A reading far from that mean (a cut) replaces all of them at once, so cuts stay fast.
 *
 * Input on stdin, one line at a time:
 *   R x y w h             read only this rectangle of the panel (the demo video while the app is open)
 *   R                     read the whole picture again
 *
 * Output on stdout:
 *   F z rrggbb rrggbb ... after each read: z is the segment just read (-1 if the read failed), then one colour
 *                         per segment along the strip path: left bottom->top, top left->right, right top->bottom,
 *                         and with 4 sides bottom right->left
 *                         With "trace" (for recording over ADB, not read by the service) each F line also ends with
 *                         "@<µs> <k> <rrggbb>": System.nanoTime in µs, the point read and its own pixel.
 *   S <text>              stats, about once per second
 *   E <text>              a problem the service should show
 */
object PixelDaemon {
    private const val HEX = "0123456789abcdef"
    /** At most this many points per segment. */
    private const val MAX_POINTS = 4
    /**
     * A point whose reading moves this far from its own last one is a cut: in luma, or in any one channel
     * (a change of hue at the same brightness, e.g. red to green, is a cut as well, not a slow mean).
     */
    private const val CUT_LUMA = 64
    private const val CUT_CHANNEL = 96

    private var controller = 0
    private var trace = false
    /** Wait between the two asks of one point: one panel frame plus a margin. */
    private var frameMs = 21L
    /** The service's estimate from Android's refresh rate; used when the HAL can't tell the panel's own. */
    private var fallbackFrameMs = 21L
    /**
     * How often the vsync time is asked again. The scan timing is extrapolated from it in between, so even with the
     * measured period a short interval keeps the error small (and a new source's timing is picked up quickly).
     */
    private const val VSYNC_CHECK_MS = 500L
    /** Margin over one panel frame; measured on the TV: 0 wrong reads in 200 at 7..11 ms for 8.33 ms frames. */
    private const val LATCH_MARGIN_NS = 1_500_000L

    @JvmStatic
    fun main(args: Array<String>) {
        val w = args[0].toInt()
        val h = args[1].toInt()
        val sides = args[2].toInt()
        val segments = args[3].toInt()
        fallbackFrameMs = args[4].toLong()
        frameMs = fallbackFrameMs
        val perSegment = args.getOrNull(5)?.toIntOrNull()?.coerceIn(1, MAX_POINTS) ?: 1
        trace = args.getOrNull(6) == "trace"
        thread(name = "stdin", isDaemon = true) { readCommands(w, h) }

        if (!RenderHal.connect()) {
            emit("E render HAL not found")
            return
        }
        // Wake on time for each panel frame (init allows every process nice down to -20).
        runCatching { android.os.Process.setThreadPriority(-10) }
        controller = RenderHal.openController()
        scan = Scan(h)
        Runtime.getRuntime().addShutdownHook(Thread { runCatching { RenderHal.closeController(controller) } })
        try {
            loop(w, h, sides, segments, perSegment)
        } finally {
            runCatching { RenderHal.closeController(controller) }
        }
    }

    /**
     * Sets [frameMs] from the panel's own frame period. The panel may run at 120 Hz while Android says 60, and the
     * latch follows the panel: waiting a 60 Hz frame there reads at ~46 points/s instead of ~80.
     */
    internal fun waitFor(periodNs: Long?, fallback: Long): Long =
        if (periodNs == null) fallback else (periodNs + LATCH_MARGIN_NS + 999_999L) / 1_000_000L

    /** The rectangle to read instead of the whole picture, set from stdin; null: the whole picture. */
    @Volatile private var region: Rect? = null

    private fun readCommands(w: Int, h: Int) {
        val input = System.`in`.bufferedReader()
        while (true) {
            val line = input.readLine() ?: return
            if (line.startsWith("R")) region = parseRegion(line, w, h)
        }
    }

    /** "R x y w h" -> that rectangle, kept inside the panel; "R" or anything malformed -> null (whole picture). */
    internal fun parseRegion(line: String, w: Int, h: Int): Rect? {
        val f = line.trim().split(' ').drop(1).map { it.toIntOrNull() ?: return null }
        if (f.size != 4 || f[2] <= 0 || f[3] <= 0) return null
        val (x, y, rw, rh) = f
        val l = x.coerceIn(0, w - 1)
        val t = y.coerceIn(0, h - 1)
        return Rect(l, t, (x + rw).coerceIn(l + 1, w), (y + rh).coerceIn(t + 1, h))
    }

    /** One point to read: point [k] of segment [seg], or a black-bar probe (seg = -1); [gen]: the point layout. */
    private class Job(val seg: Int, val k: Int, val x: Int, val y: Int, val gen: Int)

    private fun loop(w: Int, h: Int, sides: Int, segments: Int, perSegment: Int) {
        // Black bars are looked for all the time, one read per round (about 8 a second), so a film's bars are
        // found within a few seconds whatever their size, and the stream never stalls for them.
        val scanner = BlackBars(w, h)
        var area = region
        fun area() = area ?: scanner.bars.let { Rect(it.x, it.y, w - it.x, h - it.y) }
        var points = samplePoints(area(), w, h, sides, segments, perSegment)
        /** Bumped whenever the points move: an answer for a point of an older layout is dropped. */
        var gen = 0
        var round = 0
        val colours = IntArray(segments)
        val recent = Array(segments) { IntArray(perSegment) }
        val pointsRead = IntArray(segments)
        /** A bar probe was asked and its answer hasn't come yet. */
        var probing = false
        var nextVsyncCheck = 0L
        var reads = 0
        var failed = 0
        var statsStart = System.nanoTime()
        val line = StringBuilder(8 * segments + 6)
        var pending: Job? = null
        var closed = false

        fun relayout() {
            points = samplePoints(area(), w, h, sides, segments, perSegment)
            pointsRead.fill(0) // readings of the old layout don't belong to the new one
            gen++
        }

        /** The answer [px] (null: failed or unclear) for [job]. */
        fun handle(job: Job, px: Int?) {
            if (job.seg < 0) {
                probing = false
                if (job.gen == gen && area == null && scanner.answer(px)) relayout()
                return
            }
            if (job.gen != gen) return
            val s = job.seg
            reads++
            if (px == null) failed++ else colours[s] = remember(recent[s], pointsRead, s, job.k, px)
            line.setLength(0)
            line.append("F ").append(if (px == null) -1 else s)
            for (c in colours) {
                line.append(' ')
                for (shift in 20 downTo 0 step 4) line.append(HEX[c shr shift and 0xf])
            }
            if (trace) {
                line.append(" @").append(System.nanoTime() / 1000).append(' ').append(job.k).append(' ')
                val p = px ?: 0
                for (shift in 20 downTo 0 step 4) line.append(HEX[p shr shift and 0xf])
            }
            emit(line.toString())
            if (System.out.checkError()) closed = true // the service closed the stream
        }

        fun run(job: Job) {
            if (vsyncPeriod > 0) {
                // One ask per panel frame: its answer belongs to the point asked before it.
                val px = ask(job.x, job.y)
                pending?.let { handle(it, px) }
                pending = job
            } else {
                pending?.let { handle(it, null) } // its answer would have come with the next ask
                pending = null
                handle(job, read(job.x, job.y))
            }
        }

        while (!closed) {
            if (region != area) {
                area = region
                scanner.restart()
                relayout()
            }
            if (System.currentTimeMillis() >= nextVsyncCheck) {
                updateVsync()
                nextVsyncCheck = System.currentTimeMillis() + VSYNC_CHECK_MS
            }
            // Two bar probes per round (half way and at the end), each once the last one's answer is in: it comes
            // with the next ask. About 15 probes a second for ~12 % of the reads.
            fun probe() {
                if (area != null || probing) return
                val (px, py) = scanner.next()
                probing = true
                run(Job(-1, 0, px, py, gen))
            }
            val k = round++ % perSegment
            for (s in 0 until segments) {
                run(Job(s, k, points[s][k].x, points[s][k].y, gen))
                if (closed) return
                if (s == segments / 2 - 1) probe()
            }
            probe()

            val now = System.nanoTime()
            if (now - statsStart >= 1_000_000_000L) {
                val secs = (now - statsStart) / 1e9
                emit(String.format(
                    Locale.ROOT, "S reads=%.1f failed=%d bars=%d,%d sync=%d", reads / secs, failed, scanner.bars.x, scanner.bars.y,
                    if (vsyncPeriod > 0) 1 else 0,
                ))
                if (failed > 0 && failed >= reads) emit("E pixel reads failing")
                reads = 0
                failed = 0
                statsStart = now
            }
        }
    }

    /** The pixel at one point without the vsync clock: ask, wait one panel frame, ask again, keep the second. */
    private fun read(x: Int, y: Int): Int? {
        RenderHal.pixel(controller, x, y)
        Thread.sleep(frameMs)
        return RenderHal.pixel(controller, x, y)
    }

    /** The panel frame; 0: not known, use [read]. */
    private var vsyncPeriod = 0L
    /** The panel's scan-out timing; period 0 until the HAL has given it. */
    private var scan = Scan(2160)
    /** Line of the last point asked (-1: none) and when that ask ended (System.nanoTime). */
    private var askedY = -1
    private var askedAt = 0L

    private fun updateVsync() {
        val v = RenderHal.vsync(controller)
        // The HAL stamps vsync with CLOCK_MONOTONIC; a stamp far from now means another clock: don't schedule on it.
        val sane = v != null && kotlin.math.abs(System.nanoTime() - v.at) < 1_000_000_000L
        if (sane) {
            scan.sync(v!!.at, v.period)
            vsyncPeriod = scan.period
        } else {
            vsyncPeriod = 0
        }
        frameMs = waitFor(v?.period, fallbackFrameMs)
    }

    /**
     * Asks for one point when the scan-out allows (see [Scan]) and returns the answer, which is the pixel of the
     * point asked before. Null when the HAL failed or the timing shows the answer may not be that point's.
     */
    private fun ask(x: Int, y: Int): Int? {
        val t = scan.askTime(System.nanoTime(), y, askedY, askedAt)
        val wait = t - System.nanoTime()
        if (wait > 0) java.util.concurrent.locks.LockSupport.parkNanos(wait)
        val t0 = System.nanoTime()
        val px = RenderHal.pixel(controller, x, y)
        val t1 = System.nanoTime()
        val trusted = scan.trusted(t0, t1, y, askedY, askedAt)
        askedY = y
        askedAt = t1
        return if (trusted) px else null
    }

    /**
     * Stores reading [px] of point [k] of segment [s] and returns the mean of the segment's points.
     *
     * A cut is a point that changed a lot since ITS OWN last reading: then all points take [px], so the segment
     * jumps with the picture instead of lagging. Points of one segment may differ a lot from each other (a bright
     * window and a dark wall): that is the picture, not a cut, and must not reset the mean, or the segment would
     * flip between its points every round. [seen] holds, per segment, a bit for each point read since the last
     * reset; a point without a reading of its own is never compared.
     */
    internal fun remember(recent: IntArray, seen: IntArray, s: Int, k: Int, px: Int): Int {
        val bit = 1 shl k
        val cut = seen[s] and bit != 0 && isCut(recent[k], px)
        if (seen[s] == 0 || cut) {
            recent.fill(px)
            seen[s] = bit
            return px
        }
        recent[k] = px
        seen[s] = seen[s] or bit
        var r = 0; var g = 0; var b = 0
        for (c in recent) { r += c shr 16 and 0xff; g += c shr 8 and 0xff; b += c and 0xff }
        val n = recent.size
        return ((r + n / 2) / n shl 16) or ((g + n / 2) / n shl 8) or ((b + n / 2) / n)
    }

    private fun isCut(a: Int, b: Int): Boolean {
        if (kotlin.math.abs(luma(a) - luma(b)) >= CUT_LUMA) return true
        for (shift in intArrayOf(16, 8, 0)) {
            if (kotlin.math.abs((a shr shift and 0xff) - (b shr shift and 0xff)) >= CUT_CHANNEL) return true
        }
        return false
    }

    private data class Point(val x: Int, val y: Int)

    /** A part of the panel, [l, r) x [t, b). */
    internal data class Rect(val l: Int, val t: Int, val r: Int, val b: Int)

    /**
     * [perSegment] points per segment inside [area] (the picture without black bars, or the demo video), spread
     * evenly along each segment's edge span: one in its middle, or several at alternating depths.
     */
    private fun samplePoints(area: Rect, w: Int, h: Int, sides: Int, segments: Int, perSegment: Int): List<List<Point>> {
        val l = area.l
        val t = area.t
        val r = area.r
        val btm = area.b
        val cw = r - l
        val ch = btm - t
        val depth = maxOf(8, minOf(cw, ch) / 20)
        // Keep bottom samples close to the bezel (16-24 px) to stay below subtitle safe-title margins
        val depthBottom = maxOf(8, minOf(24, depth / 4))
        val path = if (sides == 4) 2 * ch + 2 * cw else 2 * ch + cw
        return List(segments) { s ->
            List(perSegment) { k ->
                val along = (k + 0.5f) / perSegment
                // Every other point sits a little deeper, so the segment covers a band rather than a line.
                val inset = if (k % 2 == 1) 2 else 1
                val pos = ((s + along) / segments * path).toInt()
                val p = when {
                    pos < ch -> Point(l + depth * inset, btm - 1 - pos)
                    pos < ch + cw -> Point(l + (pos - ch), t + depth * inset)
                    pos < 2 * ch + cw -> Point(r - 1 - depth * inset, t + (pos - ch - cw))
                    else -> Point(r - 1 - (pos - 2 * ch - cw), btm - 1 - depthBottom * inset)
                }
                Point(p.x.coerceIn(0, w - 1), p.y.coerceIn(0, h - 1))
            }
        }
    }

    private fun luma(px: Int?): Int {
        if (px == null) return 0
        return ((px shr 16 and 0xff) * 2 + (px shr 8 and 0xff) * 5 + (px and 0xff)) / 8
    }

    private fun emit(line: String) {
        System.out.println(line)
        System.out.flush()
    }
}
