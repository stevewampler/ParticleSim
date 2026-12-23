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
 * Synthetic earthquake ground motion along one direction: a sum of [COMPONENTS] sinusoids with
 * seeded random frequencies (0.3-10 Hz) and phases, their amplitudes shaped by the Clough-Penzien
 * spectrum - the Kanai-Tajimi filter for the soil (peaking near its soil frequency, by default
 * [SOIL_FREQUENCY]; damping [SOIL_DAMPING])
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
    /** Hz: the soil's dominant frequency. */
    soilFrequency: Double = SOIL_FREQUENCY,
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
            val g = 2 * PI * soilFrequency; val f = 2 * PI * HIGH_PASS_FREQUENCY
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

    /** The ground's displacement at [t], metres. */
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
 * Ground shaking in all three directions. Only [displacement] is defined; velocity and acceleration
 * are its finite differences, the same way a moving collider gets its velocity (§12.5).
 */
interface Shaking {
    val start: Double
    /** When the shaking has died away. */
    val end: Double

    /** The ground's displacement from where it started, metres. */
    fun displacement(t: Double): Vector3

    /** Its velocity over the step from [t] to [t] + [dt]. */
    fun velocity(t: Double, dt: Double): Vector3 = (displacement(t + dt) - displacement(t)) * (1.0 / dt)

    /** Its acceleration at [t] (a central second difference), m/s². */
    fun acceleration(t: Double): Vector3 {
        val h = GroundMotion.SAMPLE_STEP
        return (displacement(t + h) - displacement(t) * 2.0 + displacement(t - h)) * (1.0 / (h * h))
    }
}

/** This motion as shaking along x alone. */
fun GroundMotion.alongX(): Shaking = object : Shaking {
    override val start = this@alongX.start
    override val end = this@alongX.end
    override fun displacement(t: Double) = Vector3(this@alongX.displacement(t), 0.0, 0.0)
}

/**
 * Synthetic shaking three ways, each an independent [GroundMotion]: along x scaled to
 * [peakAcceleration] (the same motion as a one-way quake of that seed), along z to
 * [SECOND_HORIZONTAL] of it, and up and down to [VERTICAL_RATIO] of it with the soil's frequency
 * at [VERTICAL_SOIL_FREQUENCY] - vertical shaking is weaker and quicker than horizontal.
 */
class SyntheticShaking(val peakAcceleration: Double, seed: Long = 1, override val start: Double = 0.0) : Shaking {
    val x = GroundMotion(peakAcceleration, seed, start)
    val z = GroundMotion(peakAcceleration * SECOND_HORIZONTAL, particlesim.lifecycle.Emitter.mixSeed(seed, "second horizontal"), start)
    val y = GroundMotion(peakAcceleration * VERTICAL_RATIO, particlesim.lifecycle.Emitter.mixSeed(seed, "vertical"), start, soilFrequency = VERTICAL_SOIL_FREQUENCY)
    override val end: Double get() = x.end

    override fun displacement(t: Double) = Vector3(x.displacement(t), y.displacement(t), z.displacement(t))

    companion object {
        const val SECOND_HORIZONTAL = 0.85
        /** The usual engineering ratio of vertical to horizontal peak ground acceleration. */
        const val VERTICAL_RATIO = 2.0 / 3.0
        const val VERTICAL_SOIL_FREQUENCY = 6.0
    }
}

/**
 * A recorded accelerogram: ground acceleration sampled every [dt] seconds, in m/s². Its velocity
 * and displacement are integrated exactly as if the acceleration ran straight between samples,
 * after a baseline correction - a quadratic through the origin fitted to the raw velocity and
 * taken off - so the record's small offsets don't send the ground drifting away. The last
 * [TAPER] seconds are tapered to nothing.
 */
class Accelerogram(val dt: Double, rawAcceleration: DoubleArray) {
    val acceleration: DoubleArray
    private val velocity: DoubleArray
    private val displacement: DoubleArray
    val duration: Double get() = dt * (acceleration.size - 1)

