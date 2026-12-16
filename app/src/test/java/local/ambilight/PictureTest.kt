package local.ambilight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureTest {
    private val FULL = floatArrayOf(1f, 1f, 1f)

    /** Red of every LED in [count] frames with all zones at picture value [zoneValue]. */
    private fun frames(zoneValue: Float, count: Int, levels: Picture.Levels?): List<IntArray> {
        val zones = Array(14) { FloatArray(3) { zoneValue } }
        return List(count) {
            val out = IntArray(72)
            Picture.leds(zones, out, reverse = false, offset = 0, gains = FULL, levels = levels)
            IntArray(72) { out[it] shr 16 and 0xff }
        }
    }

    @Test
    fun aStillValueGivesSteadyLevelsThatAverageRight() {
        // 40 of 255 in the picture is 6.27 of 255 in light: between two PWM steps.
        val target = 255f * (40f / 255f) * (40f / 255f)
        assertTrue("rounded", frames(40f, 1, null)[0].all { it == 6 })
        val f = frames(40f, 120, Picture.Levels())
        for (frame in f) assertTrue("never changes", frame.contentEquals(f[0]))
        assertEquals("the strip's mean", target, f[0].average().toFloat(), 0.05f)
        assertTrue("only neighbouring levels", f[0].all { it == 6 || it == 7 })
    }

    @Test
    fun noiseRoundAValueDoesntMakeLedsToggle() {
        val levels = Picture.Levels().apply { size(72) }
        val rnd = kotlin.random.Random(3)
        val first = IntArray(72) { levels.level(it * 3, it, 6.27f) }
        repeat(500) {
            for (led in 0 until 72) {
                val v = 6.27f + rnd.nextFloat() * 0.6f - 0.3f
                assertEquals("LED $led", first[led], levels.level(led * 3, led, v))
            }
        }
    }

    @Test
    fun aSlowFadeStepsAFewLedsAtATime() {
        val levels = Picture.Levels().apply { size(72) }
        var last = IntArray(72) { levels.level(it * 3, it, 8f) }
        for (frame in 1..960) { // 8 -> 0 over 8 s
            val v = 8f * (1f - frame / 960f)
            val now = IntArray(72) { levels.level(it * 3, it, v) }
            val changed = (0 until 72).count { now[it] != last[it] }
            // Off is off: the few LEDs still at the lowest level go out together, at a level nobody can see.
            assertTrue("$changed LEDs changed at $v", changed <= if (v < Picture.Levels.OFF) 8 else 3)
            assertTrue("only by one level", (0 until 72).all { kotlin.math.abs(now[it] - last[it]) <= 1 })
            if (v > 0.5f) assertEquals("follows the value at $v", v, now.average().toFloat(), Picture.Levels.HYSTERESIS + 0.1f)
            last = now
        }
        assertTrue("ends off", last.all { it == 0 })
    }

    @Test
    fun blackStaysBlack() {
        assertTrue(frames(0f, 30, Picture.Levels()).all { f -> f.all { it == 0 } })
    }

    /** Red and green light of LED 0 (0..255, before rounding) with every zone at [colour], at sensitivity [gamma]. */
    private fun lit(colour: FloatArray, gamma: Float): Pair<Float, Float> {
        val zones = Array(14) { colour }
        val out = IntArray(72)
        // Rounded values are too coarse to compare hues at the low end: read the light through a gain of 8.
        Picture.leds(zones, out, reverse = false, offset = 0, gains = floatArrayOf(8f, 8f, 8f), darkGamma = gamma)
        return Pair((out[0] shr 16 and 0xff) / 8f, (out[0] shr 8 and 0xff) / 8f)
    }

    @Test
    fun aHigherSensitivityLiftsDarkColoursAndKeepsTheirHue() {
        val brown = floatArrayOf(30f, 15f, 4f) // a dark colour that is plainly visible on the screen
        val (r2, g2) = lit(brown, Sensitivity.LOW.gamma)
        val (r14, g14) = lit(brown, Sensitivity.HIGH.gamma)
        assertEquals("the LED curve alone: 3.5 of 255", 3.5f, r2, 0.2f)
        assertTrue("high: about 3.6x the light ($r14)", r14 in 12f..13.5f)
        assertEquals("same hue (red to green in light)", r2 / g2, r14 / g14, 0.35f)
        assertTrue("medium lies in between", lit(brown, Sensitivity.MEDIUM.gamma).first in r2 + 1f..r14 - 1f)
    }

    @Test
    fun fullBrightnessAndBlackDontDependOnSensitivity() {
        for (s in Sensitivity.entries) {
            val zones = Array(14) { FloatArray(3) { 255f } }
            val out = IntArray(72)
            Picture.leds(zones, out, reverse = false, offset = 0, gains = FULL, darkGamma = s.gamma)
            assertTrue("$s white", out.all { it == 0xffffff })
            Picture.leds(Array(14) { FloatArray(3) }, out, reverse = false, offset = 0, gains = FULL, darkGamma = s.gamma)
            assertTrue("$s black", out.all { it == 0 })
        }
    }

    @Test
    fun theLiftedCurveOnlyRises() {
        for (s in Sensitivity.entries) {
            var last = -1f
            for (i in 0..2550) {
                val v = i / 10f
                val light = (v / 255f) * (v / 255f) * Picture.lift(floatArrayOf(v, v * 0.5f, 0f), s.gamma)
                assertTrue("$s at $v", light >= last)
                last = light
            }
        }
    }

    @Test
    fun zonesMixInLight() {
        // Half way between a red zone and a black one: half the light, not half the picture value.
        val zones = Array(2) { FloatArray(3) }
        zones[0][0] = 255f
        val out = IntArray(4) // LED 1 sits a quarter from zone 0, LED 2 a quarter from zone 1 (smoothstep)
        Picture.leds(zones, out, reverse = false, offset = 0, gains = FULL)
        val r1 = out[1] shr 16 and 0xff
        val r2 = out[2] shr 16 and 0xff
        assertEquals(255f, (r1 + r2).toFloat(), 1f)
    }
}
