package local.ambilight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BlackBarsTest {
    private val w = 3840
    private val h = 2160

    /** A picture: black outside [top]/[bottom] rows and [side] columns, [inside] within, plus optional extras. */
    private fun picture(top: Int, bottom: Int = top, side: Int = 0, inside: Int = 0x806040, extra: (Int, Int) -> Int? = { _, _ -> null }) =
        { x: Int, y: Int ->
            extra(x, y) ?: if (y < top || y >= h - bottom || x < side || x >= w - side) 0x000000 else inside
        }

    /** Runs [sweeps] full sweeps over [pic]; returns the bars after each. */
    private fun BlackBars.sweep(pic: (Int, Int) -> Int, sweeps: Int = 1): List<BlackBars.Bars> = List(sweeps) {
        val target = this.sweeps + 1
        var reads = 0
        while (this.sweeps < target) {
            val (x, y) = next()
            answer(pic(x, y))
            assertTrue("a sweep ends", ++reads < 200)
        }
        bars
    }

    private fun letterbox(ratio: Double) = ((h - w / ratio) / 2).toInt()

    @Test
    fun scopeFilmBarsAreFoundAfterTwoSweeps() {
        val bars = letterbox(2.39) // 277 px
        val b = BlackBars(w, h)
        val after = b.sweep(picture(bars), 2)
        assertEquals("waits for a second look", 0, after[0].y)
        assertEquals("within one step of the real bar", bars.toFloat(), after[1].y.toFloat(), h * 0.02f)
        assertEquals(0, after[1].x)
    }

    @Test
    fun anySizeIsFound() {
        for (ratio in listOf(1.85, 2.0, 2.2, 2.39, 2.76)) {
            val bars = letterbox(ratio)
            val got = BlackBars(w, h).sweep(picture(bars), 2).last().y
            assertEquals("$ratio:1", bars.toFloat(), got.toFloat(), h * 0.02f)
        }
    }

    @Test
    fun pillarboxIsFound() {
        val side = (w - h * 4 / 3) / 2 // 480 px
        val got = BlackBars(w, h).sweep(picture(0, 0, side), 2).last()
        assertEquals(side.toFloat(), got.x.toFloat(), w * 0.02f)
        assertEquals(0, got.y)
    }

    @Test
    fun subtitlesInTheBottomBarDontCount() {
        val bars = letterbox(2.39)
        val subtitles = { x: Int, y: Int -> if (y > h - bars + 40 && y < h - 40 && x in w / 4..w * 3 / 4) 0xffffff else null }
        val got = BlackBars(w, h).sweep(picture(bars, extra = subtitles), 2).last().y
        assertEquals(bars.toFloat(), got.toFloat(), h * 0.02f)
    }

    @Test
    fun aDarkSceneKeepsTheBars() {
        val bars = letterbox(2.39)
        val b = BlackBars(w, h)
        val found = b.sweep(picture(bars), 2).last()
        val dark = b.sweep(picture(bars, inside = 0x050505), 3).last()
        assertEquals(found, dark)
    }

    @Test
    fun aDarkNavyBackgroundIsNotABar() {
        val navy = { _: Int, _: Int -> 0x010f13 }
        val ui = { x: Int, y: Int -> if (y in 1500..1800 && x in 300..3500) 0xf5f5f5 else null }
        assertEquals(BlackBars.Bars(0, 0), BlackBars(w, h).sweep({ x, y -> ui(x, y) ?: navy(x, y) }, 3).last())
    }

    @Test
    fun aDarkSkyCantMakeTheBarsBigger() {
        val bars = letterbox(2.39)
        val sky = { _: Int, y: Int -> if (y in bars until h / 3) 0x020208 else null }
        val got = BlackBars(w, h).sweep(picture(bars, extra = sky), 3).last().y
        assertEquals("the bottom edge decides", bars.toFloat(), got.toFloat(), h * 0.02f)
    }

    @Test
    fun barsThatShrinkAreTakenAtOnce() {
        val b = BlackBars(w, h)
        b.sweep(picture(letterbox(2.39)), 2)
        val got = b.sweep(picture(letterbox(1.85)), 1).last().y
        assertEquals(letterbox(1.85).toFloat(), got.toFloat(), h * 0.02f)
        assertEquals("full picture again", 0, b.sweep(picture(0), 1).last().y)
    }

    @Test
    fun anUnclearReadIsTakenAgainAndChangesNothing() {
        val b = BlackBars(w, h)
        b.sweep(picture(letterbox(2.39)), 2)
        val found = b.bars
        repeat(50) { val p = b.next(); b.answer(null); assertEquals("same point again", p, b.next()) }
        assertEquals(found, b.bars)
    }
}
