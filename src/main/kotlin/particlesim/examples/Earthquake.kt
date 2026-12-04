package particlesim.examples

import particlesim.collision.CollisionSystem
import particlesim.collision.ParticleColliderRule
import particlesim.collision.ParticleCollisionRule
import particlesim.collision.ParticleCollisionSystem
import particlesim.collision.PlaneCollider
import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.core.VectorExpr
import particlesim.physics.ChunkAccumulator
import particlesim.physics.Constraint
import particlesim.physics.Force
import particlesim.physics.Integrator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Synthetic earthquake ground motion along x: a sum of [COMPONENTS] sinusoids with seeded random
 * frequencies (0.3-10 Hz) and phases, their amplitudes shaped by the Clough-Penzien spectrum -
 * the Kanai-Tajimi filter for the soil (peaking near [SOIL_FREQUENCY], damping [SOIL_DAMPING])
 * with a high-pass that keeps the ground from drifting away - under an envelope that rises over
 * [rise] seconds from [start], holds for [strong], and dies away over [decay]. Scaled so the
 * ground's peak acceleration is [peakAcceleration] (m/s²).
 *
 * Only [displacement] is defined; velocity and acceleration are its finite differences, the
 * same way a moving collider gets its velocity (§12.5).
 */
class GroundMotion(
    val peakAcceleration: Double,
    seed: Long = 1,
    val start: Double = 0.0,
    val rise: Double = 2.0,
    val strong: Double = 8.0,
    val decay: Double = 6.0,
) {
    private val omega: DoubleArray
    private val phase: DoubleArray
    private val amplitude: DoubleArray

    init {
        val rng = java.util.Random(seed)
        omega = DoubleArray(COMPONENTS) { 2 * PI * (MIN_FREQUENCY + (MAX_FREQUENCY - MIN_FREQUENCY) * rng.nextDouble()) }
        phase = DoubleArray(COMPONENTS) { 2 * PI * rng.nextDouble() }
        val raw = DoubleArray(COMPONENTS) { i ->
            val w = omega[i]
            val g = 2 * PI * SOIL_FREQUENCY; val f = 2 * PI * HIGH_PASS_FREQUENCY
            val r = w / g
            val kanaiTajimi = (1 + 4 * SOIL_DAMPING * SOIL_DAMPING * r * r) / ((1 - r * r) * (1 - r * r) + 4 * SOIL_DAMPING * SOIL_DAMPING * r * r)
            val highPass = w * w * w * w / ((f * f - w * w) * (f * f - w * w) + 4 * HIGH_PASS_DAMPING * HIGH_PASS_DAMPING * f * f * w * w)
            // Acceleration amplitude from the power spectrum; displacement is that over ω².
            sqrt(kanaiTajimi * highPass) / (w * w)
        }
        // Scale so the sampled peak acceleration is the one asked for.
        var unscaledPeak = 0.0
        var t = start
        val end = start + rise + strong + decay
        while (t < end) {
            unscaledPeak = maxOf(unscaledPeak, abs(secondDifference(raw, t)))
            t += SAMPLE_STEP
        }
        val scale = if (unscaledPeak > 0.0) peakAcceleration / unscaledPeak else 0.0
        amplitude = DoubleArray(COMPONENTS) { raw[it] * scale }
    }

    /** When the shaking has died away. */
    val end: Double get() = start + rise + strong + decay

    /** The envelope: 0 before [start], rising smoothly to 1, holding, then falling smoothly back to 0. */
    fun envelope(t: Double): Double {
        val s = t - start
        return when {
            s <= 0.0 -> 0.0
            s < rise -> sin(PI / 2 * s / rise).let { it * it }
            s < rise + strong -> 1.0
            s < rise + strong + decay -> cos(PI / 2 * (s - rise - strong) / decay).let { it * it }
            else -> 0.0
        }
    }

    private fun displacement(a: DoubleArray, t: Double): Double {
        val e = envelope(t)
        if (e == 0.0) return 0.0
        val s = t - start
        var sum = 0.0
        for (i in a.indices) sum += a[i] * sin(omega[i] * s + phase[i])
        return e * sum
    }

    private fun secondDifference(a: DoubleArray, t: Double): Double =
        (displacement(a, t + SAMPLE_STEP) - 2 * displacement(a, t) + displacement(a, t - SAMPLE_STEP)) / (SAMPLE_STEP * SAMPLE_STEP)

    /** The ground's displacement along x at [t], metres. */
    fun displacement(t: Double): Double = displacement(amplitude, t)

    /** Its acceleration at [t] (a central second difference), m/s². */
    fun acceleration(t: Double): Double = secondDifference(amplitude, t)

    companion object {
        const val COMPONENTS = 60
        const val MIN_FREQUENCY = 0.3
        const val MAX_FREQUENCY = 10.0
        /** Hz: the soil's dominant frequency - firm ground. */
        const val SOIL_FREQUENCY = 2.5
        const val SOIL_DAMPING = 0.6
        const val HIGH_PASS_FREQUENCY = 0.25
        const val HIGH_PASS_DAMPING = 0.6
        const val SAMPLE_STEP = 1e-3
    }
}

