package particlesim.collision

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.core.VectorExpr
import particlesim.physics.Integrator
import particlesim.physics.UniformGravity
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Rolling contacts (§12.5, [ParticleColliderRule.rolling], [ParticleCollisionRule.rolling]):
 * friction at the contact point spins solid spheres. Analytic: a ball thrown sliding along the
 * floor ends up rolling at 5/7 of its speed; one on an incline rolls down at 5/7 g sin θ;
 * rolling resistance μ_r slows a rolling ball at 5/7 μ_r g and holds one on a slope gentler
 * than atan(μ_r). Between two particles friction conserves momentum and angular momentum.
 */
class RollingContactTest {
    // Large enough that gravity's push into the floor each step (g dt) is over the contacts'
    // resting speed, so kinetic friction governs throughout.
    private val dt = 1.0 / 240
    private val r = 0.1
    private val g = 9.81

    private class Run(val store: ParticleStore, val id: Int, val step: () -> Unit)

    /** A ball on a plane tilted [degrees] (downhill +x), set going at [speed] along it. */
    private fun ball(degrees: Double = 0.0, speed: Double = 0.0, rolling: Boolean = true, friction: Double = 0.5, resistance: Double = 0.0, spin: Boolean = false): Run {
        val store = ParticleStore(); val groups = Groups()
        val a = Math.toRadians(degrees)
        val normal = Vector3(sin(a), cos(a), 0.0)
        val downhill = Vector3(cos(a), -sin(a), 0.0)
        val id = store.create(position = normal * r, velocity = downhill * speed, radius = ScalarExpr.of(r)).also { groups.add("g", it) }
        if (spin) store.setAngularVelocity(id, Vector3(0.0, 0.0, -speed / r))
        val plane = PlaneCollider(VectorExpr.of(Vector3.ZERO), normal)
        val contacts = CollisionSystem(listOf(ParticleColliderRule("g", plane, restitution = 0.0, kineticFriction = friction, rolling = rolling, rollingResistance = resistance)))
        val gravity = listOf(UniformGravity("g", Vector3(0.0, -g, 0.0)))
        val integrator = Integrator()
        var t = 0.0
        return Run(store, id) {
            integrator.step(store, groups, gravity, emptyList(), t, dt)
            t += dt
            contacts.resolve(store, groups, t, dt)
        }
    }

    @Test
    fun `a ball thrown sliding along the floor ends up rolling at five sevenths of its speed`() {
        val run = ball(speed = 2.0, friction = 0.3)
        // It slides for 2 v0 / (7 μ g) = 0.19 s.
        repeat(240) { run.step() }
        val v = run.store.velocity(run.id)
        val w = run.store.angularVelocity(run.id)
        assertEquals(2.0 * 5 / 7, v.x, 0.01, "rolling speed")
        assertEquals(-v.x / r, w.z, 0.1, "spin matches the roll, ω r = v")
        assertEquals(0.0, w.x, 1e-12); assertEquals(0.0, w.y, 1e-12)
        // Without rolling, friction just stops it, and nothing spins.
        val sliding = ball(speed = 2.0, friction = 0.3, rolling = false)
        repeat(240) { sliding.step() }
        assertEquals(0.0, sliding.store.velocity(sliding.id).length(), 1e-9)
        assertEquals(Vector3.ZERO, sliding.store.angularVelocity(sliding.id))
    }

    @Test
    fun `a ball rolls down an incline at five sevenths of g sin theta, where a sliding one would hold`() {
        val run = ball(degrees = 20.0)
        repeat(240) { run.step() }
        val expected = 5.0 / 7 * g * sin(Math.toRadians(20.0))
        assertEquals(expected, run.store.velocity(run.id).length(), 0.02 * expected)
        val held = ball(degrees = 20.0, rolling = false)
        repeat(240) { held.step() }
        assertTrue(held.store.velocity(held.id).length() < 0.05, "friction 0.5 holds a sliding ball at 20°")
    }

    @Test
    fun `rolling resistance slows a rolling ball at five sevenths of mu_r g and holds one on a gentle slope`() {
        val run = ball(speed = 1.0, resistance = 0.05, spin = true)
        repeat(240) { run.step() }
        assertEquals(1.0 - 5.0 / 7 * 0.05 * g, run.store.velocity(run.id).x, 0.02)
        repeat(480) { run.step() }
        assertTrue(run.store.velocity(run.id).length() < 0.01, "stopped after 3 s")
        fun after(degrees: Double): Double = ball(degrees = degrees, resistance = 0.05).let { b -> repeat(480) { b.step() }; b.store.velocity(b.id).length() }
        // atan(0.05) is 2.9°.
        assertTrue(after(2.0) < 0.02, "held at 2°: ${after(2.0)}")
        assertTrue(after(5.0) > 0.3, "rolled at 5°: ${after(5.0)}")
    }