    init {
        val n = rawAcceleration.size
        require(n >= 3) { "a record needs samples" }
        val taperSamples = minOf(n - 1, (TAPER / dt).toInt())
        val a = DoubleArray(n) { i ->
            val left = n - 1 - i
            val w = if (left < taperSamples) 0.5 * (1 - kotlin.math.cos(PI * left / taperSamples)) else 1.0
            rawAcceleration[i] * w
        }
        // Raw velocity, then the least-squares fit v ≈ c1 t + c2 t² taken off the acceleration.
        val v = DoubleArray(n)
        for (i in 1 until n) v[i] = v[i - 1] + dt * (a[i - 1] + a[i]) / 2
        var s22 = 0.0; var s23 = 0.0; var s33 = 0.0; var s2v = 0.0; var s3v = 0.0
        for (i in 0 until n) {
            val t = i * dt
            s22 += t * t; s23 += t * t * t; s33 += t * t * t * t; s2v += t * v[i]; s3v += t * t * v[i]
        }
        val det = s22 * s33 - s23 * s23
        val c1 = (s2v * s33 - s3v * s23) / det
        val c2 = (s22 * s3v - s23 * s2v) / det
        acceleration = DoubleArray(n) { a[it] - c1 - 2 * c2 * it * dt }
        velocity = DoubleArray(n)
        displacement = DoubleArray(n)
        for (i in 1 until n) {
            val a0 = acceleration[i - 1]; val a1 = acceleration[i]
            velocity[i] = velocity[i - 1] + dt * (a0 + a1) / 2
            displacement[i] = displacement[i - 1] + dt * velocity[i - 1] + dt * dt * (2 * a0 + a1) / 6
        }
    }

    /** The ground's displacement [s] seconds into the record, metres (held at its last value after). */
    fun displacementAt(s: Double): Double {
        if (s <= 0.0) return 0.0
        val last = acceleration.size - 1
        if (s >= duration) return displacement[last]
        val i = (s / dt).toInt().coerceAtMost(last - 1)
        val tau = s - i * dt
        val a0 = acceleration[i]; val a1 = acceleration[i + 1]
        return displacement[i] + velocity[i] * tau + a0 * tau * tau / 2 + (a1 - a0) * tau * tau * tau / (6 * dt)
    }

    /** The largest sampled acceleration either way, m/s². */
    val peak: Double get() = acceleration.maxOf { abs(it) }

    companion object {
        const val TAPER = 2.0

        /** A record from the classpath: `#` comments, a `dt <seconds>` line, then one sample a line in g. */
        fun resource(path: String): Accelerogram {
            val text = Accelerogram::class.java.getResourceAsStream(path)?.bufferedReader()?.readText()
                ?: throw IllegalArgumentException("no record at $path")
            var dt: Double? = null
            val samples = ArrayList<Double>()
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                if (line.startsWith("dt ")) { dt = line.removePrefix("dt ").trim().toDouble(); continue }
                samples += line.toDouble() * STANDARD_GRAVITY
            }
            return Accelerogram(dt ?: throw IllegalArgumentException("$path has no dt line"), samples.toDoubleArray())
        }

        /** The 1940 Imperial Valley earthquake at El Centro: its north-south and east-west components. */
        val EL_CENTRO_NS: Accelerogram by lazy { resource("/particlesim/quakes/elcentro1940_ns.txt") }
        val EL_CENTRO_EW: Accelerogram by lazy { resource("/particlesim/quakes/elcentro1940_ew.txt") }
        val EL_CENTRO_UP: Accelerogram by lazy { resource("/particlesim/quakes/elcentro1940_up.txt") }
    }
}

/**
 * A recorded quake's components - [alongX] along x, [alongZ] along z, and [vertical] (if
 * recorded) up - from [start], all scaled together so the stronger horizontal one's peak is
 * [peakAcceleration] (null: as recorded).
 */
class RecordedShaking(
    val alongX: Accelerogram,
    val alongZ: Accelerogram,
    peakAcceleration: Double? = null,
    override val start: Double = 0.0,
    val vertical: Accelerogram? = null,
) : Shaking {
    val scale: Double = peakAcceleration?.let { it / maxOf(alongX.peak, alongZ.peak) } ?: 1.0
    override val end: Double get() = start + maxOf(alongX.duration, alongZ.duration, vertical?.duration ?: 0.0)

    override fun displacement(t: Double) = Vector3(
        alongX.displacementAt(t - start) * scale,
        (vertical?.displacementAt(t - start) ?: 0.0) * scale,
        alongZ.displacementAt(t - start) * scale,
    )

    companion object {
        /** El Centro, 1940: north-south (peak 0.35 g) along x, east-west (0.21 g) along z, and
         * the vertical (0.21 g) up. */
        fun elCentro(peakAcceleration: Double? = null, start: Double = 0.0) =
            RecordedShaking(Accelerogram.EL_CENTRO_NS, Accelerogram.EL_CENTRO_EW, peakAcceleration, start, Accelerogram.EL_CENTRO_UP)
    }
}

