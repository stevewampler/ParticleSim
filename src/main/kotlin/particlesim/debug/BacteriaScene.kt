package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.Bacteria
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.Light
import particlesim.render.Material
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry
import particlesim.render.SurfaceRenderer
import particlesim.surface.Grid
import particlesim.surface.Surface
import kotlin.math.exp

/**
 * §9.6 scene-library demo of [Bacteria]: a culture chamber seen from above, the agar tinted by
 * how much nutrient is left in it (amber where it's rich, pale where it's been eaten out). Grazers
 * are green, lagging at first, then growing and dividing into colonies that stick together;
 * hunters red, darker while they digest, chasing grazers and, when hungry, each other, and grey
 * while dormant as cysts. Drops of nutrient land now and then.
 *
 * Options, each starting again: `hunters` (none, a few, many) and `feeding` (drops of nutrient,
 * or a closed chamber that runs down). `speed` (live): minutes of culture a second.
 * Readouts: time, grazers, hunters, cysts, divisions, cells eaten, cells starved, nutrient left.
 */
class BacteriaScene : DemoScene {
    private inner class Built(val huntersName: String, val feeding: Boolean) {
        val culture = Bacteria(hunters = HUNTERS.getValue(huntersName), feeding = feeding)
        val store get() = culture.store
        val agar: List<List<Int>> = (0 until AGAR_N).map { j ->
            (0 until AGAR_N).map { i ->
                val step = 2 * Bacteria.HALF / (AGAR_N - 1)
                culture.store.create(position = Vector3(-Bacteria.HALF + i * step, AGAR_Y, -Bacteria.HALF + j * step))
            }
        }
        val agarSurface = Surface(Grid.triangles(agar), name = "agar")
        val startNutrient = culture.nutrient.total()
        val registry = SceneRegistry.build(forces = culture.forces, groups = culture.groups, lights = LIGHTS)
    }

    private var built = Built(DEFAULT_HUNTERS, feeding = true)
    private var speed = DEFAULT_SPEED

    override val dt = FRAME_DT
    override val store: ParticleStore get() = built.store

