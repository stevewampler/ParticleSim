package particlesim.examples

import particlesim.physics.Integrator
import kotlin.math.PI

/**
 * A town and its ring road for [RoadNetwork] (§5.6): a one-way, three-lane highway loop - two 300 m
 * straights and two half circles of 135 m radius, 80 km/h - round a town at 50 km/h. Everything in
 * the town is two-way, two lanes each way, driving on the right: a loop round its edge (260 × 150 m),
 * clockwise on the inside and anticlockwise on the outside, and two cross streets through the
 * middle, east and north.
 * - **Crossroads.** The streets cross at a signalled crossroads with four phases: one street's
 *   left-turn arrows, then that street straight on and right, then the same for the other street.
 *   Each approach's left lane turns left only, on its arrow ([Road.movementPhase]), while the
 *   oncoming traffic waits; its right lane goes straight on or right. The lefts still give way to
 *   the oncoming lane ([Road.yieldsTo]), for anyone who went through on the amber.
 * - **Where the streets meet the loop.** Each street end is a signalled T, in two phases. The loop
 *   goes straight on either way; the clockwise (near) side turns right into the street, and the
 *   anticlockwise side turns left into it, giving way to the clockwise lanes going straight on. Then the street turns
 *   right onto the clockwise loop, or left onto the anticlockwise.
 * - **Ramps**, both on the outer, anticlockwise side, so right in and right out. An exit lane drops
 *   off the highway's south side onto an off-ramp that turns into the loop by a lane of its own,
 *   which drivers merge out of. An on-ramp leaves the loop on the north and joins the highway by an
 *   acceleration lane.
 *
 * Where each driver goes is chosen at each fork, by fixed weights:
 * - 15% take the exit;
 * - 40% of the anticlockwise loop take the on-ramp;
 * - half turn into a cross street from the loop at each T, and half of those leaving a street turn left;
 * - at the crossroads, 25% turn left and 25% right.
 *
 * Or, with [routes], each driver heads for a destination - a road on the highway or in town, by
 * length, in the other of the two [crossShare] of the time - the quickest way
 * ([RoadNetwork.destinationWeights]). With [actuated], the signals run from detectors.
 */
