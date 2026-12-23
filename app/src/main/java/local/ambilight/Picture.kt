package local.ambilight

import kotlin.math.abs

/** Pure colour maths between a zone reading and the strip: saturation, the subtitle filter, zones -> LEDs. */
object Picture {
    private const val SATURATION = 1.25f
    /**
     * Dark colours get at most this many times the light of the LED curve: reached only below ~8 of 255 (at the
     * highest sensitivity), under the black gate, so it just keeps the very end of a fade a plain square to black.
     */
    private const val MAX_LIFT = 8f

    /** A little more saturation; very dark colours keep theirs, so noise in black doesn't turn colourful. */
    fun enhance(rgb: Int): Int {
        val r = (rgb shr 16 and 0xff).toFloat()
        val g = (rgb shr 8 and 0xff).toFloat()
        val b = (rgb and 0xff).toFloat()
        val sat = 1f + (SATURATION - 1f) * ((maxOf(r, g, b) - 8f) / 24f).coerceIn(0f, 1f)
        val luma = 0.299f * r + 0.587f * g + 0.114f * b
        fun ch(v: Float) = (luma + (v - luma) * sat).toInt().coerceIn(0, 255)
        return (ch(r) shl 16) or (ch(g) shl 8) or ch(b)
    }

    /**
     * With 4 sides and 14 zones, subtitles sit over the two middle zones of the bottom edge (11 and 12). When one
     * of them looks like subtitle text, it is replaced in [raw] by a blend of its neighbours along the bottom.
     * Returns whether anything was replaced.
     */
    fun filterSubtitles(raw: IntArray): Boolean {
        if (raw.size != 14) return false
        val luma = ColourEngine::luma
        // A bright scene (daylight, snow, a white flash) along the top: bright bottom zones are picture, not text.
        if ((luma(raw[3]) + luma(raw[4]) + luma(raw[5]) + luma(raw[6])) / 4f > 180f) return false

        val left = raw[10]
        val right = raw[13]
        val background = maxOf(luma(left), luma(right))
        val sub11 = isSubtitle(raw[11], background)
        val sub12 = isSubtitle(raw[12], background)
        when {
            sub11 && sub12 -> {
                raw[11] = blend(left, right, 0.67f)
                raw[12] = blend(left, right, 0.33f)
            }
            sub11 -> raw[11] = blend(left, raw[12], 0.60f)
            sub12 -> raw[12] = blend(right, raw[11], 0.60f)
        }
        return sub11 || sub12
    }

    /** Bright, clearly brighter than the picture beside it, and white/grey or yellow. */
    private fun isSubtitle(rgb: Int, backgroundLuma: Float): Boolean {
        val r = rgb shr 16 and 0xff
        val g = rgb shr 8 and 0xff
        val b = rgb and 0xff
        val l = ColourEngine.luma(rgb)
        if (l < 110f || l < backgroundLuma * 1.4f + 35f) return false
        val white = maxOf(r, g, b) - minOf(r, g, b) <= 40
        val yellow = r >= 150 && g >= 130 && b <= 110 && r - b >= 45 && abs(r - g) <= 45
        return white || yellow
    }

