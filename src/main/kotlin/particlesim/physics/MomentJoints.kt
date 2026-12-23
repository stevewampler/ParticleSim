package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import kotlin.math.acos
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Rigid (moment-resisting) connections between straight members that meet at a node (§5.1) -
 * what makes a steel moment frame stand without braces. Particles carry no rotation, so each
 * [Joint] holds the *angle* between two members' chords at their shared node [Joint.node]: the
 * one from it to [Joint.a] and the one to [Joint.b] (typically a column and a beam, square to
 * each other). Turning one chord against the other takes a moment `M = k (θ - θ0)` at the joint,
 * [Joint.stiffness] `k` in N·m per radian, θ0 the as-built angle. The forces that moment puts on
 * the three particles are `-M ∂θ/∂x` - equal and opposite in total, with no net torque. Each
 * joint acts in its own members' plane: a column with beams along x and along z gets one joint
 * with each, so sway either way is resisted by the beams that way.
 *
 * Damping is on the angle's rate ([stiffnessDamping] seconds: `c = this × k`).
 *
 * **Failure** (§5.4), while [failure] is on: past its [Joint.plasticMoment] a joint turns on at
 * that moment, its rest angle following - a plastic hinge - and once it has turned plastically
 * past its [Joint.fractureRotation] the connection fractures and carries nothing more (the beam
 * hangs on as a pinned member, if the truss still holds it). What has yielded or fractured stays
 * so if [failure] is turned off.
 *
 * The angle's derivative is singular where the chords are in line; joints are meant for members
 * meeting at an angle well away from 0 and 180°, and the sine is floored so a joint folded flat
 * can't divide by zero.
 *
 * Deterministic under chunking (§9.3): joint `i` belongs to chunk `i mod chunkCount`.
 */
