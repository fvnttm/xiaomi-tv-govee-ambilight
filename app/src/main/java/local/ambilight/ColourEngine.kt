package local.ambilight

import kotlin.math.abs
import kotlin.math.exp

/** How softly the strip follows the picture. Times are to 90 % of a change; the change itself starts at once. */
enum class Smoothing(val label: String, val attackMs: Float, val releaseMs: Float, val cutMs: Float) {
    DYNAMIC("dynamiczna", 80f, 300f, 80f),
    STANDARD("standardowa", 130f, 450f, 90f),
    CALM("spokojna", 280f, 800f, 150f),
}

/**
 * Turns zone readings into the colours the strip shows over time.
 *
 * Each zone is read only about 7 times a second. Jumping to a reading and holding it until the next one looks like
 * a staircase, so every channel of every zone instead follows its newest reading like a critically damped spring:
 *  - a new reading only moves the target; the channel keeps its speed, so motion flows on without stop-and-go;
 *  - it starts moving in the very next frame, and reaches 90 % of the way in [Smoothing.attackMs] when getting
 *    brighter and the softer [Smoothing.releaseMs] when getting darker. Channels are separate, so in a change of
 *    colour the new one comes in quickly while the old one fades out: the light passes through a bright mix
 *    instead of dimming half way;
 *  - small changes (slow fades, pans, grain) don't move the target at once but glide it there over the time until
 *    the zone's next reading, so a gradual change in the picture stays a gradual change on the strip instead of
 *    "arrive and wait" steps; big changes move the target at once;
 *  - near-black readings set the target to off, and the zone fades there at the release pace (no hard switch).
 *
 * Works on the picture's own (gamma-encoded) 8-bit values, so a fade looks even and ends visibly at black. The
 * LED curve, mixing between zones in light and the choice of 8-bit levels come at the end ([Picture.leds]).
 *
 * Cuts and fades: when several fresh readings in a row change brightness the same way, the zones that showed it, and
 * every zone's next reading, move at [Smoothing.cutMs] in both directions, so a cut to a dark scene doesn't fade
 * out slowly at the release pace. Each zone still goes only where its own reading says. Zones not read yet are not
 * guessed: a change over part of the picture (a row of posters scrolling past the bottom edge, a bright object
 * coming in) looks just like the start of a cut, and giving its colour or brightness to the rest of the strip lit
 * up zones that were dark and flashed the whole strip with every row. With every zone read within ~0.15 s, a guess
 * would win little anyway.
 *
 * Thread-safe: readings arrive on the session thread, [current] is called by the render thread.
 */
class ColourEngine(private val zones: Int) {
    /** Position and speed (per ms) of each channel, picture values 0..255. */
    private val pos = Array(zones) { FloatArray(3) }
    private val vel = Array(zones) { FloatArray(3) }
    /** Where each channel is heading: [glideFrom] moving to [goal] over [glideMs] from [glideAt]. */
    private val goal = Array(zones) { FloatArray(3) }
    private val glideFrom = Array(zones) { FloatArray(3) }
    private val glideAt = LongArray(zones)
    private val glideMs = LongArray(zones)
    /** The zone is following a cut: both directions move at the cut pace until its next reading. */
    private val cutPace = BooleanArray(zones)
    /** A cut was found before the zone was read again: its next reading is part of it. */
    private val cutNext = BooleanArray(zones)
    /** The zone's last reading was black: it fades out at [toBlack] when that is set. */
    private val heading0 = BooleanArray(zones)
    private var steppedTo = Long.MIN_VALUE

    /** Last real reading of each zone (after the black gate), -1 before the first one. */
    private val lastReading = IntArray(zones) { -1 }
    private val readAt = LongArray(zones) { Long.MIN_VALUE }
    private val dark = BooleanArray(zones) { true }

    private data class Change(val at: Long, val oldLuma: Float, val newLuma: Float)
    private val recent = ArrayDeque<Change>()
    private var lastCutAt = Long.MIN_VALUE / 2
    /** When the change behind the last cut began: zones last read before it are only catching up with it. */
    private var lastCutSince = Long.MIN_VALUE

    private var attack = omega(Smoothing.STANDARD.attackMs)
    private var release = omega(Smoothing.STANDARD.releaseMs)
    private var cut = omega(Smoothing.STANDARD.cutMs)
    /** Pace of a zone going black; 0: the release pace. */
    private var toBlack = 0f
    private var glide = true

