package particlesim.examples

import particlesim.collision.BoxCollider
import particlesim.collision.CollisionSystem
import particlesim.collision.ParticleColliderRule
import particlesim.collision.ParticleCollisionRule
import particlesim.collision.ParticleCollisionSystem
import particlesim.collision.PlaneCollider
import particlesim.collision.SleepSystem
import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.core.VectorExpr
import particlesim.lifecycle.DestroyCondition
import particlesim.lifecycle.DestructionSystem
import particlesim.lifecycle.Emitter
import particlesim.lifecycle.EmitterCapPolicy
import particlesim.lifecycle.ScalarDistribution
import particlesim.lifecycle.VectorDistribution
import particlesim.physics.CurlNoiseTurbulence
import particlesim.physics.FieldDrag
import particlesim.physics.Force
import particlesim.physics.Integrator
import particlesim.physics.UniformGravity
import kotlin.math.abs

/**
 * Snow falling in a wind and drifting (§14.1's emitters, §5.2's drag and turbulence, §12.5's
 * collisions with friction): snow falls across a yard with a house and a snow fence standing
 * across the wind, and piles up in drifts around them.
 *
 * - **Falling.** An [Emitter] high up releases parcels of snow ([FLAKE_RADIUS] balls, standing
 *   for a little clump of flakes) at [rate] a second. A snowflake falls at about 1 m/s
 *   ([FALL_SPEED]) however long it falls - drag holds it there - so each parcel's drag
 *   coefficient is set to give exactly that: `c = m g / FALL_SPEED`. The same drag carries it
 *   with the wind ([wind], a [FieldDrag]), and curl-noise eddies ([eddies]) make it flutter.
 * - **Drifting.** Snow that lands isn't stuck: on open ground the wind keeps pushing it along
 *   (a drift needs the wind to *move* snow - "saltation") against its friction with the ground
 *   and with the snow under it ([SNOW_FRICTION]). It moves wherever the wind near the ground
 *   pushes harder than friction holds, `c u > mu m g`, i.e. `u > mu FALL_SPEED`. In the lee of
 *   the house and the fence the wind slackens ([windAt]: a wake [WAKE_LENGTHS] heights long,
 *   recovering steadily) and in front of them it's held back, so blown snow stops there: drifts
 *   build behind and in front of each, as they do in a real yard, and the open ground between
 *   is scoured thin.
 * - The fence is a snow fence, about half gaps: it slows the wind but lets blown snow through,
 *   so the snow drops in the slack air behind it - which is what a snow fence is for (a solid
 *   wall stops the blown snow in front of it instead). It has no collider.
 * - Snow parcels collide with each other ([ParticleCollisionSystem], two passes) so drifts build
 *   up in depth, and with the ground and the house. Snow blown out of the yard downwind leaves
 *   the simulation.
 *
 * The wind field is a modelling choice, not a flow calculation: a log-like profile, slower near
 * the ground ([windSpeed] at 2 m and above), and simple wakes and bow zones around each
 * obstacle. Snow lying still sleeps (§12.7, [sleep]) - out of the integration and the wind and
 * its contacts with other sleepers - until blown snow lands on it or the wind changes; the
 * snow cover is capped at [MAX_PARCELS] (emission stops there - it never deletes the oldest,
 * which would eat the drifts).
 */
