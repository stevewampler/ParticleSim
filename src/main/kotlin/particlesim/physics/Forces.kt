package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import kotlin.math.sqrt

/** Constant acceleration applied to every member of [group] (§5.2) — e.g. `[0, -9.8, 0]`. */
class UniformGravity(
    private val group: String,
    private var acceleration: Vector3,
    override val name: String? = null,
) : Force, UniformFieldForce, EditableFields {
    override fun editableFields(): Map<String, FieldValue> = mapOf("acceleration" to FieldValue.Vector(acceleration))

    override fun setField(field: String, value: FieldValue): Boolean {
        if (field != "acceleration" || value !is FieldValue.Vector) return false
        acceleration = value.value
        return true
    }

    override fun accumulate(
        store: ParticleStore, groups: Groups, t: Double,
        chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int,
    ) {
        if (!groups.isEnabled(group)) return
        val members = groups.membersOf(group).toList()
        var i = chunkIndex
        while (i < members.size) {
            val id = members[i]
            if (store.isAsleep(id)) { i += chunkCount; continue } // §12.7: frozen, no force
            chunk.add(store.slotOf(id), acceleration * store.mass(id))
            i += chunkCount
        }
    }

    /** Uniform everywhere — [position] is unused (§10.2's arrow renderer still needs to pass
     * one, since [UniformFieldForce] is shared with forces that could vary spatially later). */
    override fun sampleAt(position: Vector3, t: Double): Vector3 = acceleration
}

/** Drag/air resistance opposing velocity, linear or quadratic in speed (§5.2). Its
 * `coefficient` is live-editable (§10.4) - N·s/m when linear, kg/m when quadratic.
 *
 * Given an [air] velocity, it drags each particle toward moving air rather than toward rest -
 * the force goes with the particle's velocity relative to the air, so a light particle ends up
 * drifting with it (e.g. fireworks smoke in a breeze). That air velocity is then live-editable
 * too, as the vector field `wind`; without one, still air, and there's no such field. */
class Drag(
    private val group: String,
    private var coefficient: Double,
    private val quadratic: Boolean = false,
    override val name: String? = null,
    private var air: Vector3? = null,
) : Force, EditableFields {
    override fun editableFields(): Map<String, FieldValue> {
        val fields = linkedMapOf<String, FieldValue>("coefficient" to FieldValue.Scalar(coefficient))
        air?.let { fields["wind"] = FieldValue.Vector(it) }
        return fields
    }

    override fun setField(field: String, value: FieldValue): Boolean {
        when {
            field == "coefficient" && value is FieldValue.Scalar -> coefficient = value.value
            field == "wind" && value is FieldValue.Vector && air != null -> air = value.value
            else -> return false
        }
        return true
    }

    override fun accumulate(
        store: ParticleStore, groups: Groups, t: Double,
        chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int,
    ) {
        if (!groups.isEnabled(group)) return
        val still = air ?: Vector3.ZERO
        val members = groups.membersOf(group).toList()
        var i = chunkIndex
        while (i < members.size) {
            val id = members[i]
            if (store.isAsleep(id)) { i += chunkCount; continue } // §12.7: frozen, no force
            val v = store.velocity(id) - still
            val speed = v.length()
            if (speed > 0.0) {
                val magnitude = if (quadratic) coefficient * speed * speed else coefficient * speed
                chunk.add(store.slotOf(id), v * (-magnitude / speed))
            }
            i += chunkCount
        }
    }
}

/**
 * Pairwise Newtonian gravity between every pair of particles in [group] (§5.2). Strides the
 * *outer* index of the O(n²) pair loop across chunks — each chunk still runs the inner loop
 * to completion for its assigned outer indices, so every pair is computed exactly once.
 * [softening] is this force's own minimum-distance floor (§13.2): N-body and spring forces
 * operate at very different distance scales, so each force type owns its own default rather
 * than sharing one global constant.
 */
class NBodyGravity(
    private val group: String,
    private var g: Double = 6.674e-11,
    private var softening: Double = DEFAULT_SOFTENING,
    override val name: String? = null,
) : Force, EditableFields {
    override fun editableFields(): Map<String, FieldValue> = mapOf(
        "g" to FieldValue.Scalar(g),
        "softening" to FieldValue.Scalar(softening),
    )

    override fun setField(field: String, value: FieldValue): Boolean {
        if (value !is FieldValue.Scalar) return false
        when (field) {
            "g" -> g = value.value
            "softening" -> softening = value.value
            else -> return false
        }
        return true
    }

    override fun accumulate(
        store: ParticleStore, groups: Groups, t: Double,
        chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int,
    ) {
        if (!groups.isEnabled(group)) return
        val members = groups.membersOf(group).toList()
        var i = chunkIndex
        while (i < members.size) {
            val idA = members[i]
            val posA = store.position(idA)
            val massA = store.mass(idA)
            for (j in i + 1 until members.size) {
                val idB = members[j]
                val delta = store.position(idB) - posA
                val distSq = delta.lengthSquared() + softening * softening
                val dist = sqrt(distSq)
                val forceMag = g * massA * store.mass(idB) / distSq
                val dir = delta * (1.0 / dist)
                chunk.add(store.slotOf(idA), dir * forceMag)
                chunk.add(store.slotOf(idB), dir * -forceMag)
            }
            i += chunkCount
        }
    }

    companion object {
        const val DEFAULT_SOFTENING = 1e-3
    }
}

