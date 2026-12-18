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
        val phi = foam.liquidFraction(id)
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
        // Coarsened: merged bubbles far bigger than any blown (the mean falls, as those open to the air lose gas).
        assertTrue(strong.bubbles().maxOf { strong.radius(it) } > 1.5 * Foam.MAX_BLOWN)
        // All in the glass, none sunk.
        for (id in strong.bubbles()) {
            val p = strong.store.position(id)
            assertTrue(kotlin.math.hypot(p.x, p.z) < Foam.GLASS_RADIUS + 0.002 && p.y > Foam.LEVEL - 0.01)
        }
    }

    @Test
    fun `a drained foam holds the liquid its Plateau borders' suction can lift, and its top dries out`() {
        // φ = 0.33 (γ / ρ g h R)²: 1 cm up, 3 mm bubbles.
        val x = Foam.SURFACE_TENSION / (Foam.WATER_DENSITY * STANDARD_GRAVITY * 0.01 * 0.003)
        assertEquals(0.33 * x * x, Foam.drained(0.01, 0.003), 1e-12)
        assertEquals(Foam.WET, Foam.drained(0.0, 0.003))
        assertEquals(Foam.WET, Foam.drained(1e-4, 0.003)) // capped near the water
        // After blowing a head of foam: wet at the bottom, dry on top.
        val foam = Foam()
        foam.run(0.0, 20.0)
        val above = foam.bubbles().filter { foam.submerged(it) < 0.5 }.sortedBy { foam.store.position(it).y }
        val bottom = above.take(above.size / 5).map { foam.liquidFraction(it) }.average()
        val top = above.takeLast(above.size / 5).map { foam.liquidFraction(it) }.average()
        assertTrue(top < 0.3 * bottom, "top $top, bottom $bottom")
        assertTrue(top < Foam.LIQUID_FRACTION, "top $top")
    }

    @Test
    fun `a popping bubble throws droplets of its cap's liquid, which fly up and come down`() {
        val foam = Foam(rate = 0.0)
        val r = 0.003
        val id = foam.addBubble(Vector3(0.0, Foam.LEVEL, 0.0), Vector3.ZERO, r)
        var t = 0.0
        var last = r // its radius as it popped: it loses gas to the air while it waits
        while (foam.popped == 0 && t < 120.0) { last = foam.radius(id); t = foam.run(t, Foam.DT) }
        assertEquals(1, foam.popped)
        val drops = foam.drops()
        assertEquals((last * 1000 * Foam.DROPS_PER_MM).toInt(), drops.size)
        // Their liquid is the cap's film: half the bubble's area, FILM_THICKNESS thick.
        val mass = drops.sumOf { foam.store.mass(it) }
        assertEquals(Foam.WATER_DENSITY * 2 * PI * last * last * Foam.FILM_THICKNESS, mass, 1e-3 * mass)
        assertTrue(drops.all { foam.store.velocity(it).y > 0 }, "thrown upward")
        var highest = 0.0
        val end = t + 2.0
        while (t < end) { t = foam.run(t, Foam.DT); for (d in foam.drops()) highest = maxOf(highest, foam.store.position(d).y) }
        assertTrue(highest > Foam.LEVEL + 0.01, "flew up: $highest")
        assertTrue(foam.drops().isEmpty(), "all down within 2 s: ${foam.drops().size} left")
        assertEquals(drops.size, foam.droplets)
    }

    @Test
    fun `the thread pool changes nothing`() {
        val pooled = Foam()
        val single = Foam(integrator = Integrator())
        pooled.run(0.0, 6.0); single.run(0.0, 6.0)
        assertEquals(single.bubbles(), pooled.bubbles())
        for (id in single.bubbles()) assertEquals(single.store.position(id), pooled.store.position(id))
        assertEquals(single.merged, pooled.merged)
        assertEquals(single.droplets, pooled.droplets)
    }
}
