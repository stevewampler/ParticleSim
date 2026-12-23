package particlesim.examples

import particlesim.physics.Integrator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [Path], [Signal] and [RoadNetwork]: geometry, lane changes (MOBIL), stopping for red, the town network. */
class RoadNetworkTest {
    private fun RoadNetwork.run(seconds: Double, each: (RoadNetwork) -> Unit = {}) {
        val end = time + seconds
        while (time < end - 1e-9) { step(time); each(this) }
    }

    @Test
    fun `an arc ends where geometry says with its curvature, and a Bezier meets its ends on their headings`() {
        val arc = PathBuilder(0.0, 0.0, 0.0).turn(50.0, 90.0, right = true).build()
        val p = PathPoint()
        arc.eval(arc.length, p)
        assertEquals(50.0, p.x, 1e-6); assertEquals(50.0, p.z, 1e-6) // right turn from east: toward +z
        assertEquals(0.0, p.tx, 1e-6); assertEquals(1.0, p.tz, 1e-6)
        arc.eval(arc.length / 2, p)
        assertEquals(1 / 50.0, p.k, 1e-12)
        assertEquals(50 * PI / 2, arc.length, 1e-9)

        val b = PathBuilder(0.0, 0.0, 0.0).bezierTo(20.0, -20.0, -PI / 2).build()
        b.eval(b.length, p)
        assertEquals(20.0, p.x, 1e-6); assertEquals(-20.0, p.z, 1e-6)
        assertEquals(0.0, p.tx, 1e-6); assertEquals(-1.0, p.tz, 1e-6)
        b.eval(b.length / 2, p)
        assertTrue(p.k < 0, "a left turn curves negative")
    }

    @Test
    fun `a signal goes green, amber, all red, then the next phase`() {
        val sig = Signal("s", doubleArrayOf(20.0, 10.0))
        assertEquals(40.0, sig.cycle) // 20 + 10 green, each phase then 3 amber and 2 all red
        assertEquals(Signal.Light.GREEN, sig.light(0, 5.0)); assertEquals(Signal.Light.RED, sig.light(1, 5.0))
        assertEquals(Signal.Light.AMBER, sig.light(0, 21.0)); assertEquals(Signal.Light.RED, sig.light(1, 21.0))
        assertEquals(Signal.Light.RED, sig.light(0, 24.0)); assertEquals(Signal.Light.RED, sig.light(1, 24.0))
        assertEquals(Signal.Light.GREEN, sig.light(1, 26.0)); assertEquals(Signal.Light.RED, sig.light(0, 26.0))
        assertEquals(Signal.Light.GREEN, sig.light(0, 40.0 + 5.0))
    }

    @Test
    fun `a phase has been red since its amber ended`() {
        val sig = Signal("s", doubleArrayOf(20.0, 10.0))
        assertEquals(0.0, sig.redFor(0, 5.0)); assertEquals(0.0, sig.redFor(0, 21.0))
        assertEquals(1.0, sig.redFor(0, 24.0), 1e-9) // amber ended at 23
        assertEquals(10.0, sig.redFor(0, 33.0), 1e-9)
        assertEquals(7.0, sig.redFor(1, 5.0 + 40.0), 1e-9) // phase 1's amber ended at 38, one cycle back
    }

    /** An unsignalled crossing on two-way streets: a driver heading east turns left, across the
     * westbound lane, onto the street north - giving way to westbound traffic going straight on. */
    private fun crossing(oncomingAt: Double): Triple<RoadNetwork, Road, Road> {
        val layout = RoadLayout()
        val east = layout.road("eastbound", PathBuilder(-200.0, 1.75, 0.0).straight(188.0).build(), doubleArrayOf(0.0), 14.0)
        val west = layout.road("westbound", PathBuilder(200.0, -1.75, PI).straight(188.0).build(), doubleArrayOf(0.0), 14.0)
        val beyond = layout.road("westbound beyond", PathBuilder(-12.0, -1.75, PI).straight(188.0).build(), doubleArrayOf(0.0), 14.0)
        val north = layout.road("northbound", PathBuilder(1.75, -12.0, -PI / 2).straight(188.0).build(), doubleArrayOf(0.0), 14.0)
        val straight = layout.connect(west, 0, beyond, 0)
        val left = layout.connect(east, 0, north, 0)
        left.yieldsTo += straight
        val net = RoadNetwork(layout, 0, starts = listOf(
            CarStart(east, 0, 180.0, speed = 5.0), // 8 m from its line
            CarStart(west, 0, oncomingAt, speed = 14.0),
        ), integrator = Integrator())
        return Triple(net, left, beyond)
    }

