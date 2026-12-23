package local.ambilight

import java.io.BufferedOutputStream
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.util.Locale
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread

/**
 * Runs as the shell user, started by AmbilightService over the TV's own ADB:
 *   CLASSPATH=<apk> app_process /system/bin local.ambilight.PixelDaemon <panelW> <panelH> <sides> <segments> <frameMs>
 *       [<pointsPerSegment> [speed=frame|scan|max] [trace]]
 *
 * It reads output pixels from the MediaTek render HAL (the call the TV's own ExtService uses), which sees the
 * final picture: apps, 4K video and HDMI inputs, without touching the GPU.
 *
 * A call returns the pixel of an earlier position: the one the hardware held when the scan-out last passed its line
 * (see [Scan]). With the HAL's vsync time the daemon times its calls from the scan, in one of two ways:
 *  - speed=frame: one point per panel frame, ~120 a second. The segments are read in turn, one point each, and each
 *    answer belongs to the point asked before.
 *  - speed=scan and max: in scan order. Each call asks for a point whose line the scan passes soon after the call
 *    is over, and the next call starts once it has, so every call returns the point asked before it. For each point
 *    the daemon weighs the chance that the call is over before the scan reaches the point's line (learnt from the
 *    calls, see [Durations]) and the time until the next call can start against how long ago its segment was read
 *    (see choose). The sides of the picture can be read at any line, the top and bottom only at the start and end of
 *    a frame: ~20 readings a second each, the sides 50-120. scan: calls take ~1.2 ms (the driver sleeps until a timer
 *    interrupt); max: [Ticks] wake every CPU just after each call starts, so calls take ~0.3 ms (but stall more often
 *    near vsync, where the top and bottom are read).
 * Answers the timing can't vouch for are dropped. Without vsync times it asks for each point twice, a panel frame
 * apart, and keeps the second answer.
 *
 * Each segment (zone) has 1, 2 or 4 points (the sampling setting), spread along its edge at two depths. The
 * segment's colour is the mean of their last readings, so a small object over one point doesn't recolour the whole
 * segment. A point whose reading moves far from its own last one (a cut) replaces all of them at once, so cuts stay
 * fast. (More points per segment, as many as it could keep fresh, with stale readings weighted down, was tried: the
 * points moved whenever a segment's count changed and the weights swayed between points of different colour, and
 * the strip flickered on a still picture.)
 *
 * Input on stdin, one line at a time:
 *   R x y w h             read only this rectangle of the panel (the demo video while the app is open)
 *   R                     read the whole picture again
 *
 * Output on stdout (in batches at most [FLUSH_NS] apart: each write goes through the TV's adbd):
 *   F z rrggbb rrggbb ... @µs
 *                         after each reading: z is the segment just read, then one colour per segment along the
 *                         strip path: left bottom->top, top left->right, right top->bottom, and with 4 sides bottom
 *                         right->left, then System.nanoTime in µs when the reading came in.
 *                         With "trace" (for recording over ADB, not read by the service) each F line also ends with
 *                         "<k> <rrggbb>": the point read and its own pixel; in scan order every call also gives a
 *                         "C t0 t1 seg k x y answer verdict vsync period start chooseNs" line.
 *   S <text>              stats, about once per second: readings/s, failed calls, bars, sync, and for spotting
 *                         stutter the longest time without a new reading (gap), the slowest HAL call (call), the
 *                         latest start of a call (late), all in ms, the answers the timing couldn't vouch for (drop),
 *                         the calls made per second (calls), and the readings per second of each segment (zones)
 *   E <text>              a problem the service should show
 */
object PixelDaemon {
    private const val HEX = "0123456789abcdef"
    private const val PR_SET_TIMERSLACK = 29
    /** At most this many points per segment. */
    private const val MAX_POINTS = 4
    /**
     * A point whose reading moves this far from its own last one is a cut: in luma, or in any one channel
     * (a change of hue at the same brightness, e.g. red to green, is a cut as well, not a slow mean).
     */
    private const val CUT_LUMA = 64
    private const val CUT_CHANNEL = 96

    /** How the calls are timed; see the class comment. */
    internal enum class Speed(val option: String) { FRAME("frame"), SCAN("scan"), MAX("max") }

