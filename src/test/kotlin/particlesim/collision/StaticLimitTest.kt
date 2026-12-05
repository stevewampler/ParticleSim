package particlesim.collision

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.core.VectorExpr
import particlesim.physics.FixedPosition
import particlesim.physics.Integrator
import particlesim.physics.UniformGravity
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertTrue

/** Coulomb's limit on resting friction ([ParticleColliderRule.staticLimit],
 * [ParticleCollisionRule.staticLimit]): a resting particle holds on a slope gentler than
 * `atan(limit)` and slides off a steeper one; with no limit it holds on any slope. */
class StaticLimitTest {
    // Small enough that gravity's push into the surface each step (g dt) is under the contacts'
    // resting speed (0.01 m/s), so these contacts rest and the static limit is what governs.
    private val dt = 1.0 / 1200

    /** Speed after [seconds] of a ball set resting on a plane tilted [degrees]. */
    private fun onIncline(degrees: Double, limit: Double, seconds: Double = 1.0): Double {
        val store = ParticleStore()
        val groups = Groups()
        val a = Math.toRadians(degrees)
        val normal = Vector3(-sin(a), cos(a), 0.0)
        val id = store.create(position = normal * 0.1, radius = ScalarExpr.of(0.1)).also { groups.add("g", it) }
        val plane = PlaneCollider(VectorExpr.of(Vector3.ZERO), normal)
        val contacts = CollisionSystem(listOf(ParticleColliderRule("g", plane, restitution = 0.0, staticFriction = 1.0, kineticFriction = 0.2, staticLimit = limit)))
        val gravity = listOf(UniformGravity("g", Vector3(0.0, -9.81, 0.0)))
        var t = 0.0
        repeat((seconds / dt).toInt()) {
            Integrator().step(store, groups, gravity, emptyList(), t, dt)
            t += dt
            contacts.resolve(store, groups, t, dt)
        }
        return store.velocity(id).length()
    }

    @Test
    fun `on a collider a resting ball holds below the friction angle and slides above it`() {
        // atan(0.7) is 35°.
        assertTrue(onIncline(30.0, 0.7) < 0.01, "held at 30°: ${onIncline(30.0, 0.7)}")
        assertTrue(onIncline(45.0, 0.7) > 0.5, "slid at 45°: ${onIncline(45.0, 0.7)}")
        assertTrue(onIncline(60.0, Double.POSITIVE_INFINITY) < 0.01, "no limit holds even at 60°")
    }

    /** Speed after a second of a ball set resting on a pinned ball, [degrees] off the top. */
    private fun onBall(degrees: Double, limit: Double): Double {
        val store = ParticleStore()
        val groups = Groups()
        val a = Math.toRadians(degrees)
        store.create(position = Vector3.ZERO, radius = ScalarExpr.of(0.1)).also { groups.add("g", it); groups.add("held", it) }
        val ball = store.create(position = Vector3(sin(a), cos(a), 0.0) * 0.2, radius = ScalarExpr.of(0.1)).also { groups.add("g", it) }
        val pin = listOf(FixedPosition("held", Vector3.ZERO))
        val contacts = ParticleCollisionSystem(listOf(ParticleCollisionRule("g", restitution = 0.0, staticFriction = 1.0, kineticFriction = 0.2, staticLimit = limit)), iterations = 3)
        val gravity = listOf(UniformGravity("g", Vector3(0.0, -9.81, 0.0)))
        var t = 0.0
        repeat((0.5 / dt).toInt()) {
            Integrator().step(store, groups, gravity, pin, t, dt)
            t += dt
            contacts.resolve(store, groups, pin)
        }
        return store.velocity(ball).length()
    }

    @Test
    fun `on another particle the same, against the contact's normal impulse over all the passes`() {
        assertTrue(onBall(25.0, 0.7) < 0.02, "held 25° off the top: ${onBall(25.0, 0.7)}")
        assertTrue(onBall(50.0, 0.7) > 0.3, "slid 50° off the top: ${onBall(50.0, 0.7)}")
    }
}
