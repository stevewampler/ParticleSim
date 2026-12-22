package particlesim.examples

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [VortexRings]: one ring at Kelvin's speed, two leapfrogging again and again, one spreading on a wall. */
class VortexRingsTest {
    private fun run(rings: VortexRings, seconds: Double, each: () -> Unit = {}) {
        repeat((seconds / VortexRings.DT).toInt()) { rings.step(); each() }
    }

    @Test
    fun `one ring travels at Kelvin's speed with its smoke round it`() {
        val one = VortexRings(VortexRings.Setup.ONE, smokePerRing = 200)
        val x0 = one.centre(0).x
        run(one, 5.0)
        assertEquals(VortexRings.KELVIN_SPEED, (one.centre(0).x - x0) / 5.0, 0.01 * VortexRings.KELVIN_SPEED)
        // The smoke goes with it: still round its core.
        val c = one.centre(0)
        val near = one.smoke[0].count { (one.store.position(it) - c).length() < 2 * VortexRings.RADIUS }
        assertTrue(near > 0.9 * 200, "$near of 200 smoke tracers still with the ring")
    }

    @Test
    fun `two rings leapfrog - each passes through the other in turn, three times in 12 s`() {
        val two = VortexRings(VortexRings.Setup.LEAPFROG, smokePerRing = 0)
        var passes = 0
        var ahead = two.centre(1).x > two.centre(0).x
        run(two, 12.0) {
            val now = two.centre(1).x > two.centre(0).x
            if (now != ahead) {
                passes++
                // The one passing through is the smaller.
                val passer = if (now) 1 else 0
                assertTrue(two.radius(passer) < two.radius(1 - passer), "the ring passing through is the smaller")
            }
            ahead = now
        }
        assertTrue(passes >= 3, "$passes passes")
        assertTrue(two.rings.indices.all { two.radius(it) in 0.15..0.4 }, "both still rings")
    }

    @Test
    fun `a ring reaching a wall slows and spreads along it`() {
        val wall = VortexRings(VortexRings.Setup.WALL, smokePerRing = 0)
        run(wall, 10.0)
        assertTrue(wall.radius(0) > 4 * VortexRings.RADIUS, "spread to ${wall.radius(0)}")
        assertTrue(wall.centre(0).x in (VortexRings.WALL_X - 0.1)..VortexRings.WALL_X, "at the wall: ${wall.centre(0).x}")
    }
}
