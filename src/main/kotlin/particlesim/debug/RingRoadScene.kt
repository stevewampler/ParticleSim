package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.Traffic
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
import kotlin.math.cos
import kotlin.math.sin

/**
 * §9.6 scene-library demo of [Traffic]: Sugiyama's ring road - 22 cars on a 230 m circle, no
 * junction, no lights, no obstacle - where a jam forms anyway within a few minutes and rolls
 * backward round the ring. Cars are drawn coloured by their speed, red stopped to green at
 * 45 km/h.
 *
 * Options, each starting it again: `cars` (16 flow freely; 22 is the experiment; 30 jam hard),
 * `drivers` (human, or attentive - quicker to respond - with which 22 cars hold steady) and
 * `smart car` (one car, marked with a blue light, that cruises at the ring's average speed with a
 * long gap; it keeps 22 human drivers from jamming). Readouts: time, average speed, slowest car,
 * cars stopped.
 */
class RingRoadScene : DemoScene {
    private inner class Built(val carsName: String, val driversName: String, val smart: Boolean) {
        val traffic = Traffic(CARS.getValue(carsName), DRIVERS.getValue(driversName), smart)
        val store get() = traffic.store
        val tails = traffic.ids.map { traffic.store.create(position = traffic.store.position(it)) }
        val beacon = if (smart) traffic.store.create(position = traffic.store.position(traffic.ids[0])) else null
        val road = annulus(traffic.store, traffic.radius - ROAD_HALF_WIDTH, traffic.radius + ROAD_HALF_WIDTH)
        val grass = FixedBox(traffic.store, Vector3(-120.0, -CAR_RADIUS - 1.0, -120.0), Vector3(120.0, -CAR_RADIUS - 0.4, 120.0), "grass")
        val grassMesh = craneMesh(grass.surface, GRASS, 1.0)
        val registry = SceneRegistry.build(forces = traffic.forces, groups = traffic.groups, lights = LIGHTS)
        var clock = 0.0

        init { placeTails() }

        /** Each car's tail particle a car's length behind its front, and the smart car's light on its roof. */
        fun placeTails() {
            for ((i, id) in traffic.ids.withIndex()) {
                val p = traffic.store.position(id)
                val a = traffic.angleOf(id)
                val back = Vector3(sin(a), 0.0, -cos(a)) * (Traffic.CAR_LENGTH - 2 * CAR_RADIUS)
                traffic.store.setPosition(tails[i], p + back)
                if (i == 0 && beacon != null) traffic.store.setPosition(beacon, p + back * 0.5 + Vector3(0.0, CAR_RADIUS + 0.3, 0.0))
            }
        }
    }

    private var built = Built(DEFAULT_CARS, DEFAULT_DRIVERS, smart = false)

    override val dt = Traffic.DT
    override val store: ParticleStore get() = built.store