/**
 * A spring between exactly two particles (§5.1) — Hooke's law about [restLength], with
 * independent [extensionStiffness]/[compressionStiffness] overriding the symmetric
 * [stiffness] default depending on whether the spring is stretched or compressed. A single
 * spring is one atomic unit of work (nothing to subdivide across chunks), so it always
 * contributes on `chunkIndex == 0`; Phase 4's auto-generated mesh springs (potentially
 * thousands of them) should be one `Force` striding its own pair list like [NBodyGravity],
 * not thousands of individual `Spring` instances that would all collide on chunk 0.
 *
 * Optionally breakable (§5.4): [breakThreshold] is a maximum *displacement from [restLength]*
 * (meters) — the default/symmetric limit; [extensionBreakThreshold]/[compressionBreakThreshold]
 * independently override it, mirroring the stiffness split above. Left at the default
 * [Double.POSITIVE_INFINITY], a spring never breaks. A rope that snaps under tension but goes
 * slack (never breaks) under compression is `extensionBreakThreshold` finite,
 * `compressionBreakThreshold` left at its infinite default.
 */
class Spring(
    private val idA: Int,
    private val idB: Int,
    private val restLength: Double,
    private val stiffness: Double,
    private var extensionStiffness: Double = stiffness,
    private var compressionStiffness: Double = stiffness,
    private val minLength: Double = DEFAULT_MIN_LENGTH,
    private val breakThreshold: Double = Double.POSITIVE_INFINITY,
    private var extensionBreakThreshold: Double = breakThreshold,
    private var compressionBreakThreshold: Double = breakThreshold,
    override val name: String? = null,
) : Force, Breakable, PairwiseForce, EditableFields {
    override val particleA: Int get() = idA
    override val particleB: Int get() = idB

    /** Exposes the extension/compression stiffness pair actually read by [accumulate], plus
     * (§10.4, new requirement) the extension/compression break-threshold pair [shouldBreak]
     * reads — the base [stiffness]/[breakThreshold] constructor defaults are never read again
     * once those pairs are set, so editing either default live would be a silent no-op. */
    override fun editableFields(): Map<String, FieldValue> = mapOf(
        "extensionStiffness" to FieldValue.Scalar(extensionStiffness),
        "compressionStiffness" to FieldValue.Scalar(compressionStiffness),
        "extensionBreakThreshold" to FieldValue.Scalar(extensionBreakThreshold),
        "compressionBreakThreshold" to FieldValue.Scalar(compressionBreakThreshold),
    )

    override fun setField(field: String, value: FieldValue): Boolean {
        if (value !is FieldValue.Scalar || value.value.isNaN()) return false
        when (field) {
            "extensionStiffness" -> extensionStiffness = value.value
            "compressionStiffness" -> compressionStiffness = value.value
            "extensionBreakThreshold" -> extensionBreakThreshold = value.value
            "compressionBreakThreshold" -> compressionBreakThreshold = value.value
            else -> return false
        }
        return true
    }

    override fun accumulate(
        store: ParticleStore, groups: Groups, t: Double,
        chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int,
    ) {
        if (chunkIndex != 0) return
        val delta = store.position(idB) - store.position(idA)
        val length = maxOf(delta.length(), minLength)
        val displacement = length - restLength
        val k = if (displacement > 0.0) extensionStiffness else compressionStiffness
        val dir = delta * (1.0 / length)
        val forceOnB = dir * (-k * displacement)
        chunk.add(store.slotOf(idB), forceOnB)
        chunk.add(store.slotOf(idA), -forceOnB)
    }

    override fun shouldBreak(store: ParticleStore): Boolean {
        val length = (store.position(idB) - store.position(idA)).length()
        val displacement = length - restLength
        return if (displacement >= 0.0) displacement > extensionBreakThreshold else -displacement > compressionBreakThreshold
    }

    override fun breakProximity(store: ParticleStore): Double {
        val length = (store.position(idB) - store.position(idA)).length()
        val displacement = length - restLength
        val threshold = if (displacement >= 0.0) extensionBreakThreshold else compressionBreakThreshold
        if (threshold.isInfinite()) return 0.0
        return kotlin.math.abs(displacement) / threshold
    }

    /** Elastic potential energy stored in the spring at its current length (§11, §13.5). */
    fun potentialEnergy(store: ParticleStore): Double {
        val length = maxOf((store.position(idB) - store.position(idA)).length(), minLength)
        val displacement = length - restLength
        val k = if (displacement > 0.0) extensionStiffness else compressionStiffness
        return 0.5 * k * displacement * displacement
    }

    companion object {
        const val DEFAULT_MIN_LENGTH = 1e-9
    }
}

