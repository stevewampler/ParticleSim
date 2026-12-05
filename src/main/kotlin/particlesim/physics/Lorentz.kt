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
