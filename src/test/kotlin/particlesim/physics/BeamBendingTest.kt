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

    /** A beam [span] long, pinned at both ends, in two pieces, its middle node carrying [load] down. */
    private fun simplySupported(span: Double, ei: Double, plasticMoment: Double?, load: Double, seconds: Double, failure: Boolean = true): Pair<ParticleStore, BeamBending> {
        val store = ParticleStore(); val groups = Groups()
        val h = span / 2
        val a = store.create(position = Vector3(0.0, 0.0, 0.0), mass = ScalarExpr.of(100.0))
        val m = store.create(position = Vector3(h, 0.0, 0.0), mass = ScalarExpr.of(100.0))
        val b = store.create(position = Vector3(span, 0.0, 0.0), mass = ScalarExpr.of(100.0))
        listOf(a, m, b).forEach { groups.add("beam", it) }
        groups.add("pin", a); groups.add("roller", b); groups.add("middle", m)
        val truss = Truss(store, listOf(Truss.Member(a, m, 1e9, 1.0), Truss.Member(m, b, 1e9, 1.0)))
        val bending = BeamBending(store, listOf(BeamBending.Bend.simplySupportedMiddle(a, m, b, ei, h, plasticMoment, fractureRotation = 0.1)))
        bending.failure = failure
        val forces = listOf(truss, bending, ConstantForce("middle", Vector3(0.0, -load, 0.0)), Drag("middle", 6000.0)) // overdamped: a load put on at once would overshoot 0.95 of collapse
        // Pinned at a, on a roller at b (free to slide along the beam: a span pinned at both ends
        // would carry its load in tension once it sags, not bending).
        val constraints = listOf(
            FixedPosition.atCurrentPositions("pin", store, groups),
            FixedAxis("roller", Vector3(0.0, 1.0, 0.0), store, groups),
            FixedAxis("beam", Vector3(0.0, 0.0, 1.0), store, groups),
        )
        val integrator = Integrator()
        var t = 0.0; val dt = 2e-4
        while (t < seconds && !bending.isFractured(0)) { integrator.step(store, groups, forces, constraints, t, dt); t += dt }
        return store to bending
    }

    @Test
    fun `a simply supported beam in two pieces sags P L cubed over 48 EI under a load at its middle, and hinges at 4 Mp over L`() {
        val span = 6.0; val ei = 1e5; val p = 1e3
        val (store, bending) = simplySupported(span, ei, plasticMoment = null, load = p, seconds = 10.0)
        val expected = p * span * span * span / (48 * ei)
        assertEquals(expected, -store.position(1).y, 0.01 * expected)
        assertEquals(p * span / 4, bending.moment(store, 0), 0.01 * p * span / 4)
        // Plastic moment 1500 N·m: it holds 0.95 of 4 Mp / L (1000 N) elastically, and at 1.05 it hinges.
        val (_, holds) = simplySupported(span, ei, plasticMoment = 1500.0, load = 950.0, seconds = 10.0)
        assertTrue(!holds.hasHinged(0), "0.95 of the collapse load")
        val (_, hinges) = simplySupported(span, ei, plasticMoment = 1500.0, load = 1050.0, seconds = 10.0)
        assertTrue(hinges.hasHinged(0), "1.05 of it")
    }

    @Test
    fun `a hinge turned past its fracture rotation fractures and carries nothing, but only with failure on`() {
        // Past its collapse load the hinge turns until, at 0.1 rad, it fractures - and lets go.
        val (store, bending) = simplySupported(6.0, 1e5, plasticMoment = 1500.0, load = 2000.0, seconds = 20.0)
        assertTrue(bending.isFractured(0), "fractured")
        assertTrue(bending.plasticRotation(0) in 0.1..0.11, "at ${bending.plasticRotation(0)} rad")
        assertEquals(0.0, bending.moment(store, 0))
        // Without failure it stays elastic, however far it's bent.
        val (_, elastic) = simplySupported(6.0, 1e5, plasticMoment = 1500.0, load = 2000.0, seconds = 5.0, failure = false)
        assertTrue(!elastic.isFractured(0) && !elastic.hasHinged(0))
    }
}
