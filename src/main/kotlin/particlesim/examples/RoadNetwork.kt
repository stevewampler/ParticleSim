package particlesim.examples

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.physics.ChunkAccumulator
import particlesim.physics.Force
import particlesim.physics.Integrator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** A point on a [Path]: position, unit tangent, and curvature - positive turning right, toward
 * `right = (-tz, tx)` (x east, z south, seen from above). */
class PathPoint {
    var x = 0.0; var z = 0.0; var tx = 1.0; var tz = 0.0; var k = 0.0
    val rightX get() = -tz
    val rightZ get() = tx
}

/**
 * A curve in the ground plane - straight lines, circular arcs and cubic Béziers end to end
 * ([PathBuilder]) - sampled every half metre or so by arc length, with each piece's tangent and
 * curvature taken from its own exact formula (not differenced from the samples), so a car held to
 * it feels a smooth centripetal force. A closed path wraps; an open one runs on straight past its
 * ends.
 */
class Path internal constructor(
    val length: Double,
    val closed: Boolean,
    private val ds: Double,
    private val xs: DoubleArray, private val zs: DoubleArray,
    private val txs: DoubleArray, private val tzs: DoubleArray, private val ks: DoubleArray,
) {
    fun eval(s: Double, out: PathPoint) {
        var u = s
        val n = xs.size - 1
        if (closed) {
            u %= length; if (u < 0) u += length
        } else if (u < 0 || u > length) {
            val at = if (u < 0) 0 else n
            val extra = if (u < 0) u else u - length
            out.tx = txs[at]; out.tz = tzs[at]; out.k = 0.0
            out.x = xs[at] + txs[at] * extra; out.z = zs[at] + tzs[at] * extra
            return
        }
        val f = u / ds
        val i = min(f.toInt(), n - 1)
        val w = f - i
        out.x = xs[i] + (xs[i + 1] - xs[i]) * w
        out.z = zs[i] + (zs[i + 1] - zs[i]) * w
        val tx = txs[i] + (txs[i + 1] - txs[i]) * w
        val tz = tzs[i] + (tzs[i + 1] - tzs[i]) * w
        val l = hypot(tx, tz)
        out.tx = tx / l; out.tz = tz / l
        out.k = ks[i] + (ks[i + 1] - ks[i]) * w
    }

    /** The largest curvature along `[s0, s1]`. */
    fun maxCurvature(s0: Double = 0.0, s1: Double = length): Double {
        var m = 0.0
        val p = PathPoint()
        var s = s0
        while (s <= s1) { eval(s, p); m = max(m, abs(p.k)); s += ds }
        return m
    }
}

/** Builds a [Path] from a start point and heading (radians from +x toward +z). */
class PathBuilder(x0: Double, z0: Double, heading: Double) {
    private interface Piece { val length: Double; fun eval(u: Double, out: PathPoint) }
    private val pieces = ArrayList<Piece>()
    private var x = x0; private var z = z0; private var h = heading
    val startX = x0; val startZ = z0; val startHeading = heading

    fun straight(length: Double): PathBuilder {
        val px = x; val pz = z; val tx = cos(h); val tz = sin(h)
        pieces += object : Piece {
            override val length = length
            override fun eval(u: Double, out: PathPoint) { out.x = px + tx * u; out.z = pz + tz * u; out.tx = tx; out.tz = tz; out.k = 0.0 }
        }
        x += tx * length; z += tz * length
        return this
    }

    /** A circular arc of [radius] through [degrees], turning right or left. */
    fun turn(radius: Double, degrees: Double, right: Boolean): PathBuilder {
        val sign = if (right) 1.0 else -1.0
        val h0 = h
        val cx = x + sign * -sin(h0) * radius
        val cz = z + sign * cos(h0) * radius
        val len = radius * degrees * PI / 180
        pieces += object : Piece {
            override val length = len
            override fun eval(u: Double, out: PathPoint) {
                val th = h0 + sign * u / radius
                out.tx = cos(th); out.tz = sin(th)
                out.x = cx - sign * radius * -sin(th); out.z = cz - sign * radius * cos(th)
                out.k = sign / radius
            }
        }
        h = h0 + sign * degrees * PI / 180
        x = cx - sign * radius * -sin(h); z = cz - sign * radius * cos(h)
        return this
    }

    /** A cubic Bézier to ([x1], [z1]) arriving on [heading1], its handles [handle] × the chord long. */
    fun bezierTo(x1: Double, z1: Double, heading1: Double, handle: Double = 0.39): PathBuilder {
        val chord = hypot(x1 - x, z1 - z)
        val p0x = x; val p0z = z
        val p1x = x + cos(h) * chord * handle; val p1z = z + sin(h) * chord * handle
        val p2x = x1 - cos(heading1) * chord * handle; val p2z = z1 - sin(heading1) * chord * handle
        val n = 400
        val ts = DoubleArray(n + 1); val ss = DoubleArray(n + 1)
        var px = p0x; var pz = p0z
        for (j in 1..n) {
            val t = j.toDouble() / n
            val (bx, bz) = bez(t, p0x, p1x, p2x, x1) to bez(t, p0z, p1z, p2z, z1)
            ss[j] = ss[j - 1] + hypot(bx - px, bz - pz); ts[j] = t
            px = bx; pz = bz
        }
        val len = ss[n]
        pieces += object : Piece {
            override val length = len
            override fun eval(u: Double, out: PathPoint) {
                // t at arc length u, by bisection in the table.
                var lo = 0; var hi = n
                while (hi - lo > 1) { val mid = (lo + hi) / 2; if (ss[mid] <= u) lo = mid else hi = mid }
                val w = if (ss[hi] > ss[lo]) ((u - ss[lo]) / (ss[hi] - ss[lo])).coerceIn(0.0, 1.0) else 0.0
                val t = ts[lo] + (ts[hi] - ts[lo]) * w
                out.x = bez(t, p0x, p1x, p2x, x1); out.z = bez(t, p0z, p1z, p2z, z1)
                val dx = dBez(t, p0x, p1x, p2x, x1); val dz = dBez(t, p0z, p1z, p2z, z1)
                val ddx = ddBez(t, p0x, p1x, p2x, x1); val ddz = ddBez(t, p0z, p1z, p2z, z1)
                val sp = hypot(dx, dz)
                out.tx = dx / sp; out.tz = dz / sp
                out.k = (dx * ddz - dz * ddx) / (sp * sp * sp)
            }
        }
        x = x1; z = z1; h = heading1
        return this
    }

    fun build(closed: Boolean = false): Path {
        val total = pieces.sumOf { it.length }
        val n = max(2, ceil(total / SAMPLE).toInt())
        val ds = total / n
        val xs = DoubleArray(n + 1); val zs = DoubleArray(n + 1); val txs = DoubleArray(n + 1); val tzs = DoubleArray(n + 1); val ks = DoubleArray(n + 1)
        val p = PathPoint()
        var piece = 0; var start = 0.0
        for (j in 0..n) {
            val s = j * ds
            while (piece < pieces.size - 1 && s > start + pieces[piece].length) { start += pieces[piece].length; piece++ }
            pieces[piece].eval((s - start).coerceIn(0.0, pieces[piece].length), p)
            xs[j] = p.x; zs[j] = p.z; txs[j] = p.tx; tzs[j] = p.tz; ks[j] = p.k
        }
        return Path(total, closed, ds, xs, zs, txs, tzs, ks)
    }

