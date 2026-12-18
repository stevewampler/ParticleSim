package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [BarnesHutGravity]: the pair sum at θ 0, close to it at θ 0.5, Gauss's law, piled-up particles, any thread count. */
class BarnesHutTest {
    /** A Plummer-like cloud: dense in the middle, thin outside, of mixed masses. */
    private fun cloud(n: Int, seed: Long): Pair<ParticleStore, Groups> {
        val store = ParticleStore(); val groups = Groups()
        val random = java.util.Random(seed)
        repeat(n) {
            // Plummer's radius for mass fraction u, `(u^(-2/3) - 1)^(-1/2)`, cut off at 20.
            val u = random.nextDouble().coerceIn(1e-6, 1 - 1e-9)
            val r = 1 / sqrt(Math.pow(u, -2.0 / 3) - 1)
            val d = Vector3(random.nextGaussian(), random.nextGaussian(), random.nextGaussian())
            store.create(position = d * (minOf(r, 20.0) / d.length()), mass = ScalarExpr.of(0.5 + random.nextDouble())).also { groups.add("b", it) }
        }
        return store to groups
    }

    private fun forces(force: Force, store: ParticleStore, groups: Groups, chunks: Int = 4): Map<Int, Vector3> {
        val acc = Array(chunks) { ChunkAccumulator(store.capacity) }
        for (k in 0 until chunks) force.accumulate(store, groups, 0.0, acc[k], k, chunks)
        val total = ChunkAccumulator(store.capacity)
        for (a in acc) a.addInto(total)
        return groups.membersOf("b").associateWith { total.at(store.slotOf(it)) }
    }

    @Test
    fun `at theta 0 it is the pair sum`() {
        val (store, groups) = cloud(300, 1)
        val exact = forces(NBodyGravity("b", g = 2.0, softening = 0.01), store, groups)
        val tree = forces(BarnesHutGravity("b", g = 2.0, softening = 0.01, theta = 0.0), store, groups)
        for ((id, f) in exact) assertTrue((tree.getValue(id) - f).length() <= 1e-10 * f.length(), "$id: ${tree.getValue(id)} vs $f")
    }

    @Test
    fun `at theta 0_5 forces are within half a percent of the pair sum, and the tree is far less work`() {
        val (store, groups) = cloud(4000, 2)
        val exact = forces(NBodyGravity("b", g = 1.0, softening = 0.01), store, groups)
        val tree = forces(BarnesHutGravity("b", g = 1.0, softening = 0.01, theta = 0.5), store, groups)
        val errors = exact.map { (id, f) -> (tree.getValue(id) - f).length() / f.length() }
        val rms = sqrt(errors.sumOf { it * it } / errors.size)
        assertTrue(rms < 5e-3, "rms error $rms")
        // The worst are near the middle, where the pulls nearly cancel: 99 in 100 within 2%.
        val p99 = errors.sorted()[errors.size * 99 / 100]
        assertTrue(p99 < 0.02, "99th percentile $p99")
        // The particles and cells each force is summed from: fewer than the 4000 particles, and
        // growing far slower - with 8 times the particles, the pair sum is 8 times the work a particle.
        fun touched(store: ParticleStore, groups: Groups): Double {
            val members = groups.membersOf("b").toList()
            val octree = BarnesHutGravity.Octree(store, members)
            return (members.indices step members.size / 100).map { octree.interactions(it, 0.25) }.average()
        }
        val small = touched(store, groups)
        val (bigStore, bigGroups) = cloud(32000, 2)
        val big = touched(bigStore, bigGroups)
        assertTrue(small < 0.4 * 4000, "$small a particle")
        assertTrue(big < 2.5 * small, "$big a particle with 8 times as many, against $small")
    }

    @Test
    fun `a ball of like charges is pushed out as Gauss's law says`() {
        val store = ParticleStore(); val groups = Groups()
        val random = java.util.Random(5)
        repeat(3000) {
            var p: Vector3
            do { p = Vector3(random.nextDouble() * 2 - 1, random.nextDouble() * 2 - 1, random.nextDouble() * 2 - 1) } while (p.length() > 1)
            store.create(position = p, mass = ScalarExpr.of(1.0)).also { groups.add("b", it) }
        }
        val f = forces(BarnesHutGravity("b", g = -1.0, softening = 1e-3), store, groups)
        val radii = groups.membersOf("b").map { store.position(it).length() }.sorted()
        val ratios = groups.membersOf("b").filter { store.position(it).length() > 0.5 }.map { id ->
            val p = store.position(id); val r = p.length()
            val inside = radii.binarySearch(r).let { if (it < 0) -it - 1 else it }
            f.getValue(id).dot(p * (1 / r)) / (inside / (r * r))
        }
        assertEquals(1.0, ratios.average(), 0.03)
    }

    @Test
    fun `particles piled on one spot don't send the tree down forever`() {
        val store = ParticleStore(); val groups = Groups()
        repeat(50) { store.create(position = Vector3(1.0, 1.0, 1.0), mass = ScalarExpr.of(1.0)).also { groups.add("b", it) } }
        val far = store.create(position = Vector3(5.0, 1.0, 1.0), mass = ScalarExpr.of(1.0)).also { groups.add("b", it) }
        val f = forces(BarnesHutGravity("b", g = 1.0, softening = 1e-9), store, groups)
        // The pile pulls the far one with 50 times one's pull; on top of each other, they don't pull each other.
        assertEquals(-50.0 / 16, f.getValue(far).x, 1e-9)
        for (id in groups.membersOf("b")) if (id != far) assertEquals(1.0 / 16, f.getValue(id).x, 1e-9)
    }

    @Test
    fun `the same on any thread count, and theta is live-editable`() {
        val force = BarnesHutGravity("b", g = -1.0, softening = 0.01, name = "repulsion")
        val (a, ga) = cloud(1000, 3); val (b, gb) = cloud(1000, 3)
        repeat(5) {
            Integrator(chunkCount = 1).step(a, ga, listOf(force), emptyList(), 0.0, 1e-3)
            Integrator(executor = Integrator.sharedPool).step(b, gb, listOf(force), emptyList(), 0.0, 1e-3)
        }
        for (id in ga.membersOf("b")) assertEquals(a.position(id), b.position(id))
        assertEquals(FieldValue.Scalar(0.5), force.editableFields()["theta"])
        assertTrue(force.setField("theta", FieldValue.Scalar(0.8)))
        assertEquals(FieldValue.Scalar(0.8), force.editableFields()["theta"])
        assertFalse(force.setField("theta", FieldValue.Vector(Vector3.ZERO)))
    }
}
