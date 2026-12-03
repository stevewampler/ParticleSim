package particlesim.examples

import particlesim.physics.Integrator
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [GalaxyCollision]: the cores' parabola, intact discs until the passage, tails only prograde. */
class GalaxyCollisionTest {
    private fun run(galaxy: GalaxyCollision, until: Double, each: (Double) -> Unit = {}) {
        val integrator = Integrator()
        var t = 0.0
        while (t < until - 1e-9) {
            integrator.step(galaxy.store, galaxy.groups, galaxy.forces, emptyList(), t, GalaxyCollision.DT)
            t += GalaxyCollision.DT
            each(t)
        }
    }

    /** Stars of [stars] more than 2 disc radii from both cores - torn out into tails. */
    private fun torn(g: GalaxyCollision, stars: List<Int>): Int {
        val a = g.store.position(g.coreA); val b = g.store.position(g.coreB)
        return stars.count { val p = g.store.position(it); (p - a).length() > 2 * GalaxyCollision.DISC_OUTER && (p - b).length() > 2 * GalaxyCollision.DISC_OUTER }
    }

    @Test
    fun `the cores pass at the pericentre when Barker's equation says, and each disc starts circular and intact`() {
        val g = GalaxyCollision(starsPerGalaxy = 200)
        for (id in g.starsA) {
            val r = (g.store.position(id) - g.store.position(g.coreA)).length()
            assertTrue(r in GalaxyCollision.DISC_INNER - 1e-9..GalaxyCollision.DISC_OUTER + 1e-9)
            val v = (g.store.velocity(id) - g.store.velocity(g.coreA)).length()
            assertEquals(GalaxyCollision.circularSpeed(r), v, 1e-9)
        }
        var closest = Double.MAX_VALUE; var at = 0.0
        var intactAt8 = -1
        run(g, 20.0) { t ->
            val d = g.coreSeparation()
            if (d < closest) { closest = d; at = t }
            if (abs(t - 8.0) < GalaxyCollision.DT / 2) {
                intactAt8 = g.starsA.count { (g.store.position(it) - g.store.position(g.coreA)).length() <= 1.1 * GalaxyCollision.DISC_OUTER }
            }
        }
        assertEquals(GalaxyCollision.PERICENTRE, closest, 0.2)
        assertEquals(GalaxyCollision.timeToPericentre(), at, 0.1)
        assertEquals(g.starsA.size, intactAt8, "before the passage every star is still in its disc")
    }

    @Test
    fun `a prograde passage tears long tails out of the disc and a retrograde one doesn't`() {
        val prograde = GalaxyCollision(starsPerGalaxy = 600, spin = GalaxyCollision.Spin.PROGRADE)
        val retrograde = GalaxyCollision(starsPerGalaxy = 600, spin = GalaxyCollision.Spin.RETROGRADE)
        run(prograde, 35.0); run(retrograde, 35.0)
        val pro = torn(prograde, prograde.starsA)
        val retro = torn(retrograde, retrograde.starsA)
        assertTrue(pro > 60, "prograde: $pro of 600 torn out")
        assertTrue(retro < 10, "retrograde: $retro of 600 torn out")
        // The second galaxy is the same in both runs.
        assertEquals(torn(prograde, prograde.starsB), torn(retrograde, retrograde.starsB))
    }

    @Test
    fun `reset puts everything back exactly, with the other spin if asked`() {
        val g = GalaxyCollision(starsPerGalaxy = 100)
        val start = (g.starsA + g.starsB + g.coreA + g.coreB).map { g.store.position(it) to g.store.velocity(it) }
        run(g, 3.0)
        g.reset(GalaxyCollision.Spin.RETROGRADE)
        assertEquals(GalaxyCollision.Spin.RETROGRADE, g.spin)
        g.reset(GalaxyCollision.Spin.PROGRADE)
        assertEquals(start, (g.starsA + g.starsB + g.coreA + g.coreB).map { g.store.position(it) to g.store.velocity(it) })
    }
}