    @Test
    fun `between two particles friction spins both and conserves momentum and angular momentum`() {
        val store = ParticleStore(); val groups = Groups()
        val a = store.create(position = Vector3.ZERO, velocity = Vector3(1.0, 0.6, 0.2), radius = ScalarExpr.of(r), mass = ScalarExpr.of(1.0)).also { groups.add("g", it) }
        // Just touching (overlapping by a micron), b to the right of a.
        val b = store.create(position = Vector3(r + 0.08 - 1e-6, 0.0, 0.0), velocity = Vector3(-0.5, -0.1, 0.0), radius = ScalarExpr.of(0.08), mass = ScalarExpr.of(3.0)).also { groups.add("g", it) }
        store.setAngularVelocity(b, Vector3(4.0, 0.0, -2.0))
        fun momentum() = store.velocity(a) * store.mass(a) + store.velocity(b) * store.mass(b)
        fun angular() = listOf(a, b).fold(Vector3.ZERO) { sum, id ->
            val rad = store.radius(id)!!
            sum + store.position(id).cross(store.velocity(id) * store.mass(id)) + store.angularVelocity(id) * (0.4 * store.mass(id) * rad * rad)
        }
        val p0 = momentum(); val l0 = angular()
        ParticleCollisionSystem(listOf(ParticleCollisionRule("g", restitution = 0.5, kineticFriction = 1.0, correctionFactor = 0.0, rolling = true)))
            .resolve(store, groups, emptyList())
        assertTrue((momentum() - p0).length() < 1e-12, "momentum")
        assertTrue((angular() - l0).length() < 1e-6, "angular momentum: ${angular() - l0}")
        assertTrue(store.angularVelocity(a).length() > 0.5, "a spun: ${store.angularVelocity(a)}")
        // Friction 1 is plenty: the surfaces no longer slip where they touch.
        val n = Vector3(-1.0, 0.0, 0.0)
        val rel = store.velocity(a) - store.velocity(b)
        val slip = rel - n * rel.dot(n) - (store.angularVelocity(a) * r + store.angularVelocity(b) * 0.08).cross(n)
        assertTrue(slip.length() < 1e-9, "slip $slip")
    }

    @Test
    fun `a spinning particle turns, sleep stops its spin, and a restore carries it`() {
        val store = ParticleStore(); val groups = Groups()
        val id = store.create(radius = ScalarExpr.of(r)).also { groups.add("g", it) }
        store.setAngularVelocity(id, Vector3(0.0, 0.0, PI))
        repeat(1000) { Integrator().step(store, groups, emptyList(), emptyList(), 0.0, 0.001) }
        // Half a turn about z: (cos π/2, 0, 0, sin π/2).
        val q = store.orientation(id)
        assertEquals(0.0, q[0], 1e-6); assertEquals(1.0, abs(q[3]), 1e-6)
        val other = ParticleStore()
        other.restoreParticle(id, store.position(id), store.velocity(id), 1.0, r, 0.0, null, store.angularVelocity(id), q)
        assertEquals(store.angularVelocity(id), other.angularVelocity(id))
        assertTrue(q.contentEquals(other.orientation(id)))
        store.sleep(id)
        assertEquals(Vector3.ZERO, store.angularVelocity(id))
        // A fresh particle in a reused slot starts still and unturned.
        store.destroy(id)
        val fresh = store.create()
        assertEquals(Vector3.ZERO, store.angularVelocity(fresh))
        assertTrue(doubleArrayOf(1.0, 0.0, 0.0, 0.0).contentEquals(store.orientation(fresh)))
    }

    @Test
    fun `a resting rolling contact with no static limit stops the slip and stays finite`() {
        // Touching the floor, not pressing into it, sliding slowly: a resting contact with no
        // normal impulse at all - where an unlimited static limit once gave ∞ · 0.
        val store = ParticleStore(); val groups = Groups()
        val id = store.create(position = Vector3(0.0, r - 0.001, 0.0), velocity = Vector3(0.005, 0.0, 0.0), radius = ScalarExpr.of(r)).also { groups.add("g", it) }
        val floor = PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(0.0, 1.0, 0.0))
        CollisionSystem(listOf(ParticleColliderRule("g", floor, restitution = 0.0, staticFriction = 1.0, rolling = true)))
            .resolve(store, groups, 0.0, 0.001)
        val v = store.velocity(id); val w = store.angularVelocity(id)
        assertTrue(v.x.isFinite() && v.y.isFinite() && v.z.isFinite() && w.z.isFinite(), "v $v, ω $w")
        // Static friction 1 takes the whole slip in one step: it rolls, v = -ω r.
        assertEquals(0.005 * 5 / 7, v.x, 1e-12)
        assertEquals(-v.x / r, w.z, 1e-9)
    }
}
