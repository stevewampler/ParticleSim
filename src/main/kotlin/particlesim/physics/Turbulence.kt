package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.expr.Noise
import kotlin.math.exp

/**
 * Buoyancy that fades (§5.2): every member of [group] is pushed up with `mass × acceleration ×
 * e^(-age / decaySeconds)`, its age counted from its spawn time - hot gas (a firework's burst
 * smoke) rising at first, then hanging once it has cooled to the air around it. Pair it with a
 * [Drag], which turns the push into a rise speed: with a drag time constant `m / c`, a fresh puff
 * climbs at about `acceleration × m / c` and rises `acceleration × (m / c) × decaySeconds` in all
 * (for a decay much longer than the drag time).
 *
 * Both are editable (§10.4). Strided across chunks; nothing to remember between steps.
 */
class Buoyancy(
    private val group: String,
    private var acceleration: Double,
    private var decaySeconds: Double,
    override val name: String? = null,
) : Force, EditableFields {
    init {
        require(decaySeconds > 0.0) { "decaySeconds must be positive, was $decaySeconds" }
    }

    override fun editableFields(): Map<String, FieldValue> = linkedMapOf(
        "acceleration" to FieldValue.Scalar(acceleration),
        "decaySeconds" to FieldValue.Scalar(decaySeconds),
    )

    override fun setField(field: String, value: FieldValue): Boolean {
        if (value !is FieldValue.Scalar) return false
        when (field) {
            "acceleration" -> acceleration = value.value
            "decaySeconds" -> if (value.value > 0.0) decaySeconds = value.value else return false
            else -> return false
        }
        return true
    }

    override fun accumulate(store: ParticleStore, groups: Groups, t: Double, chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int) {
        if (!groups.isEnabled(group)) return
        val members = groups.membersOf(group).toList()
        var i = chunkIndex
        while (i < members.size) {
            val id = members[i]
            if (store.isAsleep(id)) { i += chunkCount; continue } // §12.7: frozen, no force
            val age = (t - store.spawnTime(id)).coerceAtLeast(0.0)
            chunk.add(store.slotOf(id), 0.0, store.mass(id) * acceleration * exp(-age / decaySeconds), 0.0)
            i += chunkCount
        }
    }
}

/**
 * Turbulent air (§5.2): a smooth, swirling velocity field `u(position, t)` that members of
 * [group] are dragged along by, with force `coefficient × u` - the turbulent part of the air's
 * motion, to add to a [Drag] toward the mean wind with the same coefficient (linear drag adds,
 * so together they drag toward wind + u). It's what spreads a cloud of smoke: neighbouring puffs
 * share an eddy and move together, farther ones don't, so the cloud tears and widens gradually
 * rather than every puff wandering on its own.
 *
 * The field is **curl noise** (Bridson, Hourihan & Nordenstam, "Curl-noise for procedural fluid
 * flow", SIGGRAPH 2007): the curl of three value-noise fields ([Noise]), so it's divergence-free
 * like real (incompressible) air and can't herd puffs into clumps. [eddySize] is the noise's
 * lattice spacing, and the field changes over about [eddyTime] (the noise is sampled at a point
 * drifting through it at one lattice cell per [eddyTime]). [intensity] is the RMS of each
 * component of `u`, m/s. Real near-ground turbulence runs at roughly 10-20% of the mean wind;
 * each scene's numbers are its own choice.
 *
 * A pure function of position and time, so deterministic, and strided across chunks. Every
 * field is editable (§10.4).
 */
class CurlNoiseTurbulence(
    private val group: String,
    private var intensity: Double,
    private var eddySize: Double,
    private var eddyTime: Double,
    private var coefficient: Double,
    override val name: String? = null,
) : Force, EditableFields {
    init {
        require(eddySize > 0.0 && eddyTime > 0.0) { "eddySize and eddyTime must be positive, were $eddySize and $eddyTime" }
    }

    override fun editableFields(): Map<String, FieldValue> = linkedMapOf(
        "intensity" to FieldValue.Scalar(intensity),
        "eddySize" to FieldValue.Scalar(eddySize),
        "eddyTime" to FieldValue.Scalar(eddyTime),
        "coefficient" to FieldValue.Scalar(coefficient),
    )

    override fun setField(field: String, value: FieldValue): Boolean {
        if (value !is FieldValue.Scalar) return false
        val v = value.value
        when (field) {
            "intensity" -> intensity = v
            "eddySize" -> if (v > 0.0) eddySize = v else return false
            "eddyTime" -> if (v > 0.0) eddyTime = v else return false
            "coefficient" -> coefficient = v
            else -> return false
        }
        return true
    }

    /** The turbulent air velocity at [p] at time [t], m/s. */
    fun velocityAt(p: Vector3, t: Double): Vector3 {
        val drift = t / eddyTime
        val x = p.x / eddySize + drift * DRIFT_X
        val y = p.y / eddySize + drift * DRIFT_Y
        val z = p.z / eddySize + drift * DRIFT_Z
        // curl psi, with psi's three components from the same noise at three far-apart offsets;
        // derivatives in lattice units, by central differences.
        val dPzDy = d(x, y, z, OFFSET_Z, 1)
        val dPyDz = d(x, y, z, OFFSET_Y, 2)
        val dPxDz = d(x, y, z, OFFSET_X, 2)
        val dPzDx = d(x, y, z, OFFSET_Z, 0)
        val dPyDx = d(x, y, z, OFFSET_Y, 0)
        val dPxDy = d(x, y, z, OFFSET_X, 1)
        val scale = intensity / CURL_RMS
        return Vector3((dPzDy - dPyDz) * scale, (dPxDz - dPzDx) * scale, (dPyDx - dPxDy) * scale)
    }

    private fun d(x: Double, y: Double, z: Double, offset: Double, axis: Int): Double {
        val ox = x + offset; val oy = y + offset; val oz = z + offset
        val plus = when (axis) {
            0 -> noise(ox + H, oy, oz)
            1 -> noise(ox, oy + H, oz)
            else -> noise(ox, oy, oz + H)
        }
        val minus = when (axis) {
            0 -> noise(ox - H, oy, oz)
            1 -> noise(ox, oy - H, oz)
            else -> noise(ox, oy, oz - H)
        }
        return (plus - minus) / (2 * H)
    }

    private val coords = ThreadLocal.withInitial { DoubleArray(3) }

    private fun noise(x: Double, y: Double, z: Double): Double {
        val c = coords.get()
        c[0] = x; c[1] = y; c[2] = z
        return Noise.eval(c)
    }

    override fun accumulate(store: ParticleStore, groups: Groups, t: Double, chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int) {
        if (!groups.isEnabled(group) || intensity == 0.0) return
        val members = groups.membersOf(group).toList()
        var i = chunkIndex
        while (i < members.size) {
            val id = members[i]
            if (store.isAsleep(id)) { i += chunkCount; continue } // §12.7: frozen, no force
            chunk.add(store.slotOf(id), velocityAt(store.position(id), t) * coefficient)
            i += chunkCount
        }
    }

    private companion object {
        const val H = 1e-4
        /** The RMS of one component of the curl of this value noise, in lattice units -
         * measured (200,000 random samples) - so [intensity] comes out as the RMS of each. */
        const val CURL_RMS = 1.073
        const val OFFSET_X = 0.0
        const val OFFSET_Y = 31.4
        const val OFFSET_Z = 77.7
        // A drift direction not along any lattice axis, so the field doesn't just slide.
        const val DRIFT_X = 0.62
        const val DRIFT_Y = 0.48
        const val DRIFT_Z = 0.37
    }
}
