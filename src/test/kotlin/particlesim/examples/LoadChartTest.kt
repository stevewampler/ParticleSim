package particlesim.examples

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LoadChartTest {
    private val chart = LoadChart(8.0, 16.5, 1.85, 54.0)

    @Test
    fun `it is flat to the maximum load's radius, meets the tip load at the tip, and holds a constant moment between`() {
        assertEquals(8.0, chart.ratedTonnes(3.0))
        assertEquals(8.0, chart.ratedTonnes(16.5), 1e-12)
        assertEquals(1.85, chart.ratedTonnes(54.0), 1e-12)
        assertEquals(1.85, chart.ratedTonnes(60.0))
        val w = chart.equivalentTonnes
        assertEquals((8.0 + w) * 16.5, (chart.ratedTonnes(30.0) + w) * 30.0, 1e-9)
        assertEquals((8.0 + w) * 16.5, (chart.ratedTonnes(45.0) + w) * 45.0, 1e-9)
        // Falls more slowly than 1/r: the riding weight is positive.
        assertTrue(w > 0.0, "w $w")
        var last = Double.POSITIVE_INFINITY
        for (r in 1..60) { val rated = chart.ratedTonnes(r.toDouble()); assertTrue(rated <= last); last = rated }
    }

    @Test
    fun `the furthest a load may go is where the chart rates it`() {
        for (tonnes in listOf(2.0, 4.0, 6.5, 8.0)) assertEquals(tonnes, chart.ratedTonnes(chart.maxRadiusFor(tonnes)), 1e-9)
        assertEquals(54.0, chart.maxRadiusFor(1.0))
        assertEquals(0.0, chart.maxRadiusFor(9.0))
    }

    @Test
    fun `a chart that doesn't fall from the maximum to the tip is refused`() {
        assertFailsWith<IllegalArgumentException> { LoadChart(2.0, 16.5, 3.0, 54.0) }
        assertFailsWith<IllegalArgumentException> { LoadChart(8.0, 54.0, 1.85, 16.5) }
    }
}
