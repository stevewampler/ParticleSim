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
        val pooled = TrafficCity(cars = 250)
        val single = TrafficCity(cars = 250, integrator = Integrator())
        pooled.network.run(30.0); single.network.run(30.0)
        assertEquals(single.network.laneChanges, pooled.network.laneChanges)
        for (i in 0 until single.network.cars) assertEquals(single.network.store.position(single.network.ids[i]), pooled.network.store.position(pooled.network.ids[i]))
    }
}
