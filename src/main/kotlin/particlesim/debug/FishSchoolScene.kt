package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.FishSchool
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.Light
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * §9.6 scene-library demo of [FishSchool]: a school of a thousand sardines over a sandy reef,
 * and a blacktip shark that circles them and rushes through every so often - see [FishSchool]
 * for the model. The camera slowly circles the school, a little below it, looking up toward the
 * light.
 *
 * The `shark` option calls the shark off (and back) without restarting; `fish` restarts with
 * another school size. Every steering weight is live-editable on the `schooling` force, the
 * shark's chase on `shark`.
 *
 * Each fish is drawn as a small lit fish ([SceneFrame.fishGlyphs]) along its swimming, 30 cm
 * long (half again a sardine, so they read from 15 m off), wagging its tail: each beats at the
 * frequency its speed needs, about one body length forward per 0.75 beats (Bainbridge, "The speed
 * of swimming of fish as related to size and to the frequency and amplitude of the tail beat",
 * J. Exp. Biol. 35, 1958), from a phase of its own.
 */
class FishSchoolScene : DemoScene {
    private inner class Built(val fishCount: Int) {
        val school = FishSchool(fishCount)
        // Wide enough that its edge is lost in the distance, as the sea floor is in murky water.
        val seabed = FixedBox(school.store, Vector3(-400.0, -FishSchool.SEABED_DEPTH - 1.0, -400.0), Vector3(400.0, -FishSchool.SEABED_DEPTH, 400.0), "seabed")
        val rocks = ROCKS.mapIndexed { i, (min, max) -> FixedBox(school.store, min, max, "rock ${i + 1}") }
        val meshes = listOf(craneMesh(seabed.surface, SAND, 1.0)) + rocks.map { craneMesh(it.surface, ROCK, 0.9) }
        val random = kotlin.random.Random(7)
        val phase = DoubleArray(school.store.capacity.coerceAtLeast(fishCount + 64)).also { for (i in it.indices) it[i] = random.nextDouble(2 * PI) }
        val fishRadii = school.fishIds.associateWith { DRAW_RADIUS }
        val sharkRadii = listOfNotNull(school.sharkId).associateWith { FishSchool.SHARK_LENGTH / 2 }
        val colors = school.fishIds.associateWith { FISH_COLOR } + listOfNotNull(school.sharkId).associateWith { SHARK_COLOR }
    }

    private var built = Built(DEFAULT_FISH)
    private var startT = 0.0

    override val dt = FishSchool.DT
    override val store: ParticleStore get() = built.school.store

    override fun ids(): List<Int> = built.school.store.liveIds()