    @Test
    fun `a driver turning left waits for oncoming traffic too close to cross ahead of, and goes once it has passed`() {
        // Oncoming 60 m from its line at 14 m/s: there in 4.3 s, inside the 4.5 s gap needed.
        val (net, left, beyond) = crossing(oncomingAt = 128.0)
        var turnedAt = -1.0; var oncomingRoad: Road? = null
        net.run(20.0) { n -> if (turnedAt < 0 && n.road(0) === left) { turnedAt = n.time; oncomingRoad = n.road(1) } }
        assertTrue(turnedAt > 4.0, "waited: turned at $turnedAt s")
        assertEquals(beyond, oncomingRoad, "the oncoming car was through the junction first")
        assertTrue(turnedAt < 9.0, "then went: $turnedAt s")
        // Far off (168 m, 12 s away), it goes straight away.
        val (early, earlyLeft, _) = crossing(oncomingAt = 20.0)
        var earlyAt = -1.0
        early.run(10.0) { n -> if (earlyAt < 0 && n.road(0) === earlyLeft) earlyAt = n.time }
        assertTrue(earlyAt in 0.0..3.0, "went at once: $earlyAt s")
    }

    /** A signalled crossing where the left turn has its own arrow (phase 0) and both streets go
     * straight on (phase 1); at time 0 the signal is [offset] into its 30 s cycle. */
    private fun arrowCrossing(offset: Double, oncoming: Boolean): Pair<RoadNetwork, Road> {
        val layout = RoadLayout()
        val east = layout.road("eastbound", PathBuilder(-200.0, 1.75, 0.0).straight(188.0).build(), doubleArrayOf(0.0), 14.0)
        val west = layout.road("westbound", PathBuilder(200.0, -1.75, PI).straight(188.0).build(), doubleArrayOf(0.0), 14.0)
        val beyond = layout.road("westbound beyond", PathBuilder(-12.0, -1.75, PI).straight(188.0).build(), doubleArrayOf(0.0), 14.0)
        val north = layout.road("northbound", PathBuilder(1.75, -12.0, -PI / 2).straight(188.0).build(), doubleArrayOf(0.0), 14.0)
        val straight = layout.connect(west, 0, beyond, 0)
        val left = layout.connect(east, 0, north, 0).apply { movementPhase = 0 }
        left.yieldsTo += straight
        val sig = layout.signal("s", 10.0, 10.0, offset = offset)
        east.signal = sig; east.phase = 1
        west.signal = sig; west.phase = 1
        val starts = listOf(CarStart(east, 0, 180.0, speed = 5.0)) + if (oncoming) listOf(CarStart(west, 0, 181.0, speed = 0.0)) else emptyList()
        return RoadNetwork(layout, 0, starts = starts, integrator = Integrator()) to left
    }

    @Test
    fun `a left turn arrow lets turners go while the oncoming traffic waits at red, and holds them while the street goes`() {
        // On the arrow, with an oncoming car waiting at its red: it goes at once.
        val (net, left) = arrowCrossing(offset = 0.0, oncoming = true)
        var turnedAt = -1.0
        net.run(8.0) { n -> if (turnedAt < 0 && n.road(0) === left) turnedAt = n.time }
        assertTrue(turnedAt in 0.0..4.0, "went on the arrow: $turnedAt s")
        assertTrue(net.road(1).name == "westbound", "the oncoming car still waits")
        // While the street goes straight on (its own light green) the arrow is red: it waits, with
        // nothing coming, until the arrow 15 s later.
        val (held, heldLeft) = arrowCrossing(offset = 15.0, oncoming = false)
        var heldAt = -1.0; var stopped = false
        held.run(20.0) { n ->
            if (heldAt < 0 && n.road(0) === heldLeft) heldAt = n.time
            if (n.time in 8.0..14.0 && abs(n.speed(0)) < 0.05) stopped = true
        }
        assertTrue(stopped, "stopped at the line")
        assertTrue(heldAt in 15.0..19.0, "went when the arrow came: $heldAt s")
    }

