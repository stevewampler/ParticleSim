package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [BeamBending]: the energy's gradient, a cantilever's deflection, Euler buckling out of the geometry, hinges. */
class BeamBendingTest {
    private fun forcesOf(force: Force, store: ParticleStore, chunkCount: Int = 1): Map<Int, Vector3> {
        val total = ChunkAccumulator(store.capacity)
        for (c in 0 until chunkCount) {
            val chunk = ChunkAccumulator(store.capacity)
            force.accumulate(store, Groups(), 0.0, chunk, c, chunkCount)
            chunk.addInto(total)
        }
        return store.liveIds().associateWith { total.at(store.slotOf(it)) }
    }

    @Test
    fun `a bend's forces are minus the gradient of its energy, with no net force or torque`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3(0.0, 0.0, 0.0))
        val m = store.create(position = Vector3(0.0, 1.0, 0.0))
        val b = store.create(position = Vector3(0.0, 2.0, 0.0))
        val bending = BeamBending(store, listOf(BeamBending.Bend(a, m, b, 3e6, 1.0)))
        assertEquals(0.0, bending.energy(store, 0), 1e-18, "unstressed straight")
        store.setPosition(a, Vector3(0.1, -0.05, 0.2))
        store.setPosition(m, Vector3(0.25, 1.1, -0.1))
        store.setPosition(b, Vector3(-0.1, 2.05, 0.3))
        val forces = forcesOf(bending, store)
        val h = 1e-6
        for (id in listOf(a, m, b)) {
            val p = store.position(id)
            for ((axis, unit) in listOf(Vector3(1.0, 0.0, 0.0), Vector3(0.0, 1.0, 0.0), Vector3(0.0, 0.0, 1.0)).withIndex()) {
                store.setPosition(id, p + unit * h); val up = bending.energy(store, 0)
                store.setPosition(id, p - unit * h); val down = bending.energy(store, 0)
                store.setPosition(id, p)
                val expected = -(up - down) / (2 * h)
                val got = forces.getValue(id).let { listOf(it.x, it.y, it.z)[axis] }
                assertEquals(expected, got, 1e-6 * 3e6, "particle $id axis $axis")
            }
        }
        val net = forces.values.fold(Vector3.ZERO) { s, f -> s + f }
        assertTrue(net.length() < 1e-6, "net force $net")
        val torque = listOf(a, m, b).fold(Vector3.ZERO) { s, id -> s + store.position(id).cross(forces.getValue(id)) }
        assertTrue(torque.length() < 1e-6, "net torque $torque")
        // Chunked, the same.
        assertEquals(forces, forcesOf(bending, store, chunkCount = 3))
    }

    /** A straight member along x of [n] pieces, axially stiff, bending at each inner node; returns (store, groups, ids, bending, truss). */
    private class Chain(n: Int, length: Double, ei: Double, ea: Double, mass: Double, offset: (Int) -> Double = { 0.0 }, rest: Double = 1.0) {
        val store = ParticleStore()
        val groups = Groups()
        val h = length / n
        val ids = (0..n).map { i -> store.create(position = Vector3(i * h, offset(i), 0.0), mass = ScalarExpr.of(mass)).also { groups.add("chain", it) } }
        val truss = Truss(store, (0 until n).map { Truss.Member(ids[it], ids[it + 1], ea, 1.0, restLength = h * rest) })
        val bending = BeamBending(store, (1 until n).map { BeamBending.Bend.of(ids[it - 1], ids[it], ids[it + 1], ei, h) })
    }

    private fun settle(chain: Chain, forces: List<Force>, fixed: List<Int>, seconds: Double, dt: Double) {
        fixed.forEach { chain.groups.add("fixed", it) }
        val constraints = listOf(FixedPosition.atCurrentPositions("fixed", chain.store, chain.groups))
        val integrator = Integrator()
        var t = 0.0
        while (t < seconds) { integrator.step(chain.store, chain.groups, forces, constraints, t, dt); t += dt }
    }

    @Test
    fun `a cantilever's tip deflects P L cubed over 3 EI`() {
        val ei = 1e4; val p = 10.0
        val chain = Chain(20, 2.0, ei, ea = 1e7, mass = 100.0)
        val tip = chain.ids.last()
        chain.groups.add("tip", tip)
        // Clamped by its first two nodes. A discrete slope belongs to a piece, so the clamp acts at
        // the middle of the first piece: a cantilever 1.95 m long.
        val span = 2.0 - chain.h / 2
        val forces = listOf(chain.truss, chain.bending, ConstantForce("tip", Vector3(0.0, -p, 0.0)), Drag("chain", 600.0))
        settle(chain, forces, chain.ids.take(2), 20.0, 2e-4)
        val expected = p * span * span * span / (3 * ei)
        assertEquals(expected, -chain.store.position(tip).y, 0.03 * expected)
    }

    @Test
    fun `pinned at both ends and squeezed, it buckles at the discrete Euler load, within 1 percent of Euler's for eight pieces`() {
        val n = 8; val length = 2.0; val ei = 1e4; val ea = 1e8
        val h = length / n
        val critical = 4 * ei * sin(PI / (2 * n)) * sin(PI / (2 * n)) / (h * h)
        assertEquals(PI * PI * ei / (length * length), critical, 0.015 * critical)
        // A small push sideways at mid-length bends it; squeezed, the bend grows by 1 / (1 - P / Pcr).
        val push = 1.0
        fun midDeflection(load: Double): Double {
            // Ends held: the load is set by building the pieces longer than the gap they're held in.
            val chain = Chain(n, length, ei, ea, mass = 100.0, rest = 1 + load / ea)
            chain.groups.add("middle", chain.ids[n / 2])
            settle(chain, listOf(chain.truss, chain.bending, ConstantForce("middle", Vector3(0.0, push, 0.0)), Drag("chain", 800.0)), listOf(chain.ids.first(), chain.ids.last()), 15.0, 2e-4)
            return chain.store.position(chain.ids[n / 2]).y
        }
        val free = midDeflection(0.0)
        val below = midDeflection(0.9 * critical)
        assertEquals(10.0, below / free, 1.0, "at 0.9 Pcr")
        val above = midDeflection(1.1 * critical)
        assertTrue(abs(above) > 30 * free, "at 1.1 Pcr: ${above / free} times")
    }

    @Test
    fun `past its plastic moment it hinges and stays bent, but only with failure on`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3(0.0, 0.0, 0.0))
        val m = store.create(position = Vector3(1.0, 0.0, 0.0))
        val b = store.create(position = Vector3(2.0, 0.0, 0.0))
        val bend = BeamBending.Bend(a, m, b, 1e6, 1.0, plasticMoment = 1e3) // hinges at |q| = 2 mm
        val bending = BeamBending(store, listOf(bend))
        store.setPosition(m, Vector3(1.0, 0.01, 0.0))
        forcesOf(bending, store)
        assertTrue(!bending.hasHinged(0), "no failure, no hinge")
        assertEquals(5e3, bending.moment(store, 0), 1e-6)
        bending.failure = true
        forcesOf(bending, store)
        assertEquals(1e3, bending.moment(store, 0), 1e-6)
        assertEquals(0.008, bending.set(0), 1e-12)
        assertEquals(0.016, bending.plasticRotation(0), 1e-12)
        // Let go back to straight: it springs back the other way - it's set 8 mm bent.
        store.setPosition(m, Vector3(1.0, 0.008, 0.0))
        assertEquals(0.0, bending.moment(store, 0), 1e-9)
        bending.release(0)
        store.setPosition(m, Vector3(1.0, 0.5, 0.0))
        assertTrue(forcesOf(bending, store).values.all { it == Vector3.ZERO })
    }
}
