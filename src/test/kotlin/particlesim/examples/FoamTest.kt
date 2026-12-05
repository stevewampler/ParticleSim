package particlesim.examples

import particlesim.core.Vector3
import particlesim.physics.Integrator
import kotlin.math.PI
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [Foam]: bubbles rise at their terminal speed, float, swap gas through films, and the foam ages away. */
class FoamTest {
    private fun Foam.run(from: Double, seconds: Double): Double { var t = from; while (t < from + seconds - 1e-9) { step(t); t += Foam.DT }; return t }

    @Test
    fun `the film between two equal bubbles is the circle where they overlap`() {
        val r = 0.003; val d = 0.004
        assertEquals(PI * (r * r - d * d / 4), Foam.contactArea(r, r, d), 1e-15)
        assertEquals(0.0, Foam.contactArea(r, r, 2 * r))
    }

    @Test
    fun `a lone bubble rises at its terminal speed, then floats with its buoyancy balancing its film's weight`() {
        val foam = Foam(rate = 0.0)
        val r = 0.003
        val id = foam.addBubble(Vector3(0.0, 0.008, 0.0), Vector3.ZERO, r)
        var t = foam.run(0.0, 0.1)
        val terminal = sqrt(8 * r * particlesim.examples.STANDARD_GRAVITY / (3 * Foam.DRAG_COEFFICIENT))
        assertEquals(terminal, foam.store.velocity(id).y, 0.05 * terminal)
        t = foam.run(t, 2.0)
        assertTrue(foam.store.velocity(id).length() < 1e-3)
        val phi = Foam.LIQUID_FRACTION
        assertEquals(phi / (1 + phi), foam.submerged(id), 0.01)
    }

    @Test
    fun `gas goes from the smaller of two touching bubbles to the larger, none lost under water`() {
        val foam = Foam(rate = 0.0)
        val small = foam.addBubble(Vector3(0.0, 0.03, 0.0), Vector3.ZERO, 0.002)
        val large = foam.addBubble(Vector3(0.0045, 0.03, 0.0), Vector3.ZERO, 0.004)
        val total = foam.totalVolume()
        foam.run(0.0, 0.01)
        assertTrue(foam.radius(small) < 0.002 && foam.radius(large) > 0.004)
        assertEquals(total, foam.totalVolume(), 1e-9 * total)
    }

    @Test
    fun `blown foam piles up, then coarsens, merges and pops away, faster with weak soap`() {
        fun life(strong: Boolean): Foam {
            val foam = Foam(strongSoap = strong)
            foam.run(0.0, 50.0)
            return foam
        }
        val strong = life(true)
        val weak = life(false)
        assertEquals(500, strong.blown)
        assertTrue(strong.merged > 50 && strong.popped > 20, "merged ${strong.merged}, popped ${strong.popped}")
        assertTrue(strong.bubbles().isNotEmpty() && strong.foamHeight() > 0.01, "a head of foam left: ${strong.foamHeight()}")
        assertTrue(weak.bubbles().size < strong.bubbles().size / 2, "weak ${weak.bubbles().size} vs strong ${strong.bubbles().size}")
        // Coarsened: the bubbles left are bigger than the blown ones on average.
        assertTrue(strong.bubbles().map { strong.radius(it) }.average() > (Foam.MIN_BLOWN + Foam.MAX_BLOWN) / 2)
        // All in the glass, none sunk.
        for (id in strong.bubbles()) {
            val p = strong.store.position(id)
            assertTrue(kotlin.math.hypot(p.x, p.z) < Foam.GLASS_RADIUS + 0.002 && p.y > Foam.LEVEL - 0.01)
        }
    }

    @Test
    fun `the thread pool changes nothing`() {
        val pooled = Foam()
        val single = Foam(integrator = Integrator())
        pooled.run(0.0, 6.0); single.run(0.0, 6.0)
        assertEquals(single.bubbles(), pooled.bubbles())
        for (id in single.bubbles()) assertEquals(single.store.position(id), pooled.store.position(id))
        assertEquals(single.merged, pooled.merged)
    }
}