    override fun ids(): List<Int> = built.store.liveIds()

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (applyEditableFieldMessage(message, built.culture.forces, emptyList(), built.store, t)) return
        if (message is SceneControlMessage.SetSceneOption) when (message.name) {
            HUNTERS_OPTION -> if (message.choice in HUNTERS) built = Built(message.choice, built.feeding)
            FEEDING_OPTION -> if (message.choice in SceneOption.ON_OFF) built = Built(built.huntersName, message.choice == "on")
            SPEED_OPTION -> if (message.choice in SPEEDS) speed = message.choice
        }
    }

    /** Each viewer step runs as many of the culture's steps as [speed] asks. */
    override fun step(t: Double) {
        repeat(stepsPerFrame()) { built.culture.step() }
    }

    internal fun stepsPerFrame(): Int = Math.round(SPEEDS.getValue(speed) * FRAME_DT / Bacteria.DT).toInt().coerceAtLeast(1)

    /** The agar's colour with [n] newborn masses a µm² of nutrient in it. */
    internal fun agarColor(n: Double): Color {
        val f = 1 - exp(-n / NUTRIENT_SCALE)
        return Color(EATEN.r + (RICH.r - EATEN.r) * f, EATEN.g + (RICH.g - EATEN.g) * f, EATEN.b + (RICH.b - EATEN.b) * f)
    }

    override fun frame(t: Double): SceneFrame {
        val b = built
        val c = b.culture
        val colors = HashMap<Int, Color>()
        for (row in b.agar) for (id in row) {
            val p = c.store.position(id)
            colors[id] = agarColor(c.nutrient.at(p.x.coerceIn(-Bacteria.HALF, Bacteria.HALF - 1e-6), p.z.coerceIn(-Bacteria.HALF, Bacteria.HALF - 1e-6)))
        }
        val cells = c.cells()
        val radii = HashMap<Int, Double>()
        val particleColors = HashMap<Int, Color>()
        for (id in cells) {
            radii[id] = Bacteria.radiusOf(c.massOf(id))
            particleColors[id] = when {
                c.kindOf(id) == Bacteria.Kind.GRAZER -> GRAZER
                c.isDormant(id) -> CYST
                c.isDigesting(id) -> DIGESTING
                else -> HUNTER
            }
        }
        return SceneFrame(
            camera = CAMERA,
            meshes = listOf(SurfaceRenderer(b.agarSurface, material = Material(color = RICH, roughness = 0.6), vertexColors = colors, pickable = false)),
            sphereRadii = radii,
            particleColors = particleColors,
            solidParticleColors = true,
            visibleIds = radii.keys,
            lights = LIGHTS,
            skyColor = SKY,
            options = listOf(
                SceneOption(HUNTERS_OPTION, HUNTERS.keys.toList(), b.huntersName),
                SceneOption.toggle(FEEDING_OPTION, b.feeding),
                SceneOption(SPEED_OPTION, SPEEDS.keys.toList(), speed),
            ),
            readouts = listOf(
                SceneReadout(TIME_READOUT, "min", c.time),
                SceneReadout(GRAZERS_READOUT, "", c.grazers().size.toDouble()),
                SceneReadout(HUNTERS_READOUT, "", c.hunters().size.toDouble()),
                SceneReadout(CYSTS_READOUT, "", c.hunters().count { c.isDormant(it) }.toDouble(), note = "hunters dormant"),
                SceneReadout(DIVISIONS_READOUT, "", c.divisions.toDouble()),
                SceneReadout(EATEN_READOUT, "", c.eaten.toDouble()),
                SceneReadout(STARVED_READOUT, "", c.starved.toDouble()),
                SceneReadout(NUTRIENT_READOUT, "%", 100 * c.nutrient.total() / b.startNutrient, note = "of the start"),
            ),
            registry = b.registry,
        )
    }

    companion object {
        const val FRAME_DT = 1.0 / 60
        const val HUNTERS_OPTION = "hunters"
        val HUNTERS = linkedMapOf("none" to 0, "a few" to 6, "many" to 20)
        const val DEFAULT_HUNTERS = "a few"
        const val FEEDING_OPTION = "feeding"
        const val SPEED_OPTION = "speed"
        /** Minutes of culture a second. */
        val SPEEDS = linkedMapOf("3 min/s" to 3.0, "15 min/s" to 15.0, "30 min/s" to 30.0)
        const val DEFAULT_SPEED = "15 min/s"
        const val TIME_READOUT = "time"
        const val GRAZERS_READOUT = "grazers"
        const val HUNTERS_READOUT = "hunters"
        const val CYSTS_READOUT = "cysts"
        const val DIVISIONS_READOUT = "divisions"
        const val EATEN_READOUT = "eaten"
        const val STARVED_READOUT = "starved"
        const val NUTRIENT_READOUT = "nutrient left"

        const val AGAR_N = 51
        /** µm: the agar's surface, just under the cells' middles. */
        const val AGAR_Y = -1.6
        const val NUTRIENT_SCALE = 0.03
        val RICH = Color(0.85, 0.62, 0.25)
        val EATEN = Color(0.93, 0.9, 0.82)
        val GRAZER = Color(0.25, 0.7, 0.3)
        val HUNTER = Color(0.85, 0.15, 0.12)
        val DIGESTING = Color(0.45, 0.05, 0.05)
        val CYST = Color(0.55, 0.45, 0.45)
        val SKY = Color(0.12, 0.13, 0.15)
        val LIGHTS = listOf(
            Light.Ambient(color = Color(1.0, 1.0, 1.0), intensity = 0.6, name = "room light"),
            Light.Directional(position = Vector3(0.5, 3.0, 1.0), color = Color(1.0, 0.98, 0.94), intensity = 0.9, name = "microscope lamp"),
        )
        val CAMERA = CameraPose(position = Vector3(0.0, 195.0, 100.0), lookAt = Vector3(0.0, 0.0, 6.0))
    }
}
