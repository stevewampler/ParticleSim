package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import kotlin.math.abs
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [CurrentLoop]'s field and [LorentzForce]'s Boris push: gyration, energy, E × B drift. */
class LorentzTest {
    @Test
    fun `the elliptic integrals match tabulated values`() {
        val (k0, e0) = CurrentLoop.ellipticKE(0.0)
        assertEquals(PI / 2, k0, 1e-14); assertEquals(PI / 2, e0, 1e-14)
        val (k, e) = CurrentLoop.ellipticKE(0.5)
        assertEquals(1.8540746773013719, k, 1e-12)
        assertEquals(1.3506438810476755, e, 1e-12)
    }

    @Test
    fun `a loop's field is the textbook one on its axis, and has no divergence off it`() {
        val loop = CurrentLoop(radius = 0.3, z = 0.2, current = 1000.0)
        for (z in listOf(0.2, 0.5, -0.4)) {
            val dz = z - 0.2
            val expected = CurrentLoop.MU0 * 1000.0 * 0.09 / (2 * (0.09 + dz * dz).pow(1.5))
            val b = loop.field(Vector3(0.0, 0.0, z))
            assertEquals(expected, b.z, 1e-12 * expected)
            assertEquals(0.0, b.x); assertEquals(0.0, b.y)
        }
        val h = 1e-5
        for (p in listOf(Vector3(0.1, 0.05, 0.3), Vector3(0.2, -0.1, 0.0), Vector3(0.0, 0.25, 0.6))) {
            fun d(axis: Vector3, pick: (Vector3) -> Double) = (pick(loop.field(p + axis * h)) - pick(loop.field(p - axis * h))) / (2 * h)
            val div = d(Vector3(1.0, 0.0, 0.0)) { it.x } + d(Vector3(0.0, 1.0, 0.0)) { it.y } + d(Vector3(0.0, 0.0, 1.0)) { it.z }
            val scale = loop.field(p).length() / 0.3
            assertTrue(kotlin.math.abs(div) < 1e-5 * scale, "div B $div at $p")
        }
    }

    private class Charge(val b: Vector3, val e: Vector3 = Vector3.ZERO, val dt: Double = 1e-3) {
        val store = ParticleStore()
        val groups = Groups()
        val id = store.create(position = Vector3.ZERO, velocity = Vector3(1.0, 0.0, 0.0), mass = ScalarExpr.of(2.0)).also { groups.add("q", it) }
        val force = LorentzForce("q", charge = 0.5, dt = dt, magnetic = { b }, electric = { e })
        val integrator = Integrator()
        fun run(steps: Int) = repeat(steps) { integrator.step(store, groups, listOf(force), emptyList(), it * dt, dt) }
    }

    @Test
    fun `in a uniform magnetic field a charge circles at its Larmor radius, keeping its speed for thousands of turns`() {
        // q = 0.5, m = 2, B = 4 along z: ω = qB/m = 1 rad/s, r = v/ω = 1 m.
        val c = Charge(Vector3(0.0, 0.0, 4.0))
        val turn = (2 * PI / c.dt).toInt()
        val radii = ArrayList<Double>()
        repeat(4) { c.run(turn / 4); radii += c.store.position(c.id).let { p -> sqrt(p.x * p.x + (p.y + 1.0).pow(2)) } }
        // Counter-clockwise from the origin moving +x for a positive charge in +z: centre (0, -1)... it turns toward -y.
        for (r in radii) assertEquals(1.0, r, 2e-3)
        c.run(3000 * turn / 100)
        assertEquals(1.0, c.store.velocity(c.id).length(), 1e-12)
    }

    @Test
    fun `crossed fields drift a charge at E over B, square to both`() {
        // E along x, B along z: drift E × B / B² along -y at E/B.
        val c = Charge(b = Vector3(0.0, 0.0, 4.0), e = Vector3(0.4, 0.0, 0.0))
        val turns = 20
        val turn = (2 * PI / c.dt).toInt()
        val start = c.store.position(c.id)
        c.run(turns * turn)
        val moved = c.store.position(c.id) - start
        val drift = moved * (1.0 / (turns * turn * c.dt))
        assertEquals(-0.1, drift.y, 2e-3)
        assertEquals(0.0, drift.x, 2e-3)
    }