    /** A typical call at each speed: where [Durations] starts learning. */
    private const val SCAN_CALL_NS = 1_150_000L
    private const val MAX_CALL_NS = 300_000L
    /**
     * Scan order: what a cycle costs at least besides waiting for the line (a call and the loop around it). The
     * schedule weighs a point's value against the time until the next call can start.
     */
    private const val CYCLE_NS = 300_000L
    private const val OVERHEAD_NS = 60_000L
    /** A point is asked only when its call is at least this likely to be over before the scan reaches its line. */
    private const val P_MIN = 0.8f
    /**
     * How much a point's own age counts beside its segment's (see choose). With 0, each segment read its most
     * convenient point: one point 20-50 times a second, the other almost never, so half the segment's mean went stale.
     */
    private const val POINT_WEIGHT = 0.3
    /** A black-bar probe counts as a segment this much younger than it is: about 10 probes a second. */
    private const val PROBE_WEIGHT = 0.5
    /** Time to choose the next point (measured ~10 us once compiled); a call is never planned sooner than this. */
    private const val CHOOSE_NS = 30_000L
    /** speed=max: the last part of a wait is spun rather than slept (a precise sleep still wakes up to ~40 us late). */
    private const val SPIN_NS = 60_000L
    /** Output is flushed at least this often (and before any longer wait). */
    private const val FLUSH_NS = 2_000_000L

    private var controller = 0
    private var trace = false
    private var speed = Speed.FRAME
    /** Wait between the two asks of one point: one panel frame plus a margin. */
    private var frameMs = 21L
    /** The service's estimate from Android's refresh rate; used when the HAL can't tell the panel's own. */
    private var fallbackFrameMs = 21L
    /**
     * How often the vsync time is asked again. The scan timing is extrapolated from it in between, so even with the
     * measured period a short interval keeps the error small (and a new source's timing is picked up quickly).
     * Reading in scan order needs it closer: until the period has been measured over a long baseline, more often.
     */
    private const val VSYNC_CHECK_FRAME_MS = 500L
    private const val VSYNC_CHECK_SCAN_MS = 100L
    private const val VSYNC_FIRST_MS = 40L
    /** Margin over one panel frame; measured on the TV: 0 wrong reads in 200 at 7..11 ms for 8.33 ms frames. */
    private const val LATCH_MARGIN_NS = 1_500_000L

    /** stdout, buffered: lines are flushed in batches (see [FLUSH_NS]). */
    private val out = PrintStream(BufferedOutputStream(FileOutputStream(FileDescriptor.out), 1 shl 16), false)
    private var flushedAt = 0L
    private var unflushed = false
    /** The service closed the stream. */
    private var closed = false