/**
 * Drives every member of [group] along x with [motion]: each keeps its starting position plus
 * the ground's displacement, and moves at the ground's velocity - the finite difference of its
 * displacement over the step [dt]. Like a fixed position (§6), so particle collisions treat the
 * members as immovable.
 */
class GroundMotionConstraint(
    private val group: String,
    store: ParticleStore,
    groups: Groups,
    private val motion: GroundMotion,
    private val dt: Double,
    override val name: String? = "ground motion",
) : Constraint {
    private val rest: Map<Int, Vector3> = groups.membersOf(group).associateWith { store.position(it) }

    private fun velocity(t: Double) = Vector3((motion.displacement(t + dt) - motion.displacement(t)) / dt, 0.0, 0.0)

    override fun applyVelocity(store: ParticleStore, groups: Groups, t: Double) {
        val v = velocity(t)
        for (id in rest.keys) store.setVelocity(id, v)
    }

    override fun applyPosition(store: ParticleStore, groups: Groups, t: Double) {
        // The integrator passes the step's start; this step ends at t + dt.
        val d = Vector3(motion.displacement(t + dt), 0.0, 0.0)
        val v = velocity(t)
        for ((id, p) in rest) {
            store.setPosition(id, p + d)
            store.setVelocity(id, v)
        }
    }

    override fun pinnedIds(groups: Groups): Set<Int> = rest.keys
}

/**
 * Damping of each member of [group] against the ground's motion, `F = -rate × m × (v - v_ground)`:
 * mass-proportional (Rayleigh) damping, giving every mode a damping ratio of `rate / (2 ω)` - so
 * [rate] = `2 ζ ω` damps a building's first mode by ζ. Relative to the moving ground, so it
 * damps the building's sway, not its riding along. Stays stable at any rate a step can follow,
 * unlike stiffness damping strong enough to do the same. Live-editable as `rate` (1/s).
 */
class GroundRelativeDamping(
    private val group: String,
    private var rate: Double,
    private val groundVelocity: (t: Double) -> Double,
    override val name: String? = "sway damping",
) : Force, particlesim.physics.EditableFields {
    override fun editableFields() = mapOf<String, particlesim.physics.FieldValue>("rate" to particlesim.physics.FieldValue.Scalar(rate))

    override fun setField(field: String, value: particlesim.physics.FieldValue): Boolean {
        if (field != "rate" || value !is particlesim.physics.FieldValue.Scalar) return false
        rate = value.value
        return true
    }

    override fun accumulate(store: ParticleStore, groups: Groups, t: Double, chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int) {
        if (!groups.isEnabled(group) || rate == 0.0) return
        val vg = groundVelocity(t)
        val members = groups.membersOf(group).toList()
        var i = chunkIndex
        while (i < members.size) {
            val id = members[i]
            val v = store.velocity(id)
            chunk.add(store.slotOf(id), Vector3(v.x - vg, v.y, v.z) * (-rate * store.mass(id)))
            i += chunkCount
        }
    }
}

