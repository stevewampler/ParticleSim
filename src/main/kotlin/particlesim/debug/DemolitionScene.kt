package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.Demolition
import particlesim.examples.Demolition.Part
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.ColorLegend
import particlesim.render.ColorRamp
import particlesim.render.Light
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry
import particlesim.render.srgbToLinear
import particlesim.surface.Surface
import particlesim.surface.Triangle

/**
 * §9.6 scene-library demo of [Demolition]: a ten-storey braced steel frame with concrete floors
 * stands for four seconds while gravity comes on, then its charges fire. The `pattern` option
 * (implode / topple) starts the demolition again with the other pattern; `colours` shows each
 * member's axial stress (blue compression, red tension) or plain steel. Cut members disappear.
 *
 * The floors are drawn as slabs between each level's nodes, so they move, tilt and pancake with
 * the frame; they're only drawn - the floor's weight and stiffness are the nodes' masses and the
 * floor beams and diagonals.
 */
class DemolitionScene : DemoScene {
    /** One demolition and everything drawn on its store; a new pattern builds a new one. */
    private inner class Built(val pattern: Demolition.Pattern) {
        val demo = Demolition(pattern)
        val ground = FixedBox(demo.store, Vector3(-60.0, -0.2, -60.0), Vector3(80.0, 0.0, 70.0), "ground")
        val groundMesh = craneMesh(ground.surface, GROUND_COLOR, 1.0)
        val slabMeshes = (1..Demolition.STOREYS).map { level -> craneMesh(slab(level), CONCRETE, 0.95) }
        val members = demo.members.map { it.a to it.b }
        val styles = members.indices.associate { i ->
            members[i] to when (demo.parts[i]) {
                Part.COLUMN -> COLUMN_STYLE
                Part.BEAM -> BEAM_STYLE
                Part.FLOOR_BRACE, Part.WALL_BRACE -> BRACE_STYLE
            }
        }
        val ids = demo.store.liveIds()
        val registry = SceneRegistry.build(forces = demo.forces, constraints = demo.constraints, groups = demo.groups, lights = LIGHTS)

        /** A level's floor, two triangles a bay, each wound both ways so it shows from below too. */
        private fun slab(level: Int): Surface {
            val triangles = ArrayList<Triangle>()
            for (ix in 0 until Demolition.BAYS_X) for (iz in 0 until Demolition.BAYS_Z) {
                val a = demo.node(ix, iz, level); val b = demo.node(ix + 1, iz, level)
                val c = demo.node(ix + 1, iz + 1, level); val d = demo.node(ix, iz + 1, level)
                triangles += listOf(Triangle(a, b, c), Triangle(a, c, d), Triangle(a, c, b), Triangle(a, d, c))
            }
            return Surface(triangles, name = "floor $level")
        }
    }

    private var built = Built(Demolition.Pattern.IMPLODE)
    private var startT = 0.0
    private var colours = "stress"

    override val dt = Demolition.DT
    override val store: ParticleStore get() = built.demo.store

    override fun ids(): List<Int> = built.ids

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (applyEditableFieldMessage(message, built.demo.forces, built.demo.constraints, built.demo.store, t)) return
        when (message) {
            is SceneControlMessage.SetSceneOption -> when (message.name) {
                PATTERN_OPTION -> PATTERNS[message.choice]?.let { built = Built(it); startT = t }
                COLOURS_OPTION -> if (message.choice in COLOUR_MODES) colours = message.choice
            }
            else -> {}
        }
    }

    /** The demolition runs on its own clock, from when this pattern started. */
    override fun step(t: Double) = built.demo.step(t - startT)

    private fun standing(): List<Int> = built.members.indices.filter { !built.demo.truss.isTorn(it) }

    internal fun stressColours(): Map<Pair<Int, Int>, Color> = standing().associate { i ->
        built.members[i] to ColorRamp.signed(built.demo.truss.stress(built.demo.store, i) / FULL_SCALE_STRESS).srgbToLinear()
    }

    override fun frame(t: Double): SceneFrame {
        val demo = built.demo
        val elapsed = t - startT
        val drawn = standing().map { built.members[it] }
        val byStress = colours == "stress"
        val firstCharge = demo.charges.first().first
        return SceneFrame(
            camera = CAMERA,
            connections = drawn,
            connectionStyles = built.styles.filterKeys { it in drawn.toSet() },
            lineColors = if (byStress) stressColours() else emptyMap(),
            lineLegend = if (byStress) ColorLegend("member stress", "MPa", -FULL_SCALE_STRESS / 1e6, FULL_SCALE_STRESS / 1e6, ColorRamp.SIGNED_STOPS) else null,
            meshes = built.slabMeshes + built.groundMesh,
            visibleIds = emptySet(),
            lights = LIGHTS,
            skyColor = SKY,
            options = listOf(
                SceneOption(PATTERN_OPTION, PATTERNS.keys.toList(), PATTERNS.entries.first { it.value == built.pattern }.key),
                SceneOption(COLOURS_OPTION, COLOUR_MODES, colours),
            ),
            readouts = listOf(
                SceneReadout(if (demo.fired) SINCE_READOUT else COUNTDOWN_READOUT, "s", kotlin.math.abs(elapsed - firstCharge)),
                SceneReadout(ROOF_READOUT, "m", demo.roofHeight()),
            ),
            registry = built.registry,
        )
    }

    companion object {
        const val PATTERN_OPTION = "pattern"
        val PATTERNS = linkedMapOf("implode" to Demolition.Pattern.IMPLODE, "topple" to Demolition.Pattern.TOPPLE)
        const val COLOURS_OPTION = "colours"
        val COLOUR_MODES = listOf("stress", "paint")
        const val COUNTDOWN_READOUT = "charges fire in"
        const val SINCE_READOUT = "since the charges fired"
        const val ROOF_READOUT = "roof height"
        /** Full colour on the stress ramp, Pa. */
        const val FULL_SCALE_STRESS = 200e6

        val STEEL = Color(0.45, 0.47, 0.5)
        val CONCRETE = Color(0.72, 0.7, 0.66)
        val GROUND_COLOR = Color(0.42, 0.38, 0.3)
        val SKY = Color(0.6, 0.74, 0.9)
        private val COLUMN_STYLE = ConnectionStyles.paintedSteel("columns", STEEL, radius = 0.2)
        private val BEAM_STYLE = ConnectionStyles.paintedSteel("beams", STEEL, radius = 0.15, joints = false)
        private val BRACE_STYLE = ConnectionStyles.paintedSteel("braces", STEEL, radius = 0.08, joints = false)
        val LIGHTS = listOf(
            Light.Ambient(color = Color(0.85, 0.9, 1.0), intensity = 0.6, name = "sky light"),
            Light.Directional(position = Vector3(40.0, 80.0, 50.0), color = Color(1.0, 0.97, 0.92), intensity = 1.1, name = "sun"),
        )
        val CAMERA = CameraPose(position = Vector3(62.0, 30.0, 70.0), lookAt = Vector3(12.0, 14.0, 9.0))
    }
}
