package particlesim.examples

import particlesim.physics.Integrator
import kotlin.math.PI

/**
 * A town and its ring road for [RoadNetwork] (§5.6): a one-way, three-lane highway loop - two 300 m
 * straights and two half circles of 135 m radius, 80 km/h - round a town whose streets are
 * one-way and two-lane at 50 km/h: a loop round its edge (230 × 150 m, clockwise like the
 * highway) and two cross streets through the middle, east and north, crossing at a signalled
 * crossroads. The cross streets leave the loop at plain turn-offs and rejoin it at signalled
 * junctions. An exit lane drops off the highway's south side onto an off-ramp that comes into
 * the town's loop by a lane of its own that drivers merge out of; an on-ramp leaves the town's
 * loop on the north and joins the highway by an acceleration lane. So traffic goes round both loops, through the town,
 * and between them.
 *
 * Where each driver goes is chosen at each fork, by fixed weights: 15% take the exit, 40% the
 * on-ramp, 30% turn into a cross street, 30% turn at the crossroads.
 */
class TrafficCity(
    cars: Int = DEFAULT_CARS,
    lorryFraction: Double = RoadNetwork.DEFAULT_LORRY_FRACTION,
    seed: Long = 1,
    integrator: Integrator = Integrator(executor = Integrator.sharedPool),
) {
    val layout = RoadLayout()
    private val two = doubleArrayOf(-LANE / 2, LANE / 2)
    private val three = doubleArrayOf(-LANE, 0.0, LANE)
    private val four = doubleArrayOf(-LANE, 0.0, LANE, 2 * LANE)
    private val one = doubleArrayOf(0.0)
    private val addedLeft = doubleArrayOf(-3 * LANE / 2, -LANE / 2, LANE / 2)

    // The highway: clockwise seen from above (x east, z south), its path down the middle of its two lanes.
    val highwayPath = PathBuilder(-HIGHWAY_STRAIGHT / 2, -HIGHWAY_RADIUS, 0.0)
        .straight(HIGHWAY_STRAIGHT).turn(HIGHWAY_RADIUS, 180.0, right = true)
        .straight(HIGHWAY_STRAIGHT).turn(HIGHWAY_RADIUS, 180.0, right = true).build(closed = true)
    private val southStraight = HIGHWAY_STRAIGHT + PI * HIGHWAY_RADIUS
    val merge = layout.road("highway merge", highwayPath, MERGE_START, MERGE_LENGTH, four, HIGHWAY_SPEED)
    val highwayEast = layout.road("highway east", highwayPath, MERGE_START + MERGE_LENGTH, southStraight + EXIT_START - MERGE_START - MERGE_LENGTH, three, HIGHWAY_SPEED)
    val exit = layout.road("highway exit", highwayPath, southStraight + EXIT_START, EXIT_LENGTH, four, HIGHWAY_SPEED)
    val highwayWest = layout.road("highway west", highwayPath, southStraight + EXIT_START + EXIT_LENGTH, highwayPath.length - southStraight - EXIT_START - EXIT_LENGTH + MERGE_START, three, HIGHWAY_SPEED)

    // The town's loop, clockwise, its path down the middle of the street.
    val loopPath = PathBuilder(-TOWN_HALF_X + CORNER, -TOWN_HALF_Z, 0.0)
        .straight(2 * (TOWN_HALF_X - CORNER)).turn(CORNER, 90.0, true)
        .straight(2 * (TOWN_HALF_Z - CORNER)).turn(CORNER, 90.0, true)
        .straight(2 * (TOWN_HALF_X - CORNER)).turn(CORNER, 90.0, true)
        .straight(2 * (TOWN_HALF_Z - CORNER)).turn(CORNER, 90.0, true).build(closed = true)
    private val quarter = CORNER * PI / 2
    private val northSide = 0.0
    private val eastSide = 2 * (TOWN_HALF_X - CORNER) + quarter
    private val southSide = eastSide + 2 * (TOWN_HALF_Z - CORNER) + quarter
    private val westSide = southSide + 2 * (TOWN_HALF_X - CORNER) + quarter
    /** Junctions round the loop, by distance along it: where the north cross street comes in, the
     * on-ramp leaves, the east street comes in, the north street leaves, the off-ramp comes in,
     * the east street leaves. */
    private val junctions = doubleArrayOf(
        northSide + TOWN_HALF_X - CORNER,          // north street joins (x = 0)
        northSide + TOWN_HALF_X - CORNER + ON_RAMP_X, // on-ramp leaves
        eastSide + TOWN_HALF_Z - CORNER,           // east street joins (z = 0)
        southSide + TOWN_HALF_X - CORNER,          // north street leaves (x = 0)
        southSide + TOWN_HALF_X - CORNER - OFF_RAMP_X, // off-ramp joins (x = OFF_RAMP_X)
        westSide + TOWN_HALF_Z - CORNER,           // east street leaves (z = 0)
    )
    /** The loop between junctions: loop[k] runs from junction k to junction k + 1. */
    val loop: List<Road> = junctions.indices.map { k ->
        val from = junctions[k] + BOX
        val to = if (k + 1 < junctions.size) junctions[k + 1] - BOX else junctions[0] + loopPath.length - BOX
        // Past the off-ramp the loop has an extra lane on the left for the ramp's traffic, ending at the next junction.
        layout.road("loop ${LOOP_NAMES[k]}", loopPath, from, to - from, if (k == RAMP_JOIN) addedLeft else two, TOWN_SPEED)
    }

    // The cross streets.
    private val eastPath = PathBuilder(-TOWN_HALF_X + BOX, 0.0, 0.0).straight(2 * (TOWN_HALF_X - BOX)).build()
    val eastStreetWest = layout.road("east street (west)", eastPath, 0.0, TOWN_HALF_X - 2 * BOX, two, TOWN_SPEED)
    val eastStreetEast = layout.road("east street (east)", eastPath, TOWN_HALF_X, TOWN_HALF_X - 2 * BOX, two, TOWN_SPEED)
    private val northPath = PathBuilder(0.0, TOWN_HALF_Z - BOX, -PI / 2).straight(2 * (TOWN_HALF_Z - BOX)).build()
    val northStreetSouth = layout.road("north street (south)", northPath, 0.0, TOWN_HALF_Z - 2 * BOX, two, TOWN_SPEED)
    val northStreetNorth = layout.road("north street (north)", northPath, TOWN_HALF_Z, TOWN_HALF_Z - 2 * BOX, two, TOWN_SPEED)

    // The ramps.
    val offRamp: Road = run {
        val a = exit.lanePoint(EXIT_LANE, exit.length)
        val path = PathBuilder(a.x, a.z, exit.heading(exit.length)).straight(10.0).bezierTo(OFF_RAMP_X, TOWN_HALF_Z + BOX, -PI / 2).build()
        layout.road("off-ramp", path, one, rampSpeed(path))
    }
    val onRamp: Road = run {
        val b = merge.lanePoint(EXIT_LANE, 0.0)
        val path = PathBuilder(ON_RAMP_X, -TOWN_HALF_Z - BOX, -PI / 2).straight(5.0).bezierTo(b.x, b.z, merge.heading(0.0)).build()
        layout.road("on-ramp", path, one, rampSpeed(path))
    }

    val centre = layout.signal("crossroads", 22.0, 16.0)
    val eastJunction = layout.signal("east junction", 32.0, 14.0, offset = 10.0)
    val northJunction = layout.signal("north junction", 36.0, 14.0, offset = 20.0)

    init {
        // Highway: round the loop, the exit lane off onto the ramp, the on-ramp into the acceleration lane.
        for (l in 0 until EXIT_LANE) {
            layout.link(highwayWest, l, merge, l)
            layout.link(merge, l, highwayEast, l)
            layout.link(highwayEast, l, exit, l)
            layout.link(exit, l, highwayWest, l, weight = 1 - EXIT_SHARE)
        }
        layout.link(exit, EXIT_LANE, offRamp, 0, weight = EXIT_SHARE)
        layout.link(onRamp, 0, merge, EXIT_LANE)

        val (nJoin, onLeave, eJoin, nLeave, rampJoin, eLeave) = loop.indices.toList()
        /** The loop's two lanes straight on through junction [k] (the off-ramp's added lane, which ends, aside). */
        fun lanes(r: Road) = if (r.lanes == 3) listOf(1, 2) else listOf(0, 1)
        fun through(k: Int, weight: Double) {
            val before = loop[(k + loop.size - 1) % loop.size]; val after = loop[k]
            for ((a, b) in lanes(before).zip(lanes(after))) layout.connect(before, a, after, b, weight)
        }
        // North street joins (signal): the loop through on phase 0, the street turning right on phase 1.
        through(nJoin, 1.0)
        for (l in 0..1) layout.connect(northStreetNorth, l, loop[nJoin], l)
        loop[(nJoin + 5) % 6].apply { signal = northJunction; phase = 0 }
        northStreetNorth.apply { signal = northJunction; phase = 1 }
        // On-ramp leaves: a left turn from the left lane.
        through(onLeave, 1 - ON_RAMP_SHARE)
        layout.connect(loop[nJoin], 0, onRamp, 0, ON_RAMP_SHARE)
        // East street joins (signal).
        through(eJoin, 1.0)
        for (l in 0..1) layout.connect(eastStreetEast, l, loop[eJoin], l)
        loop[onLeave].apply { signal = eastJunction; phase = 0 }
        eastStreetEast.apply { signal = eastJunction; phase = 1 }
        // North street leaves: a right turn from the right lane.
        through(nLeave, 1 - TURN_OFF_SHARE)
        layout.connect(loop[eJoin], 1, northStreetSouth, 1, TURN_OFF_SHARE)
        // Off-ramp joins: a left turn into a lane of its own, which drivers merge out of.
        through(rampJoin, 1.0)
        layout.connect(offRamp, 0, loop[rampJoin], 0)
        // East street leaves.
        through(eLeave, 1 - TURN_OFF_SHARE)
        layout.connect(loop[rampJoin], 2, eastStreetWest, 1, TURN_OFF_SHARE)
        // The crossroads (signal): east street on phase 0 (straight, or left from the left lane),
        // north street on phase 1 (straight, or right from the right lane).
        for (l in 0..1) layout.connect(eastStreetWest, l, eastStreetEast, l, 1 - CROSSROADS_TURN)
        layout.connect(eastStreetWest, 0, northStreetNorth, 0, CROSSROADS_TURN)
        for (l in 0..1) layout.connect(northStreetSouth, l, northStreetNorth, l, 1 - CROSSROADS_TURN)
        layout.connect(northStreetSouth, 1, eastStreetEast, 1, CROSSROADS_TURN)
        eastStreetWest.apply { signal = centre; phase = 0 }
        northStreetSouth.apply { signal = centre; phase = 1 }
    }

    val highway: Set<Road> = setOf(merge, highwayEast, exit, highwayWest)
    /** Cars start more thinly spread on the highway, where they run faster and need more room. */
    val network = RoadNetwork(layout, cars, lorryFraction, seed, integrator, startSpacing = { if (it in highway) HIGHWAY_START_SPACING else RoadNetwork.SLOT })

    /** Roads ending at a signal. */
    val signalled: List<Road> = layout.roads.filter { it.signal != null }
    fun onHighway(i: Int): Boolean = network.road(i) in highway

    private operator fun <T> List<T>.component6() = this[5]

    companion object {
        const val DEFAULT_CARS = 250
        const val HIGHWAY_START_SPACING = 20.0
        const val LANE = 3.5
        /** The highway's lanes; its acceleration and exit lanes are one more, on the right. */
        const val HIGHWAY_LANES = 3
        const val EXIT_LANE = HIGHWAY_LANES
        const val HIGHWAY_STRAIGHT = 300.0
        const val HIGHWAY_RADIUS = 135.0
        const val HIGHWAY_SPEED = 80 / 3.6
        const val TOWN_SPEED = 50 / 3.6
        const val RAMP_SPEED = 60 / 3.6
        /** Along the highway from its north-west corner: the acceleration lane, and (from the start
         * of the south straight) the exit lane. */
        const val MERGE_START = 235.0
        const val MERGE_LENGTH = 160.0
        const val EXIT_START = 20.0
        const val EXIT_LENGTH = 160.0
        const val TOWN_HALF_X = 130.0
        const val TOWN_HALF_Z = 75.0
        const val CORNER = 15.0
        /** Half a junction's length along the road through it. */
        const val BOX = 10.0
        const val ON_RAMP_X = 45.0
        /** The loop road past the off-ramp, with the ramp's added lane. */
        const val RAMP_JOIN = 4
        const val OFF_RAMP_X = -60.0
        const val EXIT_SHARE = 0.15
        const val ON_RAMP_SHARE = 0.4
        const val TURN_OFF_SHARE = 0.3
        const val CROSSROADS_TURN = 0.3
        val LOOP_NAMES = listOf("north, middle", "north-east", "south-east", "south, middle", "south-west", "north-west")

        private fun rampSpeed(path: Path): Double {
            val k = path.maxCurvature()
            return if (k > 1e-6) minOf(RAMP_SPEED, kotlin.math.sqrt(3.0 / k)) else RAMP_SPEED
        }
    }
}