    /**
     * [s]: the profile. [blackMs]: time to fade a zone that went black (0: the profile's release time).
     * [glideSmall]: whether small changes glide over the time between readings (smoother, a little later).
     */
    @Synchronized
    fun setSmoothing(s: Smoothing, blackMs: Int = 0, glideSmall: Boolean = true) {
        attack = omega(s.attackMs)
        release = omega(s.releaseMs)
        cut = omega(s.cutMs)
        toBlack = if (blackMs > 0) omega(blackMs.toFloat()) else 0f
        glide = glideSmall
    }

    @Synchronized
    fun reset() {
        for (z in 0 until zones) {
            pos[z].fill(0f); vel[z].fill(0f); goal[z].fill(0f); glideFrom[z].fill(0f)
            glideAt[z] = 0; glideMs[z] = 0
            cutPace[z] = false
            cutNext[z] = false
            heading0[z] = false
            lastReading[z] = -1; readAt[z] = Long.MIN_VALUE; dark[z] = true
        }
        steppedTo = Long.MIN_VALUE
        recent.clear()
        lastCutAt = Long.MIN_VALUE / 2
        lastCutSince = Long.MIN_VALUE
    }

    /** A new reading [colour] (0xRRGGBB, after saturation) of [zone] at time [now] (ms). */
    @Synchronized
    fun onReading(zone: Int, colour: Int, now: Long) {
        step(now)
        val gated = blackGate(zone, colour)
        val previous = lastReading[zone]
        val previousAt = readAt[zone]
        lastReading[zone] = gated
        readAt[zone] = now
        cutPace[zone] = cutNext[zone] && now - lastCutAt <= CUT_FOLLOW_MS
        cutNext[zone] = false
        heading0[zone] = gated == 0
        val big = maxOf(
            abs((gated shr 16 and 0xff) - goal[zone][0]),
            abs((gated shr 8 and 0xff) - goal[zone][1]),
            abs((gated and 0xff) - goal[zone][2]),
        ) > GLIDE_MAX
        val interval = if (previous < 0) 0L else (now - previousAt).coerceIn(0L, MAX_GLIDE_MS)
        setTarget(zone, gated, now, if (big || gated == 0 || !glide) 0L else interval)

        // A zone whose last reading is older than the last cut is only catching up with it: its jump is that
        // same cut, not a new one.
        if (previous >= 0 && previousAt >= lastCutSince) detectCut(luma(previous), gated, now)
    }

    /** The colour of every zone at [now], in picture values 0..255. Returns whether anything is still moving. */
    @Synchronized
    fun current(now: Long, out: Array<FloatArray>): Boolean {
        step(now)
        var moving = false
        for (z in 0 until zones) for (c in 0 until 3) {
            out[z][c] = pos[z][c]
            if (abs(pos[z][c] - goal[z][c]) > SETTLED || abs(vel[z][c]) > SETTLED / 100f) moving = true
        }
        return moving
    }

    /** Moves every channel on to [now], in steps short enough that the pace follows the direction of motion. */
    private fun step(now: Long) {
        if (steppedTo == Long.MIN_VALUE || now - steppedTo > MAX_GAP_MS) steppedTo = now // first call, or a pause
        while (steppedTo < now) {
            val dt = minOf(STEP_MS, now - steppedTo)
            steppedTo += dt
            for (z in 0 until zones) for (c in 0 until 3) advance(z, c, dt.toFloat(), targetOf(z, c, steppedTo))
        }
    }

    /** Exact critically damped step: stable for any [dt], never overshoots a target it approaches from rest. */
    private fun advance(z: Int, c: Int, dt: Float, goal: Float) {
        val x = pos[z][c]
        val v = vel[z][c]
        val w = when {
            cutPace[z] -> cut
            goal > x -> attack
            heading0[z] && toBlack > 0f -> toBlack
            else -> release
        }
        val e = x - goal
        val k = v + w * e
        val decay = exp(-w * dt)
        var nx = goal + (e + k * dt) * decay
        var nv = (v - w * k * dt) * decay
        if (nx <= 0f) { nx = 0f; nv = maxOf(nv, 0f) }
        if (nx >= 255f) { nx = 255f; nv = minOf(nv, 0f) }
        if (goal == 0f && nx < SNAP_TO_BLACK && nv <= 0f) { nx = 0f; nv = 0f } // the tail ends: off, not glimmer
        pos[z][c] = nx
        vel[z][c] = nv
    }