    companion object {
        const val SAMPLE = 0.5
        private fun bez(t: Double, a: Double, b: Double, c: Double, d: Double): Double { val m = 1 - t; return m * m * m * a + 3 * m * m * t * b + 3 * m * t * t * c + t * t * t * d }
        private fun dBez(t: Double, a: Double, b: Double, c: Double, d: Double): Double { val m = 1 - t; return 3 * m * m * (b - a) + 6 * m * t * (c - b) + 3 * t * t * (d - c) }
        private fun ddBez(t: Double, a: Double, b: Double, c: Double, d: Double): Double = 6 * (1 - t) * (c - 2 * b + a) + 6 * t * (d - 2 * c + b)
    }
}

/** Where a car starts, for a network laid out by hand: on [lane] of [road], its front [s] along,
 * at [speed], a lorry or not, liking [keenness] × the limit. */
data class CarStart(val road: Road, val lane: Int, val s: Double, val speed: Double = 0.0, val lorry: Boolean = false, val keenness: Double = 1.0)

/** Where a lane leads at its road's end: onto [lane] of [road], which is a connector through a
 * junction or the next road itself, on the way to [destination] (the road past the connector). */
class Link(val road: Road, val lane: Int, val destination: Road)

/**
 * A one-way road: a stretch `[s0, s0 + length]` of a [Path], with lanes at [laneOffsets] to the
 * path's right (lane 0 leftmost). Each lane leads somewhere at the end ([links]) - or nowhere, for
 * an acceleration lane that ends. Cars on it choose where to go next among [choices] (destination
 * road → weight) as they come onto it. [signal] (phase [phase]) stands at its end, if any; a
 * connector leaving it can have a phase of its own there ([movementPhase]), a turn arrow.
 */
class Road(
    val name: String,
    val path: Path,
    val s0: Double,
    val length: Double,
    val laneOffsets: DoubleArray,
    val speedLimit: Double,
    val isConnector: Boolean = false,
) {
    val lanes get() = laneOffsets.size
    val links: Array<ArrayList<Link>> = Array(laneOffsets.size) { ArrayList() }
    val choices = LinkedHashMap<Road, Double>()
    var signal: Signal? = null
    var phase = 0
    /** For a connector: its own phase at the signal at the end of the road it leaves - a turn arrow,
     * green while the rest of that road waits - instead of that road's [phase]. */
    var movementPhase: Int? = null
    /** For a connector: the connectors it gives way to - a left turn across oncoming traffic gives
     * way to the oncoming lanes going straight on. A driver waits at the line until there's no car
     * on any of them and none coming that would reach its line within [RoadNetwork.CRITICAL_GAP]. */
    val yieldsTo = ArrayList<Road>()
    var index = -1
        internal set

    fun eval(s: Double, out: PathPoint) = path.eval(s0 + s, out)

    /** The middle of [lane] at [s]. */
    fun lanePoint(lane: Int, s: Double): Vector3 {
        val p = PathPoint(); eval(s, p)
        val o = laneOffsets[lane]
        return Vector3(p.x + p.rightX * o, 0.0, p.z + p.rightZ * o)
    }

    fun heading(s: Double): Double { val p = PathPoint(); eval(s, p); return atan2(p.tz, p.tx) }

    override fun toString() = name
}

/**
 * Traffic signals at one junction: phases served in turn, each green for its time in [greens], then
 * amber for [AMBER] s, then all red for [ALL_RED] s while the junction clears. [offset] shifts the
 * cycle (to stagger neighbouring junctions). That's fixed time; with [actuation] set, the
 * [RoadNetwork] runs the signal from what its detectors see instead (see [Actuation]), and its
 * lights are read from the network ([RoadNetwork.light]) - [light] and [redFor] here are the
 * fixed-time plan.
 */
class Signal(val name: String, val greens: DoubleArray, val offset: Double = 0.0) {
    /**
     * Vehicle-actuated control (as in the US's Traffic Signal Timing Manual, ch. 5): a detector zone
     * [detector] m long before each stop line. Any car in it calls its phase. A phase's green lasts
     * at least [minGreen] s; after that it goes on while cars keep coming - each car moving through
     * the zone holds it [passage] s more - and ends once none has for [passage] s (a gap-out) or at
     * [maxGreen] s (a max-out). A stopped car doesn't hold it: a queue that can't get out past the
     * junction isn't using its green. It ends only if another phase has a call; with none it rests
     * in green. Phases nobody calls are skipped.
     */
    class Actuation(val minGreen: DoubleArray, val maxGreen: DoubleArray, val passage: Double = 2.5, val detector: Double = 35.0)

    /** Null: fixed time. */
    var actuation: Actuation? = null

    enum class Light { GREEN, AMBER, RED }
    val cycle = greens.sum() + greens.size * (AMBER + ALL_RED)

    fun light(phase: Int, t: Double): Light {
        var u = (t + offset) % cycle
        if (u < 0) u += cycle
        for (p in greens.indices) {
            if (u < greens[p]) return if (p == phase) Light.GREEN else Light.RED
            u -= greens[p]
            if (u < AMBER) return if (p == phase) Light.AMBER else Light.RED
            u -= AMBER
            if (u < ALL_RED) return Light.RED
            u -= ALL_RED
        }
        return Light.RED
    }

    /** How long [phase] has been red at [t]: 0 unless red, counted from the end of its amber. */
    fun redFor(phase: Int, t: Double): Double {
        if (light(phase, t) != Light.RED) return 0.0
        var u = (t + offset) % cycle
        if (u < 0) u += cycle
        var end = 0.0
        for (p in 0..phase) end += greens[p] + AMBER + if (p < phase) ALL_RED else 0.0
        var since = u - end
        if (since < 0) since += cycle
        return since
    }

    companion object {
        const val AMBER = 3.0
        const val ALL_RED = 2.0
    }
}

/** Builds the roads of a [RoadNetwork]: roads, the links between them, junction connectors. */
class RoadLayout {
    val roads = ArrayList<Road>()
    val signals = ArrayList<Signal>()

    fun road(name: String, path: Path, s0: Double, length: Double, laneOffsets: DoubleArray, speedLimit: Double): Road =
        Road(name, path, s0, length, laneOffsets, speedLimit).also { it.index = roads.size; roads += it }

    fun road(name: String, path: Path, laneOffsets: DoubleArray, speedLimit: Double): Road = road(name, path, 0.0, path.length, laneOffsets, speedLimit)

    /** [from]'s lane [fromLane] runs straight on into [to]'s [toLane] (their paths already meet). */
    fun link(from: Road, fromLane: Int, to: Road, toLane: Int, weight: Double = 1.0) {
        from.links[fromLane] += Link(to, toLane, to)
        from.choices[to] = weight
    }

