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
 * The fluid is [SphFluid], 1638 particles [SPACING] apart, its rest density measured from this
 * lattice the way [buildFluid] does. Settling behind the gate, the column sinks from 0.80 m to
 * about 0.60 m as the particles' cubic starting lattice packs closer. Tuned at [buildFluid]'s
 * coarser 5 cm spacing (all by trial; see the TODO entry), then scaled to this one
 * ([VOLUME_SCALE]):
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
    obstacle: Boolean = true,
    val releaseTime: Double = DEFAULT_RELEASE_TIME,
    gasConstant: Double = GAS_CONSTANT,
    viscosity: Double = VISCOSITY,
    val dt: Double = DT,
    wallFriction: Double = WALL_FRICTION,
) {
    val store = ParticleStore()
    val groups = Groups()
    val spacing = SPACING
    val ids: List<Int>
    val restDensity: Double

    init {
        val nx = (COLUMN_WIDTH / SPACING).toInt()
        val ny = (COLUMN_HEIGHT / SPACING).toInt()
        val nz = (FLUME_WIDTH / SPACING).toInt()
        val positions = ArrayList<Vector3>()
        var centre = Vector3.ZERO
        for (ix in 0 until nx) for (iy in 0 until ny) for (iz in 0 until nz) {
            val p = Vector3((ix + 0.5) * SPACING, (iy + 0.5) * SPACING, (iz + 0.5) * SPACING - FLUME_WIDTH / 2)
            positions += p
            if (ix == nx / 2 && iy == ny / 2 && iz == nz / 2) centre = p
        }
        ids = positions.map { p ->
            store.create(position = p, mass = ScalarExpr.of(PARTICLE_MASS), radius = ScalarExpr.of(SPACING / 2)).also { groups.add(WATER_GROUP, it) }
        }
        restDensity = SphFluid.measureDensity(positions, centre, PARTICLE_MASS, SMOOTHING_RADIUS)
    }

    val sph = SphFluid(
        group = WATER_GROUP,
        restDensity = restDensity,
        gasConstant = gasConstant,
        viscosity = viscosity,
        smoothingRadius = SMOOTHING_RADIUS,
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
        collisions.resolve(store, groups, t, dt)
    }

    /** How far along the flume the water has got: its farthest particle's x. */
    fun front(): Double = ids.maxOf { store.position(it).x }

    companion object {
        const val DT = 5e-4
        const val DEFAULT_RELEASE_TIME = 1.0
        /** 3.8 cm apart: twice as many particles as [buildFluid]'s 5 cm spacing would give. */
        const val SPACING = 0.038
        /** [buildFluid]'s spacing, which the gas constant and viscosity below were tuned at. */
        const val REFERENCE_SPACING = 0.05
        /** Each particle's share of the volume against the reference spacing's. */
        const val VOLUME_SCALE = SPACING * SPACING * SPACING / (REFERENCE_SPACING * REFERENCE_SPACING * REFERENCE_SPACING)
        /** Scaled with the volume each particle stands for (1 kg at the reference spacing), so the
         * water is as dense. */
        const val PARTICLE_MASS = 1.0 * VOLUME_SCALE
        const val SMOOTHING_RADIUS = 2 * SPACING
        /** [SphFluid] adds Müller's force density to each particle as a force, which makes its
         * pressure and viscous accelerations grow as 1 / spacing³ at a fixed gas constant and
         * viscosity; scaling both with the particle volume keeps the water behaving the same as
         * it was tuned at the reference spacing (0.06 and 0.02 there). */
        const val GAS_CONSTANT = 0.06 * VOLUME_SCALE
        const val VISCOSITY = 0.02 * VOLUME_SCALE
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
