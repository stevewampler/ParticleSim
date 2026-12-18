package particlesim.examples

import particlesim.core.Vector3
import particlesim.physics.Integrator
import kotlin.math.exp
import kotlin.math.ln
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [Bacteria]: Monod growth with a lag, division into colonies, starvation and cysts, predation, mass kept, and the same on any thread count. */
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
    fun `starving hunters shrink by their upkeep, some encyst and wait, the rest die at half a newborn, returning their mass`() {
        val c = empty()
        // Forty hunters, each beyond the others' reach.
        val hunters = (0 until 40).map { k -> c.addCell(Bacteria.Kind.HUNTER, Vector3(-90.0 + 30.0 * (k % 7), 0.0, -90.0 + 30.0 * (k / 7)), 1.0) }
        val before = c.totalMass()
        val diedAt = HashMap<Int, Double>()
        c.runFor(120.0) { for (h in hunters) if (h !in diedAt && !c.store.contains(h)) diedAt[h] = c.time }
        // They wander, and a cyst woken by a starving hunter in reach may eat it; the rest starve together.
        val expected = ln(1.0 / Bacteria.STARVED) / Bacteria.HUNTER_UPKEEP
        assertEquals(expected, diedAt.values.max(), 2 * Bacteria.DT)
        assertEquals(c.starved, diedAt.values.count { kotlin.math.abs(it - expected) < 2 * Bacteria.DT })
        assertTrue(c.starved >= 20, "${c.starved} starved")
        val cysts = hunters.filter { c.store.contains(it) }
        assertEquals(40, cysts.size + c.starved + c.eaten)
        assertTrue(cysts.size in 3..16, "${cysts.size} of 40 encysted (a fifth, by chance)")
        // A cyst respires a tenth as fast: those that went dormant at 0.9 and haven't eaten since.
        val encysted = ln(1.0 / Bacteria.DORMANT_AT) / Bacteria.HUNTER_UPKEEP
        val m = Bacteria.DORMANT_AT * exp(-Bacteria.DORMANT_UPKEEP * (120.0 - encysted))
        val untouched = cysts.filter { c.isDormant(it) && c.massOf(it) < 0.9 }
        assertTrue(untouched.isNotEmpty())
        for (h in untouched) assertEquals(m, c.massOf(h), 0.01)
        assertEquals(before, c.totalMass(), 1e-9 * before)
        // Prey in reach wakes a cyst, and it hunts.
        val cyst = untouched.first()
        val p = c.store.position(cyst)
        val prey = c.addCell(Bacteria.Kind.GRAZER, p + Vector3(6.0, 0.0, 0.0), 0.7)
        c.runFor(10.0)
        assertTrue(!c.isDormant(cyst), "woken")
        assertTrue(!c.store.contains(prey), "and fed")
    }

    @Test
    fun `cells from an old culture lag before they grow at their best`() {
        val c = empty()
        val old = c.addCell(Bacteria.Kind.GRAZER, Vector3(-30.0, 0.0, 0.0), 1.0, Bacteria.INOCULUM_READY)
        val fresh = c.addCell(Bacteria.Kind.GRAZER, Vector3(30.0, 0.0, 0.0), 1.0)
        // Baranyi: q grows at the best rate, so it grows at q / (1 + q) of its best - an eighth at
        // first, about half after its hour's lag.
        assertEquals(1 / exp(Bacteria.GRAZER_GROWTH * 60.0), c.readiness(old), 1e-9)
        assertEquals(1.0, c.readiness(fresh))
        c.runFor(20.0)
        assertTrue(c.massOf(old) - 1.0 < 0.3 * (c.massOf(fresh) - 1.0), "old ${c.massOf(old)}, fresh ${c.massOf(fresh)}")
        c.runFor(40.0)
        val q = Bacteria.INOCULUM_READY * exp(Bacteria.GRAZER_GROWTH * 60.0)
        assertEquals(q / (1 + q), c.readiness(old), 1e-3)
    }

    @Test
    fun `a grazer's daughter stays stuck to it, and the pair doesn't glide`() {
        val c = empty()
        val mother = c.addCell(Bacteria.Kind.GRAZER, Vector3(10.0, 0.0, 10.0), 1.9999)
        c.runFor(1.0)
        assertEquals(1, c.bonds().size)
        val (a, b) = c.bonds().single()
        assertTrue(mother == a || mother == b)
        val start = (c.store.position(a) + c.store.position(b)) * 0.5
        c.runFor(20.0)
        assertEquals(1, c.bonds().size, "still stuck")
        val gap = (c.store.position(b) - c.store.position(a)).length() - (c.store.radius(a) ?: 0.0) - (c.store.radius(b) ?: 0.0)
        assertTrue(gap < Bacteria.BOND_BREAK, "touching: $gap")
        val moved = ((c.store.position(a) + c.store.position(b)) * 0.5 - start).length()
        assertTrue(moved < 1.0, "stayed put: $moved µm (a gliding cell covers 40)")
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
        c.runFor(900.0)
        assertTrue(c.drops >= 59, "${c.drops} drops")
        assertTrue(c.grazers().isNotEmpty(), "grazers survive")
        assertTrue(c.eaten > 300 && c.divisions > 1000, "${c.eaten} eaten, ${c.divisions} divisions")
    }

    @Test
    fun `closed, both kinds outlast a hunter wave - the hunters as cysts - and the grazers grow in colonies`() {
        val c = Bacteria(feeding = false)
        var biggestColony = 0
        c.runFor(900.0) {
            if (c.time % 30.0 < Bacteria.DT) {
                val parent = HashMap<Int, Int>()
                fun find(x: Int): Int { var y = x; while (parent[y] != null && parent[y] != y) y = parent.getValue(y); return y }
                for ((a, b) in c.bonds()) { val ra = find(a); val rb = find(b); if (ra != rb) parent[ra] = rb }
                biggestColony = maxOf(biggestColony, c.grazers().groupBy { find(it) }.values.maxOfOrNull { it.size } ?: 0)
            }
        }
        assertTrue(c.grazers().isNotEmpty() && c.hunters().isNotEmpty(), "${c.grazers().size} grazers, ${c.hunters().size} hunters")
        assertTrue(c.hunters().any { c.isDormant(it) })
        assertTrue(biggestColony >= 8, "colonies of up to $biggestColony")
        assertEquals(0, c.immigrants)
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
