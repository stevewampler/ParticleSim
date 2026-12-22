package particlesim.physics

import particlesim.collision.SpatialGrid
import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import kotlin.math.sqrt

/**
 * A sticky, stretchy liquid (§5.5): Clavet, Beaudoin and Poulin's particle-based viscoelastic
 * fluid ("Particle-based Viscoelastic Fluid Simulation", SCA 2005). Unlike [SphFluid] it works on
 * positions, not forces: each [step] predicts where the particles go, then relaxes their
 * positions toward the rest density, and takes their velocity from how far they moved.
 *
 * - **Double density relaxation**: each particle's density `ρ = Σ (1 − r/h)²` and *near* density
 *   `ρⁿ = Σ (1 − r/h)³` over its neighbours within [interactionRadius] `h`. A pressure
 *   `P = k (ρ − ρ₀)` - negative where the liquid is thin, pulling it together - and a near pressure
 *   `Pⁿ = kⁿ ρⁿ`, always pushing, keeping neighbours apart, move each pair along the line between
 *   them. The pull at the surface is surface tension: a blob rounds up, a stream breaks into
 *   drops. (SPH's pressure here is clamped at zero, so [SphFluid] has none.)
 * - **Viscosity**: pairs lose some of their speed toward or away from each other, linearly in
 *   it, and closing pairs some more, quadratically - honey, thick; water, hardly.
 * - **Elasticity and plasticity**: for slime, springs form between neighbours, with a rest length
 *   that gives way (plastic flow) once stretched or squeezed past a yield ratio, and a spring is
 *   gone once its rest length passes `h`. A strand stretches and holds, then thins and snaps.
 * - **Walls**: planes the liquid can't pass, with friction along them, and stickiness: a liquid
 *   near one is pulled onto it - so it hangs from a ceiling and drips.
 *
 * Neighbours come from the shared spatial grid (§9.3), cells `h` across. The relaxation is
 * Gauss-Seidel - each particle's update sees the ones before it - in the group's order, on one
 * thread; springs are kept in the order they formed, keyed by their two ids. So the result
 * doesn't depend on the thread count (§11), there being only one.
 */
