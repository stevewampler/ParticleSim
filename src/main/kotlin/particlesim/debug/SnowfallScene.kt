package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.examples.Snowfall
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.Light
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry
import particlesim.surface.Surface
import particlesim.surface.Triangle

/**
 * §9.6 scene-library demo of [Snowfall]: snow falling on a yard in a wind, with a house and a
 * slatted snow fence standing across it. Snow blows along the ground and piles up in drifts
 * behind the fence and around the house, while the open ground between is scoured thin. See
 * [Snowfall] for the model.
 *
 * Options, both live: `wind` (calm, breeze 3 m/s, gale 6 m/s) - in calm air the snow just lies
 * where it falls, evenly; and `snow` (light, steady, heavy). Readouts: snow parcels in the scene,
 * how many are lying (and how many of those are asleep - §12.7: still, frozen and skipped until
 * blown snow lands on them), the deepest drift, and how many have blown out of the yard. The snow
 * cover is capped; at the cap the snow stops falling until some blows away.
 */
class SnowfallScene : DemoScene {
    private val snow = Snowfall()
    private val store0 = snow.store
    private val groundIds = listOf(-1.0 to -1.0, 1.0 to -1.0, 1.0 to 1.0, -1.0 to 1.0).map { (sx, sz) ->
        store0.create(position = Vector3(sx * 60.0, -0.01, sz * 50.0), mass = ScalarExpr.of(1.0))
    }
    private val ground = Surface(listOf(Triangle(groundIds[0], groundIds[2], groundIds[1]), Triangle(groundIds[0], groundIds[3], groundIds[2])), name = "ground")
    private val house = snow.obstacles.first { it.name == "house" }.let { FixedBox(store0, it.min, it.max, "house") }
    // The snow fence drawn as it is: posts, and horizontal slats with gaps between.
    private val fence = snow.obstacles.first { it.porous }
    private val fenceParts = (0..10).map { i ->
        val z = fence.min.z + i * (fence.max.z - fence.min.z) / 10
        FixedBox(store0, Vector3(fence.min.x - 0.05, 0.0, z - 0.06), Vector3(fence.max.x + 0.05, fence.max.y + 0.1, z + 0.06), "fence post ${i + 1}")
    } + (0 until 4).map { j ->
        val y = 0.12 + j * fence.height / 4
        FixedBox(store0, Vector3(fence.min.x, y, fence.min.z), Vector3(fence.max.x, y + fence.height / 8, fence.max.z), "fence slat ${j + 1}")
    }
    private val meshes = listOf(craneMesh(ground, EARTH, 1.0), craneMesh(house.surface, HOUSE, 0.8)) + fenceParts.map { craneMesh(it.surface, TIMBER, 0.9) }
    private var windName = "breeze"
    private var snowName = "steady"
    private val snowColor = Color(0.96, 0.97, 1.0)

    override val dt = Snowfall.DT
    override val store: ParticleStore = snow.store

    override fun ids(): List<Int> = snow.store.liveIds()

    override fun handleControl(message: SceneControlMessage, t: Double) {
        // Anything edited could disturb snow that's asleep (§12.7).
        if (applyEditableFieldMessage(message, snow.forces, emptyList(), snow.store, t)) {
            snow.sleep.wakeAll(snow.store)
            return
        }
        if (applyEmitterMessage(message, listOf(snow.emitter))) return
        if (message is SceneControlMessage.SetSceneOption) when (message.name) {
            WIND_OPTION -> WINDS[message.choice]?.let { windName = message.choice; snow.setWindSpeed(it) }
            SNOW_OPTION -> RATES[message.choice]?.let { snowName = message.choice; snow.setRate(it) }
        }
    }

    override fun step(t: Double) = snow.step(t)

    override fun frame(t: Double): SceneFrame {
        val parcels = snow.parcels()
        val atCap = parcels.size >= Snowfall.MAX_PARCELS
        return SceneFrame(
            camera = CAMERA,
            sphereRadii = parcels.associateWith { DRAW_RADIUS },
            particleColors = parcels.associateWith { snowColor },
            solidParticleColors = true,
            meshes = meshes,
            visibleIds = parcels.toSet(),
            lights = LIGHTS,
            skyColor = SKY,
            skyHorizonColor = SKY_HORIZON,
            options = listOf(
                SceneOption(WIND_OPTION, WINDS.keys.toList(), windName),
                SceneOption(SNOW_OPTION, RATES.keys.toList(), snowName),
            ),
            readouts = listOf(
                SceneReadout(PARCELS_READOUT, "", parcels.size.toDouble(), note = if (atCap) "at the cap - snow paused" else ""),
                SceneReadout(LYING_READOUT, "", snow.lying().size.toDouble(), note = "${snow.store.asleepCount} asleep"),
                SceneReadout(DEEPEST_READOUT, "m", snow.deepest()),
                SceneReadout(BLOWN_READOUT, "", snow.blownAway.toDouble()),
            ),
            registry = SceneRegistry.build(forces = snow.forces, groups = snow.groups, emitters = listOf(snow.emitter), lights = LIGHTS),
        )
    }

    companion object {
        const val WIND_OPTION = "wind"
        val WINDS = linkedMapOf("calm" to 0.0, "breeze" to Snowfall.DEFAULT_WIND, "gale" to 6.0)
        const val SNOW_OPTION = "snow"
        val RATES = linkedMapOf("light" to 120.0, "steady" to Snowfall.DEFAULT_RATE, "heavy" to 500.0)
        const val PARCELS_READOUT = "snow parcels"
        const val LYING_READOUT = "lying"
        const val DEEPEST_READOUT = "deepest drift"
        const val BLOWN_READOUT = "blown out of the yard"

        /** Drawn a little larger than they collide, so lying snow reads as a cover. */
        const val DRAW_RADIUS = 0.08
        val EARTH = Color(0.24, 0.22, 0.18)
        val HOUSE = Color(0.55, 0.28, 0.22)
        val TIMBER = Color(0.42, 0.3, 0.2)
        /** An overcast winter sky. */
        val SKY = Color(0.55, 0.58, 0.63)
        val SKY_HORIZON = Color(0.78, 0.8, 0.83)
        val LIGHTS = listOf(
            Light.Ambient(color = Color(0.85, 0.88, 0.95), intensity = 0.8, name = "overcast"),
            Light.Directional(position = Vector3(-20.0, 50.0, 40.0), color = Color(0.95, 0.96, 1.0), intensity = 0.6, name = "hazy sun"),
        )
        /** From downwind and to one side, looking back at the house and fence. */
        val CAMERA = CameraPose(position = Vector3(22.0, 11.0, 26.0), lookAt = Vector3(-4.0, 0.5, 0.0))
    }
}
