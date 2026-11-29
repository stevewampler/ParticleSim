package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** §5.2's [Buoyancy] and [CurlNoiseTurbulence], each in isolation. */
class TurbulenceTest {
    private fun forceOn(store: ParticleStore, groups: Groups, force: Force, id: Int, t: Double): Vector3 {
        val chunk = ChunkAccumulator(store.capacity)
        for (i in 0 until 3) force.accumulate(store, groups, t, chunk, i, 3)
        return chunk.at(store.slotOf(id))
    }

    @Test
    fun `buoyancy pushes up with mass times its acceleration, fading with age`() {
        val store = ParticleStore()
        val groups = Groups()
        val fresh = store.create(position = Vector3.ZERO, mass = ScalarExpr.of(2.0), spawnTime = 10.0).also { groups.add("smoke", it) }
        val old = store.create(position = Vector3.ZERO, mass = ScalarExpr.of(2.0), spawnTime = 2.0).also { groups.add("smoke", it) }
        val lift = Buoyancy("smoke", acceleration = 1.5, decaySeconds = 4.0)
        assertEquals(Vector3(0.0, 2.0 * 1.5, 0.0), forceOn(store, groups, lift, fresh, 10.0))
        val f = forceOn(store, groups, lift, old, 10.0)
        assertEquals(2.0 * 1.5 * exp(-8.0 / 4.0), f.y, 1e-12)
        assertEquals(0.0, f.x); assertEquals(0.0, f.z)
        groups.setEnabled("smoke", false)
        assertEquals(Vector3.ZERO, forceOn(store, groups, lift, fresh, 10.0))
    }

    @Test
    fun `buoyancy's fields are editable and a non-positive decay is refused`() {
        val lift = Buoyancy("smoke", 1.0, 4.0)
        assertTrue(lift.setField("acceleration", FieldValue.Scalar(2.0)))
        assertFalse(lift.setField("decaySeconds", FieldValue.Scalar(0.0)))
        assertEquals(mapOf("acceleration" to FieldValue.Scalar(2.0), "decaySeconds" to FieldValue.Scalar(4.0)), lift.editableFields())
    }

    private val turbulence = CurlNoiseTurbulence("smoke", intensity = 0.5, eddySize = 10.0, eddyTime = 8.0, coefficient = 0.5)

    private fun samples(n: Int, t: Double = 3.0): List<Vector3> {
        val random = kotlin.random.Random(7)
        return List(n) { Vector3(random.nextDouble(-200.0, 200.0), random.nextDouble(0.0, 150.0), random.nextDouble(-200.0, 200.0)) }
            .map { turbulence.velocityAt(it, t) }
    }

    @Test
    fun `turbulence's air speed has the RMS asked for in each direction`() {
        val u = samples(20000)
        for ((axis, of) in listOf<Pair<String, (Vector3) -> Double>>("x" to { it.x }, "y" to { it.y }, "z" to { it.z })) {
            val rms = sqrt(u.sumOf { of(it) * of(it) } / u.size)
            assertEquals(0.5, rms, 0.05, "RMS of $axis")
        }
    }

    @Test
    fun `turbulence is divergence-free, so it can't herd puffs into clumps`() {
        val random = kotlin.random.Random(11)
        val h = 1e-3
        repeat(200) {
            val p = Vector3(random.nextDouble(-100.0, 100.0), random.nextDouble(0.0, 100.0), random.nextDouble(-100.0, 100.0))
            fun u(dx: Double, dy: Double, dz: Double) = turbulence.velocityAt(p + Vector3(dx, dy, dz), 3.0)
            val div = (u(h, 0.0, 0.0).x - u(-h, 0.0, 0.0).x + u(0.0, h, 0.0).y - u(0.0, -h, 0.0).y + u(0.0, 0.0, h).z - u(0.0, 0.0, -h).z) / (2 * h)
            // Next to a typical velocity gradient (0.5 m/s over a 10 m eddy, 0.05 /s), zero.
            assertTrue(kotlin.math.abs(div) < 1e-3, "divergence $div at $p")
        }
    }

    @Test
    fun `turbulence is smooth in space, and changes over its eddy time`() {
        fun correlation(a: List<Vector3>, b: List<Vector3>) = a.zip(b).sumOf { (x, y) -> x.dot(y) } / sqrt(a.sumOf { it.dot(it) } * b.sumOf { it.dot(it) })
        val random = kotlin.random.Random(5)
        val points = List(3000) { Vector3(random.nextDouble(-200.0, 200.0), random.nextDouble(0.0, 150.0), random.nextDouble(-200.0, 200.0)) }
        val now = points.map { turbulence.velocityAt(it, 0.0) }
        // A metre away (a tenth of an eddy): nearly the same air.
        assertTrue(correlation(now, points.map { turbulence.velocityAt(it + Vector3(1.0, 0.0, 0.0), 0.0) }) > 0.9)
        // A fraction of a second on: nearly the same; three eddy times on: unrelated.
        assertTrue(correlation(now, points.map { turbulence.velocityAt(it, 0.2) }) > 0.95)
        assertTrue(kotlin.math.abs(correlation(now, points.map { turbulence.velocityAt(it, 24.0) })) < 0.2)
    }

    @Test
    fun `turbulence drags each puff with its coefficient times the air's velocity`() {
        val store = ParticleStore()
        val groups = Groups()
        val p = Vector3(12.0, 40.0, -7.0)
        val id = store.create(position = p, velocity = Vector3(5.0, 0.0, 0.0), mass = ScalarExpr.of(1.0)).also { groups.add("smoke", it) }
        assertEquals(turbulence.velocityAt(p, 2.0) * 0.5, forceOn(store, groups, turbulence, id, 2.0))
    }

    @Test
    fun `turbulence's fields are editable and a non-positive eddy is refused`() {
        val f = CurlNoiseTurbulence("smoke", 0.5, 10.0, 8.0, 0.5)
        assertTrue(f.setField("intensity", FieldValue.Scalar(1.0)))
        assertFalse(f.setField("eddySize", FieldValue.Scalar(0.0)))
        assertFalse(f.setField("eddyTime", FieldValue.Scalar(-1.0)))
        assertEquals(FieldValue.Scalar(1.0), f.editableFields()["intensity"])
    }
}