    @Test
    fun `macroparticles repel by Coulomb's law - gravity with the sign turned - so a ball of them obeys Gauss's law`() {
        // A uniform ball of macroparticles, each W protons; from rest, one step of repulsion alone.
        val e = 1.602176634e-19; val m = 1.67262192e-27; val weight = 1e5
        val radius = 0.01; val count = 2000
        val store = ParticleStore(); val groups = Groups()
        val random = java.util.Random(5)
        repeat(count) {
            var p: Vector3
            do { p = Vector3(random.nextDouble() * 2 - 1, random.nextDouble() * 2 - 1, random.nextDouble() * 2 - 1) } while (p.length() > 1)
            store.create(position = p * radius, mass = ScalarExpr.of(m)).also { groups.add("q", it) }
        }
        val repulsion = NBodyGravity("q", g = -CoulombCollisions.COULOMB * weight * e * e / (m * m), softening = 1e-5)
        val dt = 1e-12
        val before = groups.membersOf("q").associateWith { store.position(it) }
        Integrator(executor = Integrator.sharedPool).step(store, groups, listOf(repulsion), emptyList(), 0.0, dt)
        val radii = before.values.map { it.length() }.sorted()
        // Each proton is pushed outward by the charge inside its radius, as if it sat at the centre:
        // a = (e / m) k Q(r) / r², Q(r) the macroparticles inside × W e.
        val ratios = before.entries.filter { it.value.length() > 0.5 * radius }.map { (id, p) ->
            val r = p.length()
            val inside = radii.binarySearch(r).let { if (it < 0) -it - 1 else it }
            val expected = e / m * CoulombCollisions.COULOMB * inside * weight * e / (r * r)
            val a = store.velocity(id).dot(p * (1 / r)) / dt
            a / expected
        }
        assertEquals(1.0, ratios.average(), 0.05, "outward push over Gauss's law")
    }

    @Test
    fun `collisions keep momentum and energy exactly, and scatter by the variance the formula gives`() {
        val store = ParticleStore(); val groups = Groups()
        val random = java.util.Random(9)
        repeat(200) {
            val v = Vector3(random.nextGaussian(), random.nextGaussian(), random.nextGaussian()) * 3e5
            store.create(position = Vector3(random.nextDouble(), random.nextDouble(), random.nextDouble()) * 0.01, velocity = v, mass = ScalarExpr.of(1.67e-27)).also { groups.add("p", it) }
        }
        fun momentum() = groups.membersOf("p").fold(Vector3.ZERO) { s, id -> s + store.velocity(id) * store.mass(id) }
        fun energy() = groups.membersOf("p").sumOf { 0.5 * store.mass(it) * store.velocity(it).lengthSquared() }
        val p0 = momentum(); val e0 = energy()
        val c = CoulombCollisions("p", 1.602e-19, weight = 1e10, boost = 1e9, cell = 0.02, seed = 1)
        repeat(50) { c.apply(store, groups, 1e-8) }
        assertTrue(c.collisions >= 50 * 100)
        assertTrue((momentum() - p0).length() < 1e-12 * 200 * 1.67e-27 * 3e5, "momentum ${momentum() - p0}")
        assertEquals(e0, energy(), 1e-12 * e0)
        assertTrue(groups.membersOf("p").any { (store.velocity(it) - Vector3.ZERO).length() > 0 })

        // tan(θ/2) normal with variance v: the mean of 1 - cos θ is about 2v, and the speed is kept.
        val u = Vector3(2e5, -1e5, 3e5)
        val v = 1e-4
        var sum = 0.0
        val samples = 20000
        repeat(samples) {
            val turned = u + c.scatter(u, v)
            assertEquals(u.length(), turned.length(), 1e-9 * u.length())
            sum += 1 - turned.dot(u) / u.lengthSquared()
        }
        assertEquals(2 * v, sum / samples, 0.05 * 2 * v)
    }
}