class MomentJoints(
    store: ParticleStore,
    val joints: List<Joint>,
    private val stiffnessDamping: Double = 0.0,
    override val name: String? = null,
) : Force, ParticleReferences {
    data class Joint(
        val a: Int,
        val node: Int,
        val b: Int,
        val stiffness: Double,
        val plasticMoment: Double? = null,
        val fractureRotation: Double? = null,
    ) {
        init {
            require(a != node && b != node && a != b) { "a joint needs three different particles" }
            require(stiffness > 0.0) { "a joint's stiffness must be positive" }
        }
    }

    var failure: Boolean = false

    private val slotA = IntArray(joints.size) { store.slotOf(joints[it].a) }
    private val slotN = IntArray(joints.size) { store.slotOf(joints[it].node) }
    private val slotB = IntArray(joints.size) { store.slotOf(joints[it].b) }
    private val k = DoubleArray(joints.size) { joints[it].stiffness }
    private val plasticMoment = DoubleArray(joints.size) { joints[it].plasticMoment ?: Double.POSITIVE_INFINITY }
    private val fractureRotation = DoubleArray(joints.size) { joints[it].fractureRotation ?: Double.POSITIVE_INFINITY }
    /** The as-built angle. */
    private val rest = DoubleArray(joints.size) { angle(store, slotA[it], slotN[it], slotB[it]) }
    /** The angle it carries no moment at now: [rest] moved by plastic rotation. */
    private val plasticRest = rest.copyOf()
    private val fractured = BooleanArray(joints.size)

    fun isFractured(joint: Int): Boolean = fractured[joint]

    /** Fractures every joint with one of its three particles among [ids] (§14.3). */
    override fun forgetParticles(ids: Set<Int>) {
        for (i in joints.indices) if (joints[i].a in ids || joints[i].node in ids || joints[i].b in ids) fractured[i] = true
    }

    /** How far [joint] has turned plastically, radians (0 if it hasn't yielded). */
    fun plasticRotation(joint: Int): Double = abs(plasticRest[joint] - rest[joint])

    /** The angle between [joint]'s chords now, radians. */
    fun angle(store: ParticleStore, joint: Int): Double = angle(store, slotA[joint], slotN[joint], slotB[joint])

    /** The moment [joint] carries now (no damping), N·m: what it really carries, failure included. */
    fun moment(store: ParticleStore, joint: Int): Double {
        if (fractured[joint]) return 0.0
        val m = k[joint] * (angle(store, joint) - plasticRest[joint])
        return if (failure) m.coerceIn(-plasticMoment[joint], plasticMoment[joint]) else m
    }

    /** Fractures [joint] from outside - e.g. the member it holds has failed in shear ([ColumnShear]). */
    fun fracture(joint: Int) { fractured[joint] = true }

    /**
     * The force [joint]'s moment puts on its particle `a` now (no damping), N: `-M ∂θ/∂a`, square
     * to the chord to `a` in the joints' plane, `|M| / |a - node|` - the shear its moment drives
     * through that member. Zero once fractured.
     */
    fun forceOnA(store: ParticleStore, joint: Int): particlesim.core.Vector3 {
        val m = moment(store, joint)
        if (m == 0.0) return particlesim.core.Vector3.ZERO
        val sa = slotA[joint]; val sn = slotN[joint]; val sb = slotB[joint]
        val ux = store.xAt(sa) - store.xAt(sn); val uy = store.yAt(sa) - store.yAt(sn); val uz = store.zAt(sa) - store.zAt(sn)
        val vx = store.xAt(sb) - store.xAt(sn); val vy = store.yAt(sb) - store.yAt(sn); val vz = store.zAt(sb) - store.zAt(sn)
        val lu = sqrt(ux * ux + uy * uy + uz * uz); val lv = sqrt(vx * vx + vy * vy + vz * vz)
        val hux = ux / lu; val huy = uy / lu; val huz = uz / lu
        val cos = ((hux * vx + huy * vy + huz * vz) / lv).coerceIn(-1.0, 1.0)
        val sin = maxOf(sqrt(1.0 - cos * cos), MIN_SINE)
        val g = -1 / (lu * sin)
        return particlesim.core.Vector3(-m * g * (vx / lv - cos * hux), -m * g * (vy / lv - cos * huy), -m * g * (vz / lv - cos * huz))
    }

    override fun accumulate(store: ParticleStore, groups: Groups, t: Double, chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int) {
        val failing = failure
        var i = chunkIndex
        while (i < slotA.size) {
            if (fractured[i]) { i += chunkCount; continue }
            val sa = slotA[i]; val sn = slotN[i]; val sb = slotB[i]
            val ux = store.xAt(sa) - store.xAt(sn); val uy = store.yAt(sa) - store.yAt(sn); val uz = store.zAt(sa) - store.zAt(sn)
            val vx = store.xAt(sb) - store.xAt(sn); val vy = store.yAt(sb) - store.yAt(sn); val vz = store.zAt(sb) - store.zAt(sn)
            val lu = sqrt(ux * ux + uy * uy + uz * uz); val lv = sqrt(vx * vx + vy * vy + vz * vz)
            if (lu < 1e-12 || lv < 1e-12) { i += chunkCount; continue }
            val hux = ux / lu; val huy = uy / lu; val huz = uz / lu
            val hvx = vx / lv; val hvy = vy / lv; val hvz = vz / lv
            val cos = (hux * hvx + huy * hvy + huz * hvz).coerceIn(-1.0, 1.0)
            val theta = acos(cos)
            val sin = maxOf(sqrt(1.0 - cos * cos), MIN_SINE)
            var m = k[i] * (theta - plasticRest[i])
            if (failing) {
                // Each joint belongs to exactly one chunk, so writing its own entries is safe.
                val cap = plasticMoment[i]
                if (m > cap) { plasticRest[i] = theta - cap / k[i]; m = cap }
                else if (m < -cap) { plasticRest[i] = theta + cap / k[i]; m = -cap }
                if (abs(plasticRest[i] - rest[i]) > fractureRotation[i]) {
                    fractured[i] = true
                    i += chunkCount
                    continue
                }
            }
            // ∂θ/∂a = -(v̂ - cosθ û) / (|u| sinθ), ∂θ/∂b likewise, ∂θ/∂node = -(both).
            val gax = -(hvx - cos * hux) / (lu * sin); val gay = -(hvy - cos * huy) / (lu * sin); val gaz = -(hvz - cos * huz) / (lu * sin)
            val gbx = -(hux - cos * hvx) / (lv * sin); val gby = -(huy - cos * hvy) / (lv * sin); val gbz = -(huz - cos * hvz) / (lv * sin)
            if (stiffnessDamping != 0.0) {
                val rate = gax * store.vxAt(sa) + gay * store.vyAt(sa) + gaz * store.vzAt(sa) +
                    gbx * store.vxAt(sb) + gby * store.vyAt(sb) + gbz * store.vzAt(sb) -
                    (gax + gbx) * store.vxAt(sn) - (gay + gby) * store.vyAt(sn) - (gaz + gbz) * store.vzAt(sn)
                m += stiffnessDamping * k[i] * rate
            }
            chunk.add(sa, -m * gax, -m * gay, -m * gaz)
            chunk.add(sb, -m * gbx, -m * gby, -m * gbz)
            chunk.add(sn, m * (gax + gbx), m * (gay + gby), m * (gaz + gbz))
            i += chunkCount
        }
    }

    private fun angle(store: ParticleStore, sa: Int, sn: Int, sb: Int): Double {
        val ux = store.xAt(sa) - store.xAt(sn); val uy = store.yAt(sa) - store.yAt(sn); val uz = store.zAt(sa) - store.zAt(sn)
        val vx = store.xAt(sb) - store.xAt(sn); val vy = store.yAt(sb) - store.yAt(sn); val vz = store.zAt(sb) - store.zAt(sn)
        val cos = (ux * vx + uy * vy + uz * vz) / (sqrt(ux * ux + uy * uy + uz * uz) * sqrt(vx * vx + vy * vy + vz * vz))
        return acos(cos.coerceIn(-1.0, 1.0))
    }

    companion object {
        private const val MIN_SINE = 1e-6
    }
}
