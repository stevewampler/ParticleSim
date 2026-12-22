package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.PathPoint
import particlesim.examples.Road
import particlesim.examples.RoadNetwork
import particlesim.examples.Signal
import particlesim.examples.TrafficCity
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.ColorLegend
import particlesim.render.ColorRamp
import particlesim.render.ConnectionShape
import particlesim.render.ConnectionStyle
import particlesim.render.Light
import particlesim.render.Material
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry
import particlesim.render.SurfaceRenderer
import particlesim.render.srgbToLinear
import particlesim.surface.Surface
import particlesim.surface.Triangle
import kotlin.math.abs
import kotlin.math.atan2

/**
 * §9.6 scene-library demo of [TrafficCity]: a town inside a highway loop, joined to it by an
 * off-ramp and an on-ramp. The town's streets - the loop round its edge and two cross streets -
 * are two-way, with a double yellow centre line.
 * - **Signals** stand at the crossroads and where each street meets the loop. At the crossroads
 *   each approach also has a left-turn arrow over its left lane, which turns left only: the
 *   arrows go first, while the oncoming traffic waits, then the street goes straight on. Where a
 *   street meets the loop, the outer side's left turns into it wait for a gap in the inner side.
 * - **Driving.** Cars and lorries drive by the Intelligent Driver Model and change lanes by MOBIL:
 *   overtaking on the highway, getting into lane for a turn or the exit, merging from the
 *   acceleration lane. They queue at red lights and back up from the off-ramp in the rush.
 * - **Colours.** Each vehicle is coloured by its speed, red when stopped to green at 80 km/h. Each
 *   signal shows its light.
 *
 * Options:
 * - `cars`: 150, 250, or 350 for rush hour; restarts.
 * - `signals`: fixed time, or actuated - each phase green while cars keep coming through, within
 *   a minimum and a maximum, and phases nobody's waiting for skipped; restarts.
 * - `routes`: random turns at each fork, or destinations - each driver heads for a road on the
 *   highway or in town (15% of trips crossing between them), the quickest way, and picks another
 *   when it gets there; restarts. Adds a `trips` readout.
 * - `lane changes`: on, or off so nobody overtakes, though drivers still get into lane for their
 *   turn; live.
 * - `camera`: the whole map, the town close up, or following one car.
 *
 * Readouts: time, average speed, average on the highway, cars stopped, lane changes in the last
 * minute, missed turns, cars on the highway.
 */
class TrafficScene : DemoScene {
    private inner class Built(val carsName: String, val signalsName: String, val routesName: String) {
        val city = TrafficCity(CARS.getValue(carsName), actuated = SIGNALS.getValue(signalsName), routes = ROUTES.getValue(routesName))
        val net get() = city.network
        val store get() = city.network.store
        val tails = net.ids.map { net.store.create(position = net.store.position(it)) }
        val roads = roadSurface(store, city.layout.roads)
        val markings = laneMarkings(store, city.layout.roads)
        val centreLines = centreLines(store, city.twoWay)
        /** A light at the end of each signalled road, beside its right lane, and a left-turn arrow
         * beside each crossroads approach's left lane: each its signal, its phase, and its particle. */
        val lights: List<Triple<Signal, Int, Int>> = city.signalled.map { r ->
            Triple(r.signal!!, r.phase, store.create(position = lightPosition(r, r.lanes - 1, LIGHT_SIDE)))
        } + city.arrows.map { (r, left) ->
            Triple(r.signal!!, left.movementPhase!!, store.create(position = lightPosition(r, 0, -LIGHT_SIDE)))
        }
        val grass = FixedBox(store, Vector3(-330.0, -1.0, -190.0), Vector3(330.0, GROUND_Y, 190.0), "grass")
        val buildings = BUILDINGS.map { (min, max) -> FixedBox(store, min, max, "building") }
        val registry = SceneRegistry.build(forces = net.forces, groups = net.groups, lights = LIGHTS)
        var clock = 0.0

        init { placeTails() }

        fun placeTails() {
            for ((i, id) in net.ids.withIndex()) {
                val p = net.store.position(id)
                net.store.setPosition(tails[i], p - net.direction(i) * (net.length[i] - 2 * radius(i)))
            }
        }

        fun radius(i: Int) = if (net.isLorry[i]) LORRY_RADIUS else CAR_RADIUS
    }

    private var built = Built(DEFAULT_CARS, DEFAULT_SIGNALS, DEFAULT_ROUTES)
    private var camera = DEFAULT_CAMERA
    private var laneChanges = true

    override val dt = RoadNetwork.DT
    override val store: ParticleStore get() = built.store