class Snowfall(
    rate: Double = DEFAULT_RATE,
    windSpeed: Double = DEFAULT_WIND,
    seed: Long = 1L,
    /** The shared thread pool by default: the result is the same with or without it (§9.3). */
    private val integrator: Integrator = Integrator(executor = Integrator.sharedPool),
) {
    val store = ParticleStore()
    val groups = Groups()

    /** The wind at 2 m and above, m/s along +x. */
    var windSpeed = windSpeed
        private set

    fun setWindSpeed(speed: Double) {
        windSpeed = speed.coerceAtLeast(0.0)
        sleep.wakeAll(store) // a new wind may move snow that was lying still
    }

    /** Puts snow that has come to rest to sleep (§12.7): saltating snow landing on it wakes it.
     * Only where a gust (the wind there plus the eddies' RMS) couldn't push it past friction -
     * the slack air in the lee and the bow of an obstacle, where drifts build. Out in the open it
     * lies still only in a lull, and the next gust moves it on, so it stays awake there. */
    val sleep = SleepSystem(listOf(SNOW_GROUP), maySleep = { s, id ->
        windAt(s.position(id)).x + EDDY_INTENSITY < SNOW_FRICTION * FALL_SPEED
    })

    /** An obstacle standing in the wind: an axis-aligned box from [min] to [max]. A [porous]
     * one (a snow fence - about half gaps) slows the wind but lets snow through, so it has no
     * collider. */
    data class Obstacle(val name: String, val min: Vector3, val max: Vector3, val porous: Boolean = false) {
        val height get() = max.y - min.y
    }

    val obstacles = listOf(
        Obstacle("house", Vector3(0.0, 0.0, -4.0), Vector3(6.0, HOUSE_HEIGHT, 4.0)),
        Obstacle("snow fence", Vector3(-14.0, 0.0, -10.0), Vector3(-13.85, FENCE_HEIGHT, 10.0), porous = true),
    )

    /**
     * How much of the free wind blows at [p]: 1 out in the open; from [LEE_SLACK] just behind
     * an obstacle back up to 1 at [WAKE_LENGTHS] heights downwind, under a wake that thins
     * toward its end; and [BOW_SLACK] in the bow zone two heights upwind of it.
     */
    fun shelter(p: Vector3): Double {
        var factor = 1.0
        for (o in obstacles) {
            if (abs(p.z - (o.min.z + o.max.z) / 2) > (o.max.z - o.min.z) / 2 + 0.5) continue
            val h = o.height
            val behind = p.x - o.max.x
            val wake = WAKE_LENGTHS * h
            if (behind in 0.0..wake && p.y < h * (1.2 - 0.6 * behind / wake)) {
                factor = minOf(factor, LEE_SLACK + (1 - LEE_SLACK) * behind / wake)
            }
            val before = o.min.x - p.x
            if (before in 0.0..2 * h && p.y < h) factor = minOf(factor, BOW_SLACK + (1 - BOW_SLACK) * before / (2 * h))
        }
        return factor
    }

    /** The wind at [p]: along +x, slower near the ground (a quarter-power profile up to 2 m),
     * and slackened around the obstacles ([shelter]). */
    fun windAt(p: Vector3): Vector3 {
        val profile = Math.pow((p.y.coerceIn(0.05, 2.0)) / 2.0, 0.25)
        return Vector3(windSpeed * profile * shelter(p), 0.0, 0.0)
    }

    val emitter = Emitter(
        name = "snow cloud",
        group = SNOW_GROUP,
        rate = ScalarExpr.of(rate),
        // Upwind of the yard, since the wind carries snow some way downwind as it falls: from
        // the cloud's height at 1 m/s in a 3 m/s wind it lands about 20 m downwind.
        position = VectorDistribution.UniformBox(Vector3(-CLOUD_UPWIND, CLOUD_HEIGHT, 0.0), Vector3(YARD_HALF_X, 0.5, YARD_HALF_Z)),
        velocity = VectorDistribution.UniformSphere(Vector3(0.0, -FALL_SPEED, 0.0), 0.2),
        mass = ScalarDistribution.Constant(PARCEL_MASS),
        radius = ScalarDistribution.Constant(FLAKE_RADIUS),
        maxAlive = MAX_PARCELS,
        capPolicy = EmitterCapPolicy.STOP,
        masterSeed = seed,
    )

    fun setRate(parcelsPerSecond: Double) = emitter.setRate(ScalarExpr.of(parcelsPerSecond.coerceAtLeast(0.0)))

    val gravity = UniformGravity(SNOW_GROUP, Vector3(0.0, -STANDARD_GRAVITY, 0.0), name = "gravity")
    val wind = FieldDrag(SNOW_GROUP, DRAG, { p, _ -> windAt(p) }, name = "wind")
    val eddies = CurlNoiseTurbulence(SNOW_GROUP, EDDY_INTENSITY, EDDY_SIZE, EDDY_TIME, DRAG, name = "eddies")
    val forces: List<Force> = listOf(gravity, wind, eddies)

    val ground = PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(0.0, 1.0, 0.0), name = "ground")
    val boxes = obstacles.filter { !it.porous }.map { BoxCollider(VectorExpr.of((it.min + it.max) * 0.5), (it.max - it.min) * 0.5, name = it.name) }
    private val collisions = CollisionSystem((listOf(ground) + boxes).map {
        ParticleColliderRule(SNOW_GROUP, it, restitution = 0.0, staticFriction = 1.0, kineticFriction = SNOW_FRICTION)
    })
    private val snowCollisions = ParticleCollisionSystem(
        listOf(ParticleCollisionRule(SNOW_GROUP, restitution = 0.0, staticFriction = 1.0, kineticFriction = SNOW_FRICTION)),
        iterations = 2,
    )
    private val destruction = DestructionSystem(destroyConditions = listOf(
        DestroyCondition(SNOW_GROUP) { s, id, _ -> val p = s.position(id); p.x > YARD_HALF_X + 2 || abs(p.z) > YARD_HALF_Z + 4 },
    ))

    /** How much snow has blown out of the yard downwind. */
    var blownAway = 0L
        private set

    fun step(t: Double) {
        integrator.step(store, groups, forces, emptyList(), t, DT)
        val now = t + DT
        collisions.resolve(store, groups, now, DT)
        snowCollisions.resolve(store, groups, emptyList())
        sleep.update(store, groups, forces, emptyList(), DT)
        blownAway += destruction.resolve(store, groups, forces, now, DT).destroyedIds.size
        emitter.update(store, groups, now, DT)
    }

    fun parcels(): List<Int> = groups.membersOf(SNOW_GROUP).toList()

    /** Parcels lying on the ground or on other snow: low down and nearly still. */
    fun lying(): List<Int> = parcels().filter { store.position(it).y < 3.0 && store.velocity(it).length() < 0.3 }

    /** Lying snow per square metre over the patch of ground [xRange] × [zRange]. */
    fun cover(xRange: ClosedFloatingPointRange<Double>, zRange: ClosedFloatingPointRange<Double>): Double {
        val n = lying().count { val p = store.position(it); p.x in xRange && p.z in zRange }
        return n / ((xRange.endInclusive - xRange.start) * (zRange.endInclusive - zRange.start))
    }

    /** The deepest snow anywhere on the ground (not on the roof), m. */
    fun deepest(): Double = lying().filter { id -> boxes.none { b -> b.contact(store.position(id), FLAKE_RADIUS * 3) != null } || store.position(id).y < 1.0 }
        .maxOfOrNull { store.position(it).y + FLAKE_RADIUS } ?: 0.0

    companion object {
        const val DT = 1.0 / 120.0
        const val SNOW_GROUP = "snow"
        const val YARD_HALF_X = 25.0
        const val YARD_HALF_Z = 18.0
        const val CLOUD_HEIGHT = 8.0
        /** How far upwind of the yard's middle the snow cloud is centred, m. */
        const val CLOUD_UPWIND = 20.0
        const val HOUSE_HEIGHT = 4.0
        const val FENCE_HEIGHT = 1.2

        /** A snow parcel: a 12 cm clump, 20 g. */
        const val FLAKE_RADIUS = 0.06
        const val PARCEL_MASS = 0.02
        /** How fast snow falls in still air, m/s. */
        const val FALL_SPEED = 1.0
        /** Linear drag giving [FALL_SPEED]: c = m g / v. */
        const val DRAG = PARCEL_MASS * STANDARD_GRAVITY / FALL_SPEED
        /** Snow on snow or ground: settled snow moves where the wind near the ground passes
         * [SNOW_FRICTION] × [FALL_SPEED]. */
        const val SNOW_FRICTION = 0.7

        const val DEFAULT_RATE = 250.0
        const val DEFAULT_WIND = 3.0
        const val MAX_PARCELS = 12000

        const val EDDY_INTENSITY = 0.35
        const val EDDY_SIZE = 4.0
        const val EDDY_TIME = 3.0

        /** The wake behind an obstacle: this many heights long, starting at this much of the wind. */
        const val WAKE_LENGTHS = 6.0
        const val LEE_SLACK = 0.1
        /** The wind held back in front of an obstacle. */
        const val BOW_SLACK = 0.3
    }
}
