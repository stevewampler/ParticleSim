package particlesim.examples

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.lifecycle.DestroyCondition
import particlesim.lifecycle.DestructionSystem
import particlesim.physics.CoulombCollisions
import particlesim.physics.CurrentLoop
import particlesim.physics.Force
import particlesim.physics.Integrator
import particlesim.physics.LorentzForce
import particlesim.physics.BarnesHutGravity
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A magnetic bottle (§5.2): two coaxial coils [COIL_RADIUS] m across, [spacing] m apart on the
 * z axis, whose field is weaker between them than at them, and a cloud of [protons] 1 keV protons
 * released in the middle in random directions. Each gyrates round a field line, slides along it,
 * and - as the field strengthens toward a coil - is turned back if it is moving steeply enough
 * across the field: its magnetic moment `μ = m v⊥² / (2B)` stays constant (an adiabatic
 * invariant) and its energy too, so `v⊥` grows with B until nothing is left along the line. It
 * bounces from end to end, and drifts slowly round the axis. One moving too nearly along the axis -
 * inside the **loss cone**, pitch angle under `θc` with `sin² θc = B_min / B_max` - escapes out
 * through a coil. For an isotropic cloud on the axis that's a fraction `1 − cos θc` of it
 * ([lossConeFraction]).
 *
 * With [electricField] on, a uniform field [E_FIELD] V/m across the bottle (along x) adds the
 * E × B drift: the whole trapped cloud slides sideways at `E / B` (along y), whatever its charge or
 * energy.
 *
 * The protons are pushed by a [LorentzForce] (the Boris scheme: energy exactly conserved in the
 * magnetic field) through the coils' exact field ([CurrentLoop]); a proton past [ESCAPE_Z] is
 * gone. Times are microseconds: a scene runs it in slow motion.
 *
 * Off by default, two things that make it a plasma rather than independent protons; each
 * simulated proton then stands for [weight] real ones ([MACRO_WEIGHT] at the default count; a macroparticle, the same charge to
 * mass), so the cloud is about 10¹³ protons a cubic metre:
 * - [spaceCharge]: the protons repel each other - Coulomb's law, which for like charges of the
 *   same charge to mass is gravity's law with the sign turned, so it's gravity with a negative
 *   constant (softened at [SOFTENING]), summed by a Barnes-Hut tree ([BarnesHutGravity]), so a
 *   cloud of thousands costs `n log n`, not `n²`. The cloud's own field across the magnetic field
 *   drives an E × B drift round the axis - the whole cloud turns, as a non-neutral plasma in a
 *   Penning trap does - and along it pushes protons out of the ends.
 * - [collisions]: [CoulombCollisions] scatter the protons' velocities, so trapped ones are
 *   knocked into the loss cone and the bottle leaks steadily instead of emptying its loss cone once
 *   and then holding. Real collisions at this density would take an hour to matter; they're sped
 *   up [COLLISION_BOOST] times.
 * The repulsion's tree is built by each of the thread pool's fixed chunks alike, each summing its own share of the protons;
 * collisions draw from their own seeded stream in a fixed order - so the result is still the same
 * for any thread count.
 */
