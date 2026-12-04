package particlesim.examples

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.physics.ChunkAccumulator
import particlesim.physics.Integrator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** [GroundMotion], [GroundMotionConstraint], [GroundRelativeDamping] and the [Earthquake]. */
class EarthquakeTest {
    @Test
    fun `ground motion is still before and after, peaks at the acceleration asked for, and is seeded`() {
        val m = GroundMotion(3.0, seed = 5, start = 2.0)
        assertEquals(0.0, m.displacement(1.9))
        assertEquals(0.0, m.displacement(m.end + 0.1))
        var peak = 0.0; var t = 2.0
        while (t < m.end) { peak = maxOf(peak, abs(m.acceleration(t))); t += GroundMotion.SAMPLE_STEP }
        assertEquals(3.0, peak, 1e-9)
        assertEquals(m.displacement(6.0), GroundMotion(3.0, seed = 5, start = 2.0).displacement(6.0))
        assertNotEquals(m.displacement(6.0), GroundMotion(3.0, seed = 6, start = 2.0).displacement(6.0))
        // Strong shaking but not runaway ground: well under a metre either way.
        t = 2.0; var reach = 0.0
        while (t < m.end) { reach = maxOf(reach, abs(m.displacement(t))); t += 0.01 }
        assertTrue(reach in 0.01..0.5, "ground moves $reach m")
    }

    @Test
    fun `driven bases follow the ground and move at its finite-difference velocity`() {
        val store = ParticleStore(); val groups = Groups()
        val a = store.create(position = Vector3(1.0, 0.0, 2.0)); groups.add("bases", a)
        val m = GroundMotion(5.0, start = 0.0)
        val dt = 1e-3
        val c = GroundMotionConstraint("bases", store, groups, m, dt)
        c.applyPosition(store, groups, 3.0)
        assertEquals(Vector3(1.0 + m.displacement(3.0 + dt), 0.0, 2.0), store.position(a))
        assertEquals((m.displacement(3.0 + dt) - m.displacement(3.0)) / dt, store.velocity(a).x, 1e-12)
        assertEquals(setOf(a), c.pinnedIds(groups))
    }

    @Test
    fun `sway damping pulls each particle toward the ground's velocity in proportion to its mass`() {
        val store = ParticleStore(); val groups = Groups()
        val a = store.create(position = Vector3.ZERO, velocity = Vector3(2.0, -1.0, 0.5), mass = ScalarExpr.of(3.0)); groups.add("frame", a)
        val b = store.create(position = Vector3(1.0, 1.0, 1.0), velocity = Vector3(0.5, 0.0, 0.0), mass = ScalarExpr.of(10.0)); groups.add("frame", b)
        val force = GroundRelativeDamping("frame", 0.8, { 0.5 })
        val total = ChunkAccumulator(store.capacity)
        for (c in 0 until 2) { val ch = ChunkAccumulator(store.capacity); force.accumulate(store, groups, 0.0, ch, c, 2); ch.addInto(total) }
        assertEquals(Vector3(1.5, -1.0, 0.5) * (-0.8 * 3.0), total.at(store.slotOf(a)))
        assertEquals(Vector3.ZERO, total.at(store.slotOf(b)), "moving with the ground: no force")
        groups.setEnabled("frame", false)
        val off = ChunkAccumulator(store.capacity); force.accumulate(store, groups, 0.0, off, 0, 1)
        assertEquals(Vector3.ZERO, off.at(store.slotOf(a)))
    }

    @Test
    fun `plucked, the frame sways at 0_70 s damped 5 percent`() {
        val q = Earthquake(peakAcceleration = 0.0, weakStorey = false)
        var t = 0.0
        while (t < 3.9) { q.step(t); t += Earthquake.DT }
        for (id in q.frame.frameNodes) q.store.setVelocity(id, Vector3(0.2 * q.store.position(id).y / 36.0, 0.0, 0.0))
        val xs = ArrayList<Pair<Double, Double>>()
        val t0 = t
        while (t < t0 + 4.0) { q.step(t); t += Earthquake.DT; xs += t to q.drift(t) }
        val peaks = (1 until xs.size - 1).filter { xs[it].second > xs[it - 1].second && xs[it].second >= xs[it + 1].second && xs[it].second > 0 }.map { xs[it] }
        val period = (peaks[3].first - peaks[0].first) / 3
        val zeta = ln(peaks[0].second / peaks[3].second) / (3 * 2 * PI)
        assertEquals(0.70, period, 0.02)
        assertEquals(0.05, zeta, 0.005)
    }

    private fun quake(pga: Double, weak: Boolean, until: Double = 22.0, integrator: Integrator = Integrator()): Earthquake {
        val q = Earthquake(pga, weak, integrator = integrator)
        var t = 0.0
        while (t < until) { q.step(t); t += Earthquake.DT }
        return q
    }

    @Test
    fun `it yields where it's weakest`() {
        assertTrue(quake(0.1, weak = false).damageByStorey().all { it == 0 }, "a regular frame stays elastic at 0.1 g")
        val weak = quake(0.1, weak = true).damageByStorey()
        assertTrue(weak[0] > 0 && weak.drop(1).all { it == 0 }, "a weak ground storey yields, and only there: ${weak.toList()}")
        val moderate = quake(Earthquake.MODERATE, weak = true).damageByStorey()
        assertTrue(moderate[0] > moderate.drop(1).sum(), "mostly in the weak storey at 0.3 g: ${moderate.toList()}")
    }

    @Test
    fun `a severe quake brings down the weak-storey building and not the regular one`() {
        val regular = quake(Earthquake.SEVERE, weak = false)
        assertTrue(regular.frame.roofHeight() > 35.0 && !regular.frame.truss.hasTorn, "regular roof at ${regular.frame.roofHeight()} m")
        val weak = quake(Earthquake.SEVERE, weak = true)
        assertTrue(weak.frame.roofHeight() < 30.0, "weak-storey roof at ${weak.frame.roofHeight()} m")
        assertTrue(weak.frame.frameNodes.all { weak.store.position(it).y > -0.01 }, "nothing through the ground")
    }

    @Test
    fun `the same on one thread or a pool, through yielding`() {
        fun positions(pool: Boolean): List<Vector3> {
            val q = quake(Earthquake.MODERATE, weak = true, until = 8.0, integrator = Integrator(chunkCount = 4, executor = if (pool) Integrator.sharedPool else null))
            return q.frame.frameNodes.map { q.store.position(it) }
        }
        assertEquals(positions(false), positions(true))
    }
}