    override fun ids(): List<Int> = built.store.liveIds()

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (applyEditableFieldMessage(message, built.net.forces, emptyList(), built.store, t)) return
        if (message is SceneControlMessage.SetSceneOption) when (message.name) {
            CARS_OPTION -> if (message.choice in CARS) { built = Built(message.choice, built.signalsName, built.routesName); built.net.laneChanging = laneChanges }
            SIGNALS_OPTION -> if (message.choice in SIGNALS) { built = Built(built.carsName, message.choice, built.routesName); built.net.laneChanging = laneChanges }
            ROUTES_OPTION -> if (message.choice in ROUTES) { built = Built(built.carsName, built.signalsName, message.choice); built.net.laneChanging = laneChanges }
            LANE_CHANGES_OPTION -> if (message.choice in SceneOption.ON_OFF) { laneChanges = message.choice == "on"; built.net.laneChanging = laneChanges }
            CAMERA_OPTION -> if (message.choice in CAMERAS) camera = message.choice
        }
    }

    override fun step(t: Double) {
        built.net.step(built.clock)
        built.clock += RoadNetwork.DT
        built.placeTails()
    }

    internal fun lightColor(light: Signal.Light): Color = when (light) {
        Signal.Light.GREEN -> GREEN_LIGHT
        Signal.Light.AMBER -> AMBER_LIGHT
        Signal.Light.RED -> RED_LIGHT
    }

    private fun cameraPose(): CameraPose = when (camera) {
        "town" -> TOWN_CAMERA
        "follow a car" -> {
            val net = built.net
            val p = net.store.position(net.ids[0])
            val d = net.direction(0)
            CameraPose(position = p - d * 28.0 + Vector3(0.0, 13.0, 0.0), lookAt = p + d * 20.0)
        }
        else -> MAP_CAMERA
    }

    override fun frame(t: Double): SceneFrame {
        val b = built
        val net = b.net
        val cars = net.ids.zip(b.tails)
        val colors = HashMap<Pair<Int, Int>, Color>()
        val styles = HashMap<Pair<Int, Int>, ConnectionStyle>()
        for ((i, car) in cars.withIndex()) {
            colors[car] = ColorRamp.along(SPEED_STOPS, net.speed(i) / FULL_SPEED).srgbToLinear()
            styles[car] = if (net.isLorry[i]) LORRY_STYLE else CAR_STYLE
        }
        for (m in b.markings) styles[m] = MARKING_STYLE
        for (m in b.centreLines) styles[m] = CENTRE_LINE_STYLE
        val lightIds = b.lights.map { it.third }
        val lightColors = b.lights.associate { (signal, phase, id) -> id to lightColor(net.light(signal, phase)) }
        val onHighway = (0 until net.cars).filter { b.city.onHighway(it) }
        return SceneFrame(
            camera = cameraPose(),
            connections = cars + b.markings + b.centreLines,
            connectionStyles = styles,
            lineColors = colors,
            lineLegend = ColorLegend("speed", "km/h", 0.0, FULL_SPEED * 3.6, SPEED_STOPS),
            meshes = listOf(
                SurfaceRenderer(b.roads, material = Material(color = ASPHALT, roughness = 0.9), pickable = false),
                craneMesh(b.grass.surface, GRASS, 1.0),
            ) + b.buildings.mapIndexed { k, box -> craneMesh(box.surface, BUILDING_COLORS[k % BUILDING_COLORS.size], 0.7) },
            visibleIds = lightIds.toSet(),
            sphereRadii = lightIds.associateWith { LIGHT_RADIUS },
            particleColors = lightColors,
            solidParticleColors = true,
            lights = LIGHTS,
            skyColor = SKY,
            options = listOf(
                SceneOption(CARS_OPTION, CARS.keys.toList(), b.carsName),
                SceneOption(SIGNALS_OPTION, SIGNALS.keys.toList(), b.signalsName),
                SceneOption(ROUTES_OPTION, ROUTES.keys.toList(), b.routesName),
                SceneOption.toggle(LANE_CHANGES_OPTION, laneChanges),
                SceneOption(CAMERA_OPTION, CAMERAS, camera),
            ),
            readouts = listOfNotNull(
                SceneReadout(TIME_READOUT, "s", b.clock),
                SceneReadout(MEAN_READOUT, "km/h", net.meanSpeed() * 3.6),
                SceneReadout(HIGHWAY_SPEED_READOUT, "km/h", if (onHighway.isEmpty()) 0.0 else onHighway.sumOf { maxOf(net.speed(it), 0.0) } / onHighway.size * 3.6),
                SceneReadout(STOPPED_READOUT, "", net.stopped().toDouble(), note = "of ${net.cars}"),
                SceneReadout(CHANGES_READOUT, "", net.changesLastMinute().toDouble(), note = "lane changes, last minute"),
                SceneReadout(MISSED_READOUT, "", net.missedTurns.toDouble(), note = "drivers who couldn't get into lane"),
                SceneReadout(ON_HIGHWAY_READOUT, "", onHighway.size.toDouble()),
                if (!b.city.routes) null else SceneReadout(TRIPS_READOUT, "", net.tripsCompleted.toDouble(),
                    note = if (net.tripsCompleted == 0) "drivers who've got where they were going" else "got there, %.1fx the time at the limits on average".format(net.tripDelayRatioSum / net.tripsCompleted)),
            ),
            registry = b.registry,
        )
    }

    companion object {
        const val CARS_OPTION = "cars"
        val CARS = linkedMapOf("150" to 150, "250" to TrafficCity.DEFAULT_CARS, "350" to 350)
        const val DEFAULT_CARS = "250"
        const val SIGNALS_OPTION = "signals"
        val SIGNALS = linkedMapOf("fixed time" to false, "actuated" to true)
        const val DEFAULT_SIGNALS = "fixed time"
        const val ROUTES_OPTION = "routes"
        val ROUTES = linkedMapOf("random turns" to false, "destinations" to true)
        const val DEFAULT_ROUTES = "random turns"
        const val TRIPS_READOUT = "trips"
        const val LANE_CHANGES_OPTION = "lane changes"
        const val CAMERA_OPTION = "camera"
        val CAMERAS = listOf("map", "town", "follow a car")
        const val DEFAULT_CAMERA = "map"
        const val TIME_READOUT = "time"
        const val MEAN_READOUT = "average speed"
        const val HIGHWAY_SPEED_READOUT = "on the highway"
        const val STOPPED_READOUT = "stopped"
        const val CHANGES_READOUT = "lane changes"
        const val MISSED_READOUT = "missed turns"
        const val ON_HIGHWAY_READOUT = "cars on the highway"

        const val CAR_RADIUS = 0.9
        const val LORRY_RADIUS = 1.3
        const val ROAD_Y = -CAR_RADIUS
        const val GROUND_Y = ROAD_Y - 0.8
        const val LIGHT_HEIGHT = 3.0
        const val LIGHT_RADIUS = 0.9
        val FULL_SPEED = TrafficCity.HIGHWAY_SPEED
        /** Red (stopped), amber, green (80 km/h) - display values. */
        val SPEED_STOPS = listOf(Color(0.85, 0.12, 0.1), Color(0.95, 0.75, 0.1), Color(0.2, 0.75, 0.25))
        private val CAR_STYLE = ConnectionStyle("car", ConnectionShape.CYLINDER, radius = CAR_RADIUS, material = Material(color = Color(0.8, 0.8, 0.8), roughness = 0.4))
        private val LORRY_STYLE = ConnectionStyle("lorry", ConnectionShape.CYLINDER, radius = LORRY_RADIUS, material = Material(color = Color(0.8, 0.8, 0.8), roughness = 0.5))
        private val CENTRE_LINE_STYLE = ConnectionStyle("centre line", ConnectionShape.LINE, material = Material(color = Color(0.95, 0.78, 0.1)))
        private val MARKING_STYLE = ConnectionStyle("lane marking", ConnectionShape.LINE, material = Material(color = Color(0.92, 0.92, 0.88)))
        val GREEN_LIGHT = Color(0.1, 0.95, 0.3)
        val AMBER_LIGHT = Color(1.0, 0.7, 0.05)
        val RED_LIGHT = Color(1.0, 0.1, 0.08)
        val ASPHALT = Color(0.2, 0.2, 0.22)
        val GRASS = Color(0.32, 0.45, 0.22)
        val BUILDING_COLORS = listOf(Color(0.72, 0.68, 0.6), Color(0.6, 0.62, 0.66), Color(0.75, 0.55, 0.45), Color(0.55, 0.6, 0.55))
        val SKY = Color(0.55, 0.65, 0.8)
        val LIGHTS = listOf(
            Light.Ambient(color = Color(0.9, 0.93, 1.0), intensity = 0.6, name = "sky light"),
            Light.Directional(position = Vector3(150.0, 300.0, 200.0), color = Color(1.0, 0.97, 0.9), intensity = 1.0, name = "sun"),
        )
        val MAP_CAMERA = CameraPose(position = Vector3(0.0, 300.0, 330.0), lookAt = Vector3(0.0, 0.0, 15.0))
        val TOWN_CAMERA = CameraPose(position = Vector3(0.0, 130.0, 170.0), lookAt = Vector3(0.0, 0.0, 10.0))

        /** Blocks of the town: two buildings in each of the four between its streets. */
        private val BUILDINGS: List<Pair<Vector3, Vector3>> = run {
            val list = ArrayList<Pair<Vector3, Vector3>>()
            val heights = listOf(18.0, 9.0, 12.0, 24.0, 8.0, 15.0, 21.0, 10.0)
            var k = 0
            for (sx in listOf(-1.0, 1.0)) for (sz in listOf(-1.0, 1.0)) for (part in 0..1) {
                val x0 = sx * (14.0 + part * 55.0); val x1 = sx * (14.0 + part * 55.0 + 42.0)
                val z0 = sz * 14.0; val z1 = sz * 58.0
                list += Vector3(minOf(x0, x1), GROUND_Y, minOf(z0, z1)) to Vector3(maxOf(x0, x1), heights[k++], maxOf(z0, z1))
            }
            list
        }

        /** Where to put vertices along [road]: at both ends, and wherever it has turned [TURN_STEP]
         * or run [STRAIGHT_STEP] since the last. */
        private fun stations(road: Road): List<Double> {
            val out = arrayListOf(0.0)
            val p = PathPoint()
            road.eval(0.0, p)
            var last = atan2(p.tz, p.tx); var lastS = 0.0
            var s = 1.0
            while (s < road.length) {
                road.eval(s, p)
                val h = atan2(p.tz, p.tx)
                var d = abs(h - last); if (d > Math.PI) d = 2 * Math.PI - d
                if (d > TURN_STEP || s - lastS > STRAIGHT_STEP) { out += s; last = h; lastS = s }
                s += 1.0
            }
            out += road.length
            return out
        }

        /** Where a signal head stands: [side] m to the right (left if negative) of [lane]'s end on [r], up a pole. */
        private fun lightPosition(r: Road, lane: Int, side: Double): Vector3 {
            val dir = Vector3(kotlin.math.cos(r.heading(r.length)), 0.0, kotlin.math.sin(r.heading(r.length)))
            val right = Vector3(-dir.z, 0.0, dir.x)
            return r.lanePoint(lane, r.length) + right * side + Vector3(0.0, LIGHT_HEIGHT, 0.0)
        }

        private const val LIGHT_SIDE = 2.8

        private fun edgePoint(road: Road, s: Double, offset: Double, y: Double): Vector3 {
            val p = PathPoint(); road.eval(s, p)
            return Vector3(p.x + p.rightX * offset, y, p.z + p.rightZ * offset)
        }

        /** Every road as a strip of asphalt, all in one surface. */
        internal fun roadSurface(store: ParticleStore, roads: List<Road>): Surface {
            val triangles = ArrayList<Triangle>()
            for (r in roads) {
                val left = r.laneOffsets.min() - TrafficCity.LANE / 2
                val right = r.laneOffsets.max() + TrafficCity.LANE / 2
                var prev: Pair<Int, Int>? = null
                for (s in stations(r)) {
                    val a = store.create(position = edgePoint(r, s, left, ROAD_Y))
                    val b = store.create(position = edgePoint(r, s, right, ROAD_Y))
                    prev?.let { (pa, pb) -> triangles += Triangle(pa, b, a); triangles += Triangle(pa, pb, b) }
                    prev = a to b
                }
            }
            return Surface(triangles, name = "roads")
        }

        /** Lines between the lanes of every road of more than one lane. */
        internal fun laneMarkings(store: ParticleStore, roads: List<Road>): List<Pair<Int, Int>> {
            val lines = ArrayList<Pair<Int, Int>>()
            for (r in roads) for (l in 0 until r.lanes - 1) {
                val offset = (r.laneOffsets[l] + r.laneOffsets[l + 1]) / 2
                var prev = -1
                for (s in stations(r)) {
                    val id = store.create(position = edgePoint(r, s, offset, ROAD_Y + 0.05))
                    if (prev >= 0) lines += prev to id
                    prev = id
                }
            }
            return lines
        }

        /** A two-way street's double yellow line: each direction's own line, just inside its left edge. */
        internal fun centreLines(store: ParticleStore, roads: List<Road>): List<Pair<Int, Int>> {
            val lines = ArrayList<Pair<Int, Int>>()
            for (r in roads) {
                val offset = r.laneOffsets.min() - TrafficCity.LANE / 2 + CENTRE_LINE_GAP
                var prev = -1
                for (s in stations(r)) {
                    val id = store.create(position = edgePoint(r, s, offset, ROAD_Y + 0.05))
                    if (prev >= 0) lines += prev to id
                    prev = id
                }
            }
            return lines
        }

        private const val CENTRE_LINE_GAP = 0.15
        private const val TURN_STEP = 0.08
        private const val STRAIGHT_STEP = 80.0
    }
}