class TrafficCity(
    cars: Int = DEFAULT_CARS,
    lorryFraction: Double = RoadNetwork.DEFAULT_LORRY_FRACTION,
    seed: Long = 1,
    integrator: Integrator = Integrator(executor = Integrator.sharedPool),
    /** Signals actuated by detectors ([Signal.Actuation]) rather than fixed time. */
    val actuated: Boolean = false,
    /** Drivers head for destinations ([RoadNetwork.destinationWeights]) rather than turning at random. */
    val routes: Boolean = false,
    /** With [routes], the share of trips from the highway into town, or from town onto the highway. */
    val crossShare: Double = CROSS_SHARE,
) {
    val layout = RoadLayout()
    private val two = doubleArrayOf(-LANE / 2, LANE / 2)
    private val three = doubleArrayOf(-LANE, 0.0, LANE)
    private val four = doubleArrayOf(-LANE, 0.0, LANE, 2 * LANE)
    private val one = doubleArrayOf(0.0)
    private val addedRight = doubleArrayOf(-LANE / 2, LANE / 2, 3 * LANE / 2)

    // The highway: clockwise seen from above (x east, z south), its path down the middle of its two lanes.
    val highwayPath = PathBuilder(-HIGHWAY_STRAIGHT / 2, -HIGHWAY_RADIUS, 0.0)
        .straight(HIGHWAY_STRAIGHT).turn(HIGHWAY_RADIUS, 180.0, right = true)
        .straight(HIGHWAY_STRAIGHT).turn(HIGHWAY_RADIUS, 180.0, right = true).build(closed = true)
    private val southStraight = HIGHWAY_STRAIGHT + PI * HIGHWAY_RADIUS
    val merge = layout.road("highway merge", highwayPath, MERGE_START, MERGE_LENGTH, four, HIGHWAY_SPEED)
    val highwayEast = layout.road("highway east", highwayPath, MERGE_START + MERGE_LENGTH, southStraight + EXIT_START - MERGE_START - MERGE_LENGTH, three, HIGHWAY_SPEED)
    val exit = layout.road("highway exit", highwayPath, southStraight + EXIT_START, EXIT_LENGTH, four, HIGHWAY_SPEED)
    val highwayWest = layout.road("highway west", highwayPath, southStraight + EXIT_START + EXIT_LENGTH, highwayPath.length - southStraight - EXIT_START - EXIT_LENGTH + MERGE_START, three, HIGHWAY_SPEED)

    // The town's loop, two-way, two lanes each way, driving on the right: each carriageway has its
    // own path down its middle, concentric with the loop's centre line (so a car's distance along its
    // road is its distance along its lane, corners included). Clockwise is the inner carriageway.
    private val loopStraightX = 2 * (TOWN_HALF_X - CORNER)
    private val loopStraightZ = 2 * (TOWN_HALF_Z - CORNER)
    private fun loopPath(clockwise: Boolean): Path {
        val r = if (clockwise) CORNER - LANE else CORNER + LANE
        val b = if (clockwise) PathBuilder(-TOWN_HALF_X + CORNER, -TOWN_HALF_Z + LANE, 0.0)
        else PathBuilder(TOWN_HALF_X - CORNER, -TOWN_HALF_Z - LANE, PI)
        repeat(2) { b.straight(loopStraightX).turn(r, 90.0, clockwise).straight(loopStraightZ).turn(r, 90.0, clockwise) }
        return b.build(closed = true)
    }
    val clockwisePath = loopPath(clockwise = true)
    val anticlockwisePath = loopPath(clockwise = false)
    private val innerQuarter = (CORNER - LANE) * PI / 2
    private val outerQuarter = (CORNER + LANE) * PI / 2
    /** Junctions on the clockwise carriageway, by distance along it from its north-west corner: the
     * north street (x = 0), the east street (z = 0), the north street's south end, the east street's west end. */
    private val clockwiseJunctions = doubleArrayOf(
        TOWN_HALF_X - CORNER,
        loopStraightX + innerQuarter + TOWN_HALF_Z - CORNER,
        loopStraightX + loopStraightZ + 2 * innerQuarter + TOWN_HALF_X - CORNER,
        2 * loopStraightX + loopStraightZ + 3 * innerQuarter + TOWN_HALF_Z - CORNER,
    )
    /** Junctions on the anticlockwise carriageway, from its north-east corner: the on-ramp leaving,
     * the north street, the east street's west end, the off-ramp joining, the north street's south
     * end, the east street's east end. */
    private val anticlockwiseJunctions = doubleArrayOf(
        TOWN_HALF_X - CORNER - ON_RAMP_X,
        TOWN_HALF_X - CORNER,
        loopStraightX + outerQuarter + TOWN_HALF_Z - CORNER,
        loopStraightX + loopStraightZ + 2 * outerQuarter + TOWN_HALF_X - CORNER + OFF_RAMP_X,
        loopStraightX + loopStraightZ + 2 * outerQuarter + TOWN_HALF_X - CORNER,
        2 * loopStraightX + loopStraightZ + 3 * outerQuarter + TOWN_HALF_Z - CORNER,
    )
    private fun carriageway(path: Path, junctions: DoubleArray, names: List<String>, lanes: (Int) -> DoubleArray): List<Road> =
        junctions.indices.map { k ->
            val from = junctions[k] + BOX
            val to = if (k + 1 < junctions.size) junctions[k + 1] - BOX else junctions[0] + path.length - BOX
            layout.road("loop ${names[k]}", path, from, to - from, lanes(k), TOWN_SPEED)
        }
    /** The clockwise loop between junctions: [clockwise] k runs from junction k to junction k + 1. */
    val clockwise: List<Road> = carriageway(clockwisePath, clockwiseJunctions, CLOCKWISE_NAMES) { two }
    /** The anticlockwise loop. Past the off-ramp it has an extra lane on the right for the ramp's
     * traffic, ending at the next junction. */
    val anticlockwise: List<Road> = carriageway(anticlockwisePath, anticlockwiseJunctions, ANTICLOCKWISE_NAMES) { k -> if (k == RAMP_JOIN) addedRight else two }

    // The cross streets: two-way, two lanes each way, driving on the right. Each direction has its own
    // path down the street's middle, its lanes to that path's right; each is split at the crossroads.
    // They stop CROSS_BOX short of the loop's centre line: it's four lanes wide, like the crossroads.
    private val streetLanes = doubleArrayOf(LANE / 2, 3 * LANE / 2)
    private val eastHalf = TOWN_HALF_X - STREET_END - CROSS_BOX
    private val northHalf = TOWN_HALF_Z - STREET_END - CROSS_BOX
    private val eastboundPath = PathBuilder(-TOWN_HALF_X + STREET_END, 0.0, 0.0).straight(2 * (TOWN_HALF_X - STREET_END)).build()
    private val westboundPath = PathBuilder(TOWN_HALF_X - STREET_END, 0.0, PI).straight(2 * (TOWN_HALF_X - STREET_END)).build()
    private val northboundPath = PathBuilder(0.0, TOWN_HALF_Z - STREET_END, -PI / 2).straight(2 * (TOWN_HALF_Z - STREET_END)).build()
    private val southboundPath = PathBuilder(0.0, -TOWN_HALF_Z + STREET_END, PI / 2).straight(2 * (TOWN_HALF_Z - STREET_END)).build()
    /** East street, eastbound: west of the crossroads (an approach to it), and east of it. */
    val eastboundWest = layout.road("east street eastbound (west)", eastboundPath, 0.0, eastHalf, streetLanes, TOWN_SPEED)
    val eastboundEast = layout.road("east street eastbound (east)", eastboundPath, eastHalf + 2 * CROSS_BOX, eastHalf, streetLanes, TOWN_SPEED)
    val westboundEast = layout.road("east street westbound (east)", westboundPath, 0.0, eastHalf, streetLanes, TOWN_SPEED)
    val westboundWest = layout.road("east street westbound (west)", westboundPath, eastHalf + 2 * CROSS_BOX, eastHalf, streetLanes, TOWN_SPEED)
    val northboundSouth = layout.road("north street northbound (south)", northboundPath, 0.0, northHalf, streetLanes, TOWN_SPEED)
    val northboundNorth = layout.road("north street northbound (north)", northboundPath, northHalf + 2 * CROSS_BOX, northHalf, streetLanes, TOWN_SPEED)
    val southboundNorth = layout.road("north street southbound (north)", southboundPath, 0.0, northHalf, streetLanes, TOWN_SPEED)
    val southboundSouth = layout.road("north street southbound (south)", southboundPath, northHalf + 2 * CROSS_BOX, northHalf, streetLanes, TOWN_SPEED)
    /** The two-way roads - the streets and both carriageways of the loop - for drawing their centre lines. */
    val twoWay: List<Road> = listOf(eastboundWest, eastboundEast, westboundEast, westboundWest, northboundSouth, northboundNorth, southboundNorth, southboundSouth) + clockwise + anticlockwise

    // The ramps, both on the loop's outer (anticlockwise) side: right in, right out.
    val offRamp: Road = run {
        val a = exit.lanePoint(EXIT_LANE, exit.length)
        val path = PathBuilder(a.x, a.z, exit.heading(exit.length)).straight(10.0).bezierTo(OFF_RAMP_X, TOWN_HALF_Z + RAMP_GAP, -PI / 2).build()
        layout.road("off-ramp", path, one, rampSpeed(path))
    }
    val onRamp: Road = run {
        val b = merge.lanePoint(EXIT_LANE, 0.0)
        val path = PathBuilder(ON_RAMP_X, -TOWN_HALF_Z - RAMP_GAP, -PI / 2).straight(5.0).bezierTo(b.x, b.z, merge.heading(0.0)).build()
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
    /** Where the streets meet the loop: the anticlockwise loop's left turns into each street,
     * across the clockwise lanes, which they give way to. */
    val teeLefts: List<Road>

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

        /** The loop's two lanes straight on through junction [k] of [way] (the off-ramp's added lane, on
         * the right, ends there), each way's straight-on connectors returned. */
        fun through(way: List<Road>, k: Int, weight: Double): List<Road> {
            val before = way[(k + way.size - 1) % way.size]; val after = way[k]
            return (0..1).map { l -> layout.connect(before, l, after, l, weight) }
        }
        fun before(way: List<Road>, k: Int) = way[(k + way.size - 1) % way.size]
        /**
         * Where a two-way street meets the loop (a signal). On phase 0 the loop: straight on either
         * way; clockwise (the near side) right into the street from its right lane; anticlockwise left
         * into it from its left lane, giving way to the clockwise lanes going straight on. On
         * phase 1 the street: right onto the clockwise loop from its right lane, left onto the
         * anticlockwise loop from its left lane.
         */
        fun tee(cw: Int, acw: Int, outOfTown: Road, intoTown: Road, signal: Signal): Road {
            // The left gives way to the clockwise lanes going straight on. Not to their right turn
            // into the same street: that keeps to the street's right lane, the left to its left, and
            // a right-turner held in a queue on its connector would otherwise hold the left up too.
            val opposing = through(clockwise, cw, 1 - TURN_OFF_SHARE)
            layout.connect(before(clockwise, cw), 1, intoTown, 1, TURN_OFF_SHARE)
            through(anticlockwise, acw, 1 - TURN_OFF_SHARE)
            val left = layout.connect(before(anticlockwise, acw), 0, intoTown, 0, TURN_OFF_SHARE)
            left.yieldsTo += opposing
            layout.connect(outOfTown, 1, clockwise[cw], 1, 1 - TEE_LEFT_SHARE)
            layout.connect(outOfTown, 0, anticlockwise[acw], 0, TEE_LEFT_SHARE)
            before(clockwise, cw).apply { this.signal = signal; phase = 0 }
            before(anticlockwise, acw).apply { this.signal = signal; phase = 0 }
            outOfTown.apply { this.signal = signal; phase = 1 }
            return left
        }
        val (acwOnRamp, acwNorth, acwWest, acwOffRamp, acwSouth, acwEast) = anticlockwise.indices.toList()
        teeLefts = listOf(
            tee(0, acwNorth, northboundNorth, southboundNorth, northJunction),
            tee(1, acwEast, eastboundEast, westboundEast, eastJunction),
            tee(2, acwSouth, southboundSouth, northboundSouth, southJunction),
            tee(3, acwWest, westboundWest, eastboundWest, westJunction),
        )
        // On-ramp leaves the anticlockwise loop: a right turn from its right lane.
        through(anticlockwise, acwOnRamp, 1 - ON_RAMP_SHARE)
        layout.connect(before(anticlockwise, acwOnRamp), 1, onRamp, 0, ON_RAMP_SHARE)
        // Off-ramp joins: a right turn into a lane of its own, which drivers merge out of.
        through(anticlockwise, acwOffRamp, 1.0)
        layout.connect(offRamp, 0, anticlockwise[acwOffRamp], 2)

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
    init {
        if (actuated) {
            centre.actuation = Signal.Actuation(CROSSROADS_MIN_GREEN, CROSSROADS_MAX_GREEN)
            for (tee in listOf(northJunction, eastJunction, southJunction, westJunction)) tee.actuation = Signal.Actuation(TEE_MIN_GREEN, TEE_MAX_GREEN)
        }
    }

    /** Where drivers may be heading, with [routes]: any road of the highway or the town but the ramps,
     * each by its length - in the other of the two [crossShare] of the time, in their own the rest. */
    private val destinationWeights: ((Road, Road) -> Double)? = if (!routes) null else {
        val town = twoWay.filter { it.choices.isNotEmpty() }.toSet()
        val highwayLength = highway.sumOf { it.length }; val townLength = town.sumOf { it.length }
        fun zone(r: Road) = when (r) { in highway -> 0; in town -> 1; else -> -1 }
        { from: Road, to: Road ->
            val zt = zone(to)
            if (zt < 0) 0.0 else {
                val share = if (zone(from) == zt) 1 - crossShare else crossShare
                share * to.length / if (zt == 0) highwayLength else townLength
            }
        }
    }

    val network = RoadNetwork(layout, cars, lorryFraction, seed, integrator, startSpacing = { if (it in highway) HIGHWAY_START_SPACING else RoadNetwork.SLOT }, destinationWeights = destinationWeights)

    /** Roads ending at a signal. */
    val signalled: List<Road> = layout.roads.filter { it.signal != null }
    fun onHighway(i: Int): Boolean = network.road(i) in highway

    private operator fun <T> List<T>.component6() = this[5]

    companion object {
        const val DEFAULT_CARS = 250
        /** With routes: the share of trips leaving the highway for the town, or the town for the highway. */
        const val CROSS_SHARE = 0.15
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
        /** Where the street ends, in from the loop's centre line: the loop is four lanes wide. */
        const val STREET_END = CROSS_BOX
        const val ON_RAMP_X = 45.0
        /** The anticlockwise loop road past the off-ramp, with the ramp's added lane. */
        const val RAMP_JOIN = 3
        /** Far enough west that the ramp's added lane is 70 m long before the south junction. */
        const val OFF_RAMP_X = -90.0
        /** The ramps' ends, out from the loop's centre line: clear of its four lanes. */
        const val RAMP_GAP = 17.0
        const val EXIT_SHARE = 0.15
        const val ON_RAMP_SHARE = 0.4
        const val TURN_OFF_SHARE = 0.5
        /** Leaving a street at the loop: the share turning left (onto the anticlockwise loop). */
        const val TEE_LEFT_SHARE = 0.5
        /** At the crossroads: the share turning left, and the share turning right. */
        const val CROSSROADS_TURN = 0.25
        /** s of green at the crossroads: each street's left arrows, then the street. */
        const val EAST_ARROW = 8.0
        const val EAST_GREEN = 20.0
        const val NORTH_ARROW = 7.0
        const val NORTH_GREEN = 14.0
        /** Actuated: the crossroads' phases (east arrows, east, north arrows, north) and the tees'
         * (the loop, the street) at least and at most this long green. */
        val CROSSROADS_MIN_GREEN = doubleArrayOf(4.0, 8.0, 4.0, 8.0)
        val CROSSROADS_MAX_GREEN = doubleArrayOf(12.0, 30.0, 12.0, 25.0)
        val TEE_MIN_GREEN = doubleArrayOf(10.0, 6.0)
        val TEE_MAX_GREEN = doubleArrayOf(40.0, 20.0)
        val CLOCKWISE_NAMES = listOf("clockwise, north-east", "clockwise, south-east", "clockwise, south-west", "clockwise, north-west")
        val ANTICLOCKWISE_NAMES = listOf("anticlockwise, north (by the on-ramp)", "anticlockwise, north-west", "anticlockwise, south-west",
            "anticlockwise, south (the off-ramp's lane)", "anticlockwise, south-east", "anticlockwise, north-east")

        private fun rampSpeed(path: Path): Double {
            val k = path.maxCurvature()
            return if (k > 1e-6) minOf(RAMP_SPEED, kotlin.math.sqrt(3.0 / k)) else RAMP_SPEED
        }
    }
}
