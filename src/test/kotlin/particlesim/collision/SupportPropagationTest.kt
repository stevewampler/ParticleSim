package particlesim.collision

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.core.VectorExpr
import particlesim.physics.Integrator
import particlesim.physics.UniformGravity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [ParticleCollisionSystem.propagateSupport], and the passes' friction limit: a deep stack
 * comes truly to rest with the sweep and carries a standing fall without it; friction over
 * several passes never exceeds Coulomb's limit on the contact's whole normal impulse. */
class SupportPropagationTest {
    private class Stack(val sweep: Boolean, val supports: (Int) -> Boolean = { true }) {
        val store = ParticleStore()
        val groups = Groups()
        val dt = 1.0 / 240
        val floor = CollisionSystem(listOf(ParticleColliderRule("g", PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(0.0, 1.0, 0.0)), restitution = 0.0)))
        val contacts = ParticleCollisionSystem(listOf(ParticleCollisionRule("g", restitution = 0.0)), iterations = 2)
        val gravity = listOf(UniformGravity("g", Vector3(0.0, -9.81, 0.0)))
        val ids = (0 until 20).map { i -> store.create(position = Vector3(0.0, 0.1 + 0.2 * i, 0.0), radius = ScalarExpr.of(0.1)).also { groups.add("g", it) } }
        var t = 0.0

        fun run(seconds: Double) = repeat((seconds / dt).toInt()) {
            Integrator().step(store, groups, gravity, emptyList(), t, dt)
            t += dt
            contacts.resolve(store, groups, emptyList())
            floor.resolve(store, groups, t, dt)
            if (sweep) contacts.propagateSupport(store, Vector3(0.0, 1.0, 0.0), supports)
        }

        fun meanFall() = ids.sumOf { -store.velocity(it).y } / ids.size
    }

    @Test
    fun `a stack twenty deep carries a standing fall without the sweep, and is still with it`() {
        val without = Stack(sweep = false).apply { run(2.0) }
        assertTrue(without.meanFall() > 0.05, "standing fall ${without.meanFall()} m/s")
        val with = Stack(sweep = true).apply { run(2.0) }
        assertTrue(with.meanFall() < 1e-3, "still falling at ${with.meanFall()} m/s")
        // The top of the stack stands where it should, not sunk into the ones below.
        assertTrue(with.store.position(with.ids.last()).y > 3.8, "top at ${with.store.position(with.ids.last()).y}")
    }

    @Test
    fun `particles that don't carry support are left to the passes`() {
        val stack = Stack(sweep = true, supports = { false }).apply { run(2.0) }
        assertTrue(stack.meanFall() > 0.05)
    }

    @Test
    fun `searching for pairs on a thread pool, and the sweep's sort, give exactly the single-threaded run`() {
        // A heap of 600 poured onto the floor: many pairs, many tied heights in the sweep.
        fun pour(pool: java.util.concurrent.ExecutorService?): ParticleStore {
            val store = ParticleStore(); val groups = Groups()
            val random = java.util.Random(4)
            repeat(600) {
                val p = Vector3(random.nextDouble() * 0.6, 0.05 + 0.055 * (it / 40) + random.nextDouble() * 0.01, (it % 40) * 0.051)
                store.create(position = p, radius = ScalarExpr.of(0.025 * (0.9 + 0.2 * random.nextDouble()))).also { groups.add("g", it) }
            }
            val floor = CollisionSystem(listOf(ParticleColliderRule("g", PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(0.0, 1.0, 0.0)), restitution = 0.0, staticFriction = 1.0, kineticFriction = 0.5)))
            val contacts = ParticleCollisionSystem(listOf(ParticleCollisionRule("g", restitution = 0.0, staticFriction = 1.0, kineticFriction = 0.5)), iterations = 4, executor = pool)
            val gravity = listOf(UniformGravity("g", Vector3(0.0, -9.81, 0.0)))
            var t = 0.0; val dt = 1.0 / 240
            repeat(240) {
                Integrator().step(store, groups, gravity, emptyList(), t, dt)
                t += dt
                contacts.resolve(store, groups, emptyList())
                floor.resolve(store, groups, t, dt)
                contacts.propagateSupport(store, Vector3(0.0, 1.0, 0.0)) { id -> store.position(id).x < 0.3 }
            }
            return store
        }
        val single = pour(null); val pooled = pour(Integrator.sharedPool)
        for (id in single.liveIds()) {
            assertEquals(single.position(id), pooled.position(id))
            assertEquals(single.velocity(id), pooled.velocity(id))
        }
    }

    @Test
    fun `friction over several passes stays within Coulomb's limit on the whole normal impulse`() {
        // A ball sliding sideways at 1 m/s, pressing at 0.2 m/s into a pinned ball below it.
        for (passes in listOf(1, 4)) {
            val store = ParticleStore()
            val groups = Groups()
            val base = store.create(position = Vector3.ZERO, radius = ScalarExpr.of(0.1)).also { groups.add("g", it) }
            val ball = store.create(position = Vector3(0.0, 0.19, 0.0), velocity = Vector3(1.0, -0.2, 0.0), radius = ScalarExpr.of(0.1)).also { groups.add("g", it) }
            groups.add("held", base)
            val system = ParticleCollisionSystem(listOf(ParticleCollisionRule("g", restitution = 0.0, kineticFriction = 0.5)), iterations = passes)
            system.resolve(store, groups, listOf(particlesim.physics.FixedPosition("held", Vector3.ZERO)))
            val v = store.velocity(ball)
            assertEquals(0.0, v.y, 1e-12, "approach stopped")
            // Normal impulse 0.2 (per unit mass) allows at most 0.5 * 0.2 off the slide.
            assertEquals(1.0 - 0.1, v.x, 1e-12, "$passes passes")
        }
    }
}
