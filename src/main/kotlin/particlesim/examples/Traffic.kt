package particlesim.examples

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.physics.ChunkAccumulator
import particlesim.physics.Force
import particlesim.physics.Integrator
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * How a driver follows the car ahead - the Intelligent Driver Model (Treiber, Hennecke & Helbing,
 * "Congested traffic states in empirical observations and microscopic simulations", Phys. Rev. E
 * 62, 2000): accelerating toward [desiredSpeed] `v0` as `a (1 - (v / v0)⁴)`, and braking as the
 * gap `s` to the car ahead closes on the gap it wants,
 * `s* = s0 + max(0, v T + v Δv / (2 √(a b)))`, by `a (s* / s)²` - [minGap] `s0`, [headway] `T`,
 * [acceleration] `a`, [comfortableBraking] `b`, `Δv` how much faster it is than the car ahead.
 */
data class Driver(
    val desiredSpeed: Double,
    val headway: Double,
    val minGap: Double,
    val acceleration: Double,
    val comfortableBraking: Double,
) {
    /** The acceleration at speed [v], [gap] metres behind a car going [leaderSpeed]. */
    fun acceleration(v: Double, gap: Double, leaderSpeed: Double, desired: Double = desiredSpeed): Double {
        val wanted = minGap + max(0.0, v * headway + v * (v - leaderSpeed) / (2 * sqrt(acceleration * comfortableBraking)))
        val s = max(gap, 0.01)
        return acceleration * (1 - (v / desired).pow(4) - (wanted / s).pow(2))
    }

    /** The speed at which it holds [gap] steadily, behind a car going as fast: where
     * [acceleration] is zero, `(s0 + v T)² = s² (1 - (v / v0)⁴)`, by bisection. */
    fun equilibriumSpeed(gap: Double): Double {
        var lo = 0.0; var hi = desiredSpeed
        repeat(60) {
            val mid = (lo + hi) / 2
            if (acceleration(mid, gap, mid) > 0) lo = mid else hi = mid
        }
        return (lo + hi) / 2
    }
}

/**
 * The ring-road experiment (§5.6's agents, with a road): [cars] cars on a single-lane circular
 * road [CIRCUMFERENCE] m round, each driven by the Intelligent Driver Model ([Driver]) with a
 * little random unsteadiness ([NOISE]). Sugiyama et al. ("Traffic jams without bottlenecks -
 * experimental evidence for the physical mechanism of the formation of a jam", New Journal of
 * Physics 10, 2008) put 22 cars on a 230 m circle, asked the drivers to cruise at 30 km/h, and
 * watched a jam form out of nothing - a stop-and-go wave travelling backward around the ring -
 * because evenly spaced traffic at that density is unstable: each driver's small over-reaction is
 * amplified by the one behind. Fewer cars flow freely; more jam harder.
 *
 * [smartCar] puts one car under a different rule, after Stern et al. ("Dissipation of stop-and-go
 * waves via control of autonomous vehicles", Transportation Research C 89, 2018), who damped the
 * wave on the same kind of ring with a single automated car: it cruises at the ring's average
 * speed (over the last [SMART_AVERAGING] s) and keeps a long gap ([SMART_HEADWAY]), soaking up the
 * wave instead of passing it on.
 *
 * The cars are particles, moved by the [road] force: each driver's acceleration along the road,
 * plus what holds a car to the circle (the centripetal pull for its speed, and a stiff spring
 * and damper back to the road's radius). The noise is drawn between steps in car order from one
 * seeded stream, and each car reads only positions and velocities, so a run is the same for any
 * thread count.
 */