    private fun targetOf(z: Int, c: Int, t: Long): Float {
        val f = if (glideMs[z] <= 0) 1f else ((t - glideAt[z]).toFloat() / glideMs[z]).coerceIn(0f, 1f)
        return glideFrom[z][c] + (goal[z][c] - glideFrom[z][c]) * f
    }

    /** Heads zone [z] for [colour], gliding there over [ms] from where its target is now (0: at once). */
    private fun setTarget(z: Int, colour: Int, now: Long, ms: Long) {
        for (c in 0 until 3) glideFrom[z][c] = targetOf(z, c, now)
        goal[z][0] = (colour shr 16 and 0xff).toFloat()
        goal[z][1] = (colour shr 8 and 0xff).toFloat()
        goal[z][2] = (colour and 0xff).toFloat()
        glideAt[z] = now
        glideMs[z] = ms
    }

    /** Near-black is shown as off; a zone has to get clearly brighter to light up again (no flicker at the edge). */
    private fun blackGate(z: Int, colour: Int): Int {
        val m = maxChannel(colour)
        if (dark[z]) {
            if (m < BLACK_OFF) return 0
            dark[z] = false
        } else if (m <= BLACK_ON) {
            dark[z] = true
            return 0
        }
        return colour
    }

    private fun detectCut(oldLuma: Float, colour: Int, now: Long) {
        recent.addLast(Change(now, oldLuma, luma(colour)))
        while (recent.size > CUT_WINDOW) recent.removeFirst()
        if (now - lastCutAt < CUT_HOLD_MS) return
        val jumps = recent.filter { abs(it.newLuma - it.oldLuma) >= CUT_JUMP }
        val found = when {
            jumps.count { it.newLuma < it.oldLuma } >= CUT_READINGS -> jumps.filter { it.newLuma < it.oldLuma }
            jumps.count { it.newLuma > it.oldLuma } >= CUT_READINGS -> jumps.filter { it.newLuma > it.oldLuma }
            else -> return
        }
        lastCutAt = now
        recent.clear()
        val since = found.minOf { it.at }
        lastCutSince = since
        for (z in 0 until zones) {
            if (lastReading[z] < 0) continue
            // Read since the change began: on its way to its new reading, now at the cut pace. The rest: their
            // next reading.
            if (readAt[z] >= since) cutPace[z] = true else cutNext[z] = true
        }
    }

    companion object {
        /** Spring rate for a time to 90 %: (1 + wt)e^(-wt) = 0.1 at wt = 3.89. */
        fun omega(ms90: Float) = 3.89f / ms90

        /** Integration step; the pace is picked per step, so a turn of direction changes it within this. */
        private const val STEP_MS = 4L
        /** A longer gap between calls (the render thread was paused) is skipped rather than replayed. */
        private const val MAX_GAP_MS = 1_000L
        /** A reading that differs from the zone's target by more than this (per channel, of 255) moves it at once. */
        private const val GLIDE_MAX = 32
        /** Smaller changes glide over the time since the zone's last reading, at most this long. */
        private const val MAX_GLIDE_MS = 400L
        /** Closer than this to the target, and slower, counts as still. */
        private const val SETTLED = 0.05f
        /** A fading channel below this (of 255, before the LED curve: well under 1 PWM step) goes off. */
        private const val SNAP_TO_BLACK = 2f

        /** Below or at this the zone goes off... */
        const val BLACK_ON = 10
        /** ...and it lights again only from this. */
        const val BLACK_OFF = 18
        /** Luma change of one reading that counts towards a cut. */
        const val CUT_JUMP = 48f
        /** Readings looked at, and how many of them must jump the same way. */
        const val CUT_WINDOW = 3
        const val CUT_READINGS = 2
        /** After a cut, the next one can be detected only after this long. */
        const val CUT_HOLD_MS = 40L
        /** A zone's next reading is part of a cut only this soon after it (a round takes ~0.15 s). */
        const val CUT_FOLLOW_MS = 400L

        /** LED curve: picture value -> light (PWM fraction). WLED applies none to realtime data by default. */
        const val OUTPUT_GAMMA = 2.0
        val LIGHT = FloatArray(256) { v -> Math.pow(v / 255.0, OUTPUT_GAMMA).toFloat() }
        val OUTPUT = IntArray(256) { v -> Math.round(255f * LIGHT[v]) }

        fun luma(c: Int) = 0.299f * (c shr 16 and 0xff) + 0.587f * (c shr 8 and 0xff) + 0.114f * (c and 0xff)

        fun maxChannel(c: Int) = maxOf(c shr 16 and 0xff, c shr 8 and 0xff, c and 0xff)
    }
}
