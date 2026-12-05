package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.Demolition
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.ColorLegend
import particlesim.render.ColorRamp
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry
import particlesim.render.srgbToLinear

/**
 * §9.6 scene-library demo of [Demolition]: a ten-storey braced steel frame with concrete floors
 * stands for four seconds while gravity comes on, then its charges fire. The `pattern` option
 * (implode / topple) starts the demolition again with the other pattern; `colours` shows each
 * member's axial stress (blue compression, red tension) or plain steel. Cut members disappear.
 *
 * The floors are drawn as slabs between each level's nodes ([BracedFrameDrawing.slabs]), so they
 * move, tilt and pancake with the frame; a bay that breaks disappears. Concrete debris is drawn
 * at its own size; the dust as soft grey-brown puffs that swell and thin as they drift. The
 * rubble's `dust` and `debris` scale how much of each.
 */
class DemolitionScene : DemoScene {
    /** One demolition and everything drawn on its store; a new pattern builds a new one. */
    private inner class Built(val pattern: Demolition.Pattern) {
        val demo = Demolition(pattern)
        val ground = FixedBox(demo.store, Vector3(-60.0, -0.2, -60.0), Vector3(80.0, 0.0, 70.0), "ground")
        val groundMesh = craneMesh(ground.surface, GROUND_COLOR, 1.0)
        val members = BracedFrameDrawing.members(demo.frame)
        val styles = BracedFrameDrawing.styles(demo.frame)
        val registry = SceneRegistry.build(forces = demo.forces, constraints = demo.constraints, groups = demo.groups, customEmitters = listOf(demo.rubble), lights = LIGHTS)
    }

    private var built = Built(Demolition.Pattern.IMPLODE)
    private var startT = 0.0
    private var colours = "stress"

    override val dt = Demolition.DT
    override val store: ParticleStore get() = built.demo.store

    override fun ids(): List<Int> = built.demo.store.liveIds()

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (applyEditableFieldMessage(message, built.demo.forces, built.demo.constraints, built.demo.store, t, customEmitters = listOf(built.demo.rubble))) return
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
        val debris = demo.debris()
        val dust = demo.dust()
        return SceneFrame(
            camera = CAMERA,
            connections = drawn,
            connectionStyles = built.styles.filterKeys { it in drawn.toSet() },
            lineColors = if (byStress) stressColours() else emptyMap(),
            lineLegend = if (byStress) ColorLegend("member stress", "MPa", -FULL_SCALE_STRESS / 1e6, FULL_SCALE_STRESS / 1e6, ColorRamp.SIGNED_STOPS) else null,
            meshes = BracedFrameDrawing.slabs(demo.frame) + built.groundMesh,
            visibleIds = debris.toSet(),
            sphereRadii = debris.associateWith { demo.store.radius(it) ?: 0.2 },
            particleColors = debris.associateWith { BracedFrameDrawing.CONCRETE },
            solidParticleColors = true,
            puffs = dust.associateWith { dustPuff(elapsed - demo.store.spawnTime(it), demo.store.lifetime(it) ?: Demolition.DUST_MAX_LIFE) },
            lights = LIGHTS,
            skyColor = SKY,
            options = listOf(
                SceneOption(PATTERN_OPTION, PATTERNS.keys.toList(), PATTERNS.entries.first { it.value == built.pattern }.key),
                SceneOption(COLOURS_OPTION, COLOUR_MODES, colours),
            ),
            readouts = listOf(
                SceneReadout(if (demo.fired) SINCE_READOUT else COUNTDOWN_READOUT, "s", kotlin.math.abs(elapsed - firstCharge)),
                SceneReadout(ROOF_READOUT, "m", demo.roofHeight()),
                SceneReadout(BAYS_READOUT, "", demo.baysIntact.toDouble(), note = "of ${demo.frame.bays.size}"),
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
        const val BAYS_READOUT = "bays of floor whole"

        /** A dust puff [age] seconds into its [life]: swelling from 1 m toward 7 m across, fading
         * in over half a second and thinning away over the second half of its life. */
        fun dustPuff(age: Double, life: Double): particlesim.render.Puff {
            val radius = 1.0 + 6.0 * (1.0 - kotlin.math.exp(-age.coerceAtLeast(0.0) / 4.0))
            val fadeIn = (age / 0.5).coerceIn(0.0, 1.0)
            val fadeOut = ((life - age) / (0.5 * life)).coerceIn(0.0, 1.0)
            return particlesim.render.Puff(radius, DUST_OPACITY * fadeIn * fadeOut, DUST_COLOR)
        }

        const val DUST_OPACITY = 0.04
        val DUST_COLOR = Color(0.5, 0.46, 0.4)
        /** Full colour on the stress ramp, Pa. */
        const val FULL_SCALE_STRESS = 200e6

        val GROUND_COLOR = BracedFrameDrawing.GROUND_COLOR
        val SKY = BracedFrameDrawing.SKY
        val LIGHTS = BracedFrameDrawing.LIGHTS
        val CAMERA = CameraPose(position = Vector3(62.0, 30.0, 70.0), lookAt = Vector3(12.0, 14.0, 9.0))
    }
}
