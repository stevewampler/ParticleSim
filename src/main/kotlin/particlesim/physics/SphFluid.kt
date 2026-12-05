package particlesim.physics

import particlesim.collision.SpatialGrid
import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sqrt
import java.util.concurrent.ExecutorService

/**
 * Smoothed Particle Hydrodynamics (SPH), Muller et al. 2003's real-time formulation: each
 * particle's local density is estimated from nearby particles via a smoothing kernel, and that
 * density (compared against [restDensity]) drives a pressure force that pushes overcrowded
 * regions apart, plus a viscosity force that damps relative velocity between neighbors.
 *
 * Reuses [particlesim.collision.SpatialGrid] for neighbor search, per requirements.md's
 * "shared spatial partitioning" intent - it's a collision-broad-phase type by package, but its
 * only real dependency is [Vector3], and SPH's smoothing radius is exactly the kind of "real,
 * physical cutoff" that class's own doc comment says it's valid for (unlike N-body gravity's
 * unbounded pairwise sum, which it explicitly isn't). Importing across `physics`/`collision`
 * this way doesn't introduce a new circular dependency: `collision` already imports
 * `physics.Constraint` for collider pinning, so the two packages already reference each other
 * within this one Gradle module.
 *
 * Unlike most [Force]s, this one has two sequential passes over the same neighborhoods - every
 * particle's density must be known before any particle's pressure force can be computed - and
 * [Force.accumulate] has no barrier between chunks to enforce that ordering. Rather than trying
 * to make this stride across chunks, [accumulate] does the whole two-pass computation serially
 * and only contributes on `chunkIndex == 0`, the same mechanism `Spring`/`Damper` use for having
 * only one atomic unit of work (see [Force]'s own doc comment) - here the "atomic unit" is the
 * whole fluid, not a single connection, but skipping every other chunk is identical.
 *
 * Pressure is clamped to non-negative (`max(0, gasConstant * (rho - restDensity))`): a sparse
 * neighborhood - a fluid's free surface, where there simply isn't a neighbor on one side - would
 * otherwise report `rho < restDensity` and go negative there, pulling surface particles inward.
 * That's genuine SPH surface tension, but for a real-time simulation it also tends to collapse a
 * free surface into clumps rather than settle into a fluid, so this trades that tension away for
 * stability - a standard simplification for this style of simulation, not an oversight.
 */
