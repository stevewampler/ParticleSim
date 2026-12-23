package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [LennardJones], [PeriodicBox] and [LangevinThermostat]: a pair rests at 2^(1/6) σ, the force
 * is the potential's slope, nearest images across the box, energy kept with no heat bath, the
 * heat bath brings particles to its temperature, and the virial is each pair's r · f. */
class LennardJonesTest {
    private fun pair(separation: Double, box: PeriodicBox? = null, at: Vector3 = Vector3.ZERO): Triple<ParticleStore, Groups, LennardJones> {
        val store = ParticleStore(); val groups = Groups()
        groups.add("a", store.create(position = at))
        groups.add("a", store.create(position = at + Vector3(separation, 0.0, 0.0)))
        return Triple(store, groups, LennardJones("a", box = box))
    }

    private fun forceOnFirst(store: ParticleStore, groups: Groups, force: Force): Vector3 {
        val chunk = ChunkAccumulator(store.capacity)
        force.accumulate(store, groups, 0.0, chunk, 0, 1)
        return chunk.at(0)
    }

    @Test
    fun `a pair rests at two to the sixth root of sigma, and oscillates about it when pulled apart`() {
        val rest = 2.0.pow(1.0 / 6)
        val (store, groups, lj) = pair(rest)
        assertEquals(0.0, forceOnFirst(store, groups, lj).length(), 1e-12)
        val integrator = Integrator()
        repeat(2000) { integrator.step(store, groups, listOf(lj), emptyList(), it * 0.002, 0.002) }
        assertEquals(rest, store.position(1).x - store.position(0).x, 1e-12, "at rest it stays")

        // Pulled a little apart, it swings back and forth about the rest distance - at the
        // well's curvature: U'' = 57.15 ε/σ² at the minimum, reduced mass 1/2.
        val (s2, g2, lj2) = pair(rest * 1.02)
        var t = 0.0; val dt = 0.001
        var crossings = 0; var last = s2.position(1).x - s2.position(0).x - rest; var firstCross = Double.NaN; var lastCross = 0.0
        var lo = Double.MAX_VALUE; var hi = -Double.MAX_VALUE
        while (t < 20.0) {
            integrator.step(s2, g2, listOf(lj2), emptyList(), t, dt); t += dt
            val d = s2.position(1).x - s2.position(0).x
            lo = minOf(lo, d); hi = maxOf(hi, d)
            if ((d - rest) * last < 0) { crossings++; if (firstCross.isNaN()) firstCross = t; lastCross = t }
            last = d - rest
        }
        assertTrue(lo < rest && hi > rest && lo > rest * 0.97, "swings $lo..$hi about $rest")
        val period = 2 * (lastCross - firstCross) / (crossings - 1)
        val expected = 2 * Math.PI / Math.sqrt(57.146 / 0.5)
        assertEquals(expected, period, 0.03 * expected, "the small swings' period")
    }

    @Test
    fun `the force is the potential's slope, the shifted potential is zero at the cutoff, and nothing reaches past it`() {
        val lj = LennardJones("a")
        assertEquals(-1.0 + 4 * (2.5.pow(-12) - 2.5.pow(-6)) * -1, lj.pairPotential(LennardJones.REST_DISTANCE), 1e-12)
        for (r in listOf(0.95, 1.1, 1.3, 1.8, 2.3)) {
            val h = 1e-6
            val slope = -(lj.pairPotential(r + h) - lj.pairPotential(r - h)) / (2 * h)
            assertEquals(slope, lj.pairForce(r), 1e-6 * maxOf(1.0, abs(slope)), "at $r")
        }
        assertEquals(0.0, lj.pairPotential(2.5 - 1e-12), 1e-9)
        val (store, groups, far) = pair(2.6)
        assertEquals(Vector3.ZERO, forceOnFirst(store, groups, far))
        val (s2, g2, near) = pair(1.3)
        assertEquals(-near.pairForce(1.3), forceOnFirst(s2, g2, near).x, 1e-12, "pushed or pulled along the line between them")
    }

    @Test
    fun `in a periodic box a pair either side of a face feels its nearest images, and leaving through one face comes back in the other`() {
        val box = PeriodicBox(Vector3(0.0, 0.0, 0.0), Vector3(8.0, 8.0, 8.0))
        // 0.2 in from one face and 1.0 in from the other: 1.2 apart across the face.
        val store = ParticleStore(); val groups = Groups()
        groups.add("a", store.create(position = Vector3(0.2, 4.0, 4.0)))
        groups.add("a", store.create(position = Vector3(7.0, 4.0, 4.0)))
        val lj = LennardJones("a", box = box)
        val across = forceOnFirst(store, groups, lj)
        assertEquals(lj.pairForce(1.2), across.x, 1e-9, "pushed away from its neighbour across the face, toward +x")
        assertEquals(lj.pairPotential(1.2), lj.potentialEnergy(store, groups), 1e-12)

        assertEquals(Vector3(7.5, 0.5, 4.0), box.wrap(Vector3(-0.5, 8.5, 4.0)))
        assertEquals(-1.2, box.nearestImage(Vector3(6.8, 0.0, 0.0)).x, 1e-12)
        store.setPosition(0, Vector3(-0.1, 4.0, 4.0))
        box.wrapAll(store, groups, "a")
        assertEquals(7.9, store.position(0).x, 1e-12)
    }