class Traffic(
    val cars: Int = SUGIYAMA_CARS,
    val driver: Driver = HUMAN,
    val smartCar: Boolean = false,
    val seed: Long = 2008,
    private val integrator: Integrator = Integrator(executor = Integrator.sharedPool),
) {
    val store = ParticleStore()
    val groups = Groups()
    private val random = java.util.Random(seed)
    val radius = CIRCUMFERENCE / (2 * PI)

    /** Cars in order round the ring (counter-clockwise seen from above): car i follows car i + 1. */
    val ids: List<Int>
    init {
        val gap = CIRCUMFERENCE / cars - CAR_LENGTH
        val v = driver.equilibriumSpeed(gap)
        ids = List(cars) { i ->
            val angle = 2 * PI * i / cars
            store.create(position = onRing(angle), velocity = tangent(angle) * v, mass = ScalarExpr.of(CAR_MASS))
                .also { groups.add(CAR_GROUP, it) }
        }
    }
    private val noise = DoubleArray(cars)
    /** The ring's speed, averaged, that the smart car cruises at. */
    var averageSpeed = driver.equilibriumSpeed(CIRCUMFERENCE / cars - CAR_LENGTH)
        private set
    private val smart = if (smartCar) Driver(driver.desiredSpeed, SMART_HEADWAY, driver.minGap, driver.acceleration, driver.comfortableBraking) else null

    private fun onRing(angle: Double) = Vector3(radius * cos(angle), 0.0, radius * sin(angle))
    private fun tangent(angle: Double) = Vector3(-sin(angle), 0.0, cos(angle))

    fun angleOf(id: Int): Double { val p = store.position(id); return atan2(p.z, p.x) }

    /** Car [i]'s speed along the road. */
    fun speed(i: Int): Double = store.velocity(ids[i]).dot(tangent(angleOf(ids[i])))

    /** The gap from car [i]'s front to the back of the car ahead, m. */
    fun gap(i: Int): Double {
        var d = angleOf(ids[(i + 1) % cars]) - angleOf(ids[i])
        while (d <= 0) d += 2 * PI
        while (d > 2 * PI) d -= 2 * PI
        return radius * d - CAR_LENGTH
    }

    val road = object : Force {
        override val name = "driving"
        override fun accumulate(store: ParticleStore, groups: Groups, t: Double, chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int) {
            var i = chunkIndex
            while (i < cars) {
                val id = ids[i]
                val p = store.position(id); val vel = store.velocity(id)
                val r = hypot(p.x, p.z)
                val angle = atan2(p.z, p.x)
                val along = tangent(angle)
                val out = Vector3(p.x / r, 0.0, p.z / r)
                val v = vel.dot(along)
                val ahead = (i + 1) % cars
                val leaderSpeed = store.velocity(ids[ahead]).dot(tangent(angleOf(ids[ahead])))
                val a = if (i == 0 && smart != null) smart.acceleration(v, gap(i), leaderSpeed, averageSpeed + SMART_MARGIN)
                    else driver.acceleration(v, gap(i), leaderSpeed)
                // Can't reverse: a stopped car's braking only holds it.
                val drive = if (v <= 0.0 && a < 0.0) -v / DT else a + noise[i]
                val radial = -v * v / r - ROAD_STIFFNESS * (r - radius) - ROAD_DAMPING * vel.dot(out)
                chunk.add(store.slotOf(id), (along * drive + out * radial) * CAR_MASS)
                i += chunkCount
            }
        }
    }
    val forces: List<Force> = listOf(road)

    fun step(t: Double) {
        for (i in 0 until cars) noise[i] = if (driverNoise) NOISE * random.nextGaussian() else 0.0
        integrator.step(store, groups, forces, emptyList(), t, DT)
        val mean = (0 until cars).sumOf { speed(it) } / cars
        averageSpeed += (mean - averageSpeed) * DT / SMART_AVERAGING
    }

    /** Off, drivers are perfectly steady (for tests of the deterministic model). */
    var driverNoise = true

    fun meanSpeed(): Double = (0 until cars).sumOf { speed(it) } / cars
    fun slowest(): Double = (0 until cars).minOf { speed(it) }
    fun fastest(): Double = (0 until cars).maxOf { speed(it) }
    /** Cars going slower than [STOPPED]. */
    fun stopped(): Int = (0 until cars).count { speed(it) < STOPPED }

    companion object {
        const val DT = 0.02
        const val CIRCUMFERENCE = 230.0
        const val SUGIYAMA_CARS = 22
        const val CAR_LENGTH = 4.5
        const val CAR_MASS = 1300.0
        /** m/s², spread of each driver's moment-to-moment unsteadiness. */
        const val NOISE = 0.3
        const val STOPPED = 1.0
        /** 1/s², 1/s: what holds a car to its lane. */
        const val ROAD_STIFFNESS = 100.0
        const val ROAD_DAMPING = 20.0
        const val CAR_GROUP = "cars"
        const val SMART_HEADWAY = 2.5
        const val SMART_AVERAGING = 30.0
        const val SMART_MARGIN = 0.3

        /** Drivers who'd like 45 km/h; evenly spaced on Sugiyama's ring they'd hold 25 km/h. */
        val HUMAN = Driver(desiredSpeed = 45 / 3.6, headway = 0.6, minGap = 1.5, acceleration = 0.8, comfortableBraking = 1.5)
        /** Quicker to respond: the same ring holds steady. */
        val ATTENTIVE = HUMAN.copy(acceleration = 2.0)
    }
}