/**
 * The [BracedFrame] office block in an earthquake (§5.1, §5.4, §6): its column bases ride the
 * ground ([GroundMotion], along x) while the frame above is shaken by its own inertia. Gravity
 * comes on over [GRAVITY_RAMP] seconds; the shaking starts at [QUAKE_START], and the truss's
 * failure is on from then, so members yield in tension and buckle in compression - first
 * wherever the frame is weakest.
 *
 * [peakAcceleration] (in g) sets how hard the ground shakes; [weakStorey] gives the ground
 * storey's wall braces [WEAK_FRACTION] of the others' area - the "soft storey" of a building
 * with an open ground floor - so the damage gathers there. With the same quake (seed 1):
 * - 0.1 g: the regular frame stays elastic; a weak ground storey yields, and only there.
 * - 0.3 g ([MODERATE]): braces buckle slightly all the way up the regular frame; with a weak
 *   ground storey most of the damage is in it.
 * - 1.0 g ([SEVERE]): the regular frame survives, its ground storey damaged; with a weak one
 *   the bottom storeys give way and the roof comes down from 36 m to about 24 m.
 *
 * The frame's first sway mode has a period of 0.70 s. It's damped 5% of critical in that mode
 * (a usual figure for a steel building) by [GroundRelativeDamping] at [SWAY_DAMPING_RATE];
 * members keep the light damping along their length ([DAMPING]) that quiets their own
 * vibration. Once moving its nodes collide with the
 * ground and each other, so if it does come down the floors pile up.
 */
class Earthquake(
    val peakAcceleration: Double = SEVERE,
    val weakStorey: Boolean = true,
    seed: Long = SEED,
    private val integrator: Integrator = Integrator(),
) {
    val store = ParticleStore()
    val groups = Groups()
    val frame = BracedFrame(
        store, groups,
        stiffnessDamping = DAMPING,
        wallBraceArea = { storey -> if (weakStorey && storey == 1) BracedFrame.WALL_BRACE_AREA * WEAK_FRACTION else BracedFrame.WALL_BRACE_AREA },
    )
    val motion = GroundMotion(peakAcceleration * STANDARD_GRAVITY, seed, start = QUAKE_START)

    val gravity = RampedGravity(listOf(BracedFrame.FRAME_GROUP), groups, GRAVITY_RAMP)
    val constraints: List<Constraint> = listOf(GroundMotionConstraint(BracedFrame.BASE_GROUP, store, groups, motion, DT))
    val swayDamping = GroundRelativeDamping(BracedFrame.FRAME_GROUP, SWAY_DAMPING_RATE, { t -> (motion.displacement(t + DT) - motion.displacement(t)) / DT })
    val forces: List<Force> = listOf(frame.truss, gravity, swayDamping)

    val ground = PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(0.0, 1.0, 0.0), name = "ground")
    private val groundCollisions = CollisionSystem(listOf(
        ParticleColliderRule(BracedFrame.FRAME_GROUP, ground, restitution = 0.0, staticFriction = 0.6, kineticFriction = 0.5),
    ))
    private val nodeCollisions = ParticleCollisionSystem(listOf(
        ParticleCollisionRule(groupA = BracedFrame.BUILDING_GROUP, restitution = 0.0, staticFriction = 0.5, kineticFriction = 0.4),
    ))

    private val restRoofX = frame.roofX()

    fun step(t: Double) {
        if (!frame.truss.failure && t >= QUAKE_START) frame.truss.failure = true
        integrator.step(store, groups, forces, constraints, t, DT)
        if (t >= QUAKE_START) {
            groundCollisions.resolve(store, groups, t, DT)
            nodeCollisions.resolve(store, groups, constraints)
        }
    }

    /** How far the roof has swayed from above the ground, metres. */
    fun drift(t: Double): Double = frame.roofX() - restRoofX - motion.displacement(t)

    /** Members buckled, yielded and torn, in each storey (index 0 = the ground storey). */
    fun damageByStorey(): IntArray {
        val counts = IntArray(BracedFrame.STOREYS)
        for (m in frame.members.indices) if (isDamaged(m)) counts[frame.storeys[m] - 1]++
        return counts
    }

    fun isDamaged(member: Int): Boolean =
        frame.truss.isTorn(member) || frame.truss.hasBuckled(member) || frame.truss.yieldStrain(member) > 0.0

    companion object {
        const val DT = 5e-4
        const val GRAVITY_RAMP = 2.0
        const val QUAKE_START = 4.0
        /** Peak ground accelerations, g. */
        const val MODERATE = 0.3
        const val STRONG = 0.6
        const val SEVERE = 1.0
        const val WEAK_FRACTION = 0.35
        /** Seconds: member damping, `c = this × EA / L`. */
        const val DAMPING = 3e-4
        /** 1/s: `2 ζ ω` for 5% in the first sway mode (0.70 s). */
        const val SWAY_DAMPING_RATE = 2 * 0.05 * 2 * PI / 0.70
        const val SEED = 1L
    }
}
