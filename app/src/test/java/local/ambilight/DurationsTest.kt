package local.ambilight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DurationsTest {
    @Test
    fun learnsHowLongCallsTake() {
        val d = Durations(300_000L)
        val t = 40_000_000L // 0 into a scheduler tick
        repeat(5000) { d.add(t, 0.5, if (it % 4 == 0) 900_000L else 300_000L) }
        val row = d.row(t, 0.5)
        assertEquals("none under 0.3 ms", 0f, d.within(row, 290_000L), 0.01f)
        assertEquals("three in four by 0.35 ms", 0.75f, d.within(row, 360_000L), 0.02f)
        assertEquals("all by 1 ms", 1f, d.within(row, 1_000_000L), 0.01f)
    }

    @Test
    fun keepsThePartsOfTheFrameAndOfTheTickApart() {
        val d = Durations(300_000L)
        val early = 40_000_000L
        val late = early + 3_000_000L // 3 ms into the 4 ms tick: calls there wait for the tick
        repeat(3000) {
            d.add(early, 0.5, 300_000L)
            d.add(late, 0.5, 1_100_000L)
            d.add(early, 0.98, 1_000_000L) // just before vsync
        }
        assertTrue(d.within(d.row(early, 0.5), 400_000L) > 0.95f)
        assertTrue("before a tick", d.within(d.row(late, 0.5), 400_000L) < 0.05f)
        assertTrue("near vsync", d.within(d.row(early, 0.98), 400_000L) < 0.05f)
    }
}
