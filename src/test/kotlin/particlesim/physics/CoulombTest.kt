package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import kotlin.math.PI
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [Coulomb]: like charges repel, unlike attract, as the pair sum says; a displaced electron ball oscillates at the plasma frequency over √3. */
class CoulombTest {
    private fun forces(force: Force, store: ParticleStore, groups: Groups, chunkCount: Int): Map<Int, Vector3> {
        val total = ChunkAccumulator(store.capacity)
        for (c in 0 until chunkCount) {
            val chunk = ChunkAccumulator(store.capacity)
            force.accumulate(store, groups, 0.0, chunk, c, chunkCount)
            chunk.addInto(total)
        }
        return store.liveIds().associateWith { total.at(store.slotOf(it)) }
    }

    @Test
    fun `opened fully the tree is the pair sum, attracting unlike charges and repelling like ones, on any number of chunks`() {
        val store = ParticleStore(); val groups = Groups()
        val random = java.util.Random(3)
        val charges = HashMap<Int, Double>()
        for ((group, q) in listOf("ions" to 2.0, "electrons" to -1.0)) repeat(40) {
            val id = store.create(position = Vector3(random.nextGaussian(), random.nextGaussian(), random.nextGaussian()))
            groups.add(group, id); charges[id] = q
        }
        val coulomb = Coulomb(listOf(Coulomb.Species("ions", 2.0), Coulomb.Species("electrons", -1.0)), k = 1.5, softening = 0.1, theta = 0.0)
        val got = forces(coulomb, store, groups, 1)
        for (i in charges.keys) {
            var f = Vector3.ZERO
            for (j in charges.keys) if (j != i) {
                val d = store.position(i) - store.position(j)
                val r2 = d.dot(d) + 0.01
                f += d * (1.5 * charges.getValue(i) * charges.getValue(j) / (r2 * sqrt(r2)))
            }
            assertTrue((got.getValue(i) - f).length() < 1e-9 * f.length(), "particle $i: ${got.getValue(i)} against $f")
        }
        assertEquals(got, forces(coulomb, store, groups, 4))
    }

    @Test
    fun `an electron ball displaced from its ions feels the continuum's pull and oscillates at the plasma frequency over root 3`() {
        // Units where k, the charges' size and the electron mass are 1: ions and electrons on the same
        // cubic lattice filling a ball of radius 1, softened at its spacing (so the lattice acts as
        // a continuum), the electrons shifted 0.01 along x. Inside, each electron feels
        // -(4π/3) k ρ q d wherever it is, so the ball oscillates as a whole at
        // ω = √((4π/3) k ρ q / m) = ωp / √3.
        val store = ParticleStore(); val groups = Groups()
        val h = 0.1; val shift = 0.01
        val n = (1.0 / h).toInt() + 1
        for (i in -n..n) for (j in -n..n) for (l in -n..n) {
            val p = Vector3(i * h, j * h, l * h)
            if (p.length() > 1.0) continue
            store.create(position = p, mass = ScalarExpr.of(1.0)).also { groups.add("ions", it) }
            store.create(position = p + Vector3(shift, 0.0, 0.0), mass = ScalarExpr.of(1.0)).also { groups.add("electrons", it) }
        }
        val omega = sqrt(4 * PI / 3 / (h * h * h))
        val coulomb = Coulomb(listOf(Coulomb.Species("ions", 1.0), Coulomb.Species("electrons", -1.0)), k = 1.0, softening = h)
        // The interior, away from the ball's edge (softened over a spacing).
        val inner = groups.membersOf("electrons").filter { store.position(it).length() < 0.5 }
        val first = forces(coulomb, store, groups, 1)
        val pull = inner.map { first.getValue(it).x / (-omega * omega * shift) }
        assertEquals(1.0, pull.average(), 0.03, "the interior's mean pull against the continuum's")
        assertTrue(pull.all { it in 0.8..1.2 }, "each within 20%: ${pull.min()}..${pull.max()}")

        val constraints = listOf(FixedPosition.atCurrentPositions("ions", store, groups))
        val integrator = Integrator(chunkCount = 8, executor = Integrator.sharedPool)
        fun centre() = inner.sumOf { store.position(it).x } / inner.size
        val x0 = centre() - shift
        val dt = 2 * PI / omega / 100
        var t = 0.0
        val crossings = ArrayList<Double>()
        var last = shift
        while (crossings.size < 4) {
            integrator.step(store, groups, listOf(coulomb), constraints, t, dt); t += dt
            val now = centre() - x0
            if ((last > 0) != (now > 0)) crossings += t - dt * now / (now - last)
            last = now
            assertTrue(t < 5 * 2 * PI / omega, "no oscillation")
        }
        // Three half-periods between the first and fourth crossings. (It runs 3-5% long: the
        // ball's soft edge.)
        val period = (crossings.last() - crossings.first()) / 1.5
        assertEquals(2 * PI / omega, period, 0.07 * 2 * PI / omega)
    }
}