    @Test
    fun `at a signal with no arrow a left turner pulls into the junction to wait, and goes when the oncoming traffic stops`() {
        // Phase 1 (both streets) green from 0 to 10 s, amber and all red to 15 s; the turner has no
        // arrow, and a steady stream comes the other way, 2 s apart, all through the green.
        val layout = RoadLayout()
        val east = layout.road("eastbound", PathBuilder(-200.0, 1.75, 0.0).straight(188.0).build(), doubleArrayOf(0.0), 14.0)
        val west = layout.road("westbound", PathBuilder(200.0, -1.75, PI).straight(188.0).build(), doubleArrayOf(0.0), 14.0)
        val beyond = layout.road("westbound beyond", PathBuilder(-12.0, -1.75, PI).straight(188.0).build(), doubleArrayOf(0.0), 14.0)
        val north = layout.road("northbound", PathBuilder(1.75, -12.0, -PI / 2).straight(188.0).build(), doubleArrayOf(0.0), 14.0)
        val straight = layout.connect(west, 0, beyond, 0)
        val left = layout.connect(east, 0, north, 0)
        left.yieldsTo += straight
        val sig = layout.signal("s", 10.0, 10.0, offset = 15.0)
        east.signal = sig; east.phase = 1
        west.signal = sig; west.phase = 1
        val oncoming = (0 until 8).map { CarStart(west, 0, 160.0 - 28.0 * it, speed = 14.0) }
        val net = RoadNetwork(layout, 0, starts = listOf(CarStart(east, 0, 170.0, speed = 8.0)) + oncoming, integrator = Integrator())
        var waitingInside = false; var crossedAt = -1.0
        net.run(20.0) { n ->
            if (n.road(0) === left && abs(n.speed(0)) < 0.05 && n.time < 10.0) {
                waitingInside = true
                assertTrue(n.s[0] <= left.length * RoadNetwork.WAIT_IN_JUNCTION + 0.01, "waits short of the oncoming lane: ${n.s[0]} m in")
            }
            if (crossedAt < 0 && n.road(0) === left && n.s[0] > left.length * RoadNetwork.WAIT_IN_JUNCTION + 0.5) {
                crossedAt = n.time
                assertTrue(n.carsIn(straight, 0).isEmpty(), "nobody coming through as it crosses")
            }
        }
        assertTrue(waitingInside, "pulled into the junction while the stream went by")
        assertTrue(crossedAt in 10.0..15.0, "crossed after the oncoming green ended, before the cross street went: $crossedAt s")
        assertTrue(net.road(0) === north, "and went on")
    }

    /** A two-lane ring road, one road joined to itself. */
    private fun ring(speedLimit: Double = 25.0): Pair<RoadLayout, Road> {
        val layout = RoadLayout()
        val r = 2000.0 / (2 * PI)
        val path = PathBuilder(0.0, -r, 0.0).turn(r, 360.0, right = true).build(closed = true)
        val road = layout.road("ring", path, doubleArrayOf(-1.75, 1.75), speedLimit)
        for (l in 0..1) layout.link(road, l, road, l)
        return layout to road
    }

    @Test
    fun `a driver held up by a slow car moves into the free lane and overtakes`() {
        val (layout, road) = ring()
        val net = RoadNetwork(layout, 0, starts = listOf(
            CarStart(road, 1, 100.0, speed = 20.0),
            CarStart(road, 1, 160.0, speed = 8.0, keenness = 0.3), // a slow car ahead
        ), integrator = Integrator())
        net.run(20.0)
        assertEquals(1, net.laneChanges)
        assertEquals(0, net.laneOf[0])
        assertTrue(net.s[0] > net.s[1] + 20, "overtaken: ${net.s[0]} vs ${net.s[1]}")
    }

