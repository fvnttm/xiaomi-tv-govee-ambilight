package local.ambilight

/**
 * Diagnostics for other render HAL calls that could make the picture reading faster. Run as the shell user:
 *   CLASSPATH=<apk> app_process /system/bin local.ambilight.HalProbe <mode> [args]
 * Modes:
 *   info                    panel fps, vsync info, output latency, local-dimming block counts (types 0..3)
 *   ldm <type> <count>      read the local-dimming block data <count> times, timing each call
 *   vsync <count>           time WaitVsync
 *   pipe <count> <x1,y1> <x2,y2>
 *                           WaitVsync, then ask for x1,y1 and x2,y2 in turn, one call per frame; prints the asked
 *                           point, the returned position and colour, to see whether the answer names its point
 *   clock                   the HAL's vsync time next to System.nanoTime and elapsedRealtimeNanos
 *   scantest <seconds> <old|new> <x,y> ...
 *                           the daemon's scan-timed reads of the points in turn, checked against each point's colour
 *                           from slow double reads before and after (static pictures only); old: the HAL's period,
 *                           synced every 2 s; new: the measured period, synced every 0.5 s
 *   sched <count> <phase%> <x1,y1> <x2,y2>
 *                           one ask per panel frame, timed <phase%> into the frame from the HAL's vsync time,
 *                           alternating the points; counts answers that belong to the previous point
 * Unknown replies are printed as raw ints. Turn Ambilight off first, so the daemon doesn't share the latch.
 */
object HalProbe {
    private var controller = 0

    @JvmStatic
    fun main(args: Array<String>) {
        check(RenderHal.connect()) { "render HAL not found" }
        controller = RenderHal.openController()
        println("controller=$controller")
        try {
            when (args.getOrNull(0)) {
                "info" -> info()
                "ldm" -> ldm(args[1].toInt(), args[2].toInt())
                "vsync" -> vsync(args[1].toInt())
                "pipe" -> pipe(args[1].toInt(), point(args[2]), point(args[3]))
                "clock" -> clock()
                "scantest" -> scantest(args[1].toInt(), args[2] == "new", args.drop(3).map { point(it) })
                "sched" -> sched(args[1].toInt(), args[2].toInt(), point(args[3]), point(args[4]))
                else -> println("modes: info | ldm <type> <count> | vsync <count> | pipe <count> <x,y> <x,y>")
            }
        } finally {
            RenderHal.closeController(controller)
        }
    }

    private fun point(s: String) = s.split(',').let { Pair(it[0].toInt(), it[1].toInt()) }

    private fun info() {
        println("GetPanelFps          " + call(44) { it.writeInt(controller) }.joinToString(" "))
        println("GetVsyncInfo         " + call(60) { it.writeInt(controller) }.joinToString(" ") + "   (ints; longs are 2 ints)")
        println("GetOutputPathLatency " + call(41) { it.writeInt(controller) }.joinToString(" "))
        for (type in 0..3) {
            val r = call(38) {
                it.writeInt(controller)
                it.writeInt(1)  // non-null ST_LDM_BLOCK_NUM_INFO
                it.writeInt(16) // size: size + type + width + height
                it.writeInt(type)
                it.writeInt(0)
                it.writeInt(0)
            }
            println("GetLdmBlockNum t=$type  " + r.joinToString(" ") + "   (… eRet, 1, size, type, width, height)")
        }
    }

    private fun ldm(type: Int, count: Int) {
        val num = call(38) {
            it.writeInt(controller); it.writeInt(1); it.writeInt(16); it.writeInt(type); it.writeInt(0); it.writeInt(0)
        }
        val w = num.getOrElse(6) { 0 }
        val h = num.getOrElse(7) { 0 }
        val n = maxOf(1, w * h)
        println("blocks ${w}x$h (eRet=${num.getOrNull(2)})")
        repeat(count) { k ->
            val t0 = System.nanoTime()
            val r = call(37) {
                it.writeInt(controller)
                it.writeInt(1) // non-null ST_LDM_BLOCK_DATA_INFO
                val start = it.dataPosition()
                it.writeInt(0) // size, fixed below
                it.writeInt(type)
                it.writeCharArray(CharArray(n))
                it.writeLong(n.toLong())
                val end = it.dataPosition()
                it.setDataPosition(start); it.writeInt(end - start); it.setDataPosition(end)
            }
            val ms = (System.nanoTime() - t0) / 1e6
            // reply: 1, size, eRet, 1, size, type, arrayLen, values..., size(long)
            val eRet = r.getOrNull(2)
            val len = r.getOrNull(6) ?: -1
            val values = if (len > 0 && r.size >= 7 + len) r.copyOfRange(7, 7 + len) else IntArray(0)
            println("#$k %.1f ms eRet=$eRet len=$len".format(ms) +
                if (values.isEmpty()) " raw=" + r.take(24).joinToString(" ") else
                    " min=${values.min()} max=${values.max()} first=" + values.take(16).joinToString(","))
            if (k == count - 1 && values.isNotEmpty() && w > 0) {
                for (y in 0 until h) println("  " + (0 until w).joinToString(" ") { x -> "%4d".format(values[y * w + x]) })
            }
        }
    }

    private fun waitVsync(): Long {
        val t0 = System.nanoTime()
        call(161) { it.writeInt(controller) }
        return System.nanoTime() - t0
    }

    private fun vsync(count: Int) {
        var last = System.nanoTime()
        repeat(count) {
            val waited = waitVsync()
            val now = System.nanoTime()
            println("waited %.2f ms, since last %.2f ms".format(waited / 1e6, (now - last) / 1e6))
            last = now
        }
    }

