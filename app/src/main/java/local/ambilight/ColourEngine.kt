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
 * Each zone is read 7 to over 100 times a second, depending on the reading speed and the zone (in scan order the
 * sides are read most, the top and bottom least), and readings may come unevenly. Jumping to a reading and holding it
 * until the next one would show every gap, so every channel of every zone instead follows its newest reading like a
 * critically damped spring:
 *  - a new reading only moves the target; the channel keeps its speed, so motion flows on without stop-and-go;
 *  - it starts moving in the very next frame, and reaches 90 % of the way in [Smoothing.attackMs] when getting
 *    brighter and the softer [Smoothing.releaseMs] when getting darker. Channels are separate, so in a change of
 *    colour the new one comes in quickly while the old one fades out: the light passes through a bright mix
 *    instead of dimming half way;
 *  - small changes (slow fades, pans, grain) don't move the target at once but glide it there over the zone's longest
 *    recent time between readings, so a gradual change in the picture stays a gradual change on the strip instead
 *    of "arrive and wait" steps; big changes move the target at once;
 *  - near-black readings set the target to off, and the zone fades there at the release pace (no hard switch).
 *
 * Works on the picture's own (gamma-encoded) 8-bit values, so a fade looks even and ends visibly at black. The
 * LED curve, mixing between zones in light and the choice of 8-bit levels come at the end ([Picture.leds]).
 *
 * Cuts and fades: when fresh readings of two zones in a row change brightness the same way by [CUT_JUMP] or more,
 * those zones, and every zone's next reading, move at [Smoothing.cutMs] in both directions (see [CUT_PACE_MS]), so a
 * cut to a dark scene doesn't fade out slowly at the release pace. Each zone still goes only where its own reading
 * says. Zones not read yet are not guessed: a change over part of the picture (a row of posters scrolling past the
 * bottom edge, a bright object coming in) looks just like the start of a cut, and giving its colour or brightness to
 * the rest of the strip lit up zones that were dark and flashed the whole strip with every row.
 *
 * Everything that compares readings is measured in time, not in readings, so it works the same however often a zone
 * is read: a reading is compared with the zone's reading about [CUT_SPAN_MS] earlier (its previous one when the zone
 * is read less often), the cut pace lasts at least [PACE_ENDS_MS], and glides last the zone's longest recent gap. (Counted in readings,
 * at 40 readings a second a fast fade to black changed too little from one reading to the next to count as a cut,
 * and the cut pace ended with the next reading 25 ms later, so fades to black became slow.)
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
    /**
     * Until when (ms) the zone follows a cut: both directions move at the cut pace. It ends sooner at the zone's
     * first reading at least [PACE_ENDS_MS] after it began ([cutFrom]): at one point per frame that is the zone's
     * next reading, as before.
     */
    private val cutUntil = LongArray(zones) { NEVER }
    private val cutFrom = LongArray(zones)
    /** A cut was found before the zone was read again: its next reading is part of it. */
    private val cutNext = BooleanArray(zones)
    /** The zone's last reading was black: it fades out at [toBlack] when that is set. */
    private val heading0 = BooleanArray(zones)
    private var steppedTo = Long.MIN_VALUE

    /** Last real reading of each zone (after the black gate), -1 before the first one. */
    private val lastReading = IntArray(zones) { -1 }
    private val readAt = LongArray(zones) { Long.MIN_VALUE }
    /**
     * Each zone's last [GAPS] times between readings (ms), in a ring: small changes glide over the longest of them,
     * so the target keeps moving until the next reading even when readings come in bursts.
     */
    private val gaps = Array(zones) { LongArray(GAPS) }
    private val gapCount = IntArray(zones)
    private val dark = BooleanArray(zones) { true }

    /**
     * Each zone's recent readings (time, luma) in a ring, oldest first, kept back to the newest one at least
     * [CUT_SPAN_MS] old: the one a new reading is compared with for cuts.
     */
    private val historyAt = Array(zones) { LongArray(HISTORY) }
    private val historyLuma = Array(zones) { FloatArray(HISTORY) }
    private val historyStart = IntArray(zones)
    private val historySize = IntArray(zones)

    private data class Change(val at: Long, val zone: Int, val oldLuma: Float, val newLuma: Float)
    private val recent = ArrayDeque<Change>()
    /** Cuts found so far (for the replay tests). */
    internal var cutsFound = 0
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
            cutUntil[z] = NEVER
            cutFrom[z] = 0
            cutNext[z] = false
            heading0[z] = false
            lastReading[z] = -1; readAt[z] = Long.MIN_VALUE; dark[z] = true; gapCount[z] = 0
            historyStart[z] = 0; historySize[z] = 0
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
        if (cutUntil[zone] >= now && now - cutFrom[zone] >= PACE_ENDS_MS) cutUntil[zone] = NEVER
        if (cutNext[zone]) {
            if (now - lastCutAt <= CUT_FOLLOW_MS) { cutUntil[zone] = now + CUT_PACE_MS; cutFrom[zone] = now }
            cutNext[zone] = false
        }
        heading0[zone] = gated == 0
        val big = maxOf(
            abs((gated shr 16 and 0xff) - goal[zone][0]),
            abs((gated shr 8 and 0xff) - goal[zone][1]),
            abs((gated and 0xff) - goal[zone][2]),
        ) > GLIDE_MAX
        // Readings may come unevenly (several in a few ms, then a longer gap), so the glide takes the longest of the
        // zone's last few gaps, not the last one: gliding over a 2 ms gap and then waiting 120 ms for the next
        // reading is a staircase (so was gliding over their mean: the speed varied 4x within each burst).
        if (previous >= 0) {
            gaps[zone][gapCount[zone] % GAPS] = (now - previousAt).coerceIn(0L, MAX_GLIDE_MS)
            gapCount[zone]++
        }
        var interval = 0L
        for (i in 0 until minOf(gapCount[zone], GAPS)) interval = maxOf(interval, gaps[zone][i])
        setTarget(zone, gated, now, if (big || gated == 0 || !glide) 0L else interval)

        // Cuts: this reading against the zone's reading about CUT_SPAN_MS ago. A zone whose reading is older than the
        // last cut is only catching up with it: its jump is that same cut, not a new one.
        val hasRef = reference(zone, now)
        val oldLuma = refLuma
        val oldAt = refAt
        record(zone, now, luma(gated))
        if (hasRef && oldAt >= lastCutSince) detectCut(zone, oldLuma, gated, now)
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
            steppedTo <= cutUntil[z] -> cut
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

    /** The reading [reference] found: its luma and time. */
    private var refLuma = 0f
    private var refAt = 0L

    /**
     * Finds in zone [z]'s history the reading to compare one at [now] with ([refLuma], [refAt]): of the newest one at
     * least [CUT_SPAN_MS] old and the one after it, the one whose age is closer to [CUT_SPAN_MS] (with rounds of
     * readings a little shorter than that, the previous reading, as before, not the one before it). Drops older ones.
     * False if the zone has no reading.
     */
    private fun reference(z: Int, now: Long): Boolean {
        if (historySize[z] == 0) return false
        while (historySize[z] >= 2 && now - historyAt[z][(historyStart[z] + 1) % HISTORY] >= CUT_SPAN_MS) {
            historyStart[z] = (historyStart[z] + 1) % HISTORY
            historySize[z]--
        }
        var i = historyStart[z]
        if (historySize[z] >= 2) {
            val j = (i + 1) % HISTORY
            if (abs(now - historyAt[z][j] - CUT_SPAN_MS) < abs(now - historyAt[z][i] - CUT_SPAN_MS)) i = j
        }
        refLuma = historyLuma[z][i]
        refAt = historyAt[z][i]
        return true
    }

    /** Adds a reading to zone [z]'s history (the oldest goes when it is full). */
    private fun record(z: Int, at: Long, luma: Float) {
        if (historySize[z] == HISTORY) {
            historyStart[z] = (historyStart[z] + 1) % HISTORY
            historySize[z]--
        }
        val i = (historyStart[z] + historySize[z]) % HISTORY
        historyAt[z][i] = at
        historyLuma[z][i] = luma
        historySize[z]++
    }

    private fun detectCut(zone: Int, oldLuma: Float, colour: Int, now: Long) {
        // One change per zone: a cut shows in several zones, a quickly changing spot in one.
        recent.removeAll { it.zone == zone }
        recent.addLast(Change(now, zone, oldLuma, luma(colour)))
        while (recent.size > CUT_WINDOW) recent.removeFirst()
        if (now - lastCutAt < CUT_HOLD_MS) return
        val jumps = recent.filter { abs(it.newLuma - it.oldLuma) >= CUT_JUMP && now - it.at <= CUT_RECENT_MS }
        val found = when {
            jumps.count { it.newLuma < it.oldLuma } >= CUT_READINGS -> jumps.filter { it.newLuma < it.oldLuma }
            jumps.count { it.newLuma > it.oldLuma } >= CUT_READINGS -> jumps.filter { it.newLuma > it.oldLuma }
            else -> return
        }
        lastCutAt = now
        cutsFound++
        recent.clear()
        val since = found.minOf { it.at }
        lastCutSince = since
        for (z in 0 until zones) {
            if (lastReading[z] < 0) continue
            // Read since the change began: on its way to its new reading, now at the cut pace. The rest: their
            // next reading.
            if (readAt[z] >= since) {
                if (cutUntil[z] < now) cutFrom[z] = now
                cutUntil[z] = maxOf(cutUntil[z], now + CUT_PACE_MS)
            } else {
                cutNext[z] = true
            }
        }
    }

    companion object {
        /** Spring rate for a time to 90 %: (1 + wt)e^(-wt) = 0.1 at wt = 3.89. */
        fun omega(ms90: Float) = 3.89f / ms90

        private const val NEVER = Long.MIN_VALUE / 2
        /** Integration step; the pace is picked per step, so a turn of direction changes it within this. */
        private const val STEP_MS = 4L
        /** A longer gap between calls (the render thread was paused) is skipped rather than replayed. */
        private const val MAX_GAP_MS = 1_000L
        /** A reading that differs from the zone's target by more than this (per channel, of 255) moves it at once. */
        private const val GLIDE_MAX = 32
        /** Smaller changes glide over the zone's longest recent time between readings, at most this long. */
        private const val MAX_GLIDE_MS = 400L
        /** Gaps between readings kept per zone for the glide (a burst of readings and the wait after it). */
        private const val GAPS = 4
        /** Closer than this to the target, and slower, counts as still. */
        private const val SETTLED = 0.05f
        /** A fading channel below this (of 255, before the LED curve: well under 1 PWM step) goes off. */
        private const val SNAP_TO_BLACK = 2f

        /** Below or at this the zone goes off... */
        const val BLACK_ON = 10
        /** ...and it lights again only from this. */
        const val BLACK_OFF = 18
        /** Luma change that counts towards a cut... */
        const val CUT_JUMP = 48f
        /**
         * ...over this long: a reading is compared with the zone's newest one at least this old (at one point per
         * panel frame every zone is read every ~130 ms, so that is its previous reading, as before).
         */
        const val CUT_SPAN_MS = 110L
        /** Changes looked at (one per zone), how many of them must jump the same way, and how recent they must be. */
        const val CUT_WINDOW = 3
        const val CUT_READINGS = 2
        const val CUT_RECENT_MS = 100L
        /** After a cut, the next one can be detected only after this long. */
        const val CUT_HOLD_MS = 40L
        /** A zone's next reading is part of a cut only this soon after it. */
        const val CUT_FOLLOW_MS = 400L
        /**
         * A zone moves at the cut pace at most this long, and only until its first reading [PACE_ENDS_MS] or more after
         * the pace began (read often, ~80-110 ms; at one point per frame, its next reading, as before).
         */
        const val CUT_PACE_MS = 150L
        const val PACE_ENDS_MS = 80L
        /** Readings kept per zone for [CUT_SPAN_MS] (the sides can be read over 200 times a second). */
        private const val HISTORY = 64

        /** LED curve: picture value -> light (PWM fraction). WLED applies none to realtime data by default. */
        const val OUTPUT_GAMMA = 2.0
        val LIGHT = FloatArray(256) { v -> Math.pow(v / 255.0, OUTPUT_GAMMA).toFloat() }
        val OUTPUT = IntArray(256) { v -> Math.round(255f * LIGHT[v]) }

        fun luma(c: Int) = 0.299f * (c shr 16 and 0xff) + 0.587f * (c shr 8 and 0xff) + 0.114f * (c and 0xff)

        fun maxChannel(c: Int) = maxOf(c shr 16 and 0xff, c shr 8 and 0xff, c and 0xff)
    }
}