    @Test
    fun `a driver doesn't cut in where the car behind would have to brake hard, and goes once it's passed`() {
        val (layout, road) = ring()
        val net = RoadNetwork(layout, 0, starts = listOf(
            CarStart(road, 1, 100.0, speed = 15.0),
            CarStart(road, 1, 130.0, speed = 6.0, keenness = 0.25),
            CarStart(road, 0, 92.0, speed = 24.0), // coming up fast in the other lane
        ), integrator = Integrator())
        var changedWhileBehind = false
        net.run(15.0) {
            if (it.laneOf[0] == 0 && it.s[2] < it.s[0]) changedWhileBehind = true
        }
        assertTrue(!changedWhileBehind, "didn't pull out in front of the fast car")
        assertEquals(0, net.laneOf[0], "then pulled out behind it")
        var worst = 0.0
        net.run(10.0) { n -> val c = n.carsIn(road, 0); for (k in 0 until c.size - 1) worst = minOf(worst, n.s[c[k + 1]] - n.length[c[k + 1]] - n.s[c[k]]) }
        assertTrue(worst > -0.1, "no overlap: $worst")
    }

    /** A signalled crossing of two one-way roads, actuated: eastbound on phase 0, northbound on
     * phase 1, each at least 5 s and at most 30 s green. Eastbound cars at [east] (from its start;
     * its road is 800 m) at 12 m/s; one northbound car waiting at its line if [northWaiting]. */
    private fun actuatedCrossing(east: List<Double>, northWaiting: Boolean): Triple<RoadNetwork, Signal, Road> {
        val layout = RoadLayout()
        val eb = layout.road("eastbound", PathBuilder(-812.0, 0.0, 0.0).straight(800.0).build(), doubleArrayOf(0.0), 14.0)
        val ebBeyond = layout.road("eastbound beyond", PathBuilder(12.0, 0.0, 0.0).straight(300.0).build(), doubleArrayOf(0.0), 14.0)
        val nb = layout.road("northbound", PathBuilder(0.0, 212.0, -PI / 2).straight(200.0).build(), doubleArrayOf(0.0), 14.0)
        val nbBeyond = layout.road("northbound beyond", PathBuilder(0.0, -12.0, -PI / 2).straight(300.0).build(), doubleArrayOf(0.0), 14.0)
        layout.connect(eb, 0, ebBeyond, 0); layout.connect(nb, 0, nbBeyond, 0)
        val sig = layout.signal("s", 20.0, 20.0)
        sig.actuation = Signal.Actuation(doubleArrayOf(5.0, 5.0), doubleArrayOf(30.0, 30.0), passage = 2.5)
        eb.signal = sig; eb.phase = 0
        nb.signal = sig; nb.phase = 1
        val starts = east.map { CarStart(eb, 0, it, speed = 12.0) } + if (northWaiting) listOf(CarStart(nb, 0, nb.length - 3.0)) else emptyList()
        return Triple(RoadNetwork(layout, 0, starts = starts, integrator = Integrator()), sig, nb)
    }

    @Test
    fun `an actuated signal with nobody coming the other way turns after its minimum green, and rests in green with no calls`() {
        val (net, sig, nb) = actuatedCrossing(east = emptyList(), northWaiting = true)
        var greenAt = -1.0
        net.run(20.0) { n -> if (greenAt < 0 && n.light(sig, 1) == Signal.Light.GREEN) greenAt = n.time }
        // 5 s minimum, 3 s amber, 2 s all red: green for the waiting car at 10 s - fixed time would be 25 s.
        assertEquals(10.0, greenAt, 0.05)
        assertTrue(net.road(0) !== nb, "the waiting car went")
        // Nobody calls the other phase, so it stays green.
        net.run(60.0)
        assertEquals(Signal.Light.GREEN, net.light(sig, 1))
        assertEquals(0.0, net.redFor(sig, 1))
        assertTrue(net.redFor(sig, 0) > 60.0, "the other way red since its amber: ${net.redFor(sig, 0)} s")
    }

