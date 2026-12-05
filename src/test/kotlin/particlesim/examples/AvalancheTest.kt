package particlesim.examples

import particlesim.physics.Integrator
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [Avalanche]: a rock slides down the slope as Coulomb friction says, the fence holds the slab
 * until release, the slab runs out farther with less friction, around the houses, and the
 * rockfall's emitter feeds rocks of the right mass. */
class AvalancheTest {
    private fun run(a: Avalanche, until: Double, from: Double = 0.0, each: (Double) -> Unit = {}): Double {
        var t = from
        while (t < until - 1e-9) { a.step(t); t += Avalanche.DT; each(t) }
        return t
    }

    @Test
    fun `a single rock slides down the slope at g (sin θ - μ cos θ)`() {
        val a = Avalanche(rockCount = 1, releaseTime = 0.0)
        val rock = a.rocks().single()
        run(a, 0.5)
        val v0 = a.store.velocity(rock).length()
        run(a, 1.5, from = 0.5)
        val v1 = a.store.velocity(rock).length()
        val theta = Math.toRadians(Avalanche.SLOPE_DEGREES)
        val expected = STANDARD_GRAVITY * (sin(theta) - a.friction * cos(theta))
        assertEquals(expected, v1 - v0, 0.05 * expected)
    }

    @Test
    fun `the fence holds the slab until release, then it runs out farther the less friction there is`() {
        val icy = Avalanche(friction = Avalanche.Friction.ICY.mu, rockCount = 600)
        val rough = Avalanche(friction = Avalanche.Friction.ROUGH.mu, rockCount = 600)
        run(icy, Avalanche.RELEASE_TIME - 0.1)
        assertEquals(0.0, icy.runOut())
        assertTrue(!icy.released)
        assertTrue(icy.meanSpeed() < 1.0, "slab moving at ${icy.meanSpeed()} m/s behind the fence")
        run(icy, 14.0, from = Avalanche.RELEASE_TIME - 0.1)
        run(rough, 14.0)
        assertTrue(icy.released && rough.released)
        assertTrue(icy.runOut() > rough.runOut() + 10.0, "icy ran out ${icy.runOut()} m, rough ${rough.runOut()} m")
        // Nothing ends up inside a house.
        for (a in listOf(icy, rough)) for (house in a.houses) for (id in a.rocks()) {
            val local = a.store.position(id) - house.position
            val inside = kotlin.math.abs(local.x) < house.halfExtents.x && kotlin.math.abs(local.y) < house.halfExtents.y && kotlin.math.abs(local.z) < house.halfExtents.z
            assertTrue(!inside, "rock $id inside ${house.name}")
        }
        // And nothing falls through the slope or the floor.
        for (a in listOf(icy, rough)) for (id in a.rocks()) {
            val p = a.store.position(id)
            assertTrue(p.y > -0.05 && p.y > a.slopeHeight(p.x) - 0.3, "rock $id below ground at $p")
        }
    }

    @Test
    fun `a rockfall feeds rocks from the release time at its rate, each as heavy as its size`() {
        val a = Avalanche(release = Avalanche.Release.ROCKFALL)
        run(a, Avalanche.RELEASE_TIME - 0.05)
        assertEquals(0, a.rocks().size)
        run(a, Avalanche.RELEASE_TIME + 2.0, from = Avalanche.RELEASE_TIME - 0.05)
        assertEquals(2 * Avalanche.ROCKFALL_RATE, a.rocks().size.toDouble(), 2.0)
        for (id in a.rocks()) assertEquals(Avalanche.massOf(a.store.radius(id)!!), a.store.mass(id), 1e-9)
    }

    @Test
    fun `the same with and without the thread pool`() {
        val a = Avalanche(rockCount = 300, integrator = Integrator(chunkCount = 4))
        val b = Avalanche(rockCount = 300, integrator = Integrator(chunkCount = 4, executor = Integrator.sharedPool))
        // Long enough for rock to settle and sleep (§12.7) - who sleeps is the same too.
        run(a, 12.0)
        run(b, 12.0)
        assertTrue(a.store.asleepCount > 0)
        for (id in a.rocks()) {
            assertEquals(a.store.position(id), b.store.position(id))
            assertEquals(a.store.isAsleep(id), b.store.isAsleep(id))
        }
    }

    @Test
    fun `once the avalanche has stopped most of it is asleep, and asleep it stays put`() {
        val a = Avalanche(rockCount = 600)
        run(a, 20.0)
        val rocks = a.rocks()
        assertTrue(a.store.asleepCount > rocks.size / 2, "${a.store.asleepCount} of ${rocks.size} asleep")
        val asleep = rocks.filter { a.store.isAsleep(it) }.associateWith { a.store.position(it) }
        run(a, 21.0, from = 20.0)
        val moved = asleep.count { (id, p) -> a.store.contains(id) && a.store.isAsleep(id) && a.store.position(id) != p }
        assertEquals(0, moved)
    }
}