class SphFluid(
    private val group: String,
    val restDensity: Double,
    private val gasConstant: Double,
    private val viscosity: Double,
    private val smoothingRadius: Double,
    override val name: String? = null,
    /** Where to compute densities and forces in parallel slices; null for one thread. The
     * result is the same either way. */
    private val executor: ExecutorService? = null,
) : Force {
    private val h = smoothingRadius
    private val h2 = h * h
    private val poly6Coeff = poly6Coefficient(h)
    private val spikyGradCoeff = -45.0 / (PI * h.pow(6))
    private val viscLapCoeff = 45.0 / (PI * h.pow(6))

    override fun accumulate(
        store: ParticleStore,
        groups: Groups,
        t: Double,
        chunk: ChunkAccumulator,
        chunkIndex: Int,
        chunkCount: Int,
    ) {
        if (chunkIndex != 0) return
        if (!groups.isEnabled(group)) return
        val members = groups.membersOf(group).toList()
        val n = members.size
        if (n == 0) return

        // Flat arrays by member index, read once - no boxing, no per-step maps.
        val slot = IntArray(n) { store.slotOf(members[it]) }
        val px = DoubleArray(n) { store.xAt(slot[it]) }
        val py = DoubleArray(n) { store.yAt(slot[it]) }
        val pz = DoubleArray(n) { store.zAt(slot[it]) }
        val vx = DoubleArray(n) { store.vxAt(slot[it]) }
        val vy = DoubleArray(n) { store.vyAt(slot[it]) }
        val vz = DoubleArray(n) { store.vzAt(slot[it]) }
        val mass = DoubleArray(n) { store.mass(members[it]) }

        // Broad-phase only, rebuilt fresh from this step's positions - see SpatialGrid's own
        // doc comment on why that's correct (not just cheap) for a fixed physical cutoff.
        // Members are inserted by index (not id), so a neighbour query hands back indices
        // directly, in the same bucket order as before.
        val grid = SpatialGrid(h)
        for (i in 0 until n) grid.insert(i, Vector3(px[i], py[i], pz[i]))

        val density = DoubleArray(n)
        val neighborsOf = arrayOfNulls<IntArray>(n)
        forEachRange(n) { from, to ->
            val scratch = IntArray(64)
            for (i in from until to) {
                var count = 0
                var buf = scratch
                var rho = 0.0
                for (j in grid.neighbors(Vector3(px[i], py[i], pz[i]))) {
                    val dx = px[j] - px[i]; val dy = py[j] - py[i]; val dz = pz[j] - pz[i]
                    val r2 = dx * dx + dy * dy + dz * dz
                    if (r2 < h2) {
                        if (count == buf.size) buf = buf.copyOf(buf.size * 2)
                        buf[count++] = j
                        rho += mass[j] * poly6Coeff * (h2 - r2).pow(3)
                    }
                }
                density[i] = rho
                neighborsOf[i] = buf.copyOf(count)
            }
        }

        val fxs = DoubleArray(n); val fys = DoubleArray(n); val fzs = DoubleArray(n)
        forEachRange(n) { from, to ->
            for (i in from until to) {
                val pressureI = (gasConstant * (density[i] - restDensity)).coerceAtLeast(0.0)
                var fx = 0.0; var fy = 0.0; var fz = 0.0
                for (j in neighborsOf[i]!!) {
                    if (j == i) continue
                    val dx = px[i] - px[j]; val dy = py[i] - py[j]; val dz = pz[i] - pz[j]
                    val r = sqrt(dx * dx + dy * dy + dz * dz)
                    if (r < 1e-9 || r >= h) continue
                    val rhoJ = density[j]
                    val pressureJ = (gasConstant * (rhoJ - restDensity)).coerceAtLeast(0.0)
                    val inv = 1.0 / r
                    val dirX = dx * inv; val dirY = dy * inv; val dirZ = dz * inv

                    val spiky = spikyGradCoeff * (h - r) * (h - r)
                    val p = -mass[j] * (pressureI + pressureJ) / (2.0 * rhoJ) * spiky
                    fx += dirX * p; fy += dirY * p; fz += dirZ * p

                    val viscLap = viscLapCoeff * (h - r)
                    val v = viscosity * mass[j] / rhoJ * viscLap
                    fx += (vx[j] - vx[i]) * v; fy += (vy[j] - vy[i]) * v; fz += (vz[j] - vz[i]) * v
                }
                fxs[i] = fx; fys[i] = fy; fzs[i] = fz
            }
        }
        for (i in 0 until n) chunk.add(slot[i], fxs[i], fys[i], fzs[i])
        cachedMembers = members; cachedDensity = density; cachedNeighbors = neighborsOf
    }

    /** The last [accumulate]'s members, densities and neighbour lists, for [smoothVelocities]. */
    private var cachedMembers: List<Int>? = null
    private var cachedDensity: DoubleArray? = null
    private var cachedNeighbors: Array<IntArray?>? = null

    /**
     * XSPH velocity smoothing (Monaghan 1989): nudges each particle's velocity [epsilon] of the
     * way toward its neighbours' kernel-weighted mean, `v_i += ε Σ_j 2 m_j / (ρ_i + ρ_j) (v_j − v_i)
     * W_ij`. Call it once a step, after the integration. It keeps neighbouring particles moving
     * together - the water stays coherent - and conserves momentum (each pair's exchange is equal
     * and opposite). In particular it damps the squirt where water piles into a corner: without it,
     * a few particles squeezed out of the pile there are launched far faster than the water around
     * them, a thin jet of spray metres high.
     *
     * Every particle's change is computed from the velocities before any is changed, so the order
     * (and the thread slicing) doesn't matter (§9.3). Right after this force's [accumulate] it
     * reuses that step's neighbour lists and densities (the weights still from the positions now,
     * so each pair's exchange stays equal and opposite) instead of finding them again.
     */
    fun smoothVelocities(store: ParticleStore, groups: Groups, epsilon: Double) {
        if (epsilon <= 0.0 || !groups.isEnabled(group)) return
        val members = groups.membersOf(group).toList()
        val n = members.size
        if (n == 0) return
        val slot = IntArray(n) { store.slotOf(members[it]) }
        val px = DoubleArray(n) { store.xAt(slot[it]) }
        val py = DoubleArray(n) { store.yAt(slot[it]) }
        val pz = DoubleArray(n) { store.zAt(slot[it]) }
        val vx = DoubleArray(n) { store.vxAt(slot[it]) }
        val vy = DoubleArray(n) { store.vyAt(slot[it]) }
        val vz = DoubleArray(n) { store.vzAt(slot[it]) }
        val mass = DoubleArray(n) { store.massAt(slot[it]) }
        val cachedRho = cachedDensity; val cachedNbrs = cachedNeighbors
        if (cachedRho != null && cachedNbrs != null && cachedMembers == members) {
            val dvx = DoubleArray(n); val dvy = DoubleArray(n); val dvz = DoubleArray(n)
            forEachRange(n) { from, to ->
                for (i in from until to) {
                    var ax = 0.0; var ay = 0.0; var az = 0.0
                    for (j in cachedNbrs[i]!!) {
                        if (j == i) continue
                        val dx = px[j] - px[i]; val dy = py[j] - py[i]; val dz = pz[j] - pz[i]
                        val r2 = dx * dx + dy * dy + dz * dz
                        if (r2 < h2) {
                            val w = 2 * mass[j] / (cachedRho[i] + cachedRho[j]) * poly6Coeff * (h2 - r2).pow(3)
                            ax += (vx[j] - vx[i]) * w; ay += (vy[j] - vy[i]) * w; az += (vz[j] - vz[i]) * w
                        }
                    }
                    dvx[i] = epsilon * ax; dvy[i] = epsilon * ay; dvz[i] = epsilon * az
                }
            }
            for (i in 0 until n) store.setVelocityAt(slot[i], vx[i] + dvx[i], vy[i] + dvy[i], vz[i] + dvz[i])
            return
        }
        val grid = SpatialGrid(h)
        for (i in 0 until n) grid.insert(i, Vector3(px[i], py[i], pz[i]))
        val density = DoubleArray(n)
        forEachRange(n) { from, to ->
            for (i in from until to) {
                var rho = 0.0
                grid.forEachNeighbor(Vector3(px[i], py[i], pz[i])) { j ->
                    val dx = px[j] - px[i]; val dy = py[j] - py[i]; val dz = pz[j] - pz[i]
                    val r2 = dx * dx + dy * dy + dz * dz
                    if (r2 < h2) rho += mass[j] * poly6Coeff * (h2 - r2).pow(3)
                }
                density[i] = rho
            }
        }
        val dvx = DoubleArray(n); val dvy = DoubleArray(n); val dvz = DoubleArray(n)
        forEachRange(n) { from, to ->
            for (i in from until to) {
                var ax = 0.0; var ay = 0.0; var az = 0.0
                grid.forEachNeighbor(Vector3(px[i], py[i], pz[i])) { j ->
                    if (j != i) {
                        val dx = px[j] - px[i]; val dy = py[j] - py[i]; val dz = pz[j] - pz[i]
                        val r2 = dx * dx + dy * dy + dz * dz
                        if (r2 < h2) {
                            val w = 2 * mass[j] / (density[i] + density[j]) * poly6Coeff * (h2 - r2).pow(3)
                            ax += (vx[j] - vx[i]) * w; ay += (vy[j] - vy[i]) * w; az += (vz[j] - vz[i]) * w
                        }
                    }
                }
                dvx[i] = epsilon * ax; dvy[i] = epsilon * ay; dvz[i] = epsilon * az
            }
        }
        for (i in 0 until n) store.setVelocityAt(slot[i], vx[i] + dvx[i], vy[i] + dvy[i], vz[i] + dvz[i])
    }

    /** Runs [body] over `0 until n` in slices on [executor] (or all at once without one). Each
     * particle's density and force depend only on this step's positions, written to its own
     * slot, so the slicing never changes the result (§9.3). */
    private fun forEachRange(n: Int, body: (from: Int, to: Int) -> Unit) {
        val pool = executor
        if (pool == null || n < PARALLEL_THRESHOLD) { body(0, n); return }
        val slices = PARALLEL_SLICES
        val futures = (0 until slices).map { k ->
            val from = n * k / slices; val to = n * (k + 1) / slices
            pool.submit { body(from, to) }
        }
        futures.forEach { it.get() }
    }

    companion object {
        /** Fewer members than this aren't worth splitting across threads. */
        private const val PARALLEL_THRESHOLD = 256
        private const val PARALLEL_SLICES = 16

        private fun poly6Coefficient(h: Double) = 315.0 / (64.0 * PI * h.pow(9))

        /**
         * The density this kernel reports for a particle at [at], given a fixed snapshot of
         * [positions] each carrying [particleMass] - a brute-force, one-off measurement (no
         * spatial grid; this runs once at scene-construction time, not every step) meant to
         * calibrate [restDensity] from the packing a scene actually uses, rather than guessing a
         * real-world figure like water's 1000 kg/m^3 that has nothing to do with this
         * simulation's particle spacing, mass, or smoothing radius - see `buildFluid`'s use of
         * this to set its own `restDensity`.
         */
        fun measureDensity(positions: List<Vector3>, at: Vector3, particleMass: Double, smoothingRadius: Double): Double {
            val h2 = smoothingRadius * smoothingRadius
            val coeff = poly6Coefficient(smoothingRadius)
            var rho = 0.0
            for (p in positions) {
                val r2 = (p - at).lengthSquared()
                if (r2 < h2) rho += particleMass * coeff * (h2 - r2).pow(3)
            }
            return rho
        }
    }
}