    /** A liquid: 4×4×4 face-centred cubic cells (256 atoms) at density 0.8, started at temperature 1. */
    private fun liquid(thermostat: LangevinThermostat? = null, temperature: Double = 1.0): Triple<ParticleStore, Groups, List<Force>> {
        val store = ParticleStore(); val groups = Groups()
        val a = (4 / 0.8).pow(1.0 / 3); val edge = 4 * a
        val box = PeriodicBox(Vector3.ZERO, Vector3(edge, edge, edge))
        val random = java.util.Random(5)
        val basis = listOf(Vector3(0.0, 0.0, 0.0), Vector3(0.5, 0.5, 0.0), Vector3(0.5, 0.0, 0.5), Vector3(0.0, 0.5, 0.5))
        for (i in 0 until 4) for (j in 0 until 4) for (k in 0 until 4) for (b in basis) {
            val v = Vector3(random.nextGaussian(), random.nextGaussian(), random.nextGaussian()) * sqrt(temperature)
            groups.add("a", store.create(position = (Vector3(i.toDouble(), j.toDouble(), k.toDouble()) + b + Vector3(0.25, 0.25, 0.25)) * a, velocity = v))
        }
        val ids = groups.membersOf("a").toList()
        val drift = ids.fold(Vector3.ZERO) { s, id -> s + store.velocity(id) } * (1.0 / ids.size)
        for (id in ids) store.setVelocity(id, store.velocity(id) - drift)
        return Triple(store, groups, listOfNotNull(LennardJones("a", box = box), thermostat))
    }

    private fun sqrt(x: Double) = kotlin.math.sqrt(x)
    private fun kinetic(store: ParticleStore, groups: Groups) = groups.membersOf("a").sumOf { val v = store.velocity(it); 0.5 * v.dot(v) }

    @Test
    fun `with no heat bath a liquid keeps its energy`() {
        val (store, groups, forces) = liquid()
        val lj = forces[0] as LennardJones
        val box = lj.box!!
        val integrator = Integrator(executor = Integrator.sharedPool)
        val dt = 0.002
        val energies = ArrayList<Double>()
        repeat(5000) {
            integrator.step(store, groups, forces, emptyList(), it * dt, dt)
            box.wrapAll(store, groups, "a")
            if (it >= 1000 && it % 50 == 0) energies += kinetic(store, groups) + lj.potentialEnergy(store, groups)
        }
        val mean = energies.average()
        val ke = kinetic(store, groups)
        // Semi-implicit Euler doesn't keep the energy exactly - it wobbles, but doesn't drift.
        val drift = abs(energies.takeLast(10).average() - energies.take(10).average())
        val wobble = energies.maxOf { abs(it - mean) }
        assertTrue(drift < 0.005 * ke, "drift $drift against kinetic energy $ke")
        assertTrue(wobble < 0.01 * ke, "wobble $wobble against kinetic energy $ke")
    }

    @Test
    fun `the heat bath brings particles to its temperature - three halves kT each - with or without forces between them`() {
        for (withForces in listOf(false, true)) {
            val bath = LangevinThermostat("a", temperature = 1.4, damping = 2.0, dt = 0.002, seed = 9)
            val (store, groups, forces) = liquid(bath, temperature = 0.2)
            val used = if (withForces) forces else listOf(bath)
            val box = (forces[0] as LennardJones).box!!
            val integrator = Integrator()
            val temps = ArrayList<Double>()
            repeat(6000) {
                integrator.step(store, groups, used, emptyList(), it * 0.002, 0.002)
                box.wrapAll(store, groups, "a")
                if (it > 2000 && it % 10 == 0) temps += 2 * kinetic(store, groups) / (3 * 256)
            }
            // The kick and drag are both from the velocity at the step's start, which runs it a
            // little hot, by about γ dt / 2.
            assertEquals(1.4, temps.average(), 0.04, "with${if (withForces) "" else "out"} forces between them")
        }
    }

    @Test
    fun `the result is the same on the thread pool as on one thread, kicks and all`() {
        fun run(executor: java.util.concurrent.ExecutorService?): List<Vector3> {
            val bath = LangevinThermostat("a", temperature = 1.0, damping = 1.0, dt = 0.002, seed = 3)
            val (store, groups, forces) = liquid(bath)
            val integrator = Integrator(executor = executor)
            repeat(300) { integrator.step(store, groups, forces, emptyList(), it * 0.002, 0.002) }
            return groups.membersOf("a").map { store.position(it) }
        }
        assertEquals(run(null), run(Integrator.sharedPool))
    }

    @Test
    fun `the virial of a pair is its separation times the force between them, across a periodic box's face too`() {
        for (r in listOf(1.0, 1.2, 2.0, 2.6)) {
            val (store, groups, lj) = pair(r)
            assertEquals(r * lj.pairForce(r), lj.virial(store, groups), 1e-12, "at $r σ")
        }
        // Either side of a face of a box 10 σ across, 1.3 σ apart by their nearest images.
        val box = PeriodicBox(Vector3(-5.0, -5.0, -5.0), Vector3(10.0, 10.0, 10.0))
        val store = ParticleStore(); val groups = Groups()
        groups.add("a", store.create(position = Vector3(4.4, 0.0, 0.0)))
        groups.add("a", store.create(position = Vector3(-4.3, 0.0, 0.0)))
        val lj = LennardJones("a", box = box)
        assertEquals(1.3 * lj.pairForce(1.3), lj.virial(store, groups), 1e-9)
    }
}