class ViscoelasticFluid(
    private val group: String,
    /** m between particles at rest. */
    val spacing: Double,
    var material: Material,
    var gravity: Vector3 = Vector3(0.0, -9.81, 0.0),
    val walls: List<Wall> = emptyList(),
) {
    /**
     * How a liquid behaves. [stiffness] `k` and [nearStiffness] `kⁿ` (m/s² per unit of density)
     * hold it at its rest density; [linearViscosity] `σ` (1/s) and [quadraticViscosity] `β` (1/m)
     * thicken it; [springStiffness] (1/s², 0 for no springs) makes it elastic, [yieldRatio] `γ` is how far
     * a spring stretches before it gives, and [plasticity] `α` (1/s) how fast it then does;
     * [stickiness] (1/s²) is how hard walls pull it on.
     */
    data class Material(
        val name: String,
        val stiffness: Double,
        val nearStiffness: Double,
        val linearViscosity: Double = 0.0,
        val quadraticViscosity: Double = 0.0,
        val springStiffness: Double = 0.0,
        val yieldRatio: Double = 0.1,
        val plasticity: Double = 0.0,
        val stickiness: Double = 0.0,
    )

    /** A plane through [point] facing [normal] (the liquid's side), with [friction] (0-1, of the
     * slide along it a step stopped) and whether the liquid sticks to it. */
    data class Wall(val point: Vector3, val normal: Vector3, val friction: Double = 0.3, val sticky: Boolean = false) {
        val n: Vector3 = normal.normalized()
    }

    /** `h`: how far particles reach each other. */
    val interactionRadius = RADIUS_IN_SPACINGS * spacing
    private val h = interactionRadius

    /** The density at rest: a particle's, among neighbours on a cubic lattice [spacing] apart. */
    val restDensity: Double = run {
        var rho = 0.0
        val reach = RADIUS_IN_SPACINGS.toInt() + 1
        for (i in -reach..reach) for (j in -reach..reach) for (k in -reach..reach) {
            if (i == 0 && j == 0 && k == 0) continue
            val q = sqrt((i * i + j * j + k * k).toDouble()) / RADIUS_IN_SPACINGS
            if (q < 1) rho += (1 - q) * (1 - q)
        }
        rho
    }

    // Springs, in the order they formed: their ends' member ids and rest lengths.
    private var springA = IntArray(256); private var springB = IntArray(256); private var springL = DoubleArray(256)
    // The same springs' ends as indices into this step's members (-1: no longer one).
    private var springI = IntArray(256); private var springJ = IntArray(256)
    private var springs = 0
    private val springIndex = HashMap<Long, Int>()

    val springCount: Int get() = springs

    /** Whether there's a spring between [a] and [b]. */
    fun hasSpring(a: Int, b: Int): Boolean = key(a, b) in springIndex

    /** The rest length of the spring between [a] and [b], or NaN. */
    fun springRestLength(a: Int, b: Int): Double = springIndex[key(a, b)]?.let { springL[it] } ?: Double.NaN

    /** Advances the liquid [dt], in [substeps] equal steps (the positions corrected after each). */
    fun step(store: ParticleStore, groups: Groups, dt: Double, substeps: Int = 1) {
        if (!groups.isEnabled(group)) return
        val members = groups.membersOf(group).toList()
        val n = members.size
        if (n == 0) return
        val slot = IntArray(n) { store.slotOf(members[it]) }
        val x = DoubleArray(n) { store.xAt(slot[it]) }; val y = DoubleArray(n) { store.yAt(slot[it]) }; val z = DoubleArray(n) { store.zAt(slot[it]) }
        val vx = DoubleArray(n) { store.vxAt(slot[it]) }; val vy = DoubleArray(n) { store.vyAt(slot[it]) }; val vz = DoubleArray(n) { store.vzAt(slot[it]) }
        val index = HashMap<Int, Int>(2 * n)
        for ((k, id) in members.withIndex()) index[id] = k
        for (s in 0 until springs) { springI[s] = index[springA[s]] ?: -1; springJ[s] = index[springB[s]] ?: -1 }
        val each = dt / substeps
        var pairs = neighbourPairs(x, y, z)
        for (sub in 0 until substeps) {
            substep(members, index, x, y, z, vx, vy, vz, pairs, each, formSprings = sub == 0)
            pairs = neighbourPairs(x, y, z)
        }
        for (i in 0 until n) {
            store.setPositionAt(slot[i], x[i], y[i], z[i])
            store.setVelocityAt(slot[i], vx[i], vy[i], vz[i])
        }
    }

    /**
     * One step of [dt]: gravity and the walls' pull, viscosity (from [pairs], found at the step's
     * start), the prediction, springs, the relaxation and the walls - then velocities from how far
     * each particle went. The pairs reach a little past `h`, so ones the step brings within it count.
     */
    private fun substep(
        members: List<Int>, index: Map<Int, Int>,
        x: DoubleArray, y: DoubleArray, z: DoubleArray, vx: DoubleArray, vy: DoubleArray, vz: DoubleArray,
        pairs: Pairs, dt: Double, formSprings: Boolean,
    ) {
        val n = x.size
        val m = material

        // Gravity, and walls pulling on liquid near them.
        val stickRange = STICK_RANGE * h
        for (i in 0 until n) {
            vx[i] += gravity.x * dt; vy[i] += gravity.y * dt; vz[i] += gravity.z * dt
            if (m.stickiness <= 0) continue
            for (w in walls) {
                if (!w.sticky) continue
                val d = (x[i] - w.point.x) * w.n.x + (y[i] - w.point.y) * w.n.y + (z[i] - w.point.z) * w.n.z
                if (d < 0 || d >= stickRange) continue
                val pull = dt * m.stickiness * d * (1 - d / stickRange)
                vx[i] -= w.n.x * pull; vy[i] -= w.n.y * pull; vz[i] -= w.n.z * pull
            }
        }

        // Viscosity: pairs closing on each other lose some of their approach.
        if (m.linearViscosity > 0 || m.quadraticViscosity > 0) {
            for (k in 0 until pairs.size) {
                val i = pairs.a[k]; val j = pairs.b[k]
                val dx = x[j] - x[i]; val dy = y[j] - y[i]; val dz = z[j] - z[i]
                val r = sqrt(dx * dx + dy * dy + dz * dz)
                if (r < 1e-12 || r >= h) continue
                val nx = dx / r; val ny = dy / r; val nz = dz / r
                val u = (vx[i] - vx[j]) * nx + (vy[i] - vy[j]) * ny + (vz[i] - vz[j]) * nz
                // Linear in the pair's speed toward or away from each other, quadratic only closing
                // (Clavet's is only closing: a slumping heap, its neighbours drawing apart, then
                // isn't slowed, and honey spreads like water). At most half of it a pair, so a very
                // thick liquid doesn't overshoot.
                val quadratic = if (u > 0) m.quadraticViscosity * u * u else 0.0
                val change = dt * (1 - r / h) * (m.linearViscosity * u + quadratic)
                val impulse = (if (u > 0) minOf(change, u / 2) else maxOf(change, u / 2)) / 2
                vx[i] -= nx * impulse; vy[i] -= ny * impulse; vz[i] -= nz * impulse
                vx[j] += nx * impulse; vy[j] += ny * impulse; vz[j] += nz * impulse
            }
        }

        // Predict.
        val px = x.copyOf(); val py = y.copyOf(); val pz = z.copyOf()
        for (i in 0 until n) { x[i] += vx[i] * dt; y[i] += vy[i] * dt; z[i] += vz[i] * dt }

        if (m.springStiffness > 0) springs(members, index, x, y, z, pairs, dt, formSprings)
        else if (springs > 0) { springs = 0; springIndex.clear() }
        relax(x, y, z, pairs, dt)

        // Walls: nothing through, and some of the slide along them stopped.
        val r0 = spacing / 2
        for (i in 0 until n) for (w in walls) {
            val d = (x[i] - w.point.x) * w.n.x + (y[i] - w.point.y) * w.n.y + (z[i] - w.point.z) * w.n.z - r0
            if (d >= 0) continue
            x[i] -= w.n.x * d; y[i] -= w.n.y * d; z[i] -= w.n.z * d
            val mx = x[i] - px[i]; val my = y[i] - py[i]; val mz = z[i] - pz[i]
            val along = mx * w.n.x + my * w.n.y + mz * w.n.z
            val tx = mx - w.n.x * along; val ty = my - w.n.y * along; val tz = mz - w.n.z * along
            x[i] -= tx * w.friction; y[i] -= ty * w.friction; z[i] -= tz * w.friction
        }

        for (i in 0 until n) { vx[i] = (x[i] - px[i]) / dt; vy[i] = (y[i] - py[i]) / dt; vz[i] = (z[i] - pz[i]) / dt }
    }

    /** Springs form between neighbours (if [form]), give way past the yield ratio, go once longer than `h`, and pull. */
    private fun springs(members: List<Int>, index: Map<Int, Int>, x: DoubleArray, y: DoubleArray, z: DoubleArray, pairs: Pairs, dt: Double, form: Boolean) {
        val m = material
        if (form) for (k in 0 until pairs.size) {
            val i = pairs.a[k]; val j = pairs.b[k]
            val r = dist(x, y, z, i, j)
            if (r >= h) continue
            val key = key(members[i], members[j])
            if (key in springIndex) continue
            if (springs == springA.size) {
                springA = springA.copyOf(2 * springs); springB = springB.copyOf(2 * springs); springL = springL.copyOf(2 * springs)
                springI = springI.copyOf(2 * springs); springJ = springJ.copyOf(2 * springs)
            }
            springA[springs] = members[i]; springB[springs] = members[j]; springL[springs] = r
            springI[springs] = i; springJ[springs] = j
            springIndex[key] = springs
            springs++
        }
        // Plastic flow: a spring stretched or squeezed past its yield gives way toward its length.
        var kept = 0
        for (s in 0 until springs) {
            val i = springI[s]; val j = springJ[s]
            if (i < 0 || j < 0) continue
            val r = dist(x, y, z, i, j)
            var l = springL[s]
            val give = m.yieldRatio * l
            if (r > l + give) l += dt * m.plasticity * (r - l - give)
            else if (r < l - give) l -= dt * m.plasticity * (l - give - r)
            if (l > h) continue
            springA[kept] = springA[s]; springB[kept] = springB[s]; springL[kept] = l
            springI[kept] = i; springJ[kept] = j
            kept++
        }
        if (kept != springs) {
            springs = kept
            springIndex.clear()
            for (s in 0 until springs) springIndex[key(springA[s], springB[s])] = s
        }
        // Each spring pulls (or pushes) its ends toward its rest length, more weakly the longer it is.
        for (s in 0 until springs) {
            val i = springI[s]; val j = springJ[s]
            val dx = x[j] - x[i]; val dy = y[j] - y[i]; val dz = z[j] - z[i]
            val r = sqrt(dx * dx + dy * dy + dz * dz)
            if (r < 1e-12) continue
            val l = springL[s]
            val d = dt * dt * m.springStiffness * (1 - l / h) * (l - r) / r / 2
            x[i] -= dx * d; y[i] -= dy * d; z[i] -= dz * d
            x[j] += dx * d; y[j] += dy * d; z[j] += dz * d
        }
    }

    /** Double density relaxation, particle by particle, each seeing the moves before it. */
    private fun relax(x: DoubleArray, y: DoubleArray, z: DoubleArray, pairs: Pairs, dt: Double) {
        val m = material
        val n = x.size
        // Each particle's neighbours, both ways, in pair order.
        val count = IntArray(n + 1)
        for (k in 0 until pairs.size) { count[pairs.a[k] + 1]++; count[pairs.b[k] + 1]++ }
        for (i in 0 until n) count[i + 1] += count[i]
        val at = count.copyOf()
        val near = IntArray(2 * pairs.size)
        for (k in 0 until pairs.size) { near[at[pairs.a[k]]++] = pairs.b[k]; near[at[pairs.b[k]]++] = pairs.a[k] }
        val dt2 = dt * dt
        for (i in 0 until n) {
            var rho = 0.0; var rhoNear = 0.0
            for (e in count[i] until count[i + 1]) {
                val q = dist(x, y, z, i, near[e]) / h
                if (q < 1) { val w = 1 - q; rho += w * w; rhoNear += w * w * w }
            }
            val p = m.stiffness * (rho - restDensity)
            val pNear = m.nearStiffness * rhoNear
            var dxi = 0.0; var dyi = 0.0; var dzi = 0.0
            for (e in count[i] until count[i + 1]) {
                val j = near[e]
                val dx = x[j] - x[i]; val dy = y[j] - y[i]; val dz = z[j] - z[i]
                val r = sqrt(dx * dx + dy * dy + dz * dz)
                if (r < 1e-12 || r >= h) continue
                val w = 1 - r / h
                val d = dt2 * (p * w + pNear * w * w) / r / 2
                x[j] += dx * d; y[j] += dy * d; z[j] += dz * d
                dxi -= dx * d; dyi -= dy * d; dzi -= dz * d
            }
            x[i] += dxi; y[i] += dyi; z[i] += dzi
        }
    }

    /** Every pair of members within `h` (a bit over, for the moves in the step), lower index first, in order. */
    private fun neighbourPairs(x: DoubleArray, y: DoubleArray, z: DoubleArray): Pairs {
        val n = x.size
        val reach = h * PAIR_MARGIN
        val grid = SpatialGrid(reach)
        for (i in 0 until n) grid.insert(i, Vector3(x[i], y[i], z[i]))
        val pairs = Pairs()
        val found = IntArray(256)
        for (i in 0 until n) {
            var c = 0; var buf = found
            grid.forEachNeighbor(Vector3(x[i], y[i], z[i])) { j ->
                if (j > i) {
                    val dx = x[j] - x[i]; val dy = y[j] - y[i]; val dz = z[j] - z[i]
                    if (dx * dx + dy * dy + dz * dz < reach * reach) {
                        if (c == buf.size) buf = buf.copyOf(2 * c)
                        buf[c++] = j
                    }
                }
            }
            java.util.Arrays.sort(buf, 0, c)
            for (k in 0 until c) pairs.add(i, buf[k])
        }
        return pairs
    }

    private class Pairs {
        var a = IntArray(1024); var b = IntArray(1024); var size = 0
        fun add(i: Int, j: Int) {
            if (size == a.size) { a = a.copyOf(2 * size); b = b.copyOf(2 * size) }
            a[size] = i; b[size] = j; size++
        }
    }

    private fun dist(x: DoubleArray, y: DoubleArray, z: DoubleArray, i: Int, j: Int): Double {
        val dx = x[j] - x[i]; val dy = y[j] - y[i]; val dz = z[j] - z[i]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    private fun key(a: Int, b: Int): Long = if (a < b) (a.toLong() shl 32) or b.toLong() else (b.toLong() shl 32) or a.toLong()

    companion object {
        /** `h` in particle spacings. */
        const val RADIUS_IN_SPACINGS = 2.0
        /** How far from a sticky wall it pulls, in `h`. */
        const val STICK_RANGE = 0.5
        /** Pairs are found once a step a little beyond `h`, so ones the step brings within it count. */
        const val PAIR_MARGIN = 1.2
    }
}
