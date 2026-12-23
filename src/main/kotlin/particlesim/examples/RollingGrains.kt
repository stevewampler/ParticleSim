package particlesim.examples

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
import particlesim.physics.Integrator
import particlesim.physics.UniformGravity
import java.util.SplittableRandom
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Rolling grains (§12.5): sand poured from a spout onto a floor builds a heap - how steep depends
 * on whether the grains can roll. [Grains.SLIDING] is the engine's friction without spin: grains
 * lock against each other wherever they touch, and the heap stands steep. [Grains.ROLLING]
 * spins them, so a grain rests only where it's cradled and the rest roll off: the heap spreads
 * low. [Grains.RESISTING] adds rolling resistance, as from rough, angular sand grains, and the
 * heap stands at about sand's angle of repose, 30-35°.
 *
 * [count] grains [GRAIN_RADIUS] across (±[SIZE_SPREAD]) fall in hexagonal layers of seven from
 * [SPOUT_HEIGHT], [POUR_RATE] a second, onto a rough round table [TABLE_RADIUS] across (the same
 * friction and rolling as between grains); grain that rolls off its edge is gone. Grain at
 * rest sleeps (§12.7).
 */
class RollingGrains(
    val grains: Grains = Grains.RESISTING,
    val count: Int = DEFAULT_GRAINS,
    seed: Long = 1,
    resistance: Double = grains.resistance,
    staticLimit: Double = STATIC_LIMIT,
    executor: java.util.concurrent.ExecutorService? = Integrator.sharedPool,
) {
    enum class Grains(val rolling: Boolean, val resistance: Double) {
        SLIDING(false, 0.0),
        ROLLING(true, 0.0),
        RESISTING(true, ROLLING_RESISTANCE),
    }

    val store = ParticleStore()
    val groups = Groups()
    var time = 0.0
        private set
    val ids = ArrayList<Int>()
    /** Grains poured so far, and those that have rolled off the table. */
    var poured = 0
        private set
    var rolledOff = 0
        private set

    private val random = SplittableRandom(seed)
    private val integrator = Integrator(executor = executor)
    private val forces = listOf(UniformGravity(GROUP, Vector3(0.0, -G, 0.0), name = "gravity"))
    private val floor = PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(0.0, 1.0, 0.0), name = "floor")
    private val floorContacts = CollisionSystem(
        listOf(ParticleColliderRule(GROUP, floor, restitution = RESTITUTION, correctionFactor = 1.0, staticFriction = 1.0, kineticFriction = FRICTION, staticLimit = staticLimit, rolling = grains.rolling, rollingResistance = resistance)),
        restVelocity = REST_CLAMP_SPEED,
    )
    private val contacts = ParticleCollisionSystem(
        listOf(ParticleCollisionRule(GROUP, restitution = RESTITUTION, correctionFactor = CORRECTION, staticFriction = 1.0, kineticFriction = FRICTION, staticLimit = staticLimit, rolling = grains.rolling, rollingResistance = resistance)),
        restVelocity = REST_CLAMP_SPEED, iterations = CONTACT_PASSES, wakeSpeed = WAKE_SPEED, executor = executor,
    )
    private val sleep = SleepSystem(listOf(GROUP), restSpeed = REST_SPEED, wakeSpeed = WAKE_SPEED)
    private var due = 0.0

    val pouring: Boolean get() = poured < count

    fun step() {
        if (pouring) {
            due += POUR_RATE * DT
            while (due >= LAYER && pouring) { pourLayer(); due -= LAYER }
        }
        integrator.step(store, groups, forces, emptyList(), time, DT)
        time += DT
        contacts.resolve(store, groups, emptyList())
        floorContacts.resolve(store, groups, time, DT)
        sleep.update(store, groups, forces, emptyList(), DT)
        val off = ids.filter { val p = store.position(it); p.x * p.x + p.z * p.z > TABLE_RADIUS * TABLE_RADIUS }
        for (id in off) { groups.removeParticle(id); store.destroy(id) }
        if (off.isNotEmpty()) { ids.removeAll(off.toSet()); rolledOff += off.size }
    }

    /** Seven grains in a hexagon at the spout, falling at [SPOUT_SPEED]. */
    private fun pourLayer() {
        val spacing = 2.3 * GRAIN_RADIUS
        val spin = random.nextDouble(0.0, 2 * PI)
        for (k in 0 until LAYER.toInt()) {
            if (!pouring) return
            poured++
            val at = if (k == 0) Vector3(0.0, SPOUT_HEIGHT, 0.0)
            else (spin + k * PI / 3).let { Vector3(spacing * cos(it), SPOUT_HEIGHT, spacing * sin(it)) }
            val r = GRAIN_RADIUS * random.nextDouble(1 - SIZE_SPREAD, 1 + SIZE_SPREAD)
            val mass = GRAIN_DENSITY * 4.0 / 3 * PI * r * r * r
            ids += store.create(position = at, velocity = Vector3(0.0, -SPOUT_SPEED, 0.0), mass = ScalarExpr.of(mass), radius = ScalarExpr.of(r), spawnTime = time)
                .also { groups.add(GROUP, it) }
        }
    }

    /** The heap's height: its top grain's highest point. */
    fun height(): Double = ids.maxOfOrNull { store.position(it).y + (store.radius(it) ?: 0.0) } ?: 0.0

    /** The heap's slope, degrees ([heapSlope]). */
    fun angle(): Double = heapSlope(ids.map { store.position(it) to (store.radius(it) ?: GRAIN_RADIUS) })

    fun asleep(): Int = ids.count { store.isAsleep(it) }

    companion object {
        /**
         * The slope, degrees, of a heap of grains (centre, radius) standing round the y axis on a
         * floor at height [floor]: the outline - each [RING]'s highest grain top - fitted by least
         * squares between a fifth and four fifths of the heap's height, so neither the rounded
         * top nor the foot counts.
         */
        fun heapSlope(grains: List<Pair<Vector3, Double>>, floor: Double = 0.0): Double {
            val rings = HashMap<Int, Double>()
            for ((p, r) in grains) {
                val ring = (sqrt(p.x * p.x + p.z * p.z) / RING).toInt()
                val top = p.y + r
                if (top > (rings[ring] ?: Double.NEGATIVE_INFINITY)) rings[ring] = top
            }
            if (rings.isEmpty()) return 0.0
            val lo = floor; val hi = rings.values.max()
            val points = rings.filter { it.value in lo + 0.2 * (hi - lo)..lo + 0.8 * (hi - lo) }.map { (it.key + 0.5) * RING to it.value }
            if (points.size < 3) return 0.0
            val mx = points.sumOf { it.first } / points.size; val my = points.sumOf { it.second } / points.size
            val slope = points.sumOf { (it.first - mx) * (it.second - my) } / points.sumOf { (it.first - mx) * (it.first - mx) }
            return Math.toDegrees(atan(-slope))
        }

        const val GROUP = "grain"
        const val DT = 1.0 / 600
        const val G = 9.81
        const val GRAIN_RADIUS = 0.01
        const val RING = 2 * GRAIN_RADIUS
        const val SIZE_SPREAD = 0.1
        const val GRAIN_DENSITY = 2500.0
        const val DEFAULT_GRAINS = 1500
        const val LAYER = 7.0
        const val POUR_RATE = 400.0
        const val SPOUT_HEIGHT = 0.2
        const val SPOUT_SPEED = 1.5
        const val FRICTION = 0.6
        const val STATIC_LIMIT = 1.0
        const val ROLLING_RESISTANCE = 0.3
        const val RESTITUTION = 0.1
        const val CORRECTION = 0.8
        const val CONTACT_PASSES = 6
        const val TABLE_RADIUS = 0.4
        const val REST_CLAMP_SPEED = 0.01
        const val REST_SPEED = 0.03
        const val WAKE_SPEED = 0.06
    }
}