    private fun registry() = SceneRegistry.build(forces = built.school.forces, groups = built.school.groups, lights = LIGHTS)

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (applyEditableFieldMessage(message, built.school.forces, emptyList(), built.school.store, t)) return
        when (message) {
            is SceneControlMessage.SetGroupEnabled -> built.school.groups.setEnabled(message.name, message.enabled)
            is SceneControlMessage.SetSceneOption -> when (message.name) {
                SHARK_OPTION -> if (message.choice in SceneOption.ON_OFF) built.school.groups.setEnabled(FishSchool.SHARK_GROUP, message.choice == "on")
                FISH_OPTION -> message.choice.toIntOrNull()?.takeIf { it in FISH_COUNTS }?.let { built = Built(it); startT = t }
            }
            else -> {}
        }
    }

    override fun step(t: Double) {
        val b = built
        b.school.step(t - startT)
        // Each fish's tail beats at the frequency its speed needs: f = v / (0.75 L).
        for (id in b.school.liveFish()) {
            val speed = b.school.store.velocity(id).length()
            if (id < b.phase.size) b.phase[id] += 2 * PI * speed / (0.75 * FishSchool.FISH_LENGTH) * dt
        }
    }

    private fun sharkHunting(t: Double): Boolean =
        built.school.pursuit?.isHunting(t - startT) == true && built.school.groups.isEnabled(FishSchool.SHARK_GROUP)

    override fun frame(t: Double): SceneFrame {
        val b = built
        val school = b.school
        val fish = school.liveFish()
        val shark = school.sharkId?.takeIf { school.groups.isEnabled(FishSchool.SHARK_GROUP) }
        val centre = school.centroid()
        val angle = (t - startT) * CAMERA_TURN_RATE
        val camera = CameraPose(
            position = centre + Vector3(sin(angle) * CAMERA_DISTANCE, -3.0, cos(angle) * CAMERA_DISTANCE),
            lookAt = centre + Vector3(0.0, 1.0, 0.0),
        )
        val glyphs = fish.associateWith { id -> TAIL_BEAT * sin(if (id < b.phase.size) b.phase[id] else 0.0) }
        return SceneFrame(
            camera = camera,
            sphereRadii = b.fishRadii + b.sharkRadii,
            particleColors = b.colors,
            meshes = b.meshes,
            visibleIds = (fish + listOfNotNull(shark)).toSet(),
            lights = LIGHTS,
            skyColor = WATER_UP,
            skyHorizonColor = WATER_DEEP,
            solidParticleColors = true,
            fishGlyphs = glyphs + listOfNotNull(shark).associateWith { 0.5 * TAIL_BEAT * sin((t - startT) * 2 * PI * 0.8) },
            options = listOf(
                SceneOption.toggle(SHARK_OPTION, school.groups.isEnabled(FishSchool.SHARK_GROUP)),
                SceneOption(FISH_OPTION, FISH_COUNTS.map { it.toString() }, b.fishCount.toString()),
            ),
            readouts = listOf(
                SceneReadout(FISH_READOUT, "", fish.size.toDouble()),
                SceneReadout(EATEN_READOUT, "", school.eaten.toDouble()),
                SceneReadout(SHARK_READOUT, "", if (sharkHunting(t)) 1.0 else 0.0, note = if (shark == null) "called off" else if (sharkHunting(t)) "rushing" else "circling"),
                SceneReadout(POLARISATION_READOUT, "", school.polarisation()),
            ),
            registry = registry(),
        )
    }

    companion object {
        const val SHARK_OPTION = "shark"
        const val FISH_OPTION = "fish"
        val FISH_COUNTS = listOf(250, 500, 1000, 2000)
        const val DEFAULT_FISH = 1000
        const val FISH_READOUT = "fish"
        const val EATEN_READOUT = "eaten"
        const val SHARK_READOUT = "shark rushing"
        const val POLARISATION_READOUT = "swimming together"

        /** Half a drawn fish's length, m. */
        const val DRAW_RADIUS = 0.15
        /** How far the tail beat turns the drawn fish each way, radians. */
        const val TAIL_BEAT = 0.18
        const val CAMERA_DISTANCE = 14.0
        const val CAMERA_TURN_RATE = 0.03

        val SAND = Color(0.42, 0.44, 0.38)
        val ROCK = Color(0.36, 0.34, 0.33)
        val FISH_COLOR = Color(0.72, 0.78, 0.84)
        val SHARK_COLOR = Color(0.42, 0.45, 0.48)
        /** Lighter toward the surface, deep blue below and around. */
        val WATER_UP = Color(0.16, 0.45, 0.6)
        val WATER_DEEP = Color(0.02, 0.12, 0.24)
        val LIGHTS = listOf(
            Light.Ambient(color = Color(0.45, 0.7, 0.85), intensity = 0.7, name = "water light"),
            Light.Directional(position = Vector3(10.0, 60.0, 20.0), color = Color(0.85, 0.97, 1.0), intensity = 1.0, name = "sun through the water"),
        )
        private val D = FishSchool.SEABED_DEPTH
        /** A few reef rocks on the sand for scale, m. */
        val ROCKS = listOf(
            Vector3(-6.0, -D, -4.0) to Vector3(-3.0, -D + 2.5, -1.0),
            Vector3(4.0, -D, 3.0) to Vector3(8.0, -D + 1.6, 5.0),
            Vector3(-2.0, -D, 7.0) to Vector3(0.5, -D + 3.5, 9.0),
            Vector3(9.0, -D, -9.0) to Vector3(11.0, -D + 1.2, -6.0),
        )
    }
}