    @Test
    fun `steady arrivals hold an actuated green to its maximum, and once they stop it gaps out`() {
        // A car every 20 m at 12 m/s - every 1.7 s, under the 2.5 s passage time - for over 40 s.
        val (busy, sig, _) = actuatedCrossing(east = (0 until 35).map { 790.0 - 20.0 * it }, northWaiting = true)
        var amberAt = -1.0
        busy.run(40.0) { n -> if (amberAt < 0 && n.light(sig, 0) == Signal.Light.AMBER) amberAt = n.time }
        assertEquals(30.0, amberAt, 0.05, "maxed out")
        // Three cars, then nobody: green ends a passage time after the last has gone through.
        val (light, sig2, _) = actuatedCrossing(east = listOf(760.0, 740.0, 720.0), northWaiting = true)
        var lastDetected = -1.0; var amber2 = -1.0
        light.run(40.0) { n ->
            if ((0 until 3).any { n.road(it).name == "eastbound" && 800.0 - n.s[it] < Signal.Actuation(doubleArrayOf(), doubleArrayOf()).detector }) lastDetected = n.time
            if (amber2 < 0 && n.light(sig2, 0) == Signal.Light.AMBER) amber2 = n.time
        }
        assertTrue(amber2 > 5.0 && amber2 < 15.0, "gapped out at $amber2 s, before the 30 s maximum")
        assertEquals(lastDetected + 2.5, amber2, 0.1, "a passage time after the last car left the zone at $lastDetected s")
    }

    @Test
    fun `a driver stops short of a red light and goes on green`() {
        val layout = RoadLayout()
        val path = PathBuilder(0.0, 0.0, 0.0).straight(600.0).build()
        val a = layout.road("a", path, 0.0, 290.0, doubleArrayOf(0.0), 14.0)
        val b = layout.road("b", path, 310.0, 290.0, doubleArrayOf(0.0), 14.0)
        layout.connect(a, 0, b, 0)
        val sig = layout.signal("s", 20.0, 20.0)
        a.signal = sig; a.phase = 1 // red until 25 s
        val net = RoadNetwork(layout, 0, starts = listOf(CarStart(a, 0, 100.0, speed = 10.0)), integrator = Integrator())
        net.run(23.0)
        val short = a.length - net.s[0]
        assertTrue(net.road(0) === a && abs(net.speed(0)) < 0.05, "stopped on a: ${net.road(0)} at ${net.speed(0)}")
        assertTrue(short in RoadNetwork.STOP_SHORT..RoadNetwork.STOP_SHORT + RoadNetwork.MIN_GAP + 1.0, "stopped $short m short")
        net.run(12.0)
        assertTrue(net.road(0) !== a, "went on green")
    }

    @Test
    fun `in the town every join is seamless, and each connector is slow enough for its bend`() {
        val city = TrafficCity(cars = 10)
        val p = PathPoint()
        for (r in city.layout.roads) for (l in 0 until r.lanes) for (link in r.links[l]) {
            val gap = (r.lanePoint(l, r.length) - link.road.lanePoint(link.lane, 0.0)).length()
            assertTrue(gap < 0.01, "${r.name} lane $l → ${link.road.name}: $gap m")
            val dh = abs(((r.heading(r.length) - link.road.heading(0.0) + 3 * PI) % (2 * PI)) - PI)
            assertTrue(dh < 0.01, "${r.name} → ${link.road.name}: heading jumps $dh")
        }
        for (r in city.layout.roads.filter { it.isConnector }) {
            var k = 0.0; var s = 0.0
            while (s <= r.length) { r.eval(s, p); k = maxOf(k, abs(p.k)); s += 0.5 }
            assertTrue(r.speedLimit * r.speedLimit * k <= RoadLayout.LATERAL_ACCELERATION + 1e-6, "${r.name}")
        }
    }

