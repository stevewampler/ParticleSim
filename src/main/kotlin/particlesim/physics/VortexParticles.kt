package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import java.util.concurrent.ExecutorService
import kotlin.math.PI
import kotlin.math.sqrt

/**
 * The vortex particle method (§5.2, §9.3): an inviscid flow carried by its vorticity. Each member
 * of [group] carries a vorticity strength `α` (vorticity times the volume it stands for, m⁴/s - a
 * vector, kept here by id: [strength]), and the flow they make moves them and any [tracers] (smoke:
 * massless markers that go wherever the flow takes them). The velocity anywhere is the
 * Biot-Savart law's, summed over the particles, softened over a core [core] across (the
 * Rosenhead-Moore kernel):
 *
 *     u(x) = (1/4π) Σ αⱼ × (x − xⱼ) / (|x − xⱼ|² + σ²)^{3/2}
 *
 * - the same shape of sum as softened gravity, so it's summed by the same Barnes-Hut tree
 * ([BarnesHutGravity.Octree]), each cell standing in with its strengths' sum at their centre,
 * weighted by their size (a ring's strengths cancel, so not their sum's). The tracers' flow is
 * summed at opening angle [theta]; the particles' own at [particleTheta], by default 0 - every
 * pair. The tree's errors aren't quite symmetric, and a ring's flow on itself feeds them back:
 * they seed the waves that break up a real ring, which here, with nothing viscous to stop them,
 * grow until the particles fly apart (two leapfrogging rings, in a few passes). Summed exactly,
 * a ring keeps its symmetry; a few hundred particles cost little that way, and the thousands of
 * tracers, which feed nothing back, are where the tree pays. And as the flow stretches a vortex line its vorticity grows: each
 * particle's strength changes as `dα/dt = (α · ∇) u`, from the same sum's gradient.
 *
 * The particles don't accelerate: [step] sets their velocity to the flow's and moves them, by a
 * second-order Runge-Kutta step (the midpoint's flow) - a first-order step lets a ring drift off
 * its circle. With a [wall] (a plane through `point` facing `normal`, the fluid on that side) the
 * flow can't pass through it: every particle has a mirror image behind it with its strength
 * reflected (the method of images), so the flow along the wall is free but across it nothing.
 *
 * The core should be wider than the particles' spacing along a vortex line, or the line is a
 * string of beads with a lumpy flow. Each target's sum is its own, so with an [executor] the
 * targets are shared out in fixed runs - the same result for any thread count (§11).
 */