/**
 * Drives every member of [group] with [motion]: each keeps its starting position plus the ground's
 * displacement, and moves at the ground's velocity - the finite difference of its displacement
 * over the step [dt]. Like a fixed position (§6), so particle collisions treat the members as
 * immovable.
 */
class GroundMotionConstraint(
    private val group: String,
    store: ParticleStore,
    groups: Groups,
    private val motion: Shaking,
    private val dt: Double,
    override val name: String? = "ground motion",
) : Constraint {
    /** One-way motion along x. */
    constructor(group: String, store: ParticleStore, groups: Groups, motion: GroundMotion, dt: Double, name: String? = "ground motion") :
        this(group, store, groups, motion.alongX(), dt, name)

    private val rest: Map<Int, Vector3> = groups.membersOf(group).associateWith { store.position(it) }

    override fun applyVelocity(store: ParticleStore, groups: Groups, t: Double) {
        val v = motion.velocity(t, dt)
        for (id in rest.keys) store.setVelocity(id, v)
    }

    override fun applyPosition(store: ParticleStore, groups: Groups, t: Double) {
        // The integrator passes the step's start; this step ends at t + dt.
        val d = motion.displacement(t + dt)
        val v = motion.velocity(t, dt)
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
    private val groundVelocity: (t: Double) -> Vector3,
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
            chunk.add(store.slotOf(id), (v - vg) * (-rate * store.mass(id)))
            i += chunkCount
        }
    }
}

