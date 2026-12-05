package particlesim.collision

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [SegmentCollisionSystem]: spheres against members - the impulse shared by lever arm, momentum kept. */
class SegmentCollisionSystemTest {
    private class Rig(sphereAt: Vector3, sphereV: Vector3, massA: Double = 4.0, massB: Double = 2.0, restitution: Double = 0.5, friction: Double = 0.0) {
        val store = ParticleStore()
        val groups = Groups()
        val a = store.create(position = Vector3(0.0, 0.0, 0.0), mass = ScalarExpr.of(massA))
        val b = store.create(position = Vector3(4.0, 0.0, 0.0), mass = ScalarExpr.of(massB))
        val ball = store.create(position = sphereAt, velocity = sphereV, mass = ScalarExpr.of(1.0), radius = ScalarExpr.of(0.3)).also { groups.add("ball", it) }
        var standing = true
        val system = SegmentCollisionSystem(listOf(a to b), 0.1, listOf(SegmentCollisionRule("ball", restitution = restitution, friction = friction)), active = { standing })
        fun momentum() = listOf(a, b, ball).fold(Vector3.ZERO) { m, id -> m + store.velocity(id) * store.mass(id) }
    }

    @Test
    fun `a sphere striking a quarter of the way along shares the impulse three to one, keeping momentum, bouncing with its restitution`() {
        // Overlapping by 0.1 m a quarter of the way along, falling at 2 m/s.
        val rig = Rig(Vector3(1.0, 0.3, 0.0), Vector3(0.0, -2.0, 0.0))
        val p0 = rig.momentum()
        rig.system.resolve(rig.store, rig.groups)
        val s = 0.25
        val invEff = 1.0 / 1.0 + (1 - s) * (1 - s) / 4.0 + s * s / 2.0
        val j = 1.5 * 2.0 / invEff // (1 + e) |vₙ| / (1/m_eff)
        assertEquals(-2.0 + j, rig.store.velocity(rig.ball).y, 1e-12)
        assertEquals(-j * (1 - s) / 4.0, rig.store.velocity(rig.a).y, 1e-12)
        assertEquals(-j * s / 2.0, rig.store.velocity(rig.b).y, 1e-12)
        assertTrue((rig.momentum() - p0).length() < 1e-12)
        // The relative speed at the contact point comes out at e times what went in.
        val point = rig.store.velocity(rig.a) * (1 - s) + rig.store.velocity(rig.b) * s
        assertEquals(0.5 * 2.0, (rig.store.velocity(rig.ball) - point).y, 1e-12)
        assertTrue(rig.store.position(rig.ball).y > 0.3, "pushed out")
        assertEquals(1, rig.system.contacts)
    }

    @Test
    fun `friction slows the slip without exceeding it, momentum still kept, and a sphere past the end meets the end`() {
        val rig = Rig(Vector3(2.0, 0.35, 0.0), Vector3(0.0, -1.0, 3.0), friction = 0.5)
        val p0 = rig.momentum()
        rig.system.resolve(rig.store, rig.groups)
        val vz = rig.store.velocity(rig.ball).z
        assertTrue(vz < 3.0 && vz > 0.0, "slowed, not reversed: $vz")
        assertTrue((rig.momentum() - p0).length() < 1e-12)

        // Beyond b along the line: the nearest point is b itself, and the push is along the line.
        val end = Rig(Vector3(4.35, 0.0, 0.0), Vector3(-1.0, 0.0, 0.0), restitution = 0.0)
        end.system.resolve(end.store, end.groups)
        assertEquals(0.0, end.store.velocity(end.a).x, 1e-15)
        assertTrue(end.store.velocity(end.b).x < 0.0)
        assertEquals(end.store.velocity(end.b).x, end.store.velocity(end.ball).x, 1e-12) // stopped relative to b
    }

    @Test
    fun `spheres that come and go, a member that's gone, and a sphere moving away are all left alone`() {
        val rig = Rig(Vector3(1.0, 5.0, 0.0), Vector3.ZERO)
        rig.system.resolve(rig.store, rig.groups)
        assertEquals(0, rig.system.contacts)
        // One spawned onto the member afterwards is found; one destroyed is forgotten.
        val late = rig.store.create(position = Vector3(3.0, -0.3, 0.0), velocity = Vector3(0.0, 1.0, 0.0), radius = ScalarExpr.of(0.3)).also { rig.groups.add("ball", it) }
        rig.system.resolve(rig.store, rig.groups)
        assertEquals(1, rig.system.contacts)
        assertTrue(rig.store.velocity(late).y < 1.0)
        rig.groups.remove("ball", late); rig.store.destroy(late)
        // Torn: nothing to hit.
        rig.store.setPosition(rig.ball, Vector3(1.0, 0.2, 0.0)); rig.store.setVelocity(rig.ball, Vector3(0.0, -1.0, 0.0))
        rig.standing = false
        rig.system.resolve(rig.store, rig.groups)
        assertEquals(-1.0, rig.store.velocity(rig.ball).y)
        // Standing again, but moving away: pushed out of the overlap, its velocity untouched.
        rig.standing = true
        rig.store.setVelocity(rig.ball, Vector3(0.0, 1.0, 0.0))
        val endBefore = rig.store.velocity(rig.a)
        rig.system.resolve(rig.store, rig.groups)
        assertEquals(1.0, rig.store.velocity(rig.ball).y)
        assertEquals(endBefore, rig.store.velocity(rig.a))
        assertTrue(rig.store.position(rig.ball).y > 0.2)
    }
}
