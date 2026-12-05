package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The magnetic field of a circular current loop (§5.2): radius [radius] m, centred on the z axis
 * at height [z] (its plane square to the axis), carrying [current] A counter-clockwise seen from
 * +z. Exact everywhere off the wire, from the complete elliptic integrals (Simpson et al., "Simple
 * analytic expressions for the magnetic field of a circular current loop", NASA, 2001): with
 * `ρ` the distance from the axis and `ζ` the height above the loop's plane,
 * `α² = a² + ρ² + ζ² − 2aρ`, `β² = a² + ρ² + ζ² + 2aρ`, `k² = 1 − α²/β²`, `C = μ0 I / π`:
 *
 *     Bρ = C ζ / (2 α² β ρ) · [(a² + ρ² + ζ²) E(k²) − α² K(k²)]
 *     Bz = C / (2 α² β)     · [(a² − ρ² − ζ²) E(k²) + α² K(k²)]
 *
 * K and E by the arithmetic-geometric mean, converged to machine precision in a handful of steps.
 */
data class CurrentLoop(val radius: Double, val z: Double, val current: Double) {
    fun field(p: Vector3): Vector3 {
        val a = radius
        val rho = sqrt(p.x * p.x + p.y * p.y)
        val zeta = p.z - z
        val r2 = rho * rho + zeta * zeta
        val alpha2 = a * a + r2 - 2 * a * rho
        val beta2 = a * a + r2 + 2 * a * rho
        val beta = sqrt(beta2)
        val m = 1 - alpha2 / beta2
        val (k, e) = ellipticKE(m)
        val c = MU0 * current / PI
        val bz = c / (2 * alpha2 * beta) * ((a * a - r2) * e + alpha2 * k)
        if (rho < 1e-12 * a) return Vector3(0.0, 0.0, bz)
        val brho = c * zeta / (2 * alpha2 * beta * rho) * ((a * a + r2) * e - alpha2 * k)
        return Vector3(brho * p.x / rho, brho * p.y / rho, bz)
    }

    companion object {
        /** T·m/A. */
        const val MU0 = 4e-7 * PI

        /** The complete elliptic integrals K(m) and E(m) of parameter m = k², 0 ≤ m < 1. */
        fun ellipticKE(m: Double): Pair<Double, Double> {
            var a = 1.0
            var b = sqrt(1 - m)
            var c2 = m
            var sum = 0.5 * c2
            var power = 0.5
            while (abs(a - b) > 1e-15 * a) {
                val an = (a + b) / 2
                val c = (a - b) / 2
                b = sqrt(a * b)
                a = an
                power *= 2
                c2 = c * c
                sum += power * c2
            }
            val k = PI / (2 * a)
            return k to k * (1 - sum)
        }
    }
}

/**
 * The force on charged particles in electric and magnetic fields (§5.2): `q (E + v × B)`, for
 * every member of [group], each with charge [charge] C. Applied the way the Boris pusher moves a
 * charge - half the electric kick, the exact-length rotation about B, the other half kick - so
 * that with the integrator's `v += F/m dt` the velocity lands exactly where Boris puts it: a
 * magnetic field turns a velocity without changing its length (energy conserved however long it
 * runs), which a plain `q v × B` with semi-implicit Euler would not do (it gains energy every
 * turn). That needs the step [dt] the integrator will use. Gyration must still be resolved:
 * `q B dt / m` well under 1.
 */
class LorentzForce(
    private val group: String,
    val charge: Double,
    private val dt: Double,
    private val magnetic: (Vector3) -> Vector3,
    private val electric: (Vector3) -> Vector3 = { Vector3.ZERO },
    override val name: String? = null,
) : Force {
    override fun accumulate(store: ParticleStore, groups: Groups, t: Double, chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int) {
        val members = groups.membersOf(group).toList()
        var i = chunkIndex
        while (i < members.size) {
            val id = members[i]
            val slot = store.slotOf(id)
            val m = store.massAt(slot)
            val p = store.position(id); val v = store.velocity(id)
            chunk.add(slot, (borisVelocity(v, p, m) - v) * (m / dt))
            i += chunkCount
        }
    }

    /** Where Boris takes velocity [v] at [p] in one step, for mass [m]. */
    fun borisVelocity(v: Vector3, p: Vector3, m: Double): Vector3 {
        val qm = charge / m
        val kick = electric(p) * (qm * dt / 2)
        val minus = v + kick
        val tv = magnetic(p) * (qm * dt / 2)
        val s = tv * (2 / (1 + tv.dot(tv)))
        val prime = minus + minus.cross(tv)
        val plus = minus + prime.cross(s)
        return plus + kick
    }
}

/**
 * Coulomb collisions among like charges (§5.2), by Takizuka & Abe's binary-collision method
 * ("A binary collision model for plasma simulation with a particle code", J. Comput. Phys. 25,
 * 1977): between steps, the members of [group] are sorted into cubic cells [cell] m across, paired
 * at random within each cell, and each pair's relative velocity `u` is turned through a random
 * angle - `tan(θ/2)` drawn from a normal distribution of variance
 * `<δ²> = q⁴ n lnΛ / (8π ε0² μ² u³) · Δt` (μ the reduced mass, n the cell's density of real
 * particles, each simulated one standing for [weight]), round a random azimuth. Turning `u` keeps
 * its length, and the pair shares the change in proportion to their masses, so momentum and
 * energy are kept exactly. It scatters velocities - small angles, many times over - which is what
 * lets a magnetic bottle leak: particles are knocked into the loss cone.
 *
 * [boost] multiplies the rate: at a scene's densities real collisions take minutes to matter, a
 * thousand million times the microseconds a scene runs. Pairing draws from one seeded stream, in
 * a fixed order, so the result is the same for any thread count. An odd one out in a cell sits
 * that round out.
 */
class CoulombCollisions(
    private val group: String,
    val charge: Double,
    val weight: Double,
    val boost: Double,
    val cell: Double,
    seed: Long,
    val coulombLog: Double = 15.0,
) {
    private val random = java.util.Random(seed)
    var collisions = 0L
        private set

    /** Collides the group's members over [dt]. */
    fun apply(store: ParticleStore, groups: Groups, dt: Double) {
        val members = groups.membersOf(group).toList()
        val keyed = members.map { id ->
            val p = store.position(id)
            Triple(Math.floor(p.x / cell).toLong(), Math.floor(p.y / cell).toLong(), Math.floor(p.z / cell).toLong()) to id
        }.sortedWith(compareBy({ it.first.first }, { it.first.second }, { it.first.third }, { it.second }))
        var start = 0
        val volume = cell * cell * cell
        while (start < keyed.size) {
            var end = start
            while (end < keyed.size && keyed[end].first == keyed[start].first) end++
            val ids = keyed.subList(start, end).map { it.second }.toMutableList()
            java.util.Collections.shuffle(ids, random)
            val density = weight * ids.size / volume
            var k = 0
            while (k + 1 < ids.size) {
                collide(store, ids[k], ids[k + 1], density, dt)
                k += 2
            }
            start = end
        }
    }

    /** The variance of `tan(θ/2)` for a pair of masses [m1], [m2] meeting at relative speed [u]. */
    fun variance(m1: Double, m2: Double, u: Double, density: Double, dt: Double): Double {
        val mu = m1 * m2 / (m1 + m2)
        val q2 = charge * charge
        return boost * q2 * q2 * density * coulombLog / (8 * PI * EPSILON0 * EPSILON0 * mu * mu * u * u * u) * dt
    }

    private fun collide(store: ParticleStore, a: Int, b: Int, density: Double, dt: Double) {
        val va = store.velocity(a); val vb = store.velocity(b)
        val ma = store.mass(a); val mb = store.mass(b)
        val du = scatter(va - vb, variance(ma, mb, (va - vb).length().coerceAtLeast(1.0), density, dt))
        store.setVelocity(a, va + du * (mb / (ma + mb)))
        store.setVelocity(b, vb - du * (ma / (ma + mb)))
        collisions++
    }

    /** How relative velocity [u] changes when turned through an angle whose `tan(θ/2)` has [variance]. */
    fun scatter(u: Vector3, variance: Double): Vector3 {
        val delta = random.nextGaussian() * sqrt(variance)
        val sinT = 2 * delta / (1 + delta * delta)
        val oneMinusCos = 2 * delta * delta / (1 + delta * delta)
        val phi = 2 * PI * random.nextDouble()
        val cosP = kotlin.math.cos(phi); val sinP = kotlin.math.sin(phi)
        val speed = u.length()
        val perp = sqrt(u.x * u.x + u.y * u.y)
        return if (perp > 1e-12 * speed) Vector3(
            u.x / perp * u.z * sinT * cosP - u.y / perp * speed * sinT * sinP - u.x * oneMinusCos,
            u.y / perp * u.z * sinT * cosP + u.x / perp * speed * sinT * sinP - u.y * oneMinusCos,
            -perp * sinT * cosP - u.z * oneMinusCos,
        ) else Vector3(speed * sinT * cosP, speed * sinT * sinP, -u.z * oneMinusCos)
    }

    companion object {
        /** F/m. */
        const val EPSILON0 = 8.8541878128e-12
        /** 1/(4π ε0), N·m²/C². */
        const val COULOMB = 1 / (4 * PI * EPSILON0)
    }
}
