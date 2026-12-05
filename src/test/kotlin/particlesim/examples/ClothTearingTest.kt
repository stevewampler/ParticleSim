package particlesim.examples

import particlesim.physics.Integrator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [ClothTearing]: a breeze leaves the flag whole; a gale rips it off its heading, and it lands and sleeps; a storm blows it away. */
class ClothTearingTest {
    private fun ClothTearing.runTo(seconds: Double): ClothTearing {
        var t = 0.0
        while (t < seconds - 1e-9) { step(t); t += ClothTearing.DT }
        return this
    }

    @Test
    fun `in a breeze the flag flies whole`() {
        val flag = ClothTearing(ClothTearing.BREEZE).runTo(14.0)
        assertEquals(0, flag.tornEdges)
        assertEquals(1.0, flag.remaining())
        assertEquals(flag.fullSurface.triangles.size, flag.surface.triangles.size)
    }

    @Test
    fun `a gale tears the flag off its heading, the torn part leaves the cloth and the wind, and the piece lands and sleeps`() {
        val flag = ClothTearing(ClothTearing.GALE).runTo(26.0)
        assertTrue(flag.tornEdges > 20, "torn ${flag.tornEdges}")
        // Only a strip by the hoist - its heading, a column or so more - is left on the pole.
        assertTrue(flag.remaining() in 2.0 / ClothTearing.COLS..4.0 / ClothTearing.COLS, "remaining ${flag.remaining()}")
        assertTrue(flag.loose.size > 0.8 * ClothTearing.ROWS * ClothTearing.COLS)
        assertTrue(flag.surface.triangles.size < flag.fullSurface.triangles.size)
        val landed = flag.loose.filter { flag.store.position(it).y < 0.1 }
        assertTrue(landed.size > 0.9 * flag.loose.size, "${landed.size} of ${flag.loose.size} on the ground")
        val asleep = flag.loose.count { flag.store.isAsleep(it) }
        assertTrue(asleep > 0.9 * flag.loose.size, "$asleep of ${flag.loose.size} asleep")
        val downwind = flag.loose.map { flag.store.position(it).x }.average()
        assertTrue(downwind in 12.0..ClothTearing.FAR, "landed $downwind m downwind")
        assertEquals(0, flag.blownAway)
    }

    @Test
    fun `a storm blows the torn flag past the far line, where its vertices are destroyed and nothing dangles`() {
        val flag = ClothTearing(ClothTearing.STORM, ClothTearing.TEAR_STRAIN).runTo(16.0)
        assertTrue(flag.blownAway > 0.8 * ClothTearing.ROWS * ClothTearing.COLS, "blown away ${flag.blownAway}")
        assertTrue(flag.surface.triangles.all { t -> listOf(t.a, t.b, t.c).all { flag.store.contains(it) } })
        assertTrue(flag.structural.activeConnections().all { (a, b) -> flag.store.contains(a) && flag.store.contains(b) })
    }

    @Test
    fun `a strong cloth holds in a gale`() {
        val flag = ClothTearing(ClothTearing.GALE, ClothTearing.STRONG).runTo(14.0)
        assertEquals(0, flag.tornEdges)
    }

    @Test
    fun `the thread pool changes nothing`() {
        val one = ClothTearing(ClothTearing.GALE, ClothTearing.WORN, integrator = Integrator()).runTo(7.0)
        val many = ClothTearing(ClothTearing.GALE, ClothTearing.WORN).runTo(7.0)
        assertTrue(one.tornEdges > 0)
        assertEquals(one.tornEdges, many.tornEdges)
        assertEquals(one.loose, many.loose)
        for (id in one.store.liveIds()) assertEquals(one.store.position(id), many.store.position(id))
    }
}