    private fun blend(c1: Int, c2: Int, w1: Float): Int {
        fun ch(shift: Int) = ((c1 shr shift and 0xff) * w1 + (c2 shr shift and 0xff) * (1f - w1)).toInt().coerceIn(0, 255)
        return (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /**
     * Fills [out] (one 0xRRGGBB per LED) from the zone colours (picture values 0..255): the LED curve, smooth
     * (Hermite) interpolation in light between the two nearest zones, the per-channel [gains] (brightness,
     * calibration and fades, 0..1), then 8 bits.
     * LED 0 of the path lands at [offset]; [reverse] runs the path the other way.
     *
     * With [levels], each LED's 8-bit level is picked so that it never flickers and a slow fade in the dark still
     * passes through in-between amounts of light (see [Levels]). Without, values are rounded.
     *
     * [darkGamma] below 2 lifts dark colours (see [Sensitivity]): a zone's light follows its brightest channel to
     * that power instead of the square, all channels scaled together, so the hue stays.
     */
    fun leds(
        zones: Array<FloatArray>, out: IntArray, reverse: Boolean, offset: Int, gains: FloatArray, levels: Levels? = null,
        darkGamma: Float = 2f,
    ) {
        val n = out.size
        val count = zones.size
        levels?.size(n)
        val lift = FloatArray(count) { lift(zones[it], darkGamma) }
        for (i in 0 until n) {
            val u = ((i + 0.5f) / n * count - 0.5f).mod(count.toFloat())
            val i0 = u.toInt().mod(count)
            val i1 = (i0 + 1) % count
            val f = u - u.toInt()
            val t = f * f * (3f - 2f * f)
            val led = ((if (reverse) n - 1 - i else i) + offset).mod(n)
            var rgb = 0
            for (c in 0 until 3) {
                val light = light(zones[i0][c]) * lift[i0] * (1f - t) + light(zones[i1][c]) * lift[i1] * t
                val v = light * 255f * gains[c]
                val q = levels?.level(led * 3 + c, led, v) ?: Math.round(v)
                rgb = (rgb shl 8) or q.coerceIn(0, 255)
            }
            out[led] = rgb
        }
    }

    /**
     * How much more light a zone of [colour] gets than the LED curve gives: its brightest channel's light goes from
     * the square to the power [gamma]. At most [MAX_LIFT]; a fade to black still ends at black.
     */
    internal fun lift(colour: FloatArray, gamma: Float): Float {
        if (gamma >= 2f) return 1f
        val m = maxOf(colour[0], colour[1], colour[2]).coerceIn(0f, 255f) / 255f
        if (m <= 0f) return 1f
        return Math.pow(m.toDouble(), (gamma - 2f).toDouble()).toFloat().coerceAtMost(MAX_LIFT)
    }

    /** Picture value (0..255, fractional) -> light 0..1 through the LED curve. */
    private fun light(v: Float): Float {
        val x = v.coerceIn(0f, 255f) / 255f
        return x * x // ColourEngine.OUTPUT_GAMMA = 2
    }

    /**
     * Picks each LED's 8-bit level without ever flickering between two levels, while a slow fade in the dark still
     * passes through in-between amounts of light:
     *  - each LED moves to the next level at its own point between the two (an offset spread evenly along the
     *    strip), so in a zone of ~5 LEDs a fade steps one LED at a time, a fifth of a level, instead of all at once;
     *  - an LED keeps its level until the value is [HYSTERESIS] past that point, so a value resting near it
     *    (picture noise, a slow drift) doesn't make it toggle. Below one level the margin shrinks with the value
     *    (so does the noise there), so the last LEDs of a fade go out one by one too, not all together at the end.
     *
     * This replaced temporal dithering, which carried the rounding error to the next frame: a value of 6.27 came
     * out as 6, 6, 6, 7, 6, 6, 7, ... At the low end one level is 15-50 % of an LED's light, a value close to a level
     * gave a pattern repeating only a few times a second, and WLED shows about every other of the 120 frames a
     * second anyway, so looked at directly the LEDs flickered (on a recorded menu scroll each LED went back and
     * forth between two levels ~80 times a second over its three channels; with this picker ~1, from the picture).
     * Used by the render thread only.
     */
    class Levels {
        private var shown = IntArray(0)

        fun size(leds: Int) {
            if (shown.size != leds * 3) shown = IntArray(leds * 3)
        }

        /** Starts from the levels of [frame] (one 0xRRGGBB per LED), e.g. to fade out what the strip shows. */
        fun seed(frame: IntArray) {
            size(frame.size)
            for (i in frame.indices) for (c in 0 until 3) shown[i * 3 + c] = frame[i] shr (16 - 8 * c) and 0xff
        }

        /** The level for channel [k] (LED * 3 + channel) of LED [led] at value [v] (0..255, fractional). */
        fun level(k: Int, led: Int, v: Float): Int {
            if (v < OFF) return 0.also { shown[k] = 0 } // black is black, whatever the offset
            val o = offset(led)
            val current = shown[k]
            // Level q is this LED's for values in [q - o, q + 1 - o); keep it within a margin round that.
            val margin = HYSTERESIS * minOf(1f, kotlin.math.sqrt(v))
            if (v > current - o - margin && v < current + 1 - o + margin) return current
            return kotlin.math.floor(v + o).toInt().coerceIn(0, 255).also { shown[k] = it }
        }

        companion object {
            /** Of a level: a value has to move this far past the switching point to change it back. */
            const val HYSTERESIS = 0.35f
            /** Below this the LED is off. */
            const val OFF = 0.02f
            /** Evenly spread over 0..1 for any run of neighbouring LEDs (golden ratio steps). */
            fun offset(led: Int): Float = ((led + 0.5f) * 0.618034f).let { it - it.toInt() }
        }
    }
}