class VortexParticles(
    val group: String,
    var core: Double,
    val tracers: String? = null,
    var theta: Double = BarnesHutGravity.DEFAULT_THETA,
    var particleTheta: Double = 0.0,
    val wall: Wall? = null,
    private val executor: ExecutorService? = null,
) {
    /** A plane the flow can't cross: through [point], the fluid on [normal]'s side. */
    data class Wall(val point: Vector3, val normal: Vector3) {
        val n: Vector3 = normal.normalized()
        fun image(p: Vector3): Vector3 = p - n * (2 * (p - point).dot(n))
        /** A strength's mirror image: vorticity is a pseudovector, so its reflection turns over. */
        fun imageStrength(a: Vector3): Vector3 = n * (2 * a.dot(n)) - a
    }

    private val index = HashMap<Int, Int>()
    private var ax = DoubleArray(16); private var ay = DoubleArray(16); private var az = DoubleArray(16)

    /** [id]'s vorticity strength, m⁴/s (zero if it has none). */
    fun strength(id: Int): Vector3 = index[id]?.let { Vector3(ax[it], ay[it], az[it]) } ?: Vector3.ZERO

    fun setStrength(id: Int, alpha: Vector3) {
        val k = index.getOrPut(id) {
            if (index.size == ax.size) { ax = ax.copyOf(2 * ax.size); ay = ay.copyOf(2 * ay.size); az = az.copyOf(2 * az.size) }
            index.size
        }
        ax[k] = alpha.x; ay[k] = alpha.y; az[k] = alpha.z
    }

    /** The flow's velocity at [p]. */
    fun velocityAt(store: ParticleStore, groups: Groups, p: Vector3): Vector3 {
        val sources = Sources(store, groups)
        val out = DoubleArray(6)
        sources.evaluate(p.x, p.y, p.z, 0.0, 0.0, 0.0, false, out, IntArray(STACK))
        return Vector3(out[0], out[1], out[2])
    }

    /** How fast a strength [alpha] at [p] would be stretched by the flow there: `(α · ∇) u`. */
    fun stretchingAt(store: ParticleStore, groups: Groups, p: Vector3, alpha: Vector3): Vector3 {
        val sources = Sources(store, groups)
        val out = DoubleArray(6)
        sources.evaluate(p.x, p.y, p.z, alpha.x, alpha.y, alpha.z, true, out, IntArray(STACK))
        return Vector3(out[3], out[4], out[5])
    }

    /** `(1/2) Σ x × α` over the particles: the flow's impulse (per density), kept with no wall. */
    fun impulse(store: ParticleStore, groups: Groups): Vector3 =
        groups.membersOf(group).fold(Vector3.ZERO) { s, id -> s + store.position(id).cross(strength(id)) * 0.5 }

    /** Advances the particles and tracers by [dt]. */
    fun step(store: ParticleStore, groups: Groups, dt: Double) {
        if (!groups.isEnabled(group)) return
        val members = groups.membersOf(group).toList()
        val smoke = tracers?.let { if (groups.isEnabled(it)) groups.membersOf(it).toList() else null } ?: emptyList()
        val n = members.size; val m = smoke.size
        val px = DoubleArray(n + m); val py = DoubleArray(n + m); val pz = DoubleArray(n + m)
        val sx = DoubleArray(n); val sy = DoubleArray(n); val sz = DoubleArray(n)
        for ((k, id) in (members + smoke).withIndex()) {
            val s = store.slotOf(id); px[k] = store.xAt(s); py[k] = store.yAt(s); pz[k] = store.zAt(s)
        }
        for ((k, id) in members.withIndex()) {
            val a = index[id] ?: continue; sx[k] = ax[a]; sy[k] = ay[a]; sz[k] = az[a]
        }
        // The midpoint's flow, from the flow at the start half a step on.
        val first = rates(px, py, pz, sx, sy, sz, n)
        val hx = DoubleArray(n + m) { px[it] + first[0][it] * dt / 2 }
        val hy = DoubleArray(n + m) { py[it] + first[1][it] * dt / 2 }
        val hz = DoubleArray(n + m) { pz[it] + first[2][it] * dt / 2 }
        val hsx = DoubleArray(n) { sx[it] + first[3][it] * dt / 2 }
        val hsy = DoubleArray(n) { sy[it] + first[4][it] * dt / 2 }
        val hsz = DoubleArray(n) { sz[it] + first[5][it] * dt / 2 }
        val mid = rates(hx, hy, hz, hsx, hsy, hsz, n)
        for ((k, id) in (members + smoke).withIndex()) {
            var p = Vector3(px[k] + mid[0][k] * dt, py[k] + mid[1][k] * dt, pz[k] + mid[2][k] * dt)
            if (wall != null) {
                // Nothing crosses the wall; the flow across it is nearly nil, but a step can overshoot.
                val behind = (p - wall.point).dot(wall.n)
                if (behind < 0) p -= wall.n * behind
            }
            val s = store.slotOf(id)
            store.setPositionAt(s, p.x, p.y, p.z)
            store.setVelocityAt(s, mid[0][k], mid[1][k], mid[2][k])
        }
        for ((k, id) in members.withIndex()) {
            setStrength(id, Vector3(sx[k] + mid[3][k] * dt, sy[k] + mid[4][k] * dt, sz[k] + mid[5][k] * dt))
        }
    }

    /**
     * The flow's velocity at each of the points and, for the first [n] (the particles, of
     * strengths [sx]...), its stretching: six arrays, `u` then `dα/dt`.
     */
    private fun rates(px: DoubleArray, py: DoubleArray, pz: DoubleArray, sx: DoubleArray, sy: DoubleArray, sz: DoubleArray, n: Int): Array<DoubleArray> {
        val sources = Sources(px, py, pz, sx, sy, sz, n)
        val total = px.size
        val out = Array(6) { DoubleArray(total) }
        fun run(from: Int, to: Int) {
            val buffer = DoubleArray(6); val stack = IntArray(STACK)
            for (k in from until to) {
                val particle = k < n
                sources.evaluate(px[k], py[k], pz[k], if (particle) sx[k] else 0.0, if (particle) sy[k] else 0.0, if (particle) sz[k] else 0.0, particle, buffer, stack)
                for (c in 0 until 6) out[c][k] = buffer[c]
            }
        }
        val exec = executor
        if (exec == null || total < 4 * RUNS) run(0, total)
        else {
            val futures = (0 until RUNS).map { r -> exec.submit { run(total * r / RUNS, total * (r + 1) / RUNS) } }
            for (f in futures) try { f.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
        }
        return out
    }

    /** The particles (and their images behind the [wall]) in a tree, ready to sum the flow from. */
    private inner class Sources(px: DoubleArray, py: DoubleArray, pz: DoubleArray, sx: DoubleArray, sy: DoubleArray, sz: DoubleArray, n: Int) {
        constructor(store: ParticleStore, groups: Groups) : this(
            groups.membersOf(group).toList(), store,
        )

        private constructor(members: List<Int>, store: ParticleStore) : this(
            DoubleArray(members.size) { store.position(members[it]).x },
            DoubleArray(members.size) { store.position(members[it]).y },
            DoubleArray(members.size) { store.position(members[it]).z },
            DoubleArray(members.size) { strength(members[it]).x },
            DoubleArray(members.size) { strength(members[it]).y },
            DoubleArray(members.size) { strength(members[it]).z },
            members.size,
        )

        private val count = if (wall != null) 2 * n else n
        private val x = DoubleArray(count); private val y = DoubleArray(count); private val z = DoubleArray(count)
        private val a = Array(3) { DoubleArray(count) }
        private val tree: BarnesHutGravity.Octree?
        private val eps2 = core * core
        private val tracerTheta2 = theta * theta
        private val particleTheta2 = particleTheta * particleTheta

        init {
            for (k in 0 until n) {
                x[k] = px[k]; y[k] = py[k]; z[k] = pz[k]; a[0][k] = sx[k]; a[1][k] = sy[k]; a[2][k] = sz[k]
                if (wall != null) {
                    val p = wall.image(Vector3(px[k], py[k], pz[k])); val s = wall.imageStrength(Vector3(sx[k], sy[k], sz[k]))
                    x[n + k] = p.x; y[n + k] = p.y; z[n + k] = p.z; a[0][n + k] = s.x; a[1][n + k] = s.y; a[2][n + k] = s.z
                }
            }
            val size = DoubleArray(count) { sqrt(a[0][it] * a[0][it] + a[1][it] * a[1][it] + a[2][it] * a[2][it]) }
            tree = if (count == 0) null else BarnesHutGravity.Octree(x, y, z, size, a)
        }

        /** The flow at (tx, ty, tz) into out[0..2], and the stretching of a strength (bx, by, bz) there into out[3..5]. */
        fun evaluate(tx: Double, ty: Double, tz: Double, bx: Double, by: Double, bz: Double, stretch: Boolean, out: DoubleArray, stack: IntArray) {
            out.fill(0.0)
            // A particle's flow (it stretches), or a tracer's.
            val theta2 = if (stretch) particleTheta2 else tracerTheta2
            val t = tree
            if (t != null) {
                var top = 0
                stack[top++] = 0
                while (top > 0) {
                    val node = stack[--top]
                    val c = t.firstChild[node]
                    if (c < 0) {
                        for (i in t.start[node] until t.end[node]) {
                            val k = t.order[i]
                            add(out, tx, ty, tz, bx, by, bz, stretch, x[k], y[k], z[k], a[0][k], a[1][k], a[2][k])
                        }
                        continue
                    }
                    val dx = t.comX[node] - tx; val dy = t.comY[node] - ty; val dz = t.comZ[node] - tz
                    val size = 2 * t.half[node]
                    if (size * size < theta2 * (dx * dx + dy * dy + dz * dz) && !t.inside(node, tx, ty, tz)) {
                        add(out, tx, ty, tz, bx, by, bz, stretch, t.comX[node], t.comY[node], t.comZ[node], t.sumX[node], t.sumY[node], t.sumZ[node])
                    } else {
                        for (k in c until c + t.children[node]) stack[top++] = k
                    }
                }
            }
            for (c in 0 until 6) out[c] *= 1 / (4 * PI)
        }

        /** One source's share: at (qx, qy, qz) of strength (jx, jy, jz). */
        private fun add(
            out: DoubleArray, tx: Double, ty: Double, tz: Double, bx: Double, by: Double, bz: Double, stretch: Boolean,
            qx: Double, qy: Double, qz: Double, jx: Double, jy: Double, jz: Double,
        ) {
            val dx = tx - qx; val dy = ty - qy; val dz = tz - qz
            val r2 = dx * dx + dy * dy + dz * dz + eps2
            val q = 1 / (r2 * sqrt(r2))
            // αⱼ × d
            val cx = jy * dz - jz * dy; val cy = jz * dx - jx * dz; val cz = jx * dy - jy * dx
            out[0] += q * cx; out[1] += q * cy; out[2] += q * cz
            if (stretch) {
                val p3 = 3 * q / r2 * (bx * dx + by * dy + bz * dz)
                // q (αⱼ × αᵢ) − 3p (αᵢ · d)(αⱼ × d)
                out[3] += q * (jy * bz - jz * by) - p3 * cx
                out[4] += q * (jz * bx - jx * bz) - p3 * cy
                out[5] += q * (jx * by - jy * bx) - p3 * cz
            }
        }
    }

    companion object {
        /** Fixed runs the targets are shared out in, whatever the thread count. */
        private const val RUNS = 16
        private const val STACK = 8 * BarnesHutGravity.MAX_DEPTH + 8

        /**
         * Kelvin's speed for a thin ring of circulation [circulation] and radius [radius] whose
         * vorticity is spread by this method's core [core]: `Γ/(4πR) (ln(8R/σ) − 1)`. The constant
         * depends on how the core is spread - a uniform core of radius a has `ln(8R/a) − 1/4` -
         * and for this kernel it's 1: the sum over a finely divided ring comes to 1.000 at
         * σ/R = 0.02 (1.006 at 0.1, the thin-ring formula's own error growing with σ/R).
         */
        fun ringSpeed(circulation: Double, radius: Double, core: Double): Double =
            circulation / (4 * PI * radius) * (kotlin.math.ln(8 * radius / core) - 1)

        /** The strengths of a ring of [count] particles round a circle: `Γ × the arc each stands for`, along it. */
        fun ringStrength(circulation: Double, radius: Double, count: Int): Double = circulation * 2 * PI * radius / count
    }
}
