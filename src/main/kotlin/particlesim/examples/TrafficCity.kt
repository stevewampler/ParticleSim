package particlesim.examples

import particlesim.physics.Integrator
import kotlin.math.PI

/**
 * A town and its ring road for [RoadNetwork] (§5.6): a one-way, three-lane highway loop - two 300 m
 * straights and two half circles of 135 m radius, 80 km/h - round a town at 50 km/h. The town has
 * a one-way, two-lane loop round its edge (260 × 150 m, clockwise like the highway), and two
 * two-way cross streets through the middle, east and north, two lanes each way, driving on the
 * right.
 * - **Crossroads.** The streets cross at a signalled crossroads with four phases: one street's
 *   left-turn arrows, then that street straight on and right, then the same for the other street.
 *   Each approach's left lane turns left only, on its arrow ([Road.movementPhase]), while the
 *   oncoming traffic waits; its right lane goes straight on or right. The lefts still give way to
 *   the oncoming lane ([Road.yieldsTo]), for anyone who went through on the amber.
 * - **Where the streets meet the loop.** Each street end is a signalled T. The loop is one-way, so
 *   every turn there, into the street or out of it, is a right turn.
 * - **Ramps.** An exit lane drops off the highway's south side onto an off-ramp that comes into
 *   the town's loop by a lane of its own, which drivers merge out of. An on-ramp leaves the town's
 *   loop on the north and joins the highway by an acceleration lane.
 *
 * Where each driver goes is chosen at each fork, by fixed weights:
 * - 15% take the exit;
 * - 40% take the on-ramp;
 * - half turn into a cross street from the loop at each T;
 * - at the crossroads, 25% turn left and 25% right.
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
    /** Junctions round the loop, by distance along it: the north street's north end, the on-ramp
     * leaving, the east street's east end, the north street's south end, the off-ramp coming in,
     * the east street's west end. */
    private val junctions = doubleArrayOf(
        northSide + TOWN_HALF_X - CORNER,          // north street, north end (x = 0)
        northSide + TOWN_HALF_X - CORNER + ON_RAMP_X, // on-ramp leaves
        eastSide + TOWN_HALF_Z - CORNER,           // east street, east end (z = 0)
        southSide + TOWN_HALF_X - CORNER,          // north street, south end (x = 0)
        southSide + TOWN_HALF_X - CORNER - OFF_RAMP_X, // off-ramp joins (x = OFF_RAMP_X)
        westSide + TOWN_HALF_Z - CORNER,           // east street, west end (z = 0)
    )
    /** The loop between junctions: loop[k] runs from junction k to junction k + 1. */
    val loop: List<Road> = junctions.indices.map { k ->
        val from = junctions[k] + BOX
        val to = if (k + 1 < junctions.size) junctions[k + 1] - BOX else junctions[0] + loopPath.length - BOX
        // Past the off-ramp the loop has an extra lane on the left for the ramp's traffic, ending at the next junction.
        layout.road("loop ${LOOP_NAMES[k]}", loopPath, from, to - from, if (k == RAMP_JOIN) addedLeft else two, TOWN_SPEED)
    }

    // The cross streets: two-way, two lanes each way, driving on the right. Each direction has its own
    // path down the street's middle, its lanes to that path's right; each is split at the crossroads.
    private val streetLanes = doubleArrayOf(LANE / 2, 3 * LANE / 2)
    private val eastHalf = TOWN_HALF_X - BOX - CROSS_BOX
    private val northHalf = TOWN_HALF_Z - BOX - CROSS_BOX
    private val eastboundPath = PathBuilder(-TOWN_HALF_X + BOX, 0.0, 0.0).straight(2 * (TOWN_HALF_X - BOX)).build()
    private val westboundPath = PathBuilder(TOWN_HALF_X - BOX, 0.0, PI).straight(2 * (TOWN_HALF_X - BOX)).build()
    private val northboundPath = PathBuilder(0.0, TOWN_HALF_Z - BOX, -PI / 2).straight(2 * (TOWN_HALF_Z - BOX)).build()
    private val southboundPath = PathBuilder(0.0, -TOWN_HALF_Z + BOX, PI / 2).straight(2 * (TOWN_HALF_Z - BOX)).build()
    /** East street, eastbound: west of the crossroads (an approach to it), and east of it. */
    val eastboundWest = layout.road("east street eastbound (west)", eastboundPath, 0.0, eastHalf, streetLanes, TOWN_SPEED)
    val eastboundEast = layout.road("east street eastbound (east)", eastboundPath, eastHalf + 2 * CROSS_BOX, eastHalf, streetLanes, TOWN_SPEED)
    val westboundEast = layout.road("east street westbound (east)", westboundPath, 0.0, eastHalf, streetLanes, TOWN_SPEED)
    val westboundWest = layout.road("east street westbound (west)", westboundPath, eastHalf + 2 * CROSS_BOX, eastHalf, streetLanes, TOWN_SPEED)
    val northboundSouth = layout.road("north street northbound (south)", northboundPath, 0.0, northHalf, streetLanes, TOWN_SPEED)
    val northboundNorth = layout.road("north street northbound (north)", northboundPath, northHalf + 2 * CROSS_BOX, northHalf, streetLanes, TOWN_SPEED)
    val southboundNorth = layout.road("north street southbound (north)", southboundPath, 0.0, northHalf, streetLanes, TOWN_SPEED)
    val southboundSouth = layout.road("north street southbound (south)", southboundPath, northHalf + 2 * CROSS_BOX, northHalf, streetLanes, TOWN_SPEED)
    /** The two-way streets' roads, in pairs side by side (for drawing their centre lines). */
    val twoWay: List<Road> = listOf(eastboundWest, eastboundEast, westboundEast, westboundWest, northboundSouth, northboundNorth, southboundNorth, southboundSouth)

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

    /** The crossroads: the east street's left arrows, the east street, the north street's arrows, the north street. */
    val centre = layout.signal("crossroads", EAST_ARROW, EAST_GREEN, NORTH_ARROW, NORTH_GREEN)
    val northJunction = layout.signal("north junction", 34.0, 14.0, offset = 20.0)
    val eastJunction = layout.signal("east junction", 32.0, 14.0, offset = 10.0)
    val southJunction = layout.signal("south junction", 34.0, 14.0, offset = 5.0)
    val westJunction = layout.signal("west junction", 32.0, 14.0, offset = 30.0)
    /** The crossroads' left turns, each on its own arrow, from the approach's left lane. */
    val leftTurns: List<Road>
    /** Each crossroads approach and its left turn (the turn arrow's [Road.movementPhase]). */
    val arrows: List<Pair<Road, Road>>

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

        val (tNorth, onLeave, tEast, tSouth, rampJoin, tWest) = loop.indices.toList()
        /** The loop's two lanes straight on through junction [k] (the off-ramp's added lane, which ends, aside). */
        fun lanes(r: Road) = if (r.lanes == 3) listOf(1, 2) else listOf(0, 1)
        fun through(k: Int, weight: Double) {
            val before = loop[(k + loop.size - 1) % loop.size]; val after = loop[k]
            for ((a, b) in lanes(before).zip(lanes(after))) layout.connect(before, a, after, b, weight)
        }
        /** Where a two-way street meets the loop (a signal): the loop straight on, or right into the
         * street from its right lane, on phase 0; the street's two lanes turning right onto the loop
         * (it's one-way: no left) on phase 1. */
        fun tee(k: Int, outOfTown: Road, intoTown: Road, signal: Signal) {
            val before = loop[(k + loop.size - 1) % loop.size]
            through(k, 1 - TURN_OFF_SHARE)
            layout.connect(before, lanes(before).last(), intoTown, 1, TURN_OFF_SHARE)
            for (l in 0..1) layout.connect(outOfTown, l, loop[k], lanes(loop[k])[l])
            before.apply { this.signal = signal; phase = 0 }
            outOfTown.apply { this.signal = signal; phase = 1 }
        }
        tee(tNorth, northboundNorth, southboundNorth, northJunction)
        tee(tEast, eastboundEast, westboundEast, eastJunction)
        tee(tSouth, southboundSouth, northboundSouth, southJunction)
        tee(tWest, westboundWest, eastboundWest, westJunction)
        // On-ramp leaves: a left turn from the left lane.
        through(onLeave, 1 - ON_RAMP_SHARE)
        layout.connect(loop[tNorth], 0, onRamp, 0, ON_RAMP_SHARE)
        // Off-ramp joins: a left turn into a lane of its own, which drivers merge out of.
        through(rampJoin, 1.0)
        layout.connect(offRamp, 0, loop[rampJoin], 0)

        // The crossroads (signal), four phases: the east street's left arrows, then the east street,
        // then the north street's arrows, then the north street. From each approach: left from the
        // left lane, on its arrow; straight on or right from the right lane. A left still gives way
        // to the oncoming lane going straight on, for anyone who went through on the amber.
        class Approach(val road: Road, val straight: Road, val left: Road, val right: Road, val arrow: Int)
        val approaches = listOf(
            Approach(eastboundWest, eastboundEast, northboundNorth, southboundSouth, 0),
            Approach(westboundEast, westboundWest, southboundSouth, northboundNorth, 0),
            Approach(northboundSouth, northboundNorth, westboundWest, eastboundEast, 2),
            Approach(southboundNorth, southboundSouth, eastboundEast, westboundWest, 2),
        )
        val straightOn = approaches.associate { a -> a.road to layout.connect(a.road, 1, a.straight, 1, 1 - 2 * CROSSROADS_TURN) }
        val lefts = ArrayList<Road>()
        for (a in approaches) {
            lefts += layout.connect(a.road, 0, a.left, 0, CROSSROADS_TURN).apply { movementPhase = a.arrow }
            layout.connect(a.road, 1, a.right, 1, CROSSROADS_TURN)
            a.road.signal = centre; a.road.phase = a.arrow + 1
        }
        for ((k, left) in lefts.withIndex()) left.yieldsTo += straightOn.getValue(approaches[k xor 1].road)
        arrows = approaches.map { it.road }.zip(lefts)
        leftTurns = lefts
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
        /** Half the crossroads' length along each street: the streets are four lanes wide. */
        const val CROSS_BOX = 12.0
        const val ON_RAMP_X = 45.0
        /** The loop road past the off-ramp, with the ramp's added lane. */
        const val RAMP_JOIN = 4
        const val OFF_RAMP_X = -60.0
        const val EXIT_SHARE = 0.15
        const val ON_RAMP_SHARE = 0.4
        const val TURN_OFF_SHARE = 0.5
        /** At the crossroads: the share turning left, and the share turning right. */
        const val CROSSROADS_TURN = 0.25
        /** s of green at the crossroads: each street's left arrows, then the street. */
        const val EAST_ARROW = 8.0
        const val EAST_GREEN = 20.0
        const val NORTH_ARROW = 7.0
        const val NORTH_GREEN = 14.0
        val LOOP_NAMES = listOf("north, middle", "north-east", "south-east", "south, middle", "south-west", "north-west")

        private fun rampSpeed(path: Path): Double {
            val k = path.maxCurvature()
            return if (k > 1e-6) minOf(RAMP_SPEED, kotlin.math.sqrt(3.0 / k)) else RAMP_SPEED
        }
    }
}
