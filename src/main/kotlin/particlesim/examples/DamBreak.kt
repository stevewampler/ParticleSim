package particlesim.examples

import particlesim.collision.BoxCollider
import particlesim.collision.Collider
import particlesim.collision.CollisionSystem
import particlesim.collision.ParticleColliderRule
import particlesim.collision.PlaneCollider
import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.core.VectorExpr
import particlesim.physics.Force
import particlesim.physics.Integrator
import particlesim.physics.SphFluid
import particlesim.physics.UniformGravity

/**
 * A dam break (§5.5): a column of water [COLUMN_WIDTH] wide and [COLUMN_HEIGHT] tall stands at one
 * end of a long, narrow flume behind a gate; the gate is pulled out of the way at [releaseTime]
 * (it holds the water until then, while it settles), and the column collapses into a surge that
 * runs along the floor, breaks over an obstacle block (if [obstacleIn]), hits the far wall and climbs
 * it, then sloshes back and settles into a pool.
 *
 * The fluid is [SphFluid]: about `particleCount` particles in a cubic lattice [spacing] apart
 * (the cube root of the column's volume shared among them; whole particles across the flume,
 * and as many layers as come nearest the count, so 3200 asked for gives 3150), its rest
 * density measured from this lattice the way [buildFluid] does. Settling behind the gate, the
 * column sinks from about 0.8 m to 0.64-0.70 m as the lattice packs closer. The constants were
 * tuned at [buildFluid]'s 5 cm spacing (all by trial; see the TODO entry) and each run scales
 * them to its own spacing ([volumeScale]); the water behaves the same from 800 particles to
 * 6400 - the front reaching the far wall 0.5-0.6 s after release - only finer. Tuned:
 * - viscosity 0.02, twice [buildFluid]'s: at 0.01 or less the water never calmed (the column
 *   boiled behind the gate, and after the surge its particles kept a metre a second of jitter);
 * - no friction on the walls ([WALL_FRICTION]): Coulomb friction of even 0.02 on each particle
 *   held the thin advancing sheet still, so the surge stopped partway along;
 * - a stiffer gas constant went unstable (particles flung metres up).
 *
 * The classic shallow-water answer for a dam break on a dry bed is a front running at
 * `2 √(g H)` (Ritter); real ones run slower, and this one slower still.
 *
 * The flume is open-topped: a floor, two side walls [FLUME_WIDTH] apart, and end walls
 * [FLUME_LENGTH] apart, all plane colliders.
 */
