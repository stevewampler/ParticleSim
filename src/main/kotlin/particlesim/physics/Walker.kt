package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import kotlin.math.PI
import kotlin.math.sin

/**
 * A walking person as a point load (§5): each member of [group] is pushed toward walking at
 * [speed] along [heading] (horizontal, whatever the ground is doing beneath it), and loads what
 * it stands on the way a walker's feet do - a vertical force that rises and falls once a step
 * and a smaller sideways one that swings once a stride (two steps: left foot, right foot).
 *
 * - **Walking**: a horizontal acceleration `(speed·heading − v_horizontal) / responseTime`, at
 *   most [maxAcceleration] - like [Pursuit]'s cruise, but toward a fixed heading. It takes out
 *   sideways drift too, so the walker keeps a straight line unless something pushes it off.
 * - **Footfall**: `gaitAmplitude · g · sin(2π · stepRate · t)` upward, about a walker's own
 *   weight. A real footfall force peaks at about 1.4 body weights and dips to 0.6 at
 *   ~2 steps a second, so 0.4 by default. With gravity this never lifts the walker off: it
 *   presses down harder and lighter, as feet do.
 * - **Sway**: `lateralAmplitude · g · sin(π · stepRate · t)` across the heading, the push
 *   against each foot in turn - about 4% of body weight, at half the step rate. Small, but at
 *   about 1 Hz it's what famously set London's Millennium Bridge swaying.
 *
 * Feet need ground: a member falling faster than [FALL_SPEED] gets no force at all (it isn't
 * walking any more, it's falling - off a snapped bridge, say). Nothing else tells it where the
 * ground is: collisions keep it on whatever it walks on.
 *
 * Each member gets its own force in its own chunk, so the result doesn't depend on the chunk
 * count (§9.3).
 */
class Walker(
    private val group: String,
    heading: Vector3,
    private var speed: Double = 1.2,
    private var responseTime: Double = 0.5,
    private var maxAcceleration: Double = 3.0,
    private var stepRate: Double = 2.0,
    private var gaitAmplitude: Double = 0.4,
    private var lateralAmplitude: Double = 0.04,
    private val gravity: Double = 9.81,
    private val up: Vector3 = Vector3(0.0, 1.0, 0.0),
    override val name: String? = null,
) : Force, EditableFields {
    private val heading: Vector3
    private val side: Vector3

    init {
        require(responseTime > 0.0) { "responseTime must be positive, was $responseTime" }
        val flat = heading - up * heading.dot(up)
        require(flat.length() > 1e-9) { "heading must have a horizontal part, was $heading" }
        this.heading = flat.normalized()
        side = this.heading.cross(up).normalized()
    }

    override fun editableFields(): Map<String, FieldValue> = mapOf(
        "speed" to FieldValue.Scalar(speed),
        "responseTime" to FieldValue.Scalar(responseTime),
        "maxAcceleration" to FieldValue.Scalar(maxAcceleration),
        "stepRate" to FieldValue.Scalar(stepRate),
        "gaitAmplitude" to FieldValue.Scalar(gaitAmplitude),
        "lateralAmplitude" to FieldValue.Scalar(lateralAmplitude),
    )

    override fun setField(field: String, value: FieldValue): Boolean {
        if (value !is FieldValue.Scalar || value.value.isNaN()) return false
        when (field) {
            "speed" -> speed = value.value.coerceAtLeast(0.0)
            "responseTime" -> if (value.value > 0.0) responseTime = value.value else return false
            "maxAcceleration" -> maxAcceleration = value.value.coerceAtLeast(0.0)
            "stepRate" -> stepRate = value.value.coerceAtLeast(0.0)
            "gaitAmplitude" -> gaitAmplitude = value.value
            "lateralAmplitude" -> lateralAmplitude = value.value
            else -> return false
        }
        return true
    }

    /** The acceleration (force per unit mass) a member at [velocity] gets at time [t]. */
    fun acceleration(velocity: Vector3, t: Double): Vector3 {
        if (velocity.dot(up) < -FALL_SPEED) return Vector3.ZERO
        val horizontal = velocity - up * velocity.dot(up)
        var walk = (heading * speed - horizontal) * (1.0 / responseTime)
        val length = walk.length()
        if (length > maxAcceleration) walk = walk * (maxAcceleration / length)
        val footfall = up * (gaitAmplitude * gravity * sin(2 * PI * stepRate * t))
        val sway = side * (lateralAmplitude * gravity * sin(PI * stepRate * t))
        return walk + footfall + sway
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
            i += chunkCount
            if (store.isAsleep(id)) continue
            chunk.add(store.slotOf(id), acceleration(store.velocity(id), t) * store.mass(id))
        }
    }

    companion object {
        /** Falling faster than this, a walker has lost its footing: no walking force, m/s. */
        const val FALL_SPEED = 1.5
    }
}