    @JvmStatic
    fun main(args: Array<String>) {
        val w = args[0].toInt()
        val h = args[1].toInt()
        val sides = args[2].toInt()
        val segments = args[3].toInt()
        fallbackFrameMs = args[4].toLong()
        frameMs = fallbackFrameMs
        val perSegment = args.getOrNull(5)?.toIntOrNull()?.coerceIn(1, MAX_POINTS) ?: 1
        val options = args.drop(6)
        trace = "trace" in options
        speed = options.firstOrNull { it.startsWith("speed=") }?.substringAfter('=')
            ?.let { o -> Speed.entries.firstOrNull { it.option == o } } ?: Speed.FRAME
        thread(name = "stdin", isDaemon = true) { readCommands(w, h) }

        if (!RenderHal.connect()) {
            emit("E render HAL not found")
            return
        }
        // Wake on time for each panel frame (init allows every process nice down to -20).
        runCatching { android.os.Process.setThreadPriority(-10) }
        controller = RenderHal.openController()
        scan = Scan(h)
        if (speed == Speed.MAX) {
            Ticks.start()
            // Precise sleeps for this thread: without this the kernel may defer each wake-up by up to 50 us.
            runCatching { android.system.Os.prctl(PR_SET_TIMERSLACK, 1, 0, 0, 0) }
        }
        Runtime.getRuntime().addShutdownHook(Thread { runCatching { RenderHal.closeController(controller) } })
        try {
            loop(w, h, sides, segments, perSegment)
        } finally {
            Ticks.stop()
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

    /**
     * One point to read: point [k] of segment [seg], or a black-bar probe (seg = -1); [gen]: the point layout.
     * Scan order: [t1] when its call returned; [risky]: its line may have been scanned during the call (see
     * [Scan.risky]); [askedPx]: what that call returned (the earlier point's pixel, or this one's own).
     */
    private class Job(val seg: Int, val k: Int, val x: Int, val y: Int, val gen: Int) {
        var t1 = 0L
        var risky = false
        var askedPx: Int? = null
    }

    private fun loop(w: Int, h: Int, sides: Int, segments: Int, perSegment: Int) {
        // Black bars are looked for all the time, so a film's bars are found within a few seconds whatever their
        // size, and the stream never stalls for them.
        val scanner = BlackBars(w, h)
        var area = region
        fun area() = area ?: scanner.bars.let { Rect(it.x, it.y, w - it.x, h - it.y) }
        // Point k of segment s is s * perSegment + k; flat arrays, as choose runs for every call.
        val m = perSegment
        val n = segments * m
        val xs = IntArray(n)
        val ys = IntArray(n)
        /** Where in the frame each point's line is scanned (share of a frame after vsync). */
        val lineAt = DoubleArray(n)
        val eff = FloatArray(n)
        /** When each point, and each segment, last gave a reading (System.nanoTime). */
        val readAt = LongArray(n)
        val segmentReadAt = LongArray(segments)
        val recent = Array(segments) { IntArray(perSegment) }
        val pointsRead = IntArray(segments)
        fun layout() {
            val points = samplePoints(area(), w, h, sides, segments, perSegment)
            for (s in 0 until segments) for (k in 0 until m) {
                val i = s * m + k
                xs[i] = points[s][k].x; ys[i] = points[s][k].y; lineAt[i] = scan.share(points[s][k].y)
                readAt[i] = 0L
            }
            pointsRead.fill(0) // readings of the old layout don't belong to the new one
        }
        layout()
        /** Bumped whenever the points move: an answer for a point of an older layout is dropped. */
        var gen = 0
        fun relayout() {
            layout()
            gen++
        }
        var round = 0
        val colours = IntArray(segments)
        /** A bar probe was asked and its answer hasn't come yet; when the last probe was answered. */
        var probing = false
        var probedAt = 0L
        var nextVsyncCheck = 0L // System.nanoTime: a wall-clock change must not stop the checks
        var reads = 0
        /** Readings per segment in this stats period. */
        val segmentReads = IntArray(segments)
        var calls = 0
        var statsStart = System.nanoTime()
        /** When the last reading came in, and the longest wait for one in this stats period (ns). */
        var lastGood = 0L
        var gapMax = 0L
        val line = StringBuilder(8 * segments + 48)
        var pending: Job? = null
        /** [pending] was asked in scan order (not one point per frame): its answer comes only from that path. */
        var scanPending = false
        val durations = Durations(if (speed == Speed.MAX) MAX_CALL_NS else SCAN_CALL_NS)

        /** The answer [px] (null: failed or unclear, already counted) for [job]. */
        fun handle(job: Job, px: Int?) {
            if (job.seg < 0) {
                probing = false
                if (px != null) probedAt = System.nanoTime()
                if (job.gen == gen && area == null && scanner.answer(px)) relayout()
                return
            }
            if (px == null || job.gen != gen) return
            val s = job.seg
            val now = System.nanoTime()
            reads++
            segmentReads[s]++
            readAt[s * m + job.k] = now
            segmentReadAt[s] = now
            colours[s] = remember(recent[s], pointsRead, s, job.k, px)
            if (lastGood != 0L) gapMax = maxOf(gapMax, now - lastGood)
            lastGood = now
            line.setLength(0)
            line.append("F ").append(s)
            for (c in colours) {
                line.append(' ')
                for (shift in 20 downTo 0 step 4) line.append(HEX[c shr shift and 0xf])
            }
            line.append(" @").append(now / 1000)
            if (trace) {
                line.append(' ').append(job.k).append(' ')
                for (shift in 20 downTo 0 step 4) line.append(HEX[px shr shift and 0xf])
            }
            emitBatched(line, now)
        }

        /**
         * Answers per time if a point's line is scanned [gap] after a call starts: the call must be over before the
         * line (chance from [row], the call durations at that time, see [Durations]), and the next call can start
         * once the line has passed.
         */
        fun efficiency(row: Int, gap: Long): Float {
            val pOk = durations.within(row, gap + Scan.REPORT_NS - Scan.MARGIN_NS)
            val cost = maxOf(gap - scan.fire + Scan.MARGIN_NS, CYCLE_NS) + OVERHEAD_NS
            return pOk / cost
        }

        /**
         * Scan order: the point to ask next in a call starting at [start]. Of the points whose call is at least
         * [P_MIN] likely to be over before the scan reaches their line, the one with the best score: how long ago its
         * segment was read (plus [POINT_WEIGHT] of how long ago the point itself was), times its answers per time
         * (see [efficiency]). So the stalest segment wins, unless reading it now would cost much more time than
         * another: the top and bottom, which can be read only right after and before vsync, get ~20 readings a second
         * instead of the ~6 they got when the most efficient points won (and the sides 50-120 instead of 90-250).
         * [pendingPoint] is the point whose answer comes with this call: not asked again. Runs for every call, so it
         * works on flat arrays: no allocation.
         */
        fun choose(start: Long, pendingPoint: Int): Job {
            val now = System.nanoTime()
            val period = scan.period
            val row = durations.row(start, scan.phase(start))
            // The earliest pass the call can capture: after its fire. Each point's next pass after that.
            val lead = scan.fire - Scan.MARGIN_NS
            val from = Math.floorMod(start + lead - scan.vsyncAt, period).toDouble()
            var bestI = -1
            var bestScore = -1.0
            var fallbackI = 0
            var fallbackEff = -1f
            for (i in 0 until n) {
                var d = lineAt[i] * period - from
                if (d < 0) d += period
                val gap = lead + d.toLong()
                val pOk = durations.within(row, gap + Scan.REPORT_NS - Scan.MARGIN_NS)
                val e = efficiency(row, gap)
                if (e > fallbackEff) { fallbackEff = e; fallbackI = i }
                if (pOk < P_MIN || i == pendingPoint) continue
                val age = (now - segmentReadAt[i / m]) + POINT_WEIGHT * (now - readAt[i])
                val score = age * e
                if (score > bestScore) { bestScore = score; bestI = i }
            }
            if (bestI < 0) bestI = fallbackI // nothing likely enough: the best bet
            // The bar probe competes like a segment.
            if (area == null && !probing) {
                val (bx, by) = scanner.next()
                var d = scan.share(by) * period - from
                if (d < 0) d += period
                val gap = lead + d.toLong()
                val pOk = durations.within(row, gap + Scan.REPORT_NS - Scan.MARGIN_NS)
                if (pOk >= P_MIN && PROBE_WEIGHT * (now - probedAt) * efficiency(row, gap) > bestScore) {
                    probing = true
                    return Job(-1, 0, bx, by, gen)
                }
            }
            return Job(bestI / m, bestI % m, xs[bestI], ys[bestI], gen)
        }

        /** One point per frame: asks for [job] when the scan allows, or the slow way without vsync times. */
        fun run(job: Job) {
            if (vsyncPeriod > 0) {
                // One ask per panel frame: its answer belongs to the point asked before it.
                val px = askInFrame(job.x, job.y)
                calls++
                pending?.let { handle(it, px) }
                // A failed call may not have set the monitor: the next answer can't be told to be this point's.
                pending = if (callFailed) null else job
            } else {
                pending?.let { handle(it, null) } // its answer would have come with the next ask
                pending = null
                val px = read(job.x, job.y)
                calls += 2
                if (px == null) failed++
                handle(job, px)
            }
        }

        while (!closed) {
            if (region != area) {
                area = region
                scanner.restart()
                relayout()
            }
            if (System.nanoTime() - nextVsyncCheck >= 0) {
                updateVsync()
                nextVsyncCheck = System.nanoTime() + 1_000_000L * when {
                    speed == Speed.FRAME -> VSYNC_CHECK_FRAME_MS
                    scan.settled -> VSYNC_CHECK_SCAN_MS
                    else -> VSYNC_FIRST_MS
                }
            }
            if (unflushed && System.nanoTime() - flushedAt >= FLUSH_NS) flush()

            if (speed != Speed.FRAME && vsyncPeriod > 0 && scan.ready) {
                if (!scanPending) { // coming from the other path: its pending point's answer timing is unknown here
                    pending?.let { handle(it, null) }
                    pending = null
                    scanPending = true
                }
                // Start once the pending point has been captured (unless its own call made that unclear).
                val p = pending
                val now = System.nanoTime()
                val live = p != null && !p.risky
                // Planned no earlier than the choice takes, so the gaps it weighs are the real ones.
                val start = maxOf(now + CHOOSE_NS, if (live) scan.startAfter(p!!.y, p.t1) else 0L)
                val c0 = System.nanoTime()
                val job = choose(start, if (p != null && p.seg >= 0) p.seg * m + p.k else -1)
                val chooseNs = System.nanoTime() - c0
                if (start - System.nanoTime() > FLUSH_NS / 2) flush()
                waitUntil(start)
                val t0 = System.nanoTime()
                Ticks.call(t0)
                val px = RenderHal.pixel(controller, job.x, job.y)
                val t1 = System.nanoTime()
                calls++
                callMax = maxOf(callMax, t1 - t0)
                lateMax = maxOf(lateMax, t0 - start)
                durations.add(t0, scan.phase(t0), t1 - t0)
                job.t1 = t1
                job.risky = scan.risky(job.y, t0, t1)
                job.askedPx = px
                var verdict = 'n'
                if (px == null) failed++
                if (p != null) {
                    verdict = when {
                        px == null -> { handle(p, null); 'f' }
                        // p's line was scanned around its own call: its capture came after that call's report (then
                        // this answer is new), or before it, or never this frame (then this call returns the very
                        // same capture again). So a different answer from a clean call is p's: 2089 of 2089 right.
                        p.risky && !job.risky && p.askedPx != null && px != p.askedPx -> { handle(p, px); 'b' }
                        p.risky -> 'p'
                        job.risky -> 'r'
                        !scan.captured(p.y, p.t1, t0) -> 'c'
                        else -> { handle(p, px); 'a' }
                    }
                    if (verdict in "prc") { dropped++; handle(p, null) }
                }
                if (trace) {
                    emit("C $t0 $t1 ${job.seg} ${job.k} ${job.x} ${job.y} ${Integer.toHexString(px ?: 0)} $verdict " +
                        "${scan.vsyncAt} ${scan.period} $start $chooseNs")
                }
                // A failed call may not have set the monitor: the next answer can't be told to be this point's.
                pending = if (px == null) null else job
            } else {
                if (scanPending) { // coming from scan order: its pending point can't be answered here
                    pending?.let { handle(it, null) }
                    pending = null
                    askedY = -1
                    scanPending = false
                }
                // Two bar probes per round (half way and at the end), each once the last one's answer is in: it comes
                // with the next ask. About 15 probes a second for ~12 % of the reads.
                fun probe() {
                    if (area != null || probing) return
                    val (px, py) = scanner.next()
                    probing = true
                    run(Job(-1, 0, px, py, gen))
                }
                val k = round++ % m
                for (s in 0 until segments) {
                    val i = s * m + k
                    run(Job(s, k, xs[i], ys[i], gen))
                    flush()
                    if (closed) return
                    if (s == segments / 2 - 1) probe()
                }
                probe()
            }

            val now = System.nanoTime()
            if (now - statsStart >= 1_000_000_000L) {
                val secs = (now - statsStart) / 1e9
                // A wait still going on counts too, so an outage shows in every second it lasts, not only after.
                if (lastGood != 0L) gapMax = maxOf(gapMax, now - lastGood)
                emit(String.format(
                    Locale.ROOT,
                    "S reads=%.1f failed=%d bars=%d,%d sync=%d gap=%d call=%.1f late=%.1f drop=%d calls=%.0f zones=%s",
                    reads / secs, failed, scanner.bars.x, scanner.bars.y, if (vsyncPeriod > 0) 1 else 0,
                    gapMax / 1_000_000, callMax / 1e6, lateMax / 1e6, dropped, calls / secs,
                    segmentReads.joinToString(",") { Math.round(it / secs).toString() },
                ))
                segmentReads.fill(0)
                if (failed > 0 && failed >= calls / 2) emit("E pixel reads failing")
                reads = 0
                failed = 0
                calls = 0
                gapMax = 0
                callMax = 0
                lateMax = 0
                dropped = 0
                statsStart = now
            }
        }
    }

    /**
     * Waits until System.nanoTime reaches [t]. speed=max sleeps with no timer slack (see main) until [SPIN_NS] before
     * it, then spins to start on time to the microsecond.
     */
    private fun waitUntil(t: Long) {
        val wait = t - System.nanoTime()
        if (speed != Speed.MAX) {
            if (wait > 0) LockSupport.parkNanos(wait)
            return
        }
        if (wait > SPIN_NS + 20_000L) LockSupport.parkNanos(wait - SPIN_NS)
        while (System.nanoTime() < t) { /* spin */ }
    }

    /** The pixel at one point without the vsync clock: ask, wait one panel frame, ask again, keep the second. */
    private fun read(x: Int, y: Int): Int? {
        timed { RenderHal.pixel(controller, x, y) }
        val t = System.nanoTime() + frameMs * 1_000_000L
        Thread.sleep(frameMs)
        lateMax = maxOf(lateMax, System.nanoTime() - t)
        return timed { RenderHal.pixel(controller, x, y) }
    }

    /** Runs one HAL call, keeping the slowest for the stats line. */
    private inline fun <T> timed(call: () -> T): T {
        val t0 = System.nanoTime()
        try {
            return call()
        } finally {
            callMax = maxOf(callMax, System.nanoTime() - t0)
        }
    }

    /** The panel frame; 0: not known, use [read]. */
    private var vsyncPeriod = 0L
    /** The panel's scan-out timing; period 0 until the HAL has given it. */
    private var scan = Scan(2160)
    /** One point per frame: line of the last point asked (-1: none) and when that ask ended (System.nanoTime). */
    private var askedY = -1
    private var askedAt = 0L
    /** For the stats line: the slowest call and the latest start of a call (ns), the answers dropped, failed calls. */
    private var callMax = 0L
    private var lateMax = 0L
    private var dropped = 0
    private var failed = 0
    /** One point per frame: the last call failed (the HAL gave no pixel). */
    private var callFailed = false

    private fun updateVsync() {
        val v = timed { RenderHal.vsync(controller) }
        // The HAL stamps vsync with CLOCK_MONOTONIC; a stamp far from now means another clock: don't schedule on it.
        val sane = v != null && kotlin.math.abs(System.nanoTime() - v.at) < 1_000_000_000L
        if (sane) {
            if (trace) emit("V ${System.nanoTime()} ${v!!.at} ${v.period}")
            scan.sync(v!!.at, v.period)
            vsyncPeriod = scan.period
        } else {
            vsyncPeriod = 0
        }
        frameMs = waitFor(v?.period, fallbackFrameMs)
    }

    /**
     * One point per frame: asks for one point when the scan-out allows (see [Scan.askTime]) and returns the answer,
     * which is the pixel of the point asked before. Null when the HAL failed or the timing shows the answer may not
     * be that point's.
     */
    private fun askInFrame(x: Int, y: Int): Int? {
        val t = scan.askTime(System.nanoTime(), y, askedY, askedAt)
        val wait = t - System.nanoTime()
        if (wait > 0) LockSupport.parkNanos(wait)
        val t0 = System.nanoTime()
        val px = RenderHal.pixel(controller, x, y)
        val t1 = System.nanoTime()
        callFailed = px == null
        if (callFailed) failed++
        val trusted = scan.trusted(t0, t1, y, askedY, askedAt)
        if (!trusted && askedY >= 0 && !callFailed) dropped++ // the very first ask has nothing to answer for
        askedY = if (callFailed) -1 else y
        askedAt = t1
        callMax = maxOf(callMax, t1 - t0)
        if (wait > 0) lateMax = maxOf(lateMax, t0 - t)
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

    internal data class Point(val x: Int, val y: Int)

    /** A part of the panel, [l, r) x [t, b). */
    internal data class Rect(val l: Int, val t: Int, val r: Int, val b: Int)

    /**
     * [perSegment] points per segment inside [area] (the picture without black bars, or the demo video), spread
     * evenly along each segment's edge span: one in its middle, or several at alternating depths.
     */
    internal fun samplePoints(area: Rect, w: Int, h: Int, sides: Int, segments: Int, perSegment: Int): List<List<Point>> {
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

    /** A line that goes out at once (stats, problems, traces). */
    private fun emit(line: String) {
        out.print(line)
        out.print('\n')
        unflushed = true
        flush()
    }

    /** A reading: out with the next flush, at most [FLUSH_NS] from now. */
    private fun emitBatched(line: CharSequence, now: Long) {
        out.append(line).append('\n')
        unflushed = true
        if (now - flushedAt >= FLUSH_NS) flush()
    }

    /** Writes out what is buffered; notices when the service has closed the stream. */
    private fun flush() {
        flushedAt = System.nanoTime()
        if (!unflushed) return
        unflushed = false
        if (out.checkError()) closed = true // flushes, and tells whether writing failed (the service is gone)
    }
}