    override fun ids(): List<Int> = built.store.liveIds()

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (applyEditableFieldMessage(message, built.traffic.forces, emptyList(), built.store, t)) return
        if (message is SceneControlMessage.SetSceneOption) when (message.name) {
            CARS_OPTION -> if (message.choice in CARS) built = Built(message.choice, built.driversName, built.smart)
            DRIVERS_OPTION -> if (message.choice in DRIVERS) built = Built(built.carsName, message.choice, built.smart)
            SMART_OPTION -> if (message.choice in SceneOption.ON_OFF) built = Built(built.carsName, built.driversName, message.choice == "on")
        }
    }

    override fun step(t: Double) {
        built.traffic.step(built.clock)
        built.clock += Traffic.DT
        built.placeTails()
    }

    override fun frame(t: Double): SceneFrame {
        val b = built
        val traffic = b.traffic
        val cars = traffic.ids.zip(b.tails)
        val colors = cars.withIndex().associate { (i, car) ->
            car to ColorRamp.along(SPEED_STOPS, traffic.speed(i) / FULL_SPEED).srgbToLinear()
        }
        return SceneFrame(
            camera = CAMERA,
            connections = cars,
            connectionStyles = cars.associateWith { CAR_STYLE },
            lineColors = colors,
            lineLegend = ColorLegend("speed", "km/h", 0.0, FULL_SPEED * 3.6, SPEED_STOPS),
            meshes = listOf(SurfaceRenderer(b.road, material = Material(color = ASPHALT, roughness = 0.9), pickable = false), b.grassMesh),
            visibleIds = setOfNotNull(b.beacon),
            sphereRadii = b.beacon?.let { mapOf(it to 0.35) } ?: emptyMap(),
            particleColors = b.beacon?.let { mapOf(it to BEACON) } ?: emptyMap(),
            solidParticleColors = true,
            lights = LIGHTS,
            skyColor = SKY,
            options = listOf(
                SceneOption(CARS_OPTION, CARS.keys.toList(), b.carsName),
                SceneOption(DRIVERS_OPTION, DRIVERS.keys.toList(), b.driversName),
                SceneOption.toggle(SMART_OPTION, b.smart),
            ),
            readouts = listOf(
                SceneReadout(TIME_READOUT, "s", b.clock),
                SceneReadout(MEAN_READOUT, "km/h", traffic.meanSpeed() * 3.6),
                SceneReadout(SLOWEST_READOUT, "km/h", maxOf(traffic.slowest(), 0.0) * 3.6),
                SceneReadout(STOPPED_READOUT, "", traffic.stopped().toDouble(), note = "of ${traffic.cars}, under ${(Traffic.STOPPED * 3.6).toInt()} km/h"),
            ),
            registry = b.registry,
        )
    }

    companion object {
        const val CARS_OPTION = "cars"
        val CARS = linkedMapOf("16" to 16, "22" to Traffic.SUGIYAMA_CARS, "30" to 30)
        const val DEFAULT_CARS = "22"
        const val DRIVERS_OPTION = "drivers"
        val DRIVERS = linkedMapOf("human" to Traffic.HUMAN, "attentive" to Traffic.ATTENTIVE)
        const val DEFAULT_DRIVERS = "human"
        const val SMART_OPTION = "smart car"
        const val TIME_READOUT = "time"
        const val MEAN_READOUT = "average speed"
        const val SLOWEST_READOUT = "slowest car"
        const val STOPPED_READOUT = "cars stopped"

        const val CAR_RADIUS = 0.8
        const val ROAD_HALF_WIDTH = 3.0
        val FULL_SPEED = Traffic.HUMAN.desiredSpeed
        /** Red (stopped), amber, green (full speed) - display values. */
        val SPEED_STOPS = listOf(Color(0.85, 0.12, 0.1), Color(0.95, 0.75, 0.1), Color(0.2, 0.75, 0.25))
        private val CAR_STYLE = ConnectionStyle("car", ConnectionShape.CYLINDER, radius = CAR_RADIUS, material = Material(color = Color(0.8, 0.8, 0.8), roughness = 0.4))
        val ASPHALT = Color(0.22, 0.22, 0.24)
        val GRASS = Color(0.32, 0.45, 0.22)
        val BEACON = Color(0.2, 0.45, 1.0)
        val SKY = Color(0.55, 0.65, 0.8)
        val LIGHTS = listOf(
            Light.Ambient(color = Color(0.9, 0.93, 1.0), intensity = 0.55, name = "sky light"),
            Light.Directional(position = Vector3(40.0, 80.0, 50.0), color = Color(1.0, 0.97, 0.9), intensity = 1.0, name = "sun"),
        )
        val CAMERA = CameraPose(position = Vector3(0.0, 55.0, 70.0), lookAt = Vector3(0.0, -5.0, 0.0))

        /** A flat ring of road between [inner] and [outer] radius, just under the cars. */
        private fun annulus(store: ParticleStore, inner: Double, outer: Double): Surface {
            val n = 96
            val y = -CAR_RADIUS
            val ins = (0 until n).map { k -> val a = 2 * Math.PI * k / n; store.create(position = Vector3(inner * cos(a), y, inner * sin(a))) }
            val outs = (0 until n).map { k -> val a = 2 * Math.PI * k / n; store.create(position = Vector3(outer * cos(a), y, outer * sin(a))) }
            val triangles = (0 until n).flatMap { k ->
                val k1 = (k + 1) % n
                listOf(Triangle(ins[k], ins[k1], outs[k]), Triangle(outs[k], ins[k1], outs[k1]))
            }
            return Surface(triangles, name = "road")
        }
    }
}
