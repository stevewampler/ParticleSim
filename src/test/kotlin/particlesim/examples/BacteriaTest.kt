package particlesim.examples

import particlesim.core.Vector3
import particlesim.physics.Integrator
import kotlin.math.exp
import kotlin.math.ln
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [Bacteria]: Monod growth, division, starvation, predation, mass kept, and the same on any thread count. */
class BacteriaTest {
    private fun empty(feeding: Boolean = false) = Bacteria(grazers = 0, hunters = 0, feeding = feeding)

    private fun Bacteria.runFor(minutes: Double, each: () -> Unit = {}) {
        val end = time + minutes
        while (time < end - 1e-9) { step(); each() }
    }

    @Test
    fun `a lone grazer grows at the Monod rate for the nutrient under it, less its upkeep`() {
        val c = empty()
        val id = c.addCell(Bacteria.Kind.GRAZER, Vector3(0.0, 0.0, 0.0), 1.0)
        val n = Bacteria.INITIAL_NUTRIENT
        val rate = Bacteria.GRAZER_GROWTH * n / (Bacteria.MONOD_K + n) - Bacteria.GRAZER_UPKEEP
        c.runFor(15.0)
        assertEquals(exp(rate * 15.0), c.massOf(id), 0.01 * exp(rate * 15.0))
        // With the nutrient this plentiful its doubling time is near ln 2 / μ.
        assertTrue(ln(2.0) / rate in 20.0..30.0)
    }

    @Test
    fun `a grown cell divides into two halves side by side, keeping its mass`() {
        val c = empty()
        val id = c.addCell(Bacteria.Kind.GRAZER, Vector3(10.0, 0.0, -5.0), 1.9999)
        val before = c.totalMass()
        c.runFor(1.0)
        assertEquals(1, c.divisions)
        val cells = c.cells()
        assertEquals(2, cells.size)
        assertEquals(c.massOf(cells[0]), c.massOf(cells[1]), 1e-3, "halves (each has grown a step or two since)")
        val apart = (c.store.position(cells[0]) - c.store.position(cells[1])).length()
        assertTrue(apart > 1.5 * Bacteria.radiusOf(1.0), "side by side: $apart µm apart")
        assertEquals(before, c.totalMass(), 1e-9 * before)
        assertTrue(id in cells)
    }

    @Test
    fun `a hunter with nothing to eat shrinks by its upkeep and dies starved at half a newborn, returning its mass to the agar`() {
        val c = empty()
        val id = c.addCell(Bacteria.Kind.HUNTER, Vector3.ZERO, 1.0)
        val before = c.totalMass()
        var diedAt = -1.0
        c.runFor(120.0) { if (diedAt < 0 && !c.store.contains(id)) diedAt = c.time }
        val expected = ln(1.0 / Bacteria.STARVED) / Bacteria.HUNTER_UPKEEP
        assertEquals(expected, diedAt, 2 * Bacteria.DT)
        assertEquals(1, c.starved)
        assertEquals(before, c.totalMass(), 1e-9 * before)
    }

    @Test
    fun `a hunter engulfs a grazer it touches, gaining half its mass and spilling the rest, but not one bigger than itself`() {
        val c = empty()
        val hunter = c.addCell(Bacteria.Kind.HUNTER, Vector3.ZERO, 1.2)
        val prey = c.addCell(Bacteria.Kind.GRAZER, Vector3(Bacteria.radiusOf(1.2) + Bacteria.radiusOf(1.0), 0.0, 0.0), 1.0)
        val big = c.addCell(Bacteria.Kind.GRAZER, Vector3(-40.0, 0.0, 0.0), 1.8)
        val smallHunter = c.addCell(Bacteria.Kind.HUNTER, Vector3(40.0, 0.0, 40.0), 0.7)
        assertTrue(!c.canEat(hunter, big) && c.canEat(hunter, prey) && c.canEat(hunter, smallHunter) && !c.canEat(smallHunter, hunter))
        val before = c.totalMass()
        c.step()
        assertTrue(!c.store.contains(prey), "eaten")
        assertEquals(1, c.eaten)
        val upkeep = 1.2 * Bacteria.HUNTER_UPKEEP * Bacteria.DT
        // The grazer fed (and respired) first, in the same step, before it was caught.
        val n = Bacteria.INITIAL_NUTRIENT
        val preyThen = 1.0 + (Bacteria.GRAZER_GROWTH * n / (Bacteria.MONOD_K + n) - Bacteria.GRAZER_UPKEEP) * Bacteria.DT
        assertEquals(1.2 - upkeep + Bacteria.PREY_EFFICIENCY * preyThen, c.massOf(hunter), 1e-9)
        assertTrue(c.isDigesting(hunter))
        assertEquals(before, c.totalMass(), 1e-9 * before)
    }

    @Test
    fun `closed, cells, nutrient and what's respired add up to the same for hours, through growth, hunting and starving`() {
        val c = Bacteria(grazers = 30, hunters = 8, feeding = false)
        val before = c.totalMass()
        var most = 0
        c.runFor(300.0) { most = maxOf(most, c.cells().size) }
        assertEquals(before, c.totalMass(), 1e-8 * before)
        assertTrue(c.divisions > 50 && c.eaten > 5, "${c.divisions} divisions, ${c.eaten} eaten")
        assertTrue(most > 60, "the culture grew to $most cells")
        assertTrue(c.cells().all { kotlin.math.abs(c.store.position(it).x) < Bacteria.HALF + 1 && kotlin.math.abs(c.store.position(it).z) < Bacteria.HALF + 1 }, "held in the chamber")
    }

    @Test
    fun `fed, the culture keeps going - grazers multiplying, hunters eating them`() {
        val c = Bacteria()
        c.runFor(400.0)
        assertEquals(26, c.drops)
        assertTrue(c.grazers().isNotEmpty(), "grazers survive")
        assertTrue(c.eaten > 30 && c.divisions > 200, "${c.eaten} eaten, ${c.divisions} divisions")
    }

    @Test
    fun `fed, a kind that dies out drifts back in at the edge - but only a kind the culture began with`() {
        val c = Bacteria(grazers = 10, hunters = 1)
        val hunter = c.hunters().single()
        c.runFor(Bacteria.IMMIGRATE_EVERY + Bacteria.DT)
        assertTrue(c.immigrants >= 1 && hunter in c.hunters(), "${c.immigrants} came in")
        val newcomer = c.hunters().first { it != hunter }
        val p = c.store.position(newcomer)
        assertTrue(maxOf(kotlin.math.abs(p.x), kotlin.math.abs(p.z)) > 0.8 * Bacteria.HALF, "at the edge: $p")
        val none = Bacteria(grazers = 10, hunters = 0)
        none.runFor(100.0)
        assertTrue(none.hunters().isEmpty() && none.immigrants == 0)
        val closed = Bacteria(grazers = 10, hunters = 1, feeding = false)
        closed.runFor(100.0)
        assertEquals(0, closed.immigrants)
    }

    @Test
    fun `the thread pool changes nothing`() {
        val pooled = Bacteria(integrator = Integrator(executor = Integrator.sharedPool))
        val single = Bacteria(integrator = Integrator())
        pooled.runFor(60.0); single.runFor(60.0)
        assertEquals(single.cells(), pooled.cells())
        for (id in single.cells()) assertEquals(single.store.position(id), pooled.store.position(id))
        assertEquals(single.totalMass(), pooled.totalMass())
    }
}
