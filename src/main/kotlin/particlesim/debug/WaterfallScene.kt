package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.Waterfall
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.Light
import particlesim.render.Material
import particlesim.render.Puff
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry
import particlesim.render.SurfaceRenderer
import kotlin.math.exp

/**
 * §9.6 scene-library demo of [Waterfall]: a river pours off a 15 m cliff into a plunge pool,
 * throwing up spray and a cloud of mist that the waterfall's own wind carries out across the
 * pool. See [Waterfall] for the model.
 *
 * The `flow` option changes the river's flow live (trickle, steady, flood). The mist and spray
 * amounts are editable on the `splash` emitter, the waterfall wind on `waterfall wind`, its
 * eddies on `mist eddies`.
 *
 * Water parcels are drawn as pale blue-white dots, a little larger than they collide so the
 * falls read as a sheet; spray as small white dots; mist as soft white puffs that swell and
 * thin as they drift.
 */
class WaterfallScene : DemoScene {
    private val falls = Waterfall()
    private val cliff = FixedBox(falls.store, Vector3(-Waterfall.CLIFF_DEPTH, -3.0, -Waterfall.CLIFF_WIDTH / 2), Vector3(0.0, Waterfall.HEIGHT, Waterfall.CLIFF_WIDTH / 2), "cliff")
    private val river = FixedBox(falls.store, Vector3(-Waterfall.CLIFF_DEPTH, Waterfall.HEIGHT, -Waterfall.WIDTH / 2), Vector3(0.0, Waterfall.HEIGHT + 0.25, Waterfall.WIDTH / 2), "river")
    private val pool = FixedBox(falls.store, Vector3(0.0, -3.0, -Waterfall.CLIFF_WIDTH / 2), Vector3(40.0, -0.05, Waterfall.CLIFF_WIDTH / 2), "pool")
    private val bank = FixedBox(falls.store, Vector3(40.0, -3.0, -Waterfall.CLIFF_WIDTH / 2), Vector3(80.0, 0.6, Waterfall.CLIFF_WIDTH / 2), "far bank")
    private val meshes = listOf(
        craneMesh(cliff.surface, ROCK, 0.95),
        craneMesh(bank.surface, GRASS, 1.0),
        SurfaceRenderer(river.surface, material = Material(color = WATER, roughness = 0.15), pickable = false, flatShading = true),
        SurfaceRenderer(pool.surface, material = Material(color = POOL, roughness = 0.1, opacity = 0.85), pickable = false, flatShading = true),
    )
    private var flowName = "steady"

    override val dt = Waterfall.DT
    override val store: ParticleStore = falls.store

    override fun ids(): List<Int> = falls.store.liveIds()

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (applyEditableFieldMessage(message, falls.forces, emptyList(), falls.store, t, customEmitters = listOf(falls.splash))) return
        if (applyEmitterMessage(message, listOf(falls.emitter))) return
        if (message is SceneControlMessage.SetSceneOption && message.name == FLOW_OPTION) {
            FLOWS[message.choice]?.let { flowName = message.choice; falls.setFlow(it) }
        }
    }

    override fun step(t: Double) {
        falls.step(t)
    }

    override fun frame(t: Double): SceneFrame {
        val water = falls.groups.membersOf(Waterfall.WATER_GROUP)
        val spray = falls.sprayDrops()
        val mist = falls.mistPuffs()
        val radii = HashMap<Int, Double>(water.size + spray.size)
        val colors = HashMap<Int, Color>(water.size + spray.size)
        for (id in water) { radii[id] = WATER_DRAW_RADIUS; colors[id] = if (id % 3 == 0) FOAM else WATER_DOT }
        for (id in spray) { radii[id] = SPRAY_DRAW_RADIUS; colors[id] = FOAM }
        val puffs = mist.associateWith { id ->
            val age = t - falls.store.spawnTime(id)
            puffAt(age, falls.store.lifetime(id) ?: Waterfall.MIST_MAX_LIFE)
        }
        return SceneFrame(
            camera = CAMERA,
            sphereRadii = radii,
            particleColors = colors,
            solidParticleColors = true,
            meshes = meshes,
            visibleIds = (water + spray).toSet(),
            puffs = puffs,
            lights = LIGHTS,
            skyColor = SKY,
            skyHorizonColor = SKY_HORIZON,
            options = listOf(SceneOption(FLOW_OPTION, FLOWS.keys.toList(), flowName)),
            readouts = listOf(
                SceneReadout(FLOW_READOUT, "m³/s", falls.flow * Waterfall.PARCEL_VOLUME),
                SceneReadout(FALLING_READOUT, "", falls.parcelsInFlight().toDouble()),
                SceneReadout(LANDING_READOUT, "m/s", falls.landingSpeed, note = "free fall: %.1f m/s".format(Waterfall.LANDING_SPEED)),
                SceneReadout(MIST_READOUT, "", mist.size.toDouble()),
            ),
            registry = SceneRegistry.build(
                forces = falls.forces, groups = falls.groups, emitters = listOf(falls.emitter),
                customEmitters = listOf(falls.splash), lights = LIGHTS,
            ),
        )
    }

    companion object {
        const val FLOW_OPTION = "flow"
        val FLOWS = linkedMapOf("trickle" to 500.0, "steady" to Waterfall.DEFAULT_FLOW, "flood" to 5000.0)
        const val FLOW_READOUT = "flow"
        const val FALLING_READOUT = "water parcels falling"
        const val LANDING_READOUT = "landing speed"
        const val MIST_READOUT = "mist puffs"

        const val WATER_DRAW_RADIUS = 0.09
        const val SPRAY_DRAW_RADIUS = 0.03

        /** A mist puff [age] seconds into its [life]: swelling from 0.4 m toward 2.5 m across,
         * fading in over half a second and thinning away over the second half of its life. */
        fun puffAt(age: Double, life: Double): Puff {
            val radius = 0.4 + 2.1 * (1.0 - exp(-age.coerceAtLeast(0.0) / 2.5))
            val fadeIn = (age / 0.5).coerceIn(0.0, 1.0)
            val fadeOut = ((life - age) / (0.5 * life)).coerceIn(0.0, 1.0)
            return Puff(radius, MIST_OPACITY * fadeIn * fadeOut, MIST_COLOR)
        }

        const val MIST_OPACITY = 0.06
        val MIST_COLOR = Color(0.95, 0.97, 1.0)
        val WATER_DOT = Color(0.72, 0.84, 0.95)
        val FOAM = Color(0.95, 0.97, 1.0)
        val WATER = Color(0.18, 0.38, 0.5)
        val POOL = Color(0.1, 0.3, 0.36)
        val ROCK = Color(0.36, 0.33, 0.3)
        val GRASS = Color(0.26, 0.36, 0.18)
        val SKY = Color(0.42, 0.62, 0.86)
        val SKY_HORIZON = Color(0.8, 0.86, 0.92)
        val LIGHTS = listOf(
            Light.Ambient(color = Color(0.85, 0.9, 1.0), intensity = 0.6, name = "sky light"),
            Light.Directional(position = Vector3(40.0, 60.0, 30.0), color = Color(1.0, 0.97, 0.9), intensity = 1.1, name = "sun"),
        )
        /** Across the pool, a little to one side, looking up at the falls. */
        val CAMERA = CameraPose(position = Vector3(30.0, 6.0, 20.0), lookAt = Vector3(2.0, 7.0, 0.0))
    }
}
