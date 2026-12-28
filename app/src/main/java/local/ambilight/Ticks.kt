package local.ambilight

import java.util.concurrent.locks.LockSupport

/**
 * Timer interrupts on every CPU just after a pixel call starts, so the call isn't held up in the driver.
 *
 * GetPixelInfo sleeps in the driver with usleep_range(0, 1000): a range timer whose soft expiry has already passed,
 * so it ends at the next timer interrupt on its CPU, or after 1 ms if none comes. On an idle CPU that is usually the
 * full 1 ms (measured: median call 1175 us). A thread per CPU that woke every 30 us cut that to ~300 us, but kept
 * the whole TV ~1.5 cores busier. These threads instead wake only a few times right after each call starts, when the
 * call is about to sleep (its fire comes 80-160 us after the start): the same effect for a few wake-ups per call.
 * The HAL thread runs on whichever CPU the scheduler picks, rarely the caller's, so every CPU gets one.
 *
 * About 1 in 5 calls still sleeps longer: the kernel stops expiring timers at the first one whose soft expiry is
 * still ahead, so a precise timer due within that 1 ms (the scheduler tick, the display's threads near vsync) holds
 * the sleep until it fires. That can't be changed from the shell user.
 */
internal object Ticks {
    private const val PR_SET_TIMERSLACK = 29
    /** When the wake-ups come, after a call starts. */
    private val OFFSETS_NS = longArrayOf(120_000, 200_000, 320_000, 520_000)

    @Volatile private var running = false
    /** Start of the latest call (System.nanoTime); each tick thread wakes after it, then waits for the next. */
    @Volatile private var callAt = 0L
    private val threads = ArrayList<Thread>()

    fun start() {
        if (running) return
        running = true
        for (cpu in 0 until Runtime.getRuntime().availableProcessors()) {
            threads += Thread({
                pinTo(cpu)
                // Precise wake-ups: without this the kernel may defer each one by up to 50 us (timer slack).
                runCatching { android.system.Os.prctl(PR_SET_TIMERSLACK, 1, 0, 0, 0) }
                var done = 0L
                while (running) {
                    val t0 = callAt
                    if (t0 == done) {
                        LockSupport.park()
                        continue
                    }
                    done = t0
                    for (offset in OFFSETS_NS) {
                        val wait = t0 + offset - System.nanoTime()
                        if (wait > 0) LockSupport.parkNanos(wait)
                        if (callAt != t0) break // the next call has started: this one is over
                    }
                }
            }, "tick$cpu").apply { isDaemon = true; start() }
        }
    }

    /** A call starts at [t0]: wake every tick thread so it times its wake-ups from it. */
    fun call(t0: Long) {
        if (!running) return
        callAt = t0
        for (t in threads) LockSupport.unpark(t)
    }

    fun stop() {
        running = false
        for (t in threads) LockSupport.unpark(t)
        threads.forEach { it.join(100) }
        threads.clear()
    }

    /** Pins the calling thread to [cpu]: taskset may change our own threads as the shell user. */
    private fun pinTo(cpu: Int) {
        val tid = android.os.Process.myTid()
        runCatching {
            Runtime.getRuntime().exec(arrayOf("taskset", "-p", Integer.toHexString(1 shl cpu), tid.toString())).waitFor()
        }
    }
}