    @Test
    fun `at rush hour traffic keeps moving, nobody overlaps, and everyone heading for the off-ramp gets there or gives up`() {
        val city = TrafficCity(cars = 350)
        val net = city.network
        var worstOverlap = 0.0; var worstOff = 0.0; var longest = 0.0
        val lastPlan = IntArray(net.cars) { -1 }; val lastRoad = IntArray(net.cars) { net.roadOf[it] }
        var exited = 0
        net.run(300.0) { n ->
            for (r in city.layout.roads) for (l in 0 until r.lanes) {
                val c = n.carsIn(r, l)
                for (k in 0 until c.size - 1) worstOverlap = minOf(worstOverlap, n.s[c[k + 1]] - n.length[c[k + 1]] - n.s[c[k]])
            }
            for (i in 0 until n.cars) {
                if (lastRoad[i] == city.exit.index && n.roadOf[i] != city.exit.index && lastPlan[i] == city.offRamp.index) {
                    assertEquals(city.offRamp, n.road(i), "car $i was heading for the off-ramp")
                    exited++
                }
                lastRoad[i] = n.roadOf[i]; lastPlan[i] = n.planOf(i).index
            }
            longest = maxOf(longest, n.longestStop())
        }
        for (i in 0 until net.cars) {
            val off = (net.store.position(net.ids[i]) - net.road(i).lanePoint(net.laneOf[i], net.s[i])).length()
            worstOff = maxOf(worstOff, off)
        }
        assertEquals(350, net.cars)
        assertTrue(worstOverlap > -0.3, "overlap $worstOverlap m")
        assertTrue(worstOff < 2 * TrafficCity.LANE, "off its lane by $worstOff m")
        assertTrue(longest < 240.0, "someone stuck for $longest s")
        assertTrue(exited > 15 && net.entered[city.onRamp.index] > 15, "off $exited, on ${net.entered[city.onRamp.index]}")
        assertTrue(net.meanSpeed() > 3.0, "still moving: ${net.meanSpeed()} m/s")
        assertTrue(net.laneChanges > 200)
    }

    @Test
    fun `at the crossroads drivers turn left on their arrow with the oncoming lanes clear, and everyone keeps moving`() {
        val city = TrafficCity(cars = 250)
        val net = city.network
        val lefts = city.leftTurns.toSet()
        val last = IntArray(net.cars) { net.roadOf[it] }
        var turns = 0; var longest = 0.0
        net.run(300.0) { n ->
            for (i in 0 until n.cars) {
                val r = n.road(i)
                if (r in lefts && last[i] != r.index) {
                    turns++
                    for (k in r.yieldsTo) for (l in 0 until k.lanes) {
                        val on = n.carsIn(k, l).filter { it != i }
                        assertTrue(on.isEmpty(), "car $i turned left with ${on.size} oncoming on ${k.name} at ${n.time}")
                    }
                }
                last[i] = n.roadOf[i]
            }
            longest = maxOf(longest, n.longestStop())
        }
        assertTrue(turns > 15, "$turns left turns in 5 minutes")
        assertTrue(longest < 240.0, "someone stuck for $longest s")
        assertTrue(net.meanSpeed() > 3.0)
    }

    @Test
    fun `the town's two-way loop - every road reachable from every other, both ways round used, and lefts into a street wait for a gap`() {
        val city = TrafficCity(cars = 250)
        // Strongly connected: random routing would hide a road nobody can leave or reach.
        val roads = city.layout.roads
        fun reach(next: (Road) -> List<Road>): Set<Road> {
            val seen = HashSet<Road>(); val todo = ArrayDeque(listOf(roads.first()))
            while (todo.isNotEmpty()) { val r = todo.removeFirst(); if (seen.add(r)) todo += next(r) }
            return seen
        }
        val into = HashMap<Road, MutableList<Road>>()
        for (r in roads) for (lane in r.links) for (link in lane) into.getOrPut(link.road) { ArrayList() } += r
        assertEquals(roads.size, reach { r -> r.links.flatMap { lane -> lane.map { it.road } } }.size, "everything reachable")
        assertEquals(roads.size, reach { into[it] ?: emptyList() }.size, "everything leads back")

        val net = city.network
        val lefts = city.teeLefts.toSet()
        // A turner may pull into the junction to wait; it crosses the oncoming lane once past its waiting point.
        val crossed = BooleanArray(net.cars)
        var turns = 0; var longest = 0.0
        val used = HashSet<Road>()
        net.run(300.0) { n ->
            for (i in 0 until n.cars) {
                val r = n.road(i)
                used += r
                if (r !in lefts) { crossed[i] = false; continue }
                if (!crossed[i] && n.s[i] > r.length * RoadNetwork.WAIT_IN_JUNCTION + 0.5) {
                    crossed[i] = true
                    turns++
                    for (k in r.yieldsTo) {
                        val on = n.carsIn(k, 0).filter { it != i }
                        assertTrue(on.isEmpty(), "car $i turned left with ${on.size} oncoming on ${k.name} at ${n.time}")
                    }
                }
            }
            longest = maxOf(longest, n.longestStop())
        }
        assertTrue(city.clockwise.all { it in used } && city.anticlockwise.all { it in used }, "both ways round")
        assertTrue(turns > 15, "$turns left turns into the streets in 5 minutes")
        assertTrue(longest < 240.0, "someone stuck for $longest s")
        assertTrue(net.meanSpeed() > 3.0)
    }