class MagneticMirror(
    val protons: Int = DEFAULT_PROTONS,
    /** The coils' spacing, m: farther apart, a deeper bottle (a higher mirror ratio). */
    val spacing: Double = WIDE,
    val electricField: Boolean = false,
    val spaceCharge: Boolean = false,
    val collisions: Boolean = false,
    val seed: Long = 1951,
    private val integrator: Integrator = Integrator(executor = Integrator.sharedPool),
) {
    val store = ParticleStore()
    val groups = Groups()
    private val random = java.util.Random(seed)
    val coils = listOf(CurrentLoop(COIL_RADIUS, -spacing / 2, CURRENT), CurrentLoop(COIL_RADIUS, spacing / 2, CURRENT))

    fun field(p: Vector3): Vector3 = coils.fold(Vector3.ZERO) { s, c -> s + c.field(p) }
    private fun eField(p: Vector3): Vector3 = if (electricField) Vector3(E_FIELD, 0.0, 0.0) else Vector3.ZERO

    val lorentz = LorentzForce(PROTON_GROUP, ELEMENTARY_CHARGE, DT, ::field, ::eField, name = "Lorentz force")
    /** Real protons each simulated one stands for: the cloud's charge is the same however many it's split into. */
    val weight = MACRO_WEIGHT * DEFAULT_PROTONS / protons
    /** The repulsion's softening, in step with the spacing between protons. */
    val softening = SOFTENING * Math.cbrt(DEFAULT_PROTONS.toDouble() / protons)
    /** Coulomb repulsion between macroparticles: `k (W e)² / r²` on mass `W m`, i.e. gravity's
     * `G m² / r²` (on the store's mass `m`) with `G = -k W e² / m²` - summed by a tree. */
    val repulsion = BarnesHutGravity(PROTON_GROUP, g = -CoulombCollisions.COULOMB * weight * ELEMENTARY_CHARGE * ELEMENTARY_CHARGE / (PROTON_MASS * PROTON_MASS), softening = softening, theta = THETA, name = "space charge")
    val forces: List<Force> = if (spaceCharge) listOf(lorentz, repulsion) else listOf(lorentz)
    val collider = CoulombCollisions(PROTON_GROUP, ELEMENTARY_CHARGE, weight, COLLISION_BOOST, COLLISION_CELL, seed * 7 + 3)
    private var stepCount = 0L
    private val destruction = DestructionSystem(destroyConditions = listOf(DestroyCondition(PROTON_GROUP) { s, id, _ -> abs(s.position(id).z) > ESCAPE_Z }))

    /** The protons, in the order released. */
    val ids: List<Int> = List(protons) {
        val p = Vector3(random.nextGaussian() * CLOUD, random.nextGaussian() * CLOUD, random.nextGaussian() * CLOUD)
        // Isotropic: uniform in cos(angle to the axis) and in azimuth.
        val cosT = 2 * random.nextDouble() - 1
        val sinT = sqrt(1 - cosT * cosT)
        val phi = 2 * PI * random.nextDouble()
        val v = Vector3(sinT * cos(phi), sinT * sin(phi), cosT) * SPEED
        store.create(position = p, velocity = v, mass = ScalarExpr.of(PROTON_MASS)).also { groups.add(PROTON_GROUP, it) }
    }

    var escaped = 0
        private set

    /** The mirror ratio on the axis: the field at a coil over the field midway. */
    val mirrorRatio: Double get() = field(Vector3(0.0, 0.0, spacing / 2)).length() / field(Vector3.ZERO).length()

    /** The loss-cone angle on the axis, radians. */
    val lossConeAngle: Double get() = asin(sqrt(1 / mirrorRatio))

    /** The fraction of an isotropic cloud on the axis that escapes: `1 − cos θc`. */
    val lossConeFraction: Double get() = 1 - cos(lossConeAngle)

    /** [id]'s pitch angle to the field where it is now, radians. */
    fun pitchAngle(id: Int): Double {
        val b = field(store.position(id)); val v = store.velocity(id)
        return acos((v.dot(b) / (v.length() * b.length())).coerceIn(-1.0, 1.0))
    }

    /** [id]'s magnetic moment `m v⊥² / (2B)`, J/T. */
    fun magneticMoment(id: Int): Double {
        val b = field(store.position(id)); val v = store.velocity(id)
        val bl = b.length()
        val along = v.dot(b) / bl
        return PROTON_MASS * (v.dot(v) - along * along) / (2 * bl)
    }

    fun step(t: Double) {
        integrator.step(store, groups, forces, emptyList(), t, DT)
        escaped += destruction.resolve(store, groups, forces, t + DT, DT).destroyedIds.size
        if (collisions && ++stepCount % COLLIDE_EVERY == 0L) collider.apply(store, groups, COLLIDE_EVERY * DT)
    }

    /** Where [id]'s guiding centre is: the middle of its gyration, `r + m (v × B) / (q B²)`. */
    fun guidingCentre(id: Int): Vector3 {
        val p = store.position(id); val b = field(p)
        return p + store.velocity(id).cross(b) * (PROTON_MASS / (ELEMENTARY_CHARGE * b.dot(b)))
    }

    private val lastAngle = HashMap<Int, Double>()
    private var lastTime = Double.NaN

    /**
     * How fast the trapped protons' guiding centres have been turning round the axis since the last
     * call, rad/s (positive counter-clockwise seen from +z): the cloud's slow drift, without each
     * proton's fast gyration. The drifts in the bottle's own field (its gradient and curvature) turn
     * it one way; with space charge, the cloud's E × B drift adds to it.
     */
    fun driftRotation(t: Double): Double {
        var sum = 0.0; var n = 0
        val angles = HashMap<Int, Double>()
        for (id in groups.membersOf(PROTON_GROUP)) {
            val g = guidingCentre(id)
            if (g.x * g.x + g.y * g.y < 1e-6) continue
            val a = kotlin.math.atan2(g.y, g.x)
            angles[id] = a
            val before = lastAngle[id] ?: continue
            var d = a - before
            while (d > PI) d -= 2 * PI
            while (d < -PI) d += 2 * PI
            sum += d; n++
        }
        val rate = if (n == 0 || lastTime.isNaN()) 0.0 else sum / n / (t - lastTime)
        lastAngle.clear(); lastAngle.putAll(angles); lastTime = t
        return rate
    }

    fun trapped(): Int = groups.membersOf(PROTON_GROUP).size

    companion object {
        /** s: 1 ns, under a seventieth of a gyration where the field is strongest. */
        const val DT = 1e-9
        const val DEFAULT_PROTONS = 300
        const val COIL_RADIUS = 0.3
        /** A, in each coil (many turns' worth). */
        const val CURRENT = 4e5
        /** Coil spacings, m. */
        const val NARROW = 0.6
        const val WIDE = 1.2
        const val ELEMENTARY_CHARGE = 1.602176634e-19
        const val PROTON_MASS = 1.67262192e-27
        /** eV: each proton's energy. */
        const val ENERGY_EV = 1000.0
        val SPEED = sqrt(2 * ENERGY_EV * ELEMENTARY_CHARGE / PROTON_MASS)
        /** m: the spread of the released cloud. */
        const val CLOUD = 0.02
        const val ESCAPE_Z = 1.2
        /** V/m across the bottle, with the electric field on. */
        const val E_FIELD = 500.0
        const val PROTON_GROUP = "protons"
        /** Real protons each of [DEFAULT_PROTONS] simulated ones stands for, with space charge or collisions on. */
        const val MACRO_WEIGHT = 1.7e8
        /** m: the repulsion's softening at [DEFAULT_PROTONS], about a third of the cloud's spacing between protons. */
        const val SOFTENING = 2e-3
        /** The tree's opening angle for the repulsion: a few parts in a thousand. */
        const val THETA = 0.5
        /** How many times faster than real the collisions run. */
        const val COLLISION_BOOST = 3e8
        const val COLLISION_CELL = 0.03
        /** Steps between collision rounds. */
        const val COLLIDE_EVERY = 10L
    }
}
