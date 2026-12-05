package particlesim.examples

import particlesim.collision.BoxCollider
import particlesim.collision.Collider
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
import particlesim.lifecycle.Emitter
import particlesim.lifecycle.EmitterCapPolicy
import particlesim.lifecycle.ScalarDistribution
import particlesim.lifecycle.VectorDistribution
import particlesim.physics.Force
import particlesim.physics.Integrator
import particlesim.physics.UniformGravity
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan
import kotlin.random.Random

/**
 * A rock avalanche (§12.3-§12.5's particle collisions and Coulomb friction, §14.1's emitters):
 * a mountainside of slope [SLOPE_DEGREES] running down [HEIGHT] metres to a level valley floor,
 * with a few houses out on the floor.
 *
 * Two ways to bring rock down ([Release]):
 * - **[Release.AVALANCHE]**: a slab of [rockCount] rocks lies on the upper slope behind a
 *   retaining fence. At [releaseTime] the fence goes and the slab slides, breaks up, pours down
 *   the slope and spreads across the valley - running out farther the less friction there is.
 * - **[Release.ROCKFALL]**: an [Emitter] drops rocks onto the top of the slope at [ROCKFALL_RATE]
 *   a second; they bounce and roll down and build a scree fan at the foot.
 *
 * Rocks are spheres [MIN_RADIUS]-[MAX_RADIUS] across (mixed sizes, so they don't stack into a
 * crystal), of rock's density ([ROCK_DENSITY]), with Coulomb friction [friction] against each
 * other and the ground. Rock on rock is about 0.6-0.8 ([Friction.ROUGH] 0.6); [Friction.ICY] is a
 * stand-in for snow, [Friction.WET] for wet debris. The contacts are resolved [CONTACT_PASSES] times a step
 * ([ParticleCollisionSystem]'s `iterations`): a heap many rocks deep needs several passes to carry
 * the weight down through it, or it stays soft and spreads flat.
 *
 * What it shows: rock comes to rest in heaps whose sides stand at an angle that rises with
 * friction (the angle of repose - about 28° at 0.8 for these frictionless-to-roll spheres, a
 * little below real angular rock's 35-40°, which interlocks); the slope is steeper than that, so
 * rock doesn't stop on it.
 *
 * The slope is a tilted [PlaneCollider] and the valley floor a level one (each holds rock on
 * its own side, so together they make the bend at the foot); the fence and houses are
 * [BoxCollider]s. Rock that has come to rest sleeps (§12.7, [sleep]) - frozen, and left out of
 * the integration, gravity and its contacts with other sleepers - until rock landing on it or
 * sliding out from under it wakes it; the release wakes everything.
 */