/**
 * A damper between exactly two particles (§5.1) — force proportional to relative velocity
 * along the connecting axis, direction-dependent on whether the pair is separating
 * (extending) or approaching (compressing). Same single-atomic-work chunking note as
 * [Spring] applies.
 *
 * Optionally breakable (§5.4), same [breakThreshold]/[extensionBreakThreshold]/
 * [compressionBreakThreshold] pattern as [Spring] — but a damper has no rest length to
 * measure a displacement against, so its threshold is a *relative-velocity magnitude*
 * (m/s) instead of a distance: the same quantity its own force law is already keyed on.
 */
class Damper(
    private val idA: Int,
    private val idB: Int,
    private val damping: Double,
    private var extensionDamping: Double = damping,
    private var compressionDamping: Double = damping,
    private val minLength: Double = Spring.DEFAULT_MIN_LENGTH,
    private val breakThreshold: Double = Double.POSITIVE_INFINITY,
    private var extensionBreakThreshold: Double = breakThreshold,
    private var compressionBreakThreshold: Double = breakThreshold,
    override val name: String? = null,
) : Force, Breakable, PairwiseForce, EditableFields {
    override val particleA: Int get() = idA
    override val particleB: Int get() = idB

    /** Same rationale as [Spring.editableFields] — the base [damping]/[breakThreshold] defaults
     * are never read again once their extension/compression pairs are set. */
    override fun editableFields(): Map<String, FieldValue> = mapOf(
        "extensionDamping" to FieldValue.Scalar(extensionDamping),
        "compressionDamping" to FieldValue.Scalar(compressionDamping),
        "extensionBreakThreshold" to FieldValue.Scalar(extensionBreakThreshold),
        "compressionBreakThreshold" to FieldValue.Scalar(compressionBreakThreshold),
    )

    override fun setField(field: String, value: FieldValue): Boolean {
        if (value !is FieldValue.Scalar || value.value.isNaN()) return false
        when (field) {
            "extensionDamping" -> extensionDamping = value.value
            "compressionDamping" -> compressionDamping = value.value
            "extensionBreakThreshold" -> extensionBreakThreshold = value.value
            "compressionBreakThreshold" -> compressionBreakThreshold = value.value
            else -> return false
        }
        return true
    }

    override fun accumulate(
        store: ParticleStore, groups: Groups, t: Double,
        chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int,
    ) {
        if (chunkIndex != 0) return
        val delta = store.position(idB) - store.position(idA)
        val length = maxOf(delta.length(), minLength)
        val dir = delta * (1.0 / length)
        val relativeVelocity = (store.velocity(idB) - store.velocity(idA)).dot(dir)
        val c = if (relativeVelocity > 0.0) extensionDamping else compressionDamping
        val forceOnB = dir * (-c * relativeVelocity)
        chunk.add(store.slotOf(idB), forceOnB)
        chunk.add(store.slotOf(idA), -forceOnB)
    }

    override fun shouldBreak(store: ParticleStore): Boolean {
        val delta = store.position(idB) - store.position(idA)
        val length = maxOf(delta.length(), minLength)
        val dir = delta * (1.0 / length)
        val relativeVelocity = (store.velocity(idB) - store.velocity(idA)).dot(dir)
        return if (relativeVelocity >= 0.0) relativeVelocity > extensionBreakThreshold else -relativeVelocity > compressionBreakThreshold
    }

    override fun breakProximity(store: ParticleStore): Double {
        val delta = store.position(idB) - store.position(idA)
        val length = maxOf(delta.length(), minLength)
        val dir = delta * (1.0 / length)
        val relativeVelocity = (store.velocity(idB) - store.velocity(idA)).dot(dir)
        val threshold = if (relativeVelocity >= 0.0) extensionBreakThreshold else compressionBreakThreshold
        if (threshold.isInfinite()) return 0.0
        return kotlin.math.abs(relativeVelocity) / threshold
    }
}

/**
 * A constant external force applied to every member of [group] — the accumulation-pass
 * implementation of §6's "fixed force" constraint. Mechanically identical to a field force
 * (it just adds a constant vector), so it's implemented as one rather than as a third,
 * separate constraint mechanism.
 */
class ConstantForce(
    private val group: String,
    private val force: Vector3,
    override val name: String? = null,
) : Force {
    override fun accumulate(
        store: ParticleStore, groups: Groups, t: Double,
        chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int,
    ) {
        if (!groups.isEnabled(group)) return
        val members = groups.membersOf(group).toList()
        var i = chunkIndex
        while (i < members.size) {
            chunk.add(store.slotOf(members[i]), force)
            i += chunkCount
        }
    }
}