    /**
     * A connector through a junction from the end of [from]'s [fromLane] to the start of [to]'s
     * [toLane]: a one-lane road along a Bézier between them, leaving and arriving on their
     * headings, slow enough for its sharpest bend ([LATERAL_ACCELERATION]). [weight] is how often
     * cars on [from] choose to go to [to].
     */
    fun connect(from: Road, fromLane: Int, to: Road, toLane: Int, weight: Double = 1.0, speedLimit: Double = to.speedLimit): Road {
        val a = from.lanePoint(fromLane, from.length); val ha = from.heading(from.length)
        val b = to.lanePoint(toLane, 0.0); val hb = to.heading(0.0)
        val path = PathBuilder(a.x, a.z, ha).bezierTo(b.x, b.z, hb).build()
        val k = path.maxCurvature()
        val limit = if (k > 1e-6) min(speedLimit, sqrt(LATERAL_ACCELERATION / k)) else speedLimit
        val c = Road("${from.name}→${to.name}", path, 0.0, path.length, doubleArrayOf(0.0), limit, isConnector = true)
        c.index = roads.size; roads += c
        from.links[fromLane] += Link(c, 0, to)
        from.choices[to] = weight
        c.links[0] += Link(to, toLane, to)
        c.choices[to] = 1.0
        return c
    }

    fun signal(name: String, vararg greens: Double, offset: Double = 0.0): Signal = Signal(name, greens, offset).also { signals += it }

    companion object {
        /** m/s²: how hard a car corners through a junction. */
        const val LATERAL_ACCELERATION = 2.0
    }
}

/**
 * Traffic on a network of one-way roads (§5.6's agents following roads): cars and lorries, each
 * driven by the Intelligent Driver Model ([Driver]) behind whatever is ahead in its lane - the
 * next car, a red light, the end of a lane - and changing lanes by MOBIL (Kesting, Treiber &
 * Helbing, "General lane-changing model MOBIL for car-following models", Transportation Research
 * Record 1999, 2007): a driver moves over if it gains more acceleration than it costs the drivers
 * behind ([POLITENESS] × their loss) by over [CHANGE_THRESHOLD], with a slight bias to keep right,
 * and only if the driver it cuts in front of needn't brake harder than [SAFE_BRAKING]. A lane that
 * doesn't lead where a driver is going must be left before its end - that change ignores the
 * gain and only asks that it's safe, and a driver stuck at the end gets let in: drivers behind in
 * the lane it wants to enter treat it as the car ahead.
 *
 * At a junction each driver picks where to go next, by the road's weights, as it comes onto the
 * road before - so it has that road's length to get into a lane that goes there. Signals: a
 * driver stops for red, and for amber if it can stop comfortably (decided once, as the light
 * turns); on green it doesn't enter the junction unless there's room to get out the other side
 * ("don't block the box"). Drivers slow before a slower road (a junction's bends) so as to reach
 * its speed by its start.
 *
 * The cars are particles, moved by a force: each car's acceleration along its road, the
 * centripetal pull for its speed round the road's bends, and a stiff spring and damper holding it
 * to the middle of its lane - which, for a lane change, glides over to the new lane in
 * [CHANGE_TIME] s. Everything a driver decides is worked out between steps, car by car in a fixed
 * order (lane changes applied one at a time, each checked against the lanes as they stand), with
 * the noise from one seeded stream - so a run is the same for any thread count.
 */