class Avalanche(
    val release: Release = Release.AVALANCHE,
    val friction: Double = Friction.WET.mu,
    val rockCount: Int = DEFAULT_ROCKS,
    val releaseTime: Double = RELEASE_TIME,
    seed: Long = 1L,
    /** The shared thread pool by default: the result is the same with or without it (§9.3). */
    private val integrator: Integrator = Integrator(executor = Integrator.sharedPool),
) {
    enum class Release { AVALANCHE, ROCKFALL }

    enum class Friction(val mu: Double) { ICY(0.2), WET(0.4), ROUGH(0.6) }

    val store = ParticleStore()
    val groups = Groups()

    private val slopeTan = tan(Math.toRadians(SLOPE_DEGREES))
    /** Where the slope meets the valley floor (x along the fall line, the floor at y = 0). */
    val footX = HEIGHT / slopeTan

    /** The slope's height above the floor at [x]. */
    fun slopeHeight(x: Double): Double = ((footX - x) * slopeTan).coerceIn(0.0, HEIGHT)

    private val slopeNormal = Vector3(sin(Math.toRadians(SLOPE_DEGREES)), cos(Math.toRadians(SLOPE_DEGREES)), 0.0)
    /** Down the slope, along its surface. */
    private val downSlope = Vector3(cos(Math.toRadians(SLOPE_DEGREES)), -sin(Math.toRadians(SLOPE_DEGREES)), 0.0)

    val slope = PlaneCollider(VectorExpr.of(Vector3(footX, 0.0, 0.0)), slopeNormal, name = "slope")
    val floor = PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(0.0, 1.0, 0.0), name = "valley floor")
    /** Holds the slab until [releaseTime]: a wall standing on the slope below it. */
    val fence: BoxCollider
    /** Houses out on the valley floor, (centre, half-size). */
    val houses: List<BoxCollider> = HOUSES.mapIndexed { i, (centre, half) ->
        BoxCollider(VectorExpr.of(Vector3(footX + centre.x, half.y, centre.z)), half, name = "house ${i + 1}")
    }

    val gravity = UniformGravity(ROCK_GROUP, Vector3(0.0, -STANDARD_GRAVITY, 0.0), name = "gravity")
    val forces: List<Force> = listOf(gravity)

    val emitter: Emitter?
    private val collisions: CollisionSystem
    private val rockCollisions: ParticleCollisionSystem
    /** Puts rock that has come to rest to sleep (§12.7). */
    val sleep = SleepSystem(listOf(ROCK_GROUP))

    init {
        // The slab: rocks packed in a block on the slope between FENCE_DISTANCE and the top,
        // SLAB_WIDTH across, as many layers deep as rockCount needs.
        val fenceAlong = FENCE_DISTANCE
        val fenceBase = Vector3(fenceAlong * downSlope.x, HEIGHT + fenceAlong * downSlope.y, 0.0)
        fence = BoxCollider(
            VectorExpr.of(fenceBase + slopeNormal * 1.5 + downSlope * 0.4),
            Vector3(0.4, 2.5, SLAB_WIDTH / 2 + 1.0),
            name = "fence",
        )
        if (release == Release.AVALANCHE) {
            val random = Random(seed)
            val spacing = 2 * MAX_RADIUS * 1.02
            val across = (SLAB_WIDTH / spacing).toInt()
            val along = ((fenceAlong - 2.0) / spacing).toInt()
            var made = 0
            var layer = 0
            while (made < rockCount) {
                for (i in 0 until along) for (k in 0 until across) {
                    if (made >= rockCount) break
                    val s = fenceAlong - 0.5 - MAX_RADIUS - i * spacing
                    val p = Vector3(s * downSlope.x, HEIGHT + s * downSlope.y, -SLAB_WIDTH / 2 + MAX_RADIUS + k * spacing) +
                        slopeNormal * (MAX_RADIUS * 1.05 + layer * spacing)
                    rock(p, Vector3.ZERO, random.nextDouble(MIN_RADIUS, MAX_RADIUS))
                    made++
                }
                layer++
            }
            emitter = null
        } else {
            fence.active = false
            emitter = Emitter(
                name = "rockfall",
                group = ROCK_GROUP,
                rate = ScalarExpr.of { t -> if (t >= releaseTime) ROCKFALL_RATE else 0.0 },
                position = VectorDistribution.UniformBox(Vector3(2.0, HEIGHT + 2.5, 0.0), Vector3(1.0, 0.5, 3.0)),
                velocity = VectorDistribution.UniformSphere(Vector3(1.0, 0.0, 0.0), 0.5),
                mass = ScalarDistribution.Constant(1.0), // set from each rock's size as it spawns
                radius = ScalarDistribution.UniformRange(MIN_RADIUS, MAX_RADIUS),
                maxAlive = rockCount,
                capPolicy = EmitterCapPolicy.STOP,
                masterSeed = seed,
            )
        }

        val colliders: List<Collider> = listOf(slope, floor, fence) + houses
        collisions = CollisionSystem(colliders.map {
            ParticleColliderRule(ROCK_GROUP, it, restitution = RESTITUTION, staticFriction = 1.0, kineticFriction = friction)
        })
        rockCollisions = ParticleCollisionSystem(
            listOf(ParticleCollisionRule(ROCK_GROUP, restitution = RESTITUTION, staticFriction = 1.0, kineticFriction = friction)),
            iterations = CONTACT_PASSES,
        )
    }

    private fun rock(position: Vector3, velocity: Vector3, radius: Double): Int =
        store.create(position = position, velocity = velocity, mass = ScalarExpr.of(massOf(radius)), radius = ScalarExpr.of(radius))
            .also { groups.add(ROCK_GROUP, it) }

    /** Whether the fence has gone (always, for a rockfall). */
    var released = release == Release.ROCKFALL
        private set

    /** One step from [t]; returns the rocks spawned this step (a rockfall's). */
    fun step(t: Double): List<Int> {
        if (!released && t >= releaseTime) {
            released = true
            fence.active = false
            sleep.wakeAll(store)
        }
        integrator.step(store, groups, forces, emptyList(), t, DT)
        val now = t + DT
        collisions.resolve(store, groups, now, DT)
        rockCollisions.resolve(store, groups, emptyList())
        sleep.update(store, groups, forces, emptyList(), DT)
        val spawned = emitter?.update(store, groups, now, DT)?.spawnedIds ?: return emptyList()
        // An emitter draws one mass for all; a rock's mass goes with its size.
        for (id in spawned) store.setMass(id, ScalarExpr.of(massOf(store.radius(id)!!)), now)
        return spawned
    }

    fun rocks(): List<Int> = groups.membersOf(ROCK_GROUP).toList()

    /** How far out across the valley floor the farthest rock has run, m from the foot. */
    fun runOut(): Double = rocks().maxOfOrNull { store.position(it).x - footX }?.coerceAtLeast(0.0) ?: 0.0

    /** The mean speed of the rocks, m/s. */
    fun meanSpeed(): Double = rocks().let { r -> if (r.isEmpty()) 0.0 else r.sumOf { store.velocity(it).length() } / r.size }

    /** How many rocks are still on the slope (above the foot). */
    fun onSlope(): Int = rocks().count { store.position(it).x < footX - 1.0 }

    companion object {
        /** A rock 0.4 m across moving 20 m/s covers a fifth of its radius a step. */
        const val DT = 1.0 / 240.0
        const val ROCK_GROUP = "rock"
        const val SLOPE_DEGREES = 40.0
        const val HEIGHT = 30.0
        const val SLAB_WIDTH = 10.0
        /** How far down the slope from the top the fence stands, m. */
        const val FENCE_DISTANCE = 14.0
        const val RELEASE_TIME = 3.0
        const val DEFAULT_ROCKS = 1500
        const val MIN_RADIUS = 0.2
        const val MAX_RADIUS = 0.3
        const val ROCK_DENSITY = 2600.0
        const val RESTITUTION = 0.15
        const val CONTACT_PASSES = 4
        const val ROCKFALL_RATE = 40.0

        fun massOf(radius: Double) = ROCK_DENSITY * 4.0 / 3.0 * PI * radius * radius * radius

        /** Houses on the valley floor: centre (x from the foot, z) and half-size, m. */
        val HOUSES = listOf(
            Vector3(16.0, 0.0, -5.0) to Vector3(3.0, 2.5, 2.5),
            Vector3(26.0, 0.0, 5.0) to Vector3(2.5, 2.5, 3.0),
            Vector3(38.0, 0.0, -2.0) to Vector3(3.0, 3.0, 3.0),
        )
    }
}
