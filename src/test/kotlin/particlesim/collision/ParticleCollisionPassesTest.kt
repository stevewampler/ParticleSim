package particlesim.collision

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.core.VectorExpr
import particlesim.lifecycle.Emitter
import particlesim.lifecycle.ScalarDistribution
import particlesim.lifecycle.VectorDistribution
import particlesim.physics.Integrator
import particlesim.physics.UniformGravity
import kotlin.math.atan
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** [ParticleCollisionSystem]'s `iterations`: one pass is the single sweep it always was; more
 * passes let a heap carry its weight, so it stands at an angle of repose that rises with friction. */
class ParticleCollisionPassesTest {
    private class Heap(mu: Double, passes: Int?, val count: Int = 600) {
        val store = ParticleStore()
        val groups = Groups()
        val dt = 1.0 / 240
        // Poured from 3 m, well above where the heap tops out, so the heap isn't capped by the spout.
        val spout = Emitter("spout", "g", ScalarExpr.of(150.0), VectorDistribution.UniformSphere(Vector3(0.0, 3.0, 0.0), 0.05),
            VectorDistribution.UniformSphere(Vector3.ZERO, 0.05), ScalarDistribution.Constant(1.0), ScalarDistribution.UniformRange(0.09, 0.11),
            maxAlive = count, masterSeed = 1)
        val floor = CollisionSystem(listOf(ParticleColliderRule("g", PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(0.0, 1.0, 0.0)), restitution = 0.0, staticFriction = 1.0, kineticFriction = mu)))
        val rule = ParticleCollisionRule("g", restitution = 0.0, staticFriction = 1.0, kineticFriction = mu)
        val grains = if (passes == null) ParticleCollisionSystem(listOf(rule)) else ParticleCollisionSystem(listOf(rule), iterations = passes)
        val gravity = listOf(UniformGravity("g", Vector3(0.0, -9.81, 0.0)))
        val integrator = Integrator()

        fun pour(): Heap {
            var t = 0.0
            while (t < count / 150.0 + 3.0) {
                integrator.step(store, groups, gravity, emptyList(), t, dt)
                t += dt
                floor.resolve(store, groups, t, dt)
                grains.resolve(store, groups, emptyList())
                spout.update(store, groups, t, dt)
            }
            return this
        }

        /** The heap's side slope, degrees: the drop in its top surface between an eighth and
         * three quarters of the way out to where 90% of the grains lie. */
        fun angle(): Double {
            val ps = groups.membersOf("g").map { store.position(it) }
            val rs = ps.map { hypot(it.x, it.z) }.sorted()
            val r90 = rs[(rs.size * 0.9).toInt()]
            fun top(bin: Int) = ps.filter { hypot(it.x, it.z) in bin * r90 / 8..(bin + 1) * r90 / 8 }.maxOf { it.y }
            return Math.toDegrees(atan((top(1) - top(6)) / (5 * r90 / 8)))
        }
    }

    @Test
    fun `one pass is exactly the single sweep`() {
        val a = Heap(0.5, passes = null, count = 150).pour()
        val b = Heap(0.5, passes = 1, count = 150).pour()
        for (id in a.store.liveIds()) assertEquals(a.store.position(id), b.store.position(id))
    }

    @Test
    fun `with several passes a poured heap stands steeper the more friction there is, and steeper than with one pass`() {
        val slippery = Heap(0.2, passes = 4).pour().angle()
        val rough = Heap(0.8, passes = 4).pour().angle()
        val roughOnePass = Heap(0.8, passes = 1).pour().angle()
        assertTrue(rough > 25.0, "rough heap at $rough°")
        assertTrue(rough > slippery + 10.0, "rough $rough° against slippery $slippery°")
        assertTrue(rough > roughOnePass + 10.0, "four passes $rough° against one $roughOnePass°")
    }

    @Test
    fun `passes must be at least one`() {
        assertFailsWith<IllegalArgumentException> { ParticleCollisionSystem(emptyList(), iterations = 0) }
    }

    @Test
    fun `afterEachPass runs after every pass, seeing that pass's corrections, so a wall is solved with the contacts`() {
        // Two overlapping particles: each pass pushes them apart; the hook records the gap it sees.
        val store = ParticleStore(); val groups = Groups()
        val a = store.create(position = Vector3(0.0, 0.0, 0.0), radius = ScalarExpr.of(0.1)).also { groups.add("g", it) }
        val b = store.create(position = Vector3(0.1, 0.0, 0.0), radius = ScalarExpr.of(0.1)).also { groups.add("g", it) }
        val contacts = ParticleCollisionSystem(listOf(ParticleCollisionRule("g", restitution = 0.0, correctionFactor = 0.5)), iterations = 3)
        val gaps = ArrayList<Double>()
        contacts.resolve(store, groups, emptyList()) { gaps += (store.position(b) - store.position(a)).length() }
        // Half the overlap out each pass: 0.1 short, then 0.05, 0.025, 0.0125.
        assertEquals(3, gaps.size)
        assertEquals(0.15, gaps[0], 1e-9); assertEquals(0.175, gaps[1], 1e-9); assertEquals(0.1875, gaps[2], 1e-9)
    }
}