class RoadNetwork(
    val layout: RoadLayout,
    count: Int,
    val lorryFraction: Double = DEFAULT_LORRY_FRACTION,
    val seed: Long = 1,
    private val integrator: Integrator = Integrator(executor = Integrator.sharedPool),
    /** How far apart the cars may start on each road: they're put in slots this far apart, chosen at random. */
    startSpacing: (Road) -> Double = { SLOT },
    /** Cars placed by hand instead (then [cars] is ignored). */
    starts: List<CarStart>? = null,
    /**
     * Origin-to-destination routes: if given, each driver heads for a destination road, chosen at
     * random by these weights for a trip from the first road to the second (0: never), and at each
     * fork takes the next road on the quickest way there at the limits ([nextRoad]); arrived, it
     * picks another. Null: a driver picks its next road at random at each fork, by the roads'
     * [Road.choices] weights.
     */
    val destinationWeights: ((from: Road, to: Road) -> Double)? = null,
) {
    /** How many cars and lorries. */
    val cars = starts?.size ?: count
    val roads: List<Road> = layout.roads
    val store = ParticleStore()
    val groups = Groups()
    private val random = java.util.Random(seed)

    // Per (road, lane): an index into [laneLists].
    private val laneBase = IntArray(roads.size).also { var k = 0; for (r in roads) { it[r.index] = k; k += r.lanes } }
    private val laneCount = roads.sumOf { it.lanes }
    private val laneLists = Array(laneCount) { ArrayList<Int>() }
    /** Lanes leading into each lane: (road, lane) pairs. */
    private val feeders = Array(laneCount) { ArrayList<Link>() }
    /** Connectors into each lane - the junction box a driver mustn't block. */
    private val boxInto = Array(laneCount) { ArrayList<Road>() }
    init {
        for (r in roads) for (l in 0 until r.lanes) for (link in r.links[l]) {
            feeders[laneBase[link.road.index] + link.lane] += Link(r, l, r)
            if (r.isConnector) boxInto[laneBase[link.road.index] + link.lane] += r
        }
    }

    val ids: List<Int>
    val length = DoubleArray(cars)
    val isLorry = BooleanArray(cars)
    private val drivers = arrayOfNulls<Driver>(cars)
    /** How fast each driver likes to go, as a fraction of the limit. */
    private val keenness = DoubleArray(cars)
    val roadOf = IntArray(cars)
    val laneOf = IntArray(cars)
    /** How far along its road each car's front is. */
    val s = DoubleArray(cars)
    /** Where each driver is heading after this road: a road index. */
    private val plan = IntArray(cars)
    private val changeFrom = DoubleArray(cars)
    private val changeAge = DoubleArray(cars) { CHANGE_COOLDOWN }
    /** Whether each car, at the front of its lane, is stopping at the lane's end (as last worked out). */
    private val stopsAtEnd = BooleanArray(cars)
    /** 0 none; 1 going through the amber; 2 stopping for it. */
    private val amberChoice = IntArray(cars)
    /** Seconds stopped, without a break. */
    val stoppedFor = DoubleArray(cars)
    private val noise = DoubleArray(cars)
    private val ax = DoubleArray(cars)
    private val az = DoubleArray(cars)

    var time = 0.0
        private set
    private var steps = 0L
    var laneChanges = 0
        private set
    /** Drivers who couldn't get into the lane for where they were going, and went elsewhere. */
    var missedTurns = 0
        private set
    /** Lane changes in the last minute, by time. */
    private val recentChanges = ArrayDeque<Double>()
    /** Lane changes allowed at all (off: everyone keeps the lane it has, unless it must leave it). */
    var laneChanging = true

    // ---- routes ----

    private val routed get() = destinationWeights != null
    /** Movements: from a road `x` to a road `c` in its [Road.choices] (through a connector, if any),
     * numbered; `movement[x * roads.size + c]`, -1 for none. Each with its time at the limits (along
     * `x` and through the connector). */
    private val movement = IntArray(roads.size * roads.size) { -1 }
    private val movementFrom = ArrayList<Int>(); private val movementTo = ArrayList<Int>()
    private val freeFlowTime: DoubleArray
    /** Free-flow time, s, from the start of road `x` to the start of road `d`: `freeTimeTo[d][x]`
     * (infinite if there's no way). */
    private val freeTimeTo: Array<DoubleArray>
    /** The road to head for after road `x` (a road in its [Road.choices]) on the quickest way to
     * road `d` at the limits: `nextRoad[x][d]`, -1 if there's none (or `x` is `d`). */
    val nextRoad: Array<IntArray>
    /** Roads a driver might head for, and from each road (by index), their cumulative weights. */
    private val destinationRoads: IntArray
    private val destinationCumulative: Array<DoubleArray>
    init {
        val n = roads.size
        val own = DoubleArray(n) { roads[it].length / roads[it].speedLimit }
        val free = ArrayList<Double>()
        for (x in roads) for ((c, _) in x.choices) {
            val via = x.links.asSequence().flatten().firstOrNull { it.destination === c && it.road.isConnector }?.road
            movement[x.index * n + c.index] = free.size
            movementFrom += x.index; movementTo += c.index
            free += own[x.index] + (via?.let { own[it.index] } ?: 0.0)
        }
        freeFlowTime = free.toDoubleArray()
        freeTimeTo = timesTo(freeFlowTime)
        nextRoad = nextRoads(freeFlowTime, freeTimeTo)
        val weights = destinationWeights
        val candidates = if (weights == null) emptyList() else roads.filter { !it.isConnector && it.choices.isNotEmpty() }
        destinationRoads = IntArray(candidates.size) { candidates[it].index }
        destinationCumulative = Array(if (weights == null) 0 else n) { from ->
            var sum = 0.0
            DoubleArray(candidates.size) { k ->
                val c = candidates[k]
                if (c.index != from && freeTimeTo[c.index][from].isFinite()) sum += weights!!(roads[from], c).coerceAtLeast(0.0)
                sum
            }
        }
    }

    /** Time from every road to every road, by Dijkstra from each destination back along [cost] per
     * movement - ties broken by road index, so it's the same every time. */
    private fun timesTo(cost: DoubleArray): Array<DoubleArray> {
        val n = roads.size
        val into = Array(n) { ArrayList<Int>() } // movements into each road
        for (m in cost.indices) into[movementTo[m]] += m
        return Array(n) { d ->
            val dist = DoubleArray(n) { Double.POSITIVE_INFINITY }
            dist[d] = 0.0
            val queue = java.util.PriorityQueue<Pair<Double, Int>>(compareBy<Pair<Double, Int>>({ it.first }, { it.second }))
            queue += 0.0 to d
            while (queue.isNotEmpty()) {
                val (t, c) = queue.poll()
                if (t > dist[c]) continue
                for (m in into[c]) { val x = movementFrom[m]; if (t + cost[m] < dist[x]) { dist[x] = t + cost[m]; queue += dist[x] to x } }
            }
            dist
        }
    }

    private fun nextRoads(cost: DoubleArray, to: Array<DoubleArray>): Array<IntArray> {
        val n = roads.size
        return Array(n) { x ->
            IntArray(n) { d ->
                if (x == d) -1 else {
                    var best = -1; var bestT = Double.POSITIVE_INFINITY
                    for ((c, _) in roads[x].choices) {
                        val t = cost[movement[x * n + c.index]] + to[d][c.index]
                        if (t < bestT - 1e-9) { bestT = t; best = c.index }
                    }
                    best
                }
            }
        }
    }


    /** Drivers who went another way out of a gridlock (routed only), and each driver's time
     * stopped when it last did (so it waits [GRIDLOCK_TIME] again before the next). */
    var gridlockReroutes = 0
        private set
    private val reroutedAt = DoubleArray(cars)

    /** Each driver's destination road (routed only). */
    private val destination = IntArray(cars) { -1 }
    /** When each driver set off for it, and how long it would take at the limits. */
    private val tripStart = DoubleArray(cars)
    private val tripFreeFlow = DoubleArray(cars)
    /** The driver [choose] is choosing for. */
    private var choosing = -1
    /** Trips finished, and their times over their free-flow times, summed. */
    var tripsCompleted = 0
        private set
    var tripDelayRatioSum = 0.0
        private set

    /** A new destination for car [i], now on [from]: another road it can get to, by the weights. */
    private fun newTrip(i: Int, from: Road) {
        val cumulative = destinationCumulative[from.index]
        val total = cumulative.lastOrNull() ?: 0.0
        if (total <= 0) { destination[i] = -1; tripStart[i] = time; tripFreeFlow[i] = 0.0; return }
        // The first road whose cumulative weight passes the draw (roads with no weight add nothing, so are never it).
        val u = random.nextDouble() * total
        var k = 0
        while (k < cumulative.size - 1 && cumulative[k] <= u) k++
        val d = destinationRoads[k]
        destination[i] = d
        tripStart[i] = time
        tripFreeFlow[i] = freeTimeTo[d][from.index]
    }

    /** Car [i]'s destination road (routed only). */
    fun destinationOf(i: Int): Road? = destination[i].takeIf { it >= 0 }?.let { roads[it] }
    /** How long car [i] has been on its way, and how long the way takes at the limits. */
    fun tripAge(i: Int): Double = time - tripStart[i]
    fun tripFreeFlow(i: Int): Double = tripFreeFlow[i]

    init {
        // Cars spread at random over every lane that leads somewhere, from rest: slots [startSpacing]
        // apart, a lorry taking as many as its length needs.
        val slots = ArrayList<Triple<Road, Int, Int>>()
        val spacing = DoubleArray(roads.size) { max(startSpacing(roads[it]), SLOT) }
        for (r in roads) if (!r.isConnector) for (l in 0 until r.lanes) if (r.links[l].isNotEmpty()) {
            val n = ((r.length - 20.0 - 8.0) / spacing[r.index]).toInt()
            for (k in 0 until n) slots += Triple(r, l, k)
        }
        if (starts == null) java.util.Collections.shuffle(slots, random)
        val lorry = BooleanArray(if (starts == null) cars else 0) { random.nextDouble() < lorryFraction }
        val taken = HashSet<Long>()
        val chosen = ArrayList<Triple<Road, Int, Double>>()
        val kinds = ArrayList<Boolean>()
        var next = 0
        for (i in lorry.indices) {
            while (true) {
                require(next < slots.size) { "no room for $cars cars" }
                val (r, l, k) = slots[next++]
                val span = if (lorry[i]) ceil((LORRY_LENGTH + MIN_GAP) / spacing[r.index]).toInt() else 1
                val key = (laneBase[r.index] + l).toLong() shl 32
                if (k - span + 1 < 0 || (0 until span).any { (key or (k - it).toLong()) in taken }) continue
                for (d in 0 until span) taken += key or (k - d).toLong()
                chosen += Triple(r, l, 8.0 + k * spacing[r.index] + CAR_LENGTH); kinds += lorry[i]
                break
            }
        }
        val order = chosen.indices.sortedWith(compareBy({ chosen[it].first.index }, { chosen[it].second }, { chosen[it].third }))
        val placed = starts ?: order.map { c ->
            val (r, l, at) = chosen[c]
            val lorryHere = kinds[c]
            CarStart(r, l, at, lorry = lorryHere, keenness = if (lorryHere) LORRY_KEENNESS else (1.0 + KEENNESS_SPREAD * random.nextGaussian()).coerceIn(0.85, 1.2))
        }
        ids = placed.mapIndexed { i, c ->
            if (routed) { choosing = i; newTrip(i, c.road) }
            isLorry[i] = c.lorry
            length[i] = if (isLorry[i]) LORRY_LENGTH else CAR_LENGTH
            drivers[i] = if (isLorry[i]) LORRY_DRIVER else CAR_DRIVER
            keenness[i] = c.keenness
            roadOf[i] = c.road.index; laneOf[i] = c.lane; s[i] = c.s
            plan[i] = choose(c.road)
            val v = Vector3(cos(c.road.heading(c.s)), 0.0, sin(c.road.heading(c.s))) * c.speed
            store.create(position = c.road.lanePoint(c.lane, c.s), velocity = v, mass = ScalarExpr.of(if (isLorry[i]) LORRY_MASS else CAR_MASS)).also { groups.add(CAR_GROUP, it) }
        }
        rebuildLanes()
    }

    private fun choose(r: Road): Int {
        if (r.choices.isEmpty()) return r.index // a dead end: nowhere to go but its end
        if (routed) {
            // On the quickest way to the destination (a connector has one way on regardless).
            val d = destination.getOrNull(choosing) ?: -1
            if (d >= 0 && r.choices.size > 1) { val n = nextRoad[r.index][d]; if (n >= 0) return n }
        }
        if (r.choices.size == 1) return r.choices.keys.first().index
        var u = random.nextDouble() * r.choices.values.sum()
        for ((road, w) in r.choices) { u -= w; if (u <= 0) return road.index }
        return r.choices.keys.last().index
    }

    private fun laneList(road: Int, lane: Int) = laneLists[laneBase[road] + lane]


    private fun rebuildLanes() {
        for (l in laneLists) l.clear()
        for (i in 0 until cars) laneList(roadOf[i], laneOf[i]) += i
        for (l in laneLists) if (l.size > 1) l.sortWith(compareBy({ s[it] }, { it }))
    }

    private val drive = object : Force {
        override val name = "driving"
        override fun accumulate(store: ParticleStore, groups: Groups, t: Double, chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int) {
            var i = chunkIndex
            while (i < cars) {
                val slot = store.slotOf(ids[i])
                val m = store.massAt(slot)
                chunk.add(slot, m * ax[i], 0.0, m * az[i])
                i += chunkCount
            }
        }
    }
    val forces: List<Force> = listOf(drive)

    // ---- what's ahead ----

    /** The gap to whatever is ahead and its speed, set by [ahead]. */
    private var gapAhead = 0.0
    private var speedAhead = 0.0

    private fun goesTo(road: Road, lane: Int, destination: Int): Link? = road.links[lane].firstOrNull { it.destination.index == destination }

    /** Whether car [i] must stop at the end of [road] (it's on it, heading for [destination]): a red
     * light, an amber it can stop for, or no room past the junction. */
    private fun mustStop(i: Int, road: Road, lane: Int, distance: Double, v: Double): Boolean {
        val link = goesTo(road, lane, plan[i]) ?: road.links[lane].firstOrNull() ?: return true
        val signal = road.signal
        val phase = link.road.movementPhase ?: road.phase
        if (signal != null) when (light(signal, phase)) {
            // Through the red only if it chose to go on the amber, and only while the junction is all red.
            Signal.Light.RED -> if (amberChoice[i] != 1 || redFor(signal, phase) > Signal.ALL_RED) { amberChoice[i] = 2; return true }
            Signal.Light.AMBER -> {
                if (amberChoice[i] == 0) amberChoice[i] = if (v * v / (2 * AMBER_BRAKING) < distance - 1.0) 2 else 1
                if (amberChoice[i] == 2) return true
            }
            Signal.Light.GREEN -> amberChoice[i] = 0
        }
        // Give way: a turn across oncoming traffic waits, near the line, for a gap - or, at a signal
        // with the junction free, pulls into it to wait there (see [ahead]), one car at a time.
        if (link.road.yieldsTo.isNotEmpty() && distance < YIELD_DECIDE && !clearToTurn(link.road) &&
            (signal == null || laneList(link.road.index, 0).isNotEmpty())) return true
        if (signal == null) return false
        // Don't block the box: room past the junction for this car.
        return !roomPast(i, link)
    }

    /** Whether there's room for car [i] in the lane [link] leads to past the junction, counting
     * the cars already on connectors into it. */
    private fun roomPast(i: Int, link: Link): Boolean {
        val out = if (link.road.isConnector) link.road.links[link.lane].firstOrNull() ?: return true else link
        val k = laneBase[out.road.index] + out.lane
        val list = laneLists[k]
        var room = if (list.isEmpty()) out.road.length else s[list[0]] - length[list[0]]
        for (box in boxInto[k]) for (j in laneList(box.index, 0)) room -= length[j] + MIN_GAP
        return room >= length[i] + MIN_GAP + 1.0
    }

    /** Whether a driver may start through [connector], which gives way to its [Road.yieldsTo]: none
     * of those has a car on it, and nobody heading into one would reach its line within
     * [CRITICAL_GAP] (or is within [YIELD_NEAR] of it). Drivers stopping at their line - for a red,
     * or waiting to turn themselves - and everyone queued behind them don't count. */
    private fun clearToTurn(connector: Road): Boolean {
        for (k in connector.yieldsTo) {
            if (laneList(k.index, 0).isNotEmpty()) return false
            for (f in feeders[laneBase[k.index]]) {
                val list = laneList(f.road.index, f.lane)
                for (idx in list.indices.reversed()) {
                    val j = list[idx]
                    if (stopsAtEnd[j]) break
                    val dist = f.road.length - s[j]
                    if (dist > YIELD_LOOK) break
                    if (goesTo(f.road, f.lane, plan[j])?.road !== k) continue
                    if (dist < YIELD_NEAR || dist < max(speed(j), 0.0) * CRITICAL_GAP) return false
                }
            }
        }
        return true
    }

    /**
     * What car [i] would have ahead at [at] on [lane] of [road] (where it is, or a lane it's thinking
     * of): the nearest car, a stop at the end (a light, a lane leading nowhere it's going), or a
     * driver waiting to come into the lane - looking up to [LOOKAHEAD] m ahead, through junctions
     * along the way it's going. Sets [gapAhead] and [speedAhead].
     */
    private fun ahead(i: Int, road: Road, lane: Int, at: Double, v: Double) {
        gapAhead = Double.POSITIVE_INFINITY; speedAhead = v
        // Drivers waiting to come into this lane, ahead.
        for (w in waitingIn(road, lane)) if (w != i && s[w] > at) {
            val g = s[w] - length[w] - at
            if (g > MIN_GAP && g < gapAhead) { gapAhead = g; speedAhead = 0.0 }
        }
        val own = road.index == roadOf[i] && lane == laneOf[i] && at == s[i]
        if (own) stopsAtEnd[i] = false
        val list = laneList(road.index, lane)
        val j = firstAfter(list, at, i)
        if (j >= 0) {
            val g = s[j] - length[j] - at
            if (g < gapAhead) { gapAhead = g; speedAhead = speed(j) }
            return
        }
        // A turner that's pulled into the junction waits a way in for its gap - past the signal now,
        // so when the oncoming traffic stops for its amber it clears.
        if (road.isConnector && road.yieldsTo.isNotEmpty() && at < road.length * WAIT_IN_JUNCTION && !clearToTurn(road)) {
            if (own) stopsAtEnd[i] = true
            val g = road.length * WAIT_IN_JUNCTION - at
            if (g < gapAhead) { gapAhead = g; speedAhead = 0.0 }
            return
        }
        var dist = road.length - at
        // The end of the car's own road: stop there if it must.
        val link = goesTo(road, lane, plan[i])
        if (link == null || mustStop(i, road, lane, dist, v)) {
            if (own) stopsAtEnd[i] = true
            val g = dist - STOP_SHORT
            if (g < gapAhead) { gapAhead = g; speedAhead = 0.0 }
            return
        }
        var r = link.road; var l = link.lane
        while (dist < LOOKAHEAD) {
            val next = laneList(r.index, l)
            if (next.isNotEmpty()) {
                val k = next[0]
                val g = dist + s[k] - length[k]
                if (g < gapAhead) { gapAhead = g; speedAhead = speed(k) }
                return
            }
            dist += r.length
            val on = r.links[l].firstOrNull() ?: run {
                val g = dist - STOP_SHORT
                if (g < gapAhead) { gapAhead = g; speedAhead = 0.0 }
                return
            }
            r = on.road; l = on.lane
        }
    }

    /** The first car in [list] (sorted by position) past [at], other than [except]; -1 if none. */
    private fun firstAfter(list: ArrayList<Int>, at: Double, except: Int): Int {
        var lo = 0; var hi = list.size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (s[list[mid]] <= at) lo = mid + 1 else hi = mid }
        while (lo < list.size && list[lo] == except) lo++
        return if (lo < list.size) list[lo] else -1
    }

    /** The last car in [list] behind [at], other than [except]; -1 if none. */
    private fun lastBefore(list: ArrayList<Int>, at: Double, except: Int): Int {
        var lo = 0; var hi = list.size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (s[list[mid]] < at) lo = mid + 1 else hi = mid }
        var k = lo - 1
        while (k >= 0 && list[k] == except) k--
        return if (k >= 0) list[k] else -1
    }

    /** The car behind [at] on [lane] of [road] - on it, or near the end of a lane leading into it -
     * and the gap from its front to [at]. */
    private var gapBehind = 0.0
    private fun behind(road: Road, lane: Int, at: Double, except: Int): Int {
        val j = lastBefore(laneList(road.index, lane), at, except)
        if (j >= 0) { gapBehind = at - s[j]; return j }
        var best = -1; gapBehind = Double.POSITIVE_INFINITY
        for (f in feeders[laneBase[road.index] + lane]) {
            val list = laneList(f.road.index, f.lane)
            val k = lastBefore(list, Double.POSITIVE_INFINITY, except)
            if (k >= 0) { val g = at + f.road.length - s[k]; if (g < gapBehind) { gapBehind = g; best = k } }
        }
        return best
    }

    private val waiting = HashMap<Int, ArrayList<Int>>()
    private fun waitingIn(road: Road, lane: Int): List<Int> = waiting[laneBase[road.index] + lane] ?: emptyList()

    /** Car [i]'s acceleration with what's ahead of it at [at] on [lane] of [road]. */
    private fun accelerationAt(i: Int, road: Road, lane: Int, at: Double, v: Double): Double {
        ahead(i, road, lane, at, v)
        val d = drivers[i]!!
        var desired = road.speedLimit * keenness[i]
        // Slowing for a slower road ahead, to reach its speed at its start.
        val link = goesTo(road, lane, plan[i])
        if (link != null && link.road.speedLimit < road.speedLimit) {
            val vNext = link.road.speedLimit * keenness[i]
            desired = min(desired, sqrt(vNext * vNext + 2 * ANTICIPATION * max(road.length - at, 0.0)))
        }
        return d.acceleration(max(v, 0.0), gapAhead, speedAhead, max(desired, 0.5))
    }

    /** Car [j]'s acceleration if the car ahead of it were [gap] away going [leaderSpeed]. */
    private fun followerAcceleration(j: Int, gap: Double, leaderSpeed: Double): Double {
        val r = roads[roadOf[j]]
        return drivers[j]!!.acceleration(max(speed(j), 0.0), gap, leaderSpeed, r.speedLimit * keenness[j])
    }

    // ---- state ----

    private val point = PathPoint()

    /** Car [i]'s speed along its road. */
    fun speed(i: Int): Double {
        roads[roadOf[i]].eval(s[i], point)
        val v = store.velocity(ids[i])
        return v.x * point.tx + v.z * point.tz
    }

    fun road(i: Int): Road = roads[roadOf[i]]

    /** Car [i]'s heading (unit, horizontal). */
    fun direction(i: Int): Vector3 { roads[roadOf[i]].eval(s[i], point); return Vector3(point.tx, 0.0, point.tz) }

    /** The middle of car [i]'s lane, to which it's being pulled - with any lane change under way. */
    private fun lateralTarget(i: Int): Double {
        val r = roads[roadOf[i]]
        val f = min(changeAge[i] / CHANGE_TIME, 1.0)
        return r.laneOffsets[laneOf[i]] + changeFrom[i] * (1 + cos(PI * f)) / 2
    }

    fun step(t: Double) {
        runSignals()
        decideLaneChanges()
        for (i in 0 until cars) noise[i] = NOISE * random.nextGaussian()
        computeAccelerations()
        integrator.step(store, groups, forces, emptyList(), t, DT)
        time += DT; steps++
        follow()
        rebuildLanes()
        while (recentChanges.isNotEmpty() && recentChanges.first() < time - 60.0) recentChanges.removeFirst()
    }

    private fun computeAccelerations() {
        waiting.clear()
        for (i in 0 until cars) {
            val r = roads[roadOf[i]]
            if (goesTo(r, laneOf[i], plan[i]) == null && r.length - s[i] < WAIT_ZONE && speed(i) < WAIT_SPEED) {
                // Waiting to get over: let in by the lane it wants.
                val target = targetLane(i) ?: continue
                waiting.getOrPut(laneBase[r.index] + target) { ArrayList() } += i
            }
        }
        for (i in 0 until cars) {
            val r = roads[roadOf[i]]
            r.eval(s[i], point)
            val tx = point.tx; val tz = point.tz; val k = point.k
            val p = store.position(ids[i]); val vel = store.velocity(ids[i])
            val v = vel.x * tx + vel.z * tz
            val rx = -tz; val rz = tx
            val lateral = (p.x - point.x) * rx + (p.z - point.z) * rz
            val vLateral = vel.x * rx + vel.z * rz
            var a = accelerationAt(i, r, laneOf[i], s[i], v) + noise[i]
            // Can't reverse: a stopped car's braking only holds it.
            if (v + a * DT < 0) a = -v / DT
            val aLat = k * v * v - LANE_STIFFNESS * (lateral - lateralTarget(i)) - LANE_DAMPING * vLateral
            ax[i] = tx * a + rx * aLat
            az[i] = tz * a + rz * aLat
            if (v < STOPPED) stoppedFor[i] += DT else { stoppedFor[i] = 0.0; reroutedAt[i] = 0.0 }
        }
    }

    /** The adjacent lane car [i] should move to for where it's going, if its own doesn't go there. */
    private fun targetLane(i: Int): Int? {
        val r = roads[roadOf[i]]; val l = laneOf[i]
        if (goesTo(r, l, plan[i]) != null) return null
        var best = -1; var bestD = Int.MAX_VALUE
        for (k in 0 until r.lanes) if (goesTo(r, k, plan[i]) != null && abs(k - l) < bestD) { bestD = abs(k - l); best = k }
        if (best < 0) { // nowhere goes there: any lane that leads somewhere
            for (k in 0 until r.lanes) if (r.links[k].isNotEmpty() && abs(k - l) < bestD) { bestD = abs(k - l); best = k }
        }
        if (best < 0) return null
        return if (best > l) l + 1 else l - 1
    }

    private fun decideLaneChanges() {
        for (i in 0 until cars) {
            changeAge[i] += DT
            val r = roads[roadOf[i]]
            // Missed the turn: a driver who can't get over in time goes where its lane goes instead.
            if (goesTo(r, laneOf[i], plan[i]) == null && r.links[laneOf[i]].isNotEmpty() &&
                (r.length - s[i] < GIVE_UP_DISTANCE || stoppedFor[i] > GIVE_UP_TIME)) {
                plan[i] = r.links[laneOf[i]][0].destination.index
                missedTurns++
            }
            // Gridlock (routed only): first at its line, stopped long with no room past the junction for
            // where it's going (as when left-turn lanes round a block fill each other), a driver goes
            // another way that has room - over into that way's lane, let in at the line - and reroutes.
            if (routed && stoppedFor[i] - reroutedAt[i] > GRIDLOCK_TIME && r.length - s[i] < WAIT_ZONE && r.choices.size > 1) {
                val list = laneList(r.index, laneOf[i])
                val link = goesTo(r, laneOf[i], plan[i])
                if (list.isNotEmpty() && list.last() == i && link != null && !roomPast(i, link)) {
                    val other = r.choices.keys.firstOrNull { c ->
                        c.index != plan[i] && (0 until r.lanes).any { l -> goesTo(r, l, c.index)?.let { roomPast(i, it) } == true }
                    }
                    if (other != null) { plan[i] = other.index; gridlockReroutes++; reroutedAt[i] = stoppedFor[i] }
                }
            }
            if (r.lanes < 2 || changeAge[i] < CHANGE_COOLDOWN) continue
            val mandatory = targetLane(i)
            if (mandatory == null && (!laneChanging || (steps + i) % DECIDE_EVERY != 0L)) continue
            val v = speed(i)
            val here = laneOf[i]
            var bestLane = -1; var bestScore = 0.0
            for (to in intArrayOf(here - 1, here + 1)) {
                if (to < 0 || to >= r.lanes) continue
                if (mandatory != null && to != mandatory) continue
                // Never into a lane that doesn't go where it's heading.
                if (mandatory == null && goesTo(r, to, plan[i]) == null) continue
                val score = changeScore(i, r, here, to, v, mandatory != null) ?: continue
                if (score > bestScore) { bestScore = score; bestLane = to }
            }
            if (bestLane >= 0) changeLane(i, r, here, bestLane)
        }
    }

    /** MOBIL: how much moving car [i] from lane [from] to [to] gains, net of the threshold; null if
     * it isn't safe (or, for a discretionary change, isn't worth it). */
    private fun changeScore(i: Int, r: Road, from: Int, to: Int, v: Double, mandatory: Boolean): Double? {
        val at = s[i]
        // The new follower, and whether there's room.
        val nf = behind(r, to, at, i)
        val nfGap = gapBehind - length[i]
        // The new leader - a car exactly alongside counts.
        val nl = firstAfter(laneList(r.index, to), at - 1e-9, i)
        if (nl >= 0 && s[nl] - length[nl] - at < MIN_GAP * 0.5) return null
        val stuck = mandatory && stoppedFor[i] > STUCK_TIME
        if (nf >= 0) {
            if (nfGap < (if (stuck) 0.5 else MIN_GAP * 0.5)) return null
            val aNfAfter = followerAcceleration(nf, nfGap, v)
            if (aNfAfter < -(if (stuck) STUCK_BRAKING else SAFE_BRAKING)) return null
        }
        if (mandatory) return 1.0
        val aNow = accelerationAt(i, r, from, at, v)
        val aThen = accelerationAt(i, r, to, at, v)
        var others = 0.0
        if (nf >= 0) {
            ahead(nf, r, to, s[nf], speed(nf)) // its leader now (with i not yet there)
            others += followerAcceleration(nf, nfGap, v) - followerAcceleration(nf, gapAhead, speedAhead)
        }
        val of = behind(r, from, at, i)
        if (of >= 0) {
            val ofGap = gapBehind - length[i]
            ahead(i, r, from, at, v)
            val leaderGap = gapAhead + ofGap + length[i]
            others += followerAcceleration(of, leaderGap, speedAhead) - followerAcceleration(of, ofGap, v)
        }
        val bias = if (to > from) KEEP_RIGHT else -KEEP_RIGHT
        val score = aThen - aNow + POLITENESS * others + bias - CHANGE_THRESHOLD
        return if (score > 0) score else null
    }

    private fun changeLane(i: Int, r: Road, from: Int, to: Int) {
        changeFrom[i] = lateralTarget(i) - r.laneOffsets[to]
        changeAge[i] = 0.0
        laneList(r.index, from).remove(i)
        val list = laneList(r.index, to)
        var k = 0
        while (k < list.size && (s[list[k]] < s[i] || (s[list[k]] == s[i] && list[k] < i))) k++
        list.add(k, i)
        laneOf[i] = to
        laneChanges++
        recentChanges.addLast(time)
    }

    /** After a step: where each car has got to along its road, and onto the next road past its end. */
    private fun follow() {
        for (i in 0 until cars) {
            val p = store.position(ids[i])
            repeat(2) {
                roads[roadOf[i]].eval(s[i], point)
                s[i] += (p.x - point.x) * point.tx + (p.z - point.z) * point.tz
            }
            var guard = 0
            while (s[i] >= roads[roadOf[i]].length && guard++ < 4) {
                val r = roads[roadOf[i]]
                val link = goesTo(r, laneOf[i], plan[i]) ?: r.links[laneOf[i]].firstOrNull()
                if (link == null) {
                    // Ran off the end of a lane leading nowhere: over to the next lane.
                    val to = targetLane(i) ?: break
                    changeLane(i, r, laneOf[i], to)
                    break
                }
                s[i] -= r.length
                roadOf[i] = link.road.index; laneOf[i] = link.lane
                choosing = i
                if (routed && destination[i] >= 0 && link.road.index == destination[i]) {
                    tripsCompleted++
                    tripDelayRatioSum += (time - tripStart[i]) / tripFreeFlow[i]
                    newTrip(i, link.road)
                }
                plan[i] = choose(link.road)
                amberChoice[i] = 0
                if (link.road.isConnector || link.road === link.destination) entered[link.destination.index]++
                repeat(2) {
                    roads[roadOf[i]].eval(s[i], point)
                    s[i] += (p.x - point.x) * point.tx + (p.z - point.z) * point.tz
                }
            }
        }
    }

    /** How many cars have set off toward each road through a junction (by road index). */
    val entered = IntArray(roads.size)

    // ---- signals ----

    /** Per signal (by its index in the layout): the phase being served, its stage (0 green, 1
     * amber, 2 all red) and when that started; per phase, when its amber last ended and when a car
     * was last in its detector zone - actuated signals only. */
    private val signals = layout.signals
    private val servedPhase = IntArray(signals.size)
    private val stage = IntArray(signals.size)
    private val stageStart = DoubleArray(signals.size)
    private val amberEnded = Array(signals.size) { DoubleArray(signals[it].greens.size) { Double.NEGATIVE_INFINITY } }
    private val lastDetected = Array(signals.size) { DoubleArray(signals[it].greens.size) { Double.NEGATIVE_INFINITY } }
    private val called = Array(signals.size) { BooleanArray(signals[it].greens.size) }
    private val signalIndex = HashMap<Signal, Int>().also { m -> signals.forEachIndexed { k, sig -> m[sig] = k } }
    /** Approaches into each signal: the roads ending at it. */
    private val approaches = signals.map { sig -> roads.filter { it.signal === sig } }

    /** [signal]'s light for [phase] now - from its actuated state, or its fixed-time plan. */
    fun light(signal: Signal, phase: Int): Signal.Light {
        if (signal.actuation == null) return signal.light(phase, time)
        val k = signalIndex.getValue(signal)
        if (servedPhase[k] != phase) return Signal.Light.RED
        return when (stage[k]) { 0 -> Signal.Light.GREEN; 1 -> Signal.Light.AMBER; else -> Signal.Light.RED }
    }

    /** How long [phase] of [signal] has been red: 0 unless red, from the end of its amber. */
    fun redFor(signal: Signal, phase: Int): Double {
        if (signal.actuation == null) return signal.redFor(phase, time)
        if (light(signal, phase) != Signal.Light.RED) return 0.0
        return time - amberEnded[signalIndex.getValue(signal)][phase]
    }

    /** The phase an actuated [signal] is serving (or changing from), and how long it's been green: 0
     * unless green. */
    fun servedPhase(signal: Signal): Int = servedPhase[signalIndex.getValue(signal)]
    fun greenFor(signal: Signal): Double { val k = signalIndex.getValue(signal); return if (stage[k] == 0) time - stageStart[k] else 0.0 }

    /** Detectors, then each actuated signal's next move - serially, signal by signal, in the layout's order. */
    private fun runSignals() {
        for ((k, sig) in signals.withIndex()) {
            val act = sig.actuation ?: continue
            java.util.Arrays.fill(called[k], false)
            for (r in approaches[k]) for (l in 0 until r.lanes) for (i in laneList(r.index, l)) {
                if (r.length - s[i] > act.detector) continue
                val link = goesTo(r, l, plan[i]) ?: r.links[l].firstOrNull() ?: continue
                val phase = link.road.movementPhase ?: r.phase
                called[k][phase] = true
                // Only a car on the move holds the green: a queue that can't get out (the road past
                // the junction full) isn't using it.
                if (speed(i) > STOPPED) lastDetected[k][phase] = time
            }
            val p = servedPhase[k]
            val since = time - stageStart[k]
            when (stage[k]) {
                0 -> {
                    val anyOther = called[k].indices.any { it != p && called[k][it] }
                    val gapOut = time - lastDetected[k][p] >= act.passage
                    if (anyOther && since >= act.minGreen[p] && (gapOut || since >= act.maxGreen[p])) { stage[k] = 1; stageStart[k] = time }
                }
                1 -> if (since >= Signal.AMBER - 1e-9) { stage[k] = 2; stageStart[k] = time; amberEnded[k][p] = time }
                else -> if (since >= Signal.ALL_RED - 1e-9) {
                    // On to the next phase with a call, in order (back to this one if none has).
                    val n = sig.greens.size
                    var next = p
                    for (d in 1..n) { val q = (p + d) % n; if (called[k][q]) { next = q; break } }
                    servedPhase[k] = next; stage[k] = 0; stageStart[k] = time
                }
            }
        }
    }

    // ---- readouts ----

    fun meanSpeed(): Double = (0 until cars).sumOf { max(speed(it), 0.0) } / cars
    fun stopped(): Int = (0 until cars).count { speed(it) < STOPPED }
    fun changesLastMinute(): Int = recentChanges.size
    fun longestStop(): Double = stoppedFor.max()
    fun carsOn(predicate: (Road) -> Boolean): Int = (0 until cars).count { predicate(roads[roadOf[it]]) }

    /** The cars in [lane] of [road], back to front. */
    fun carsIn(road: Road, lane: Int): List<Int> = laneList(road.index, lane).toList()

    /** What car [i] is planning to do after this road. */
    fun planOf(i: Int): Road = roads[plan[i]]

    companion object {
        const val DT = 0.02
        const val CAR_GROUP = "cars"
        const val CAR_LENGTH = 4.5
        const val LORRY_LENGTH = 12.0
        const val CAR_MASS = 1300.0
        const val LORRY_MASS = 12000.0
        const val DEFAULT_LORRY_FRACTION = 0.08
        const val MIN_GAP = 2.0
        /** Drivers: the IDM's headway, minimum gap, acceleration, comfortable braking. */
        val CAR_DRIVER = Driver(desiredSpeed = 14.0, headway = 1.2, minGap = MIN_GAP, acceleration = 1.2, comfortableBraking = 2.0)
        val LORRY_DRIVER = Driver(desiredSpeed = 14.0, headway = 1.6, minGap = MIN_GAP, acceleration = 0.6, comfortableBraking = 1.5)
        const val KEENNESS_SPREAD = 0.07
        const val LORRY_KEENNESS = 0.85
        /** m/s²: spread of each driver's moment-to-moment unsteadiness. */
        const val NOISE = 0.15
        const val STOPPED = 1.0
        /** m/s²: deceleration a driver plans on to come down to a slower road's speed. */
        const val ANTICIPATION = 1.5
        /** m/s²: braking a driver will use to stop for an amber. */
        const val AMBER_BRAKING = 3.0
        /** m: how far short of a stop line a driver aims to stop (its minimum gap besides). */
        const val STOP_SHORT = 0.5
        const val LOOKAHEAD = 200.0
        /** s: the gap in oncoming traffic a driver turning across it needs (HCM's left-turn
         * critical headway is about 4.1 s for a car, a little more across two lanes). */
        const val CRITICAL_GAP = 4.5
        /** m: an oncoming car this close to its line always counts, however slow. */
        const val YIELD_NEAR = 12.0
        /** m: how far back an oncoming lane is looked along. */
        const val YIELD_LOOK = 90.0
        /** m: a turning driver starts looking for its gap this far from the line. */
        const val YIELD_DECIDE = 30.0
        /** How far along its connector a turner that's pulled into a signalled junction waits for its gap. */
        const val WAIT_IN_JUNCTION = 0.35
        // MOBIL
        const val POLITENESS = 0.3
        const val CHANGE_THRESHOLD = 0.2
        const val KEEP_RIGHT = 0.1
        const val SAFE_BRAKING = 4.0
        /** A driver stuck at a lane's end, stopped this long, takes a tighter gap. */
        const val STUCK_TIME = 3.0
        const val STUCK_BRAKING = 7.0
        const val WAIT_ZONE = 40.0
        /** A driver in the wrong lane gives up on its turn this close to the end, or stopped this long. */
        const val GIVE_UP_DISTANCE = 12.0
        const val GIVE_UP_TIME = 8.0
        /** s stopped first at a line with no room past it before a driver goes another way. */
        const val GRIDLOCK_TIME = 60.0
        const val WAIT_SPEED = 3.0
        const val CHANGE_TIME = 3.0
        const val CHANGE_COOLDOWN = 4.0
        /** Steps between a driver's (discretionary) lane-change decisions: 0.5 s. */
        const val DECIDE_EVERY = 25
        /** 1/s², 1/s: what holds a car to its lane. */
        const val LANE_STIFFNESS = 25.0
        const val LANE_DAMPING = 10.0
        /** m: initial cars at least this far apart. */
        const val SLOT = 7.0
    }
}
