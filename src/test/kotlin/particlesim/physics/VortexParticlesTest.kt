package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [VortexParticles]: Kelvin's speed for a thin ring, the tree against the exact sum, the
 * stretching against the flow's gradient, a travelling ring keeping its shape and impulse, the
 * wall letting nothing through, and the thread pool changing nothing. */
class VortexParticlesTest {
    private class Ring(count: Int, radius: Double, core: Double, theta: Double = 0.0, wall: VortexParticles.Wall? = null, x: Double = 0.0, executor: java.util.concurrent.ExecutorService? = null) {
        val store = ParticleStore(); val groups = Groups()
        val vortices = VortexParticles("v", core, tracers = "smoke", theta = theta, wall = wall, executor = executor)
        val ids = List(count) { k ->
            val a = 2 * PI * k / count
            val id = store.create(position = Vector3(x, radius * cos(a), radius * sin(a)))
            groups.add("v", id)
            vortices.setStrength(id, Vector3(0.0, -sin(a), cos(a)) * VortexParticles.ringStrength(1.0, radius, count))
            id
        }
        fun speed() = ids.sumOf { vortices.velocityAt(store, groups, store.position(it)).x } / ids.size
        fun centreX() = ids.sumOf { store.position(it).x } / ids.size
        fun radius() = ids.sumOf { val p = store.position(it); hypot(p.y, p.z) } / ids.size
    }

    @Test
    fun `a thin ring travels at Kelvin's speed for its core, and the speed goes as ln(8R over sigma) - 1 over R`() {
        val core = 0.05
        val one = Ring(400, 1.0, core)
        assertEquals(VortexParticles.ringSpeed(1.0, 1.0, core), one.speed(), 0.005 * one.speed(), "through its middle, along its axis")
        val two = Ring(800, 2.0, core)
        val expected = (ln(16 / core) - 1) / 2 / (ln(8 / core) - 1)
        assertEquals(expected, two.speed() / one.speed(), 0.005 * expected, "twice as wide")
        // Not into or out of its plane, nor round it.
        val u = one.vortices.velocityAt(one.store, one.groups, one.store.position(one.ids[7]))
        assertEquals(0.0, hypot(u.y, u.z), 1e-12)
    }

    @Test
    fun `the tree comes close to the exact sum, closer the smaller its opening angle`() {
        val exact = Ring(300, 1.0, 0.1)
        val points = List(60) { k -> Vector3(0.3 * k / 60 - 0.15, cos(k * 1.3) * 1.5, sin(k * 0.7) * 1.2) }
        fun error(theta: Double): Double {
            val tree = Ring(300, 1.0, 0.1, theta)
            var e = 0.0; var norm = 0.0
            for (p in points) {
                val a = exact.vortices.velocityAt(exact.store, exact.groups, p); val b = tree.vortices.velocityAt(tree.store, tree.groups, p)
                e += (a - b).dot(a - b); norm += a.dot(a)
            }
            return sqrt(e / norm)
        }
        val half = error(0.5); val third = error(0.3)
        assertTrue(half < 0.015, "rms error $half at 0.5")
        assertTrue(third < 0.005 && third < half, "rms error $third at 0.3")
    }

    @Test
    fun `the stretching is the strength times the flow's gradient`() {
        // A particle off to one side of a ring, tilted: (α · ∇) u there, against u's differences.
        val ring = Ring(200, 1.0, 0.1)
        val p = Vector3(0.3, 0.6, 0.2)
        val alpha = Vector3(0.002, -0.001, 0.003)
        val stretch = ring.vortices.stretchingAt(ring.store, ring.groups, p, alpha)
        val h = 1e-5
        val du = (ring.vortices.velocityAt(ring.store, ring.groups, p + alpha * (h / alpha.length())) -
            ring.vortices.velocityAt(ring.store, ring.groups, p - alpha * (h / alpha.length()))) * (alpha.length() / (2 * h))
        assertEquals(0.0, (stretch - du).length(), 1e-7 * du.length() + 1e-12)
    }

    @Test
    fun `a ring travels steadily, keeping its radius, its impulse and its total vorticity`() {
        val ring = Ring(120, 0.3, 0.06)
        val start = ring.speed()
        val impulse0 = ring.vortices.impulse(ring.store, ring.groups)
        repeat(400) { ring.vortices.step(ring.store, ring.groups, 0.01) }
        assertEquals(start * 4, ring.centreX(), 0.01 * start * 4, "4 s at its starting speed")
        assertEquals(0.3, ring.radius(), 1e-4)
        val impulse = ring.vortices.impulse(ring.store, ring.groups)
        assertEquals(0.0, (impulse - impulse0).length(), 1e-3 * impulse0.length(), "impulse $impulse0 to $impulse")
        val total = ring.ids.fold(Vector3.ZERO) { s, id -> s + ring.vortices.strength(id) }
        assertEquals(0.0, total.length(), 1e-12)
        // Every particle moves with the flow: its velocity is the flow's.
        assertTrue(ring.store.velocity(ring.ids[0]).x > 0.9 * start)
    }

    @Test
    fun `nothing flows through a wall, and a ring heading for one slows and grows`() {
        val wall = VortexParticles.Wall(Vector3(0.5, 0.0, 0.0), Vector3(-1.0, 0.0, 0.0))
        val ring = Ring(120, 0.3, 0.06, wall = wall, x = -0.5)
        for (k in 0 until 20) {
            val u = ring.vortices.velocityAt(ring.store, ring.groups, Vector3(0.5, 0.1 * k - 1.0, 0.05 * k))
            assertEquals(0.0, u.x, 1e-12, "across the wall at ${0.1 * k - 1.0}")
        }
        val far = ring.speed()
        repeat(500) { ring.vortices.step(ring.store, ring.groups, 0.01) }
        assertTrue(ring.radius() > 1.5 * 0.3, "grown to ${ring.radius()}")
        assertTrue(ring.speed() < 0.3 * far, "slowed from $far to ${ring.speed()}")
        assertTrue(ring.ids.all { ring.store.position(it).x <= 0.5 }, "none through the wall")
    }

    @Test
    fun `the result is the same on the thread pool as on one thread`() {
        fun run(executor: java.util.concurrent.ExecutorService?): List<Vector3> {
            val ring = Ring(120, 0.3, 0.06, theta = 0.3, executor = executor)
            val random = java.util.Random(3)
            repeat(500) { ring.groups.add("smoke", ring.store.create(position = Vector3(random.nextGaussian() * 0.05, 0.3 + random.nextGaussian() * 0.05, random.nextGaussian() * 0.3))) }
            repeat(50) { ring.vortices.step(ring.store, ring.groups, 0.01) }
            return ring.store.liveIds().map { ring.store.position(it) }
        }
        assertEquals(run(null), run(Integrator.sharedPool))
    }
}