    @Test
    fun `with lane changes off nobody overtakes, but drivers still get into lane for their turn`() {
        val city = TrafficCity(cars = 150)
        city.network.laneChanging = false
        city.network.run(120.0)
        val changes = city.network.laneChanges
        assertTrue(changes > 0, "into lane for turns")
        val free = TrafficCity(cars = 150)
        free.network.run(120.0)
        assertTrue(free.network.laneChanges > 2 * changes, "${free.network.laneChanges} free vs $changes")
    }

    @Test
    fun `the thread pool changes nothing`() {
        for (routes in listOf(false, true)) {
            val pooled = TrafficCity(cars = 250, routes = routes, actuated = routes)
            val single = TrafficCity(cars = 250, routes = routes, actuated = routes, integrator = Integrator())
            pooled.network.run(30.0); single.network.run(30.0)
            assertEquals(single.network.laneChanges, pooled.network.laneChanges)
            assertEquals(single.network.tripsCompleted, pooled.network.tripsCompleted)
            for (i in 0 until single.network.cars) assertEquals(single.network.store.position(single.network.ids[i]), pooled.network.store.position(pooled.network.ids[i]))
        }
    }

    @Test
    fun `routed, the next road from anywhere leads to any destination`() {
        val city = TrafficCity(cars = 0, routes = true)
        val net = city.network
        val roads = city.layout.roads
        // Every road a trip can head for (not a connector), from every road.
        for (d in roads.filter { !it.isConnector && it.choices.isNotEmpty() }) for (x in roads) {
            if (x === d) continue
            var at = x; var hops = 0
            while (at !== d && hops <= roads.size) {
                // A connector has one way on; anywhere else, the table.
                val next = if (at.isConnector) at.links[0][0].destination.index else net.nextRoad[at.index][d.index]
                assertTrue(next >= 0, "no way on from ${at.name} (from ${x.name}) to ${d.name}")
                at = roads[next]
                hops++
            }
            assertTrue(at === d, "from ${x.name} to ${d.name}")
        }
        // On the highway, a destination on it is straight on - never off and back on.
        assertEquals(city.highwayWest, roads[net.nextRoad[city.exit.index][city.merge.index]])
    }

    @Test
    fun `routed, drivers head for destinations and get there`() {
        val city = TrafficCity(cars = 150, routes = true)
        val net = city.network
        val arrived = BooleanArray(net.cars)
        var last = DoubleArray(net.cars)
        net.run(600.0) { n ->
            for (i in 0 until n.cars) { if (n.tripAge(i) < last[i]) arrived[i] = true }
            last = DoubleArray(n.cars) { n.tripAge(it) }
        }
        // 147-149 of 150 measured; the rest are still on their way, held in the south-east corner,
        // where all the highway's traffic for the town comes in off the ramp.
        assertTrue(arrived.count { it } >= 145, "${arrived.count { it }} of 150 got to a destination in 10 min")
        assertTrue(net.tripsCompleted > 450, "${net.tripsCompleted} trips")
        assertTrue((0 until net.cars).all { net.destinationOf(it) != null && net.destinationOf(it) !== net.road(it) })
    }
}