/**
 * The [BracedFrame] office block in an earthquake (§5.1, §5.4, §6): its column bases ride the
 * ground ([motion]: synthetic three ways by default, one way along x, or the 1940 El Centro
 * record - see [Record]) while the frame above is shaken by its own inertia. It's braced, or a
 * moment frame ([lateral]) held up by plastic-hinging joints. Gravity
 * comes on over [GRAVITY_RAMP] seconds; the shaking starts at [QUAKE_START], and the truss's
 * failure is on from then, so members yield in tension and buckle in compression - first
 * wherever the frame is weakest.
 *
 * [peakAcceleration] (in g) sets how hard the ground shakes; [weakStorey] gives the ground
 * storey's wall braces (or a moment frame's joints) [WEAK_FRACTION] of the others' - the "soft
 * storey" of a building with an open ground floor - so the damage gathers there. With the same
 * quake (seed 1) along x only (shaken three ways the braced frame fares far worse - at 1.0 g it
 * comes down even without a weak storey - while the moment frame hinges and stands):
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
    val record: Record = Record.SYNTHETIC,
    val lateral: BracedFrame.Lateral = BracedFrame.Lateral.BRACED,
) {
    /** The ground motion: seeded synthetic shaking three ways, one way (along x only, as this
     * scene first shook), or the 1940 El Centro record. */
    enum class Record { SYNTHETIC, ONE_WAY, EL_CENTRO }

    val store = ParticleStore()
    val groups = Groups()
    val frame = BracedFrame(
        store, groups,
        stiffnessDamping = DAMPING,
        wallBraceArea = { storey -> if (weakStorey && storey == 1) BracedFrame.WALL_BRACE_AREA * WEAK_FRACTION else BracedFrame.WALL_BRACE_AREA },
        lateral = lateral,
        jointScale = { storey -> if (weakStorey && storey == 1) WEAK_FRACTION else 1.0 },
    )
    val motion: Shaking = when (record) {
        Record.SYNTHETIC -> SyntheticShaking(peakAcceleration * STANDARD_GRAVITY, seed, start = QUAKE_START)
        Record.ONE_WAY -> GroundMotion(peakAcceleration * STANDARD_GRAVITY, seed, start = QUAKE_START).alongX()
        Record.EL_CENTRO -> RecordedShaking.elCentro(peakAcceleration * STANDARD_GRAVITY, start = QUAKE_START)
    }

    val gravity = RampedGravity(listOf(BracedFrame.FRAME_GROUP), groups, GRAVITY_RAMP)
    val constraints: List<Constraint> = listOf(GroundMotionConstraint(BracedFrame.BASE_GROUP, store, groups, motion, DT))
    val swayDamping = GroundRelativeDamping(
        BracedFrame.FRAME_GROUP,
        when (lateral) {
            BracedFrame.Lateral.BRACED -> SWAY_DAMPING_RATE
            BracedFrame.Lateral.MOMENT -> MOMENT_SWAY_DAMPING_RATE
            BracedFrame.Lateral.CONCRETE, BracedFrame.Lateral.OLD_CONCRETE -> CONCRETE_SWAY_DAMPING_RATE
        },
        { t -> motion.velocity(t, DT) },
    )
    val forces: List<Force> = listOfNotNull(frame.truss, frame.joints, frame.bending, gravity, swayDamping)

    val ground = PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(0.0, 1.0, 0.0), name = "ground")
    private val groundCollisions = CollisionSystem(listOf(
        ParticleColliderRule(BracedFrame.FRAME_GROUP, ground, restitution = 0.0, staticFriction = 0.6, kineticFriction = 0.5),
    ))
    private val nodeCollisions = ParticleCollisionSystem(listOf(
        ParticleCollisionRule(groupA = BracedFrame.BUILDING_GROUP, restitution = 0.0, staticFriction = 0.5, kineticFriction = 0.4),
    ))

    private val restRoof: Vector3 = frame.roofNodes.fold(Vector3.ZERO) { a, id -> a + store.position(id) } * (1.0 / frame.roofNodes.size)

    fun step(t: Double) {
        if (!frame.truss.failure && t >= QUAKE_START) {
            frame.truss.failure = true
            frame.joints?.failure = true
            frame.bending?.failure = true
            frame.columnShear?.failure = true
        }
        integrator.step(store, groups, forces, constraints, t, DT)
        if (t >= QUAKE_START) {
            groundCollisions.resolve(store, groups, t, DT)
            nodeCollisions.resolve(store, groups, constraints)
            frame.columnShear?.resolve(store)
        }
    }

    /** How many columns have failed in shear, and how many of those have lost their axial load. */
    fun shearFailures(): Pair<Int, Int> = frame.columnShear?.let { c ->
        c.columns.indices.count { c.hasFailedInShear(it) } to c.columns.indices.count { c.hasFailedAxially(it) }
    } ?: (0 to 0)

    /** How far the roof has swayed from above the ground, metres: x and z (y is how far it has
     * come down, relative to the ground). */
    fun driftVector(t: Double): Vector3 {
        val roof = frame.roofNodes.fold(Vector3.ZERO) { a, id -> a + store.position(id) } * (1.0 / frame.roofNodes.size)
        return roof - restRoof - motion.displacement(t)
    }

    /** How far the roof has swayed along x from above the ground, metres. */
    fun drift(t: Double): Double = driftVector(t).x

    /** How far it has swayed sideways, either way, metres. */
    fun sideDrift(t: Double): Double = driftVector(t).let { kotlin.math.sqrt(it.x * it.x + it.z * it.z) }

    /** Members buckled, yielded and torn, and joints yielded and fractured, in each storey
     * (index 0 = the ground storey). */
    fun damageByStorey(): IntArray {
        val counts = IntArray(BracedFrame.STOREYS)
        for (m in frame.members.indices) if (isDamaged(m)) counts[frame.storeys[m] - 1]++
        frame.joints?.let { j -> for (i in j.joints.indices) if (isJointDamaged(i)) counts[frame.jointStoreys[i] - 1]++ }
        frame.bending?.let { b -> for (i in b.bends.indices) if (b.hasHinged(i)) counts[frame.bendStoreys[i] - 1]++ }
        frame.columnShear?.let { c -> for (i in c.columns.indices) if (c.hasFailedInShear(i)) counts[frame.shearStoreys[i] - 1]++ }
        return counts
    }

    fun isDamaged(member: Int): Boolean =
        frame.truss.isTorn(member) || frame.truss.hasBuckled(member) || frame.truss.yieldStrain(member) > 0.0

    /** Whether a moment frame's [joint] has yielded (a plastic hinge) or fractured. */
    fun isJointDamaged(joint: Int): Boolean = frame.joints?.let { it.isFractured(joint) || it.plasticRotation(joint) > 0.0 } ?: false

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
        /** The same for the moment frames, at their own first periods. */
        /** s: the moment frames' first sway periods, measured (`EarthquakeTest`). */
        const val MOMENT_PERIOD = 0.81
        const val CONCRETE_PERIOD = 0.89
        const val MOMENT_SWAY_DAMPING_RATE = 2 * 0.05 * 2 * PI / MOMENT_PERIOD
        const val CONCRETE_SWAY_DAMPING_RATE = 2 * 0.05 * 2 * PI / CONCRETE_PERIOD
        const val SEED = 1L
    }
}