class DamBreak(
    particleCount: Int = DEFAULT_PARTICLES,
    obstacle: Boolean = true,
    val releaseTime: Double = DEFAULT_RELEASE_TIME,
    gasConstant: Double = GAS_CONSTANT,
    viscosity: Double = VISCOSITY,
    dt: Double? = null,
    wallFriction: Double = WALL_FRICTION,
    /** XSPH velocity smoothing a step ([SphFluid.smoothVelocities]). */
    val smoothing: Double = SMOOTHING,
) {
    val store = ParticleStore()
    val groups = Groups()

    /** The particles' spacing: the cube root of the column's volume shared among [particleCount]. */
    val spacing: Double = Math.cbrt(COLUMN_WIDTH * COLUMN_HEIGHT * FLUME_WIDTH / particleCount)
    /** Each particle's share of the volume against the [REFERENCE_SPACING]'s. */
    val volumeScale: Double = (spacing / REFERENCE_SPACING).let { it * it * it }
    /** Scaled with the volume each particle stands for (1 kg at the reference spacing), so the
     * water is as dense whatever the count. */
    val particleMass: Double = 1.0 * volumeScale
    val smoothingRadius: Double = 2 * spacing
    /** [DT] down to [FINEST_FULL_STEP_SPACING]; finer, in proportion to the spacing (the
     * pressure waves cross a particle in less time). */
    val dt: Double = dt ?: (DT * minOf(1.0, spacing / FINEST_FULL_STEP_SPACING))
    val ids: List<Int>
    val restDensity: Double

    init {
        require(particleCount >= MIN_PARTICLES) { "at least $MIN_PARTICLES particles, not $particleCount" }
        // Whole particles across the flume and along the column; as many layers as bring the
        // count nearest the one asked for (so the column stands about [COLUMN_HEIGHT] tall).
        val nx = maxOf(2, (COLUMN_WIDTH / spacing).toInt())
        val nz = maxOf(2, (FLUME_WIDTH / spacing).toInt())
        val ny = maxOf(2, Math.round(particleCount.toDouble() / (nx * nz)).toInt())
        val positions = ArrayList<Vector3>()
        var centre = Vector3.ZERO
        for (ix in 0 until nx) for (iy in 0 until ny) for (iz in 0 until nz) {
            val p = Vector3((ix + 0.5) * spacing, (iy + 0.5) * spacing, (iz + 0.5) * spacing - FLUME_WIDTH / 2)
            positions += p
            if (ix == nx / 2 && iy == ny / 2 && iz == nz / 2) centre = p
        }
        ids = positions.map { p ->
            store.create(position = p, mass = ScalarExpr.of(particleMass), radius = ScalarExpr.of(spacing / 2)).also { groups.add(WATER_GROUP, it) }
        }
        restDensity = SphFluid.measureDensity(positions, centre, particleMass, smoothingRadius)
    }

    val sph = SphFluid(
        group = WATER_GROUP,
        restDensity = restDensity,
        // SphFluid adds Muller's force density to each particle as a force, so at fixed constants
        // its pressure and viscous accelerations grow as 1 / spacing³; scaling both with the
        // particle volume keeps the water behaving as tuned at the reference spacing.
        gasConstant = gasConstant * volumeScale,
        viscosity = viscosity * volumeScale,
        smoothingRadius = smoothingRadius,
        name = "water",
        executor = Integrator.sharedPool,
    )
    val gravity = UniformGravity(WATER_GROUP, Vector3(0.0, -9.8, 0.0), name = "gravity")
    val forces: List<Force> = listOf(sph, gravity)

    val gate = PlaneCollider(VectorExpr.of(Vector3(COLUMN_WIDTH, 0.0, 0.0)), Vector3(-1.0, 0.0, 0.0), name = "gate")
    val obstacleBox = BoxCollider(
        VectorExpr.of(Vector3(OBSTACLE_X, OBSTACLE_HEIGHT / 2, 0.0)),
        Vector3(OBSTACLE_LENGTH / 2, OBSTACLE_HEIGHT / 2, FLUME_WIDTH),
        name = "obstacle",
    ).also { it.active = obstacle }

    /** Whether the obstacle is in the flume; it can be put in or taken out at any time. */
    var obstacleIn: Boolean
        get() = obstacleBox.active
        set(value) { obstacleBox.active = value }

    val walls: List<Collider> = listOf(
        PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(0.0, 1.0, 0.0), name = "floor"),
        PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(1.0, 0.0, 0.0), name = "back wall"),
        PlaneCollider(VectorExpr.of(Vector3(FLUME_LENGTH, 0.0, 0.0)), Vector3(-1.0, 0.0, 0.0), name = "far wall"),
        PlaneCollider(VectorExpr.of(Vector3(0.0, 0.0, -FLUME_WIDTH / 2)), Vector3(0.0, 0.0, 1.0), name = "side wall"),
        PlaneCollider(VectorExpr.of(Vector3(0.0, 0.0, FLUME_WIDTH / 2)), Vector3(0.0, 0.0, -1.0), name = "glass"),
        gate,
        obstacleBox,
    )
    val collisions = CollisionSystem(walls.map { wall ->
        ParticleColliderRule(WATER_GROUP, wall, restitution = 0.0, correctionFactor = 0.5, staticFriction = wallFriction, kineticFriction = wallFriction)
    })

    private val integrator = Integrator()

    /** Whether the gate has been pulled. */
    val released: Boolean get() = !gate.active

    fun step(t: Double) {
        if (gate.active && t >= releaseTime) gate.active = false
        integrator.step(store, groups, forces, emptyList(), t, dt)
        sph.smoothVelocities(store, groups, smoothing)
        collisions.resolve(store, groups, t, dt)
    }

    /** How far along the flume the water has got: its farthest particle's x. */
    fun front(): Double = ids.maxOf { store.position(it).x }

    companion object {
        const val DT = 5e-4
        /** Spacing down to which [DT] is used: 3200 particles (3.15 cm) were found stable at it.
         * Finer steps in proportion - 0.40 ms at 2.5 cm (6400), where 0.4 ms was found stable. */
        const val FINEST_FULL_STEP_SPACING = 0.031
        const val DEFAULT_RELEASE_TIME = 1.0
        /** About twice the 1638 particles 3.8 cm apart this scene had, which was twice the 800
         * at [buildFluid]'s 5 cm. */
        const val DEFAULT_PARTICLES = 3200
        const val MIN_PARTICLES = 50
        /** [buildFluid]'s spacing, which [GAS_CONSTANT] and [VISCOSITY] were tuned at; each run
         * scales them by its own particle volume ([volumeScale]). */
        const val REFERENCE_SPACING = 0.05
        const val GAS_CONSTANT = 0.06
        const val VISCOSITY = 0.02
        /** XSPH smoothing a step: at 0.03 the spray off the far wall tops out near a metre (it went
         * 3.4 m up with 800 particles without it, a thin jet); the front arrives as before. */
        const val SMOOTHING = 0.03
        const val WALL_FRICTION = 0.0

        const val COLUMN_WIDTH = 0.5
        const val COLUMN_HEIGHT = 0.8
        const val FLUME_LENGTH = 2.0
        const val FLUME_WIDTH = 0.25
        const val OBSTACLE_X = 1.3
        const val OBSTACLE_LENGTH = 0.1
        const val OBSTACLE_HEIGHT = 0.15

        const val WATER_GROUP = "water"
    }
}