    private fun pipe(count: Int, a: Pair<Int, Int>, b: Pair<Int, Int>) {
        repeat(count) { k ->
            val p = if (k % 2 == 0) a else b
            waitVsync()
            val t = System.nanoTime()
            val r = RenderHal.pixelRaw(controller, p.first, p.second)
            // 1, size, eRet, 1, size, 1, size, x, y, R, G, B
            println("#$k asked ${p.first},${p.second}  pos ${r.getOrNull(7)},${r.getOrNull(8)}  rgb %02x%02x%02x  t=%.1f ms".format(
                (r.getOrElse(9) { 0 } and 0xffff).coerceAtMost(255),
                (r.getOrElse(10) { 0 } and 0xffff).coerceAtMost(255),
                (r.getOrElse(11) { 0 } and 0xffff).coerceAtMost(255),
                (System.nanoTime() - t) / 1e6))
        }
    }

    private fun clock() {
        repeat(5) {
            val v = RenderHal.vsync(controller)
            println("vsync at ${v?.at} period ${v?.period}  nanoTime ${System.nanoTime()}  elapsed ${android.os.SystemClock.elapsedRealtimeNanos()}")
            Thread.sleep(100)
        }
    }

    private fun sched(count: Int, phasePct: Int, a: Pair<Int, Int>, b: Pair<Int, Int>) {
        val v = RenderHal.vsync(controller) ?: error("no vsync info")
        val offset = 0L // the HAL stamps vsync with System.nanoTime's clock (CLOCK_MONOTONIC)
        println("period ${v.period} clock offset ${offset}")
        val ref = v.at + offset
        val period = v.period
        val colours = IntArray(count)
        val starts = LongArray(count)
        var frame = (System.nanoTime() - ref) / period + 2
        for (k in 0 until count) {
            val p = if (k % 2 == 0) a else b
            val target = ref + frame * period + period * phasePct / 100
            while (true) {
                val left = target - System.nanoTime()
                if (left <= 0) break
                if (left > 1_000_000) Thread.sleep((left - 500_000) / 1_000_000, 0) else Thread.onSpinWait()
            }
            starts[k] = System.nanoTime()
            colours[k] = RenderHal.pixel(controller, p.first, p.second) ?: -1
            frame++
        }
        // Answer k belongs to the point asked at k-1.
        var lightA = 0; var lightB = 0; var nA = 0; var nB = 0
        for (k in 1 until count) {
            val l = (colours[k] shr 16 and 0xff) > 128
            if ((k - 1) % 2 == 0) { nA++; if (l) lightA++ } else { nB++; if (l) lightB++ }
        }
        val late = (1 until count).count { (starts[it] - starts[it - 1]) > period * 3 / 2 }
        println("asked A: $lightA/$nA light, asked B: $lightB/$nB light, late frames $late, " +
            "rate %.1f/s".format((count - 1) * 1e9 / (starts[count - 1] - starts[0])))
    }

    private fun truth(points: List<Pair<Int, Int>>) = points.map { (x, y) ->
        RenderHal.pixel(controller, x, y)
        Thread.sleep(12)
        RenderHal.pixel(controller, x, y) ?: -1
    }

    private fun scantest(seconds: Int, measured: Boolean, points: List<Pair<Int, Int>>) {
        val before = truth(points)
        val scan = Scan(2160)
        fun sync() {
            val v = RenderHal.vsync(controller) ?: error("no vsync info")
            if (measured) scan.sync(v.at, v.period) else { scan.vsyncAt = v.at; scan.period = v.period }
        }
        sync()
        val syncMs = if (measured) 500L else 2_000L
        var nextSync = System.currentTimeMillis() + syncMs
        val end = System.currentTimeMillis() + seconds * 1000L
        var prev = -1
        var prevY = -1
        var prevEnd = 0L
        val answers = ArrayList<Pair<Int, Int>>() // point index, colour
        var unclear = 0
        var i = 0
        while (System.currentTimeMillis() < end) {
            if (System.currentTimeMillis() >= nextSync) { sync(); nextSync += syncMs }
            val (x, y) = points[i]
            val t = scan.askTime(System.nanoTime(), y, prevY, prevEnd)
            val wait = t - System.nanoTime()
            if (wait > 0) java.util.concurrent.locks.LockSupport.parkNanos(wait)
            val t0 = System.nanoTime()
            val px = RenderHal.pixel(controller, x, y)
            val t1 = System.nanoTime()
            if (prev >= 0) {
                if (px != null && scan.trusted(t0, t1, y, prevY, prevEnd)) answers += prev to px else unclear++
            }
            prev = i; prevY = y; prevEnd = t1
            i = (i + 1) % points.size
        }
        val after = truth(points)
        fun far(a: Int, b: Int) = (0..2).any { kotlin.math.abs((a shr (it * 8) and 0xff) - (b shr (it * 8) and 0xff)) > 24 }
        val static = points.indices.filter { !far(before[it], after[it]) }
        val checked = answers.filter { it.first in static }
        val wrong = checked.count { (k, c) -> far(c, before[k]) }
        println("${if (measured) "new" else "old"}: period ${scan.period} ns, ${answers.size / seconds} reads/s, " +
            "wrong $wrong/${checked.size} (${static.size}/${points.size} points static), unclear $unclear")
    }

    private fun call(code: Int, write: (android.os.Parcel) -> Unit) = RenderHal.ints(code, write)
}
