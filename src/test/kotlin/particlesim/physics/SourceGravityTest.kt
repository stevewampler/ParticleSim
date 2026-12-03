package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [SourceGravity]: softened pulls from sources on test particles, nothing back. */
class SourceGravityTest {
    private fun applied(store: ParticleStore, groups: Groups, force: Force, chunkCount: Int = 1): ChunkAccumulator {
        val total = ChunkAccumulator(store.capacity)
        for (c in 0 until chunkCount) {
            val chunk = ChunkAccumulator(store.capacity)
            force.accumulate(store, groups, 0.0, chunk, c, chunkCount)
            chunk.addInto(total)
        }
        return total
    }

    @Test
    fun `each target feels g Ms Mt over softened distance squared from each source, sources feel nothing`() {
        val store = ParticleStore(); val groups = Groups()
        val s1 = store.create(position = Vector3(0.0, 0.0, 0.0), mass = ScalarExpr.of(100.0))
        val s2 = store.create(position = Vector3(0.0, 6.0, 0.0), mass = ScalarExpr.of(50.0))
        val star = store.create(position = Vector3(3.0, 0.0, 0.0), mass = ScalarExpr.of(2.0))
        groups.add("cores", s1); groups.add("cores", s2); groups.add("stars", star)
        val g = 1.5; val eps = 0.5
        val total = applied(store, groups, SourceGravity("cores", "stars", g, eps))

        fun pull(source: Vector3, mass: Double): Vector3 {
            val d = source - Vector3(3.0, 0.0, 0.0)
            return d * (g * mass * 2.0 / (d.lengthSquared() + eps * eps).pow(1.5))
        }
        val expected = pull(Vector3.ZERO, 100.0) + pull(Vector3(0.0, 6.0, 0.0), 50.0)
        assertTrue((total.at(store.slotOf(star)) - expected).length() < 1e-12 * expected.length(), "${total.at(store.slotOf(star))} vs $expected")
        assertEquals(Vector3.ZERO, total.at(store.slotOf(s1)))
        assertEquals(Vector3.ZERO, total.at(store.slotOf(s2)))
    }

    @Test
    fun `a star holds a circular orbit at the softened circular speed`() {
        val store = ParticleStore(); val groups = Groups()
        val m = 250.0; val eps = 1.0; val r = 6.0
        val core = store.create(position = Vector3.ZERO, mass = ScalarExpr.of(m))
        val v = sqrt(m * r * r / (r * r + eps * eps).pow(1.5))
        val star = store.create(position = Vector3(r, 0.0, 0.0), velocity = Vector3(0.0, 0.0, v), mass = ScalarExpr.of(1.0))
        groups.add("cores", core); groups.add("stars", star)
        val force = SourceGravity("cores", "stars", 1.0, eps)
        val integrator = Integrator()
        val dt = 1e-3
        val period = 2 * PI * r / v
        var t = 0.0; var lo = r; var hi = r
        repeat((5 * period / dt).toInt()) {
            integrator.step(store, groups, listOf(force), emptyList(), t, dt); t += dt
            val d = store.position(star).length()
            lo = minOf(lo, d); hi = maxOf(hi, d)
        }
        assertTrue(abs(lo - r) / r < 0.01 && abs(hi - r) / r < 0.01, "radius wandered $lo..$hi")
        assertEquals(Vector3.ZERO, store.position(core), "the core feels nothing from the star")
    }

    @Test
    fun `the same on one chunk or several, on a thread pool, and nothing while disabled`() {
        fun run(chunks: Int, pool: Boolean): List<Vector3> {
            val store = ParticleStore(); val groups = Groups()
            groups.add("cores", store.create(position = Vector3(-5.0, 0.0, 0.0), mass = ScalarExpr.of(200.0)))
            groups.add("cores", store.create(position = Vector3(5.0, 1.0, 0.0), mass = ScalarExpr.of(150.0)))
            val stars = (0 until 40).map { i ->
                store.create(position = Vector3(i * 0.37 - 7.0, (i % 5) * 0.8, (i % 3) * 1.1), velocity = Vector3(0.0, 0.0, 3.0), mass = ScalarExpr.of(1.0))
            }
            stars.forEach { groups.add("stars", it) }
            val executor = if (pool) Executors.newFixedThreadPool(3) else null
            val integrator = Integrator(chunkCount = chunks, executor = executor)
            val force = SourceGravity("cores", "stars", 1.0, 0.5)
            var t = 0.0
            repeat(500) { integrator.step(store, groups, listOf(force), emptyList(), t, 1e-3); t += 1e-3 }
            executor?.shutdown()
            return stars.map { store.position(it) }
        }
        val one = run(1, false)
        assertEquals(one, run(4, false))
        assertEquals(one, run(4, true))

        val store = ParticleStore(); val groups = Groups()
        groups.add("cores", store.create(position = Vector3.ZERO, mass = ScalarExpr.of(10.0)))
        val star = store.create(position = Vector3(1.0, 0.0, 0.0), mass = ScalarExpr.of(1.0))
        groups.add("stars", star)
        groups.setEnabled("stars", false)
        assertEquals(Vector3.ZERO, applied(store, groups, SourceGravity("cores", "stars", 1.0, 0.1)).at(store.slotOf(star)))
    }
}
