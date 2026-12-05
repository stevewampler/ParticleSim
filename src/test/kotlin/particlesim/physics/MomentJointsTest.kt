package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [MomentJoints]: forces from the joint angle's energy, a portal frame's sway, plastic hinges. */
class MomentJointsTest {
    private fun forcesOf(force: Force, store: ParticleStore, chunkCount: Int = 1): Map<Int, Vector3> {
        val total = ChunkAccumulator(store.capacity)
        for (c in 0 until chunkCount) {
            val chunk = ChunkAccumulator(store.capacity)
            force.accumulate(store, Groups(), 0.0, chunk, c, chunkCount)
            chunk.addInto(total)
        }
        return store.liveIds().associateWith { total.at(store.slotOf(it)) }
    }

    private fun particle(store: ParticleStore, p: Vector3) = store.create(position = p, mass = ScalarExpr.of(1.0))

    @Test
    fun `a turned joint's forces are minus the gradient of its energy, with no net force or torque`() {
        val store = ParticleStore()
        val a = particle(store, Vector3(0.0, 2.0, 0.0))
        val n = particle(store, Vector3.ZERO)
        val b = particle(store, Vector3(3.0, 0.0, 0.0))
        val k = 5e6
        val joints = MomentJoints(store, listOf(MomentJoints.Joint(a, n, b, k)))
        // Turn and stretch it out of square, out of plane too.
        store.setPosition(a, Vector3(0.4, 1.9, 0.3))
        store.setPosition(b, Vector3(2.9, -0.2, 0.5))
        val forces = forcesOf(joints, store)
        val rest = PI / 2
        fun energy(): Double { val d = joints.angle(store, 0) - rest; return 0.5 * k * d * d }
        val h = 1e-6
        for (id in listOf(a, n, b)) {
            val p = store.position(id)
            for ((axis, unit) in listOf(Vector3(1.0, 0.0, 0.0), Vector3(0.0, 1.0, 0.0), Vector3(0.0, 0.0, 1.0)).withIndex()) {
                store.setPosition(id, p + unit * h); val up = energy()
                store.setPosition(id, p - unit * h); val down = energy()
                store.setPosition(id, p)
                val expected = -(up - down) / (2 * h)
                val got = forces.getValue(id).let { listOf(it.x, it.y, it.z)[axis] }
                assertEquals(expected, got, 1e-5 * k, "particle $id axis $axis")
            }
        }
        val net = forces.values.fold(Vector3.ZERO) { s, f -> s + f }
        assertTrue(net.length() < 1e-6, "net force $net")
        val torque = listOf(a, n, b).fold(Vector3.ZERO) { s, id -> s + store.position(id).cross(forces.getValue(id)) }
        assertTrue(torque.length() < 1e-6, "net torque $torque")
    }

    @Test
    fun `a portal frame with rigid top corners sways under a side load as statics gives`() {
        // Pinned bases, columns h tall, a beam L long; joints at the top corners only. Swayed by
        // δ (columns keeping their length), each corner turns θ = δ / h and takes M = k θ, so
        // the frame pushes back with 2 M / h at the top: the stiffness 2 k / h².
        val store = ParticleStore()
        val h = 4.0; val l = 6.0; val k = 2e8
        val base1 = particle(store, Vector3.ZERO); val base2 = particle(store, Vector3(l, 0.0, 0.0))
        val top1 = particle(store, Vector3(0.0, h, 0.0)); val top2 = particle(store, Vector3(l, h, 0.0))
        val joints = MomentJoints(store, listOf(MomentJoints.Joint(base1, top1, top2, k), MomentJoints.Joint(base2, top2, top1, k)))
        val theta = 1e-3
        val dx = h * kotlin.math.sin(theta); val y = h * kotlin.math.cos(theta)
        store.setPosition(top1, Vector3(dx, y, 0.0)); store.setPosition(top2, Vector3(l + dx, y, 0.0))
        val forces = forcesOf(joints, store)
        val pushBack = forces.getValue(top1).x + forces.getValue(top2).x
        assertEquals(-2 * k * theta / h, pushBack, 1e-3 * 2 * k * theta / h)
    }

    @Test
    fun `with failure on, a joint yields at its plastic moment, keeps its plastic rotation, and fractures past its rotation capacity`() {
        val store = ParticleStore()
        val a = particle(store, Vector3(0.0, 1.0, 0.0))
        val n = particle(store, Vector3.ZERO)
        val b = particle(store, Vector3(1.0, 0.0, 0.0))
        val k = 1e6; val mp = 5e3 // yields at 5 mrad
        val joints = MomentJoints(store, listOf(MomentJoints.Joint(a, n, b, k, plasticMoment = mp, fractureRotation = 0.03)))
        fun turn(phi: Double) = store.setPosition(a, Vector3(-kotlin.math.sin(phi), kotlin.math.cos(phi), 0.0))
        turn(0.002)
        forcesOf(joints, store)
        assertEquals(k * 0.002, joints.moment(store, 0), 1e-6, "elastic, failure off")
        joints.failure = true
        turn(0.02)
        forcesOf(joints, store)
        assertEquals(mp, joints.moment(store, 0), 1e-6)
        assertEquals(0.015, joints.plasticRotation(0), 1e-9)
        turn(0.015)
        forcesOf(joints, store)
        assertEquals(0.0, joints.moment(store, 0), 1e-6, "back at its plastic rest angle: no moment")
        turn(0.04)
        assertEquals(Vector3.ZERO, forcesOf(joints, store).getValue(a))
        assertTrue(joints.isFractured(0), "35 mrad plastic: fractured")
        assertEquals(0.0, joints.moment(store, 0))
    }

    @Test
    fun `joint forces don't depend on how the joints are split into chunks`() {
        val store = ParticleStore()
        val ids = (0 until 12).map { particle(store, Vector3((it % 4).toDouble() * 3, (it / 4).toDouble() * 3, 0.0)) }
        val list = (0 until 8).map { i -> MomentJoints.Joint(ids[i], ids[i + 4], ids[if (i % 4 == 3) i + 3 else i + 5], 1e6) }
        val joints = MomentJoints(store, list)
        ids.forEachIndexed { i, id -> store.setPosition(id, store.position(id) + Vector3(0.01 * (i % 3), 0.02 * (i % 2), 0.005 * i)) }
        val one = forcesOf(joints, store, 1)
        val four = forcesOf(joints, store, 4)
        for (id in ids) assertTrue((one.getValue(id) - four.getValue(id)).length() < 1e-9 * (1 + one.getValue(id).length()))
    }
}
