package particlesim.examples

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.lifecycle.DestroyCondition
import particlesim.lifecycle.DestructionSystem
import particlesim.physics.Flocking
import particlesim.physics.Force
import particlesim.physics.Integrator
import particlesim.physics.Pursuit
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * A school of sardines with a shark (§5.6's [Flocking], retuned for water): [fishCount] fish
 * schooling over a reef, and a blacktip shark that circles them and makes a rush through the
 * school every so often. A fish the shark's mouth reaches ([CATCH_RADIUS]) is eaten.
 *
 * The same steering as [buildMurmuration]'s starlings - separation, alignment and cohesion over
 * each fish's 7 nearest neighbours, a preferred cruise speed, a pull back over a home spot, and
 * fleeing from the predator - with what changes in water:
 * - **No lift and no gravity.** A fish's swim bladder makes it neutrally buoyant, so it neither
 *   sinks nor needs lift to stay up: no [particlesim.physics.UniformGravity], no bank limit
 *   (`maxBankAngle` 90°), and lift doesn't depend on speed. A fish can turn as hard as its
 *   muscles allow, at any speed.
 * - **Water drag.** Water is some 800 times denser than air, so a fish coasts to a stop in about
 *   a second once it stops beating its tail, and holds its speed only by swimming. That's the
 *   cruise-speed term ([Flocking]'s `speedRelaxation`, here [FISH_SPEED_RELAXATION]): thrust
 *   minus drag, relaxing the speed back to cruise. It also brings a fish's flight from the shark
 *   back down to cruise once the shark has passed. A separate [particlesim.physics.Drag] would
 *   only fight it - the fish would settle below cruise speed.
 * - **Body lengths, not metres.** Everything scales with a 20 cm sardine ([FISH_LENGTH]): it
 *   cruises at 3 body lengths a second, keeps about a body length from its neighbours, and
 *   sees about 15 body lengths in clear water.
 *
 * The values are modelling choices in the range reported for small schooling fish, not
 * measurements of one species: sardines (*Sardinops sagax*) are 15-25 cm long and cruise at a
 * few body lengths a second, schooling fish generally keep roughly a body length apart, and a
 * blacktip shark (*Carcharhinus limbatus*) is 1.5-2 m long, cruises around 1 m/s and rushes a
 * bait ball at several times that. The shark is far less nimble than its prey - its
 * [Pursuit] closes on its target over [SHARK_RESPONSE_TIME] and overshoots, which is how real
 * schools survive: they part around the shark and close up behind it.
 *
 * The school starts as a loose ball [HOME_DEPTH] below the surface over the home spot, swimming
 * roughly the same way, from a fixed [seed] so a run repeats exactly (§11). The shark starts
 * off to one side and makes its first rush once its first rest (circling) is over.
 */
class FishSchool(
    val fishCount: Int = 1000,
    withShark: Boolean = true,
    seed: Long = 1L,
    private val integrator: Integrator = Integrator(),
) {
    val store = ParticleStore()
    val groups = Groups()
    val home = Vector3(0.0, -HOME_DEPTH, 0.0)
    val fishIds: List<Int>
    val sharkId: Int?
    val flocking: Flocking
    val pursuit: Pursuit?
    val forces: List<Force>
    private val destruction: DestructionSystem

    /** How many fish the shark has eaten. */
    var eaten = 0
        private set

    init {
        val random = Random(seed)
        // A ball giving each fish a few body lengths' worth of room - looser than it settles to.
        val ballRadius = cbrt(fishCount * 0.03 / (4.0 / 3.0 * Math.PI))
        val start = home + Vector3(-4.0, 0.0, 0.0)
        fishIds = (0 until fishCount).map {
            var offset: Vector3
            do {
                offset = Vector3(random.nextDouble(-1.0, 1.0), random.nextDouble(-1.0, 1.0), random.nextDouble(-1.0, 1.0))
            } while (offset.lengthSquared() > 1.0)
            val heading = random.nextDouble(-0.5, 0.5)
            val velocity = Vector3(cos(heading), random.nextDouble(-0.1, 0.1), sin(heading)) * FISH_CRUISE_SPEED
            store.create(position = start + offset * ballRadius, velocity = velocity, mass = ScalarExpr.of(FISH_MASS))
                .also { groups.add(FISH_GROUP, it) }
        }

        flocking = Flocking(
            group = FISH_GROUP,
            neighbours = 7,
            perceptionRadius = 15 * FISH_LENGTH,
            separationDistance = FISH_LENGTH * 1.25,
            separationStrength = 6.0,
            alignmentStrength = 2.0,
            cohesionStrength = 1.5,
            cruiseSpeed = FISH_CRUISE_SPEED,
            speedRelaxation = FISH_SPEED_RELAXATION,
            roostCenter = home,
            roostRadius = HOME_RADIUS,
            roostStrength = 0.3,
            altitudeStrength = 0.4,
            predatorGroup = if (withShark) SHARK_GROUP else null,
            fleeRadius = FLEE_RADIUS,
            fleeStrength = 12.0,
            maxAcceleration = FISH_MAX_ACCELERATION,
            name = "schooling",
            cellSize = FISH_LENGTH * 1.25,
        )

        if (withShark) {
            sharkId = store.create(position = home + Vector3(10.0, 1.0, -10.0), velocity = Vector3(SHARK_CRUISE_SPEED, 0.0, 0.0), mass = ScalarExpr.of(SHARK_MASS))
                .also { groups.add(SHARK_GROUP, it) }
            pursuit = Pursuit(
                SHARK_GROUP, FISH_GROUP,
                chaseSpeed = SHARK_RUSH_SPEED,
                responseTime = SHARK_RESPONSE_TIME,
                maxAcceleration = SHARK_MAX_ACCELERATION,
                huntSeconds = SHARK_RUSH_SECONDS,
                restSeconds = SHARK_CIRCLE_SECONDS,
                // It circles above and to one side of the school between rushes - at half its
                // rush speed, so it overshoots this point and loops back around it.
                restPoint = home + Vector3(0.0, 2.0, 6.0),
                name = "shark",
            )
        } else {
            sharkId = null
            pursuit = null
        }
        forces = listOfNotNull(flocking, pursuit)

        val shark = sharkId
        destruction = DestructionSystem(
            destroyConditions = if (shark == null) emptyList() else listOf(
                DestroyCondition(FISH_GROUP) { s, id, t ->
                    groups.isEnabled(SHARK_GROUP) && pursuit!!.isHunting(t) && s.contains(shark) &&
                        (s.position(id) - mouth(s, shark)).length() < CATCH_RADIUS
                },
            ),
        )
    }

    /** Where the shark's mouth is: half its length ahead of its centre, along its swimming. */
    private fun mouth(s: ParticleStore, shark: Int): Vector3 {
        val v = s.velocity(shark)
        val speed = v.length()
        return if (speed < 1e-9) s.position(shark) else s.position(shark) + v * (0.5 * SHARK_LENGTH / speed)
    }

    /** One step from [t]; returns the ids of fish eaten this step. */
    fun step(t: Double): List<Int> {
        integrator.step(store, groups, forces, emptyList(), t, DT)
        val gone = destruction.resolve(store, groups, forces, t + DT, DT).destroyedIds
        eaten += gone.size
        return gone
    }

    /** The live fish. */
    fun liveFish(): List<Int> = groups.membersOf(FISH_GROUP).toList()

    /** The school's centre: the mean position of the live fish. */
    fun centroid(): Vector3 {
        val fish = liveFish()
        if (fish.isEmpty()) return home
        var sum = Vector3.ZERO
        for (id in fish) sum += store.position(id)
        return sum * (1.0 / fish.size)
    }

    /** The mean distance from each live fish to its nearest neighbour, m - how tightly it schools. */
    fun meanNearestNeighbour(): Double {
        val fish = liveFish()
        if (fish.size < 2) return 0.0
        val grid = particlesim.collision.SpatialGrid(FISH_LENGTH * 2)
        for (id in fish) grid.insert(id, store.position(id))
        return fish.sumOf { id ->
            val near = grid.nearest(store.position(id), 1, 10.0, exclude = id, positionOf = store::position)
            if (near.isEmpty()) 10.0 else (store.position(near.first()) - store.position(id)).length()
        } / fish.size
    }

    /** How well the fish swim the same way: the length of their mean unit heading, 0 (every
     * which way) to 1 (all parallel) - the "polarisation" schooling studies measure. */
    fun polarisation(): Double {
        val fish = liveFish()
        if (fish.isEmpty()) return 0.0
        var sum = Vector3.ZERO
        for (id in fish) {
            val v = store.velocity(id)
            val speed = v.length()
            if (speed > 1e-9) sum += v * (1.0 / speed)
        }
        return sum.length() / fish.size
    }

    companion object {
        /** Nothing here is stiff, so the step is one viewer frame - real time. */
        const val DT = 1.0 / 60.0
        const val FISH_GROUP = "fish"
        const val SHARK_GROUP = "shark"

        /** A sardine: 20 cm, 100 g. */
        const val FISH_LENGTH = 0.2
        const val FISH_MASS = 0.1
        /** 3 body lengths a second. */
        const val FISH_CRUISE_SPEED = 3 * FISH_LENGTH
        /** Thrust minus drag brings a fish back to cruise speed with this time constant, s. */
        const val FISH_SPEED_RELAXATION = 0.5
        /** A fast-start escape is one of the hardest accelerations in nature (tens of g for a
         * moment); this caps the sustained steering lower, m/s². */
        const val FISH_MAX_ACCELERATION = 20.0
        /** A fish flees once the shark is closer than this, m. */
        const val FLEE_RADIUS = 3.0

        /** A blacktip: 1.8 m, 50 kg; cruises at 1 m/s, rushes at 4 m/s. */
        const val SHARK_LENGTH = 1.8
        const val SHARK_MASS = 50.0
        const val SHARK_CRUISE_SPEED = 1.0
        const val SHARK_RUSH_SPEED = 4.0
        const val SHARK_RESPONSE_TIME = 0.8
        const val SHARK_MAX_ACCELERATION = 8.0
        const val SHARK_RUSH_SECONDS = 6.0
        const val SHARK_CIRCLE_SECONDS = 10.0
        /** A fish this close to the shark's mouth during a rush is eaten, m. */
        const val CATCH_RADIUS = 0.15

        /** How far below the surface the school's home is, and how far it roams from it, m. */
        const val HOME_DEPTH = 8.0
        const val HOME_RADIUS = 6.0
        /** The sea floor, m below the surface. */
        const val SEABED_DEPTH = 18.0
    }
}
