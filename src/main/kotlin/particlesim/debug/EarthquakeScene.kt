package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.Earthquake
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.ColorLegend
import particlesim.render.ColorRamp
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry
import particlesim.render.srgbToLinear

/**
 * §9.6 scene-library demo of [Earthquake]: the ten-storey office block of the demolition scene,
 * in steel or concrete, shaken by an earthquake that starts four seconds in. The ground slab
 * moves with the ground.
 *
 * Options, each starting the quake again: `strength` (moderate 0.3 g, strong 0.6 g, severe
 * 1.0 g peak ground acceleration), `weak ground storey` (its wall braces, or a moment frame's
 * joints, a third the size - a "soft storey"), `frame` (braced steel, or a steel or reinforced
 * concrete moment frame of rigid beam-to-column joints, its columns bending between floors; plastic
 * hinges, at joints or mid-column, are drawn as red balls at their nodes) and `shaking`
 * (synthetic three ways, synthetic along x only, or the 1940 El Centro record's three components
 * scaled to the strength). `colours`: `damage` shows each member's permanent (plastic) strain, grey
 * undamaged through yellow to red at [FULL_SCALE_STRAIN]; `stress` its axial stress; `paint`
 * plain steel. It opens at severe with the weak storey, which brings the building down; take
 * the weak storey away and the same quake leaves it standing.
 */
class EarthquakeScene : DemoScene {
    private inner class Built(val strength: String, val weakStorey: Boolean, val frameName: String = DEFAULT_FRAME, val shakingName: String = DEFAULT_SHAKING) {
        val quake = Earthquake(STRENGTHS.getValue(strength), weakStorey, record = SHAKINGS.getValue(shakingName), lateral = FRAMES.getValue(frameName))
        val groundBox = FixedBox(quake.store, Vector3(-40.0, -0.4, -40.0), Vector3(64.0, 0.0, 58.0), "ground")
        val groundRest = groundBox.ids.map { quake.store.position(it) }
        val groundMesh = craneMesh(groundBox.surface, BracedFrameDrawing.GROUND_COLOR, 1.0)
        val members = BracedFrameDrawing.members(quake.frame)
        val styles = BracedFrameDrawing.styles(quake.frame)
        val registry = SceneRegistry.build(forces = quake.forces, constraints = quake.constraints, groups = quake.groups, lights = BracedFrameDrawing.LIGHTS)
    }

    private var built = Built(DEFAULT_STRENGTH, weakStorey = true)
    private var startT = 0.0
    private var colours = "damage"

    override val dt = Earthquake.DT
    override val store: ParticleStore get() = built.quake.store

    override fun ids(): List<Int> = built.quake.store.liveIds()

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (applyEditableFieldMessage(message, built.quake.forces, built.quake.constraints, built.quake.store, t)) return
        when (message) {
            is SceneControlMessage.SetSceneOption -> when (message.name) {
                STRENGTH_OPTION -> if (message.choice in STRENGTHS) { built = Built(message.choice, built.weakStorey, built.frameName, built.shakingName); startT = t }
                WEAK_OPTION -> if (message.choice in SceneOption.ON_OFF) { built = Built(built.strength, message.choice == "on", built.frameName, built.shakingName); startT = t }
                FRAME_OPTION -> if (message.choice in FRAMES) { built = Built(built.strength, built.weakStorey, message.choice, built.shakingName); startT = t }
                SHAKING_OPTION -> if (message.choice in SHAKINGS) { built = Built(built.strength, built.weakStorey, built.frameName, message.choice); startT = t }
                COLOURS_OPTION -> if (message.choice in COLOUR_MODES) colours = message.choice
            }
            else -> {}
        }
    }

    /** The quake runs on its own clock, from when these options started it. */
    override fun step(t: Double) {
        val local = t - startT
        built.quake.step(local)
        // The ground slab rides the ground, where the bases are at the end of the step.
        val shift = built.quake.motion.displacement(local + dt)
        built.groundBox.ids.forEachIndexed { i, id -> built.quake.store.setPosition(id, built.groundRest[i] + shift) }
    }

    private fun standing(): List<Int> = built.members.indices.filter { !built.quake.frame.truss.isTorn(it) }

    /** Each standing member's colour for its permanent strain, buckled or stretched. */
    internal fun damageColours(): Map<Pair<Int, Int>, Color> {
        val truss = built.quake.frame.truss
        return standing().associate { i ->
            val strain = maxOf(truss.bucklingStrain(i), truss.yieldStrain(i))
            built.members[i] to ColorRamp.along(DAMAGE_STOPS, strain / FULL_SCALE_STRAIN).srgbToLinear()
        }
    }

    private fun stressColours(): Map<Pair<Int, Int>, Color> = standing().associate { i ->
        built.members[i] to ColorRamp.signed(built.quake.frame.truss.stress(built.quake.store, i) / FULL_SCALE_STRESS).srgbToLinear()
    }

    /** The nodes with a yielded or fractured joint, and the column nodes where a column has hinged. */
    internal fun hingeNodes(): Set<Int> {
        val frame = built.quake.frame
        val joints = frame.joints ?: return emptySet()
        val atJoints = joints.joints.indices.filter { built.quake.isJointDamaged(it) }.map { joints.joints[it].node }
        val midColumn = frame.bending?.let { b -> b.bends.indices.filter { b.hasHinged(it) }.map { b.bends[it].mid } } ?: emptyList()
        return (atJoints + midColumn).toSet()
    }

    override fun frame(t: Double): SceneFrame {
        val quake = built.quake
        val local = t - startT
        val drawn = standing().map { built.members[it] }
        val damaged = quake.frame.members.indices.count { quake.isDamaged(it) }
        val hinges = hingeNodes()
        return SceneFrame(
            camera = CAMERA,
            connections = drawn,
            connectionStyles = built.styles.filterKeys { it in drawn.toSet() },
            lineColors = when (colours) {
                "damage" -> damageColours()
                "stress" -> stressColours()
                else -> emptyMap()
            },
            lineLegend = when (colours) {
                "damage" -> ColorLegend("permanent strain", "%", 0.0, FULL_SCALE_STRAIN * 100, DAMAGE_STOPS)
                "stress" -> ColorLegend("member stress", "MPa", -FULL_SCALE_STRESS / 1e6, FULL_SCALE_STRESS / 1e6, ColorRamp.SIGNED_STOPS)
                else -> null
            },
            meshes = BracedFrameDrawing.slabs(built.quake.frame) + built.groundMesh,
            visibleIds = hinges,
            sphereRadii = hinges.associateWith { HINGE_RADIUS },
            particleColors = hinges.associateWith { HINGE_COLOR },
            solidParticleColors = true,
            lights = BracedFrameDrawing.LIGHTS,
            skyColor = BracedFrameDrawing.SKY,
            options = listOf(
                SceneOption(STRENGTH_OPTION, STRENGTHS.keys.toList(), built.strength),
                SceneOption.toggle(WEAK_OPTION, built.weakStorey),
                SceneOption(FRAME_OPTION, FRAMES.keys.toList(), built.frameName),
                SceneOption(SHAKING_OPTION, SHAKINGS.keys.toList(), built.shakingName),
                SceneOption(COLOURS_OPTION, COLOUR_MODES, colours),
            ),
            readouts = listOf(
                if (local < Earthquake.QUAKE_START) SceneReadout(COUNTDOWN_READOUT, "s", Earthquake.QUAKE_START - local)
                else SceneReadout(TIME_READOUT, "s", local - Earthquake.QUAKE_START),
                SceneReadout(GROUND_READOUT, "g", quake.motion.acceleration(local).length() / particlesim.examples.STANDARD_GRAVITY),
                SceneReadout(DRIFT_READOUT, "m", quake.sideDrift(local)),
                SceneReadout(ROOF_READOUT, "m", quake.frame.roofHeight()),
                SceneReadout(DAMAGED_READOUT, "", damaged.toDouble()),
            ) + listOfNotNull(quake.frame.joints?.let { j ->
                val bends = quake.frame.bending
                val midHinges = bends?.let { b -> b.bends.indices.count { b.hasHinged(it) } } ?: 0
                SceneReadout(HINGES_READOUT, "", (j.joints.indices.count { quake.isJointDamaged(it) } + midHinges).toDouble(), note = "$midHinges mid-column, of ${j.joints.size} joints and ${bends?.bends?.size ?: 0} columns")
            }),
            registry = built.registry,
        )
    }

    companion object {
        const val STRENGTH_OPTION = "strength"
        val STRENGTHS = linkedMapOf("moderate" to Earthquake.MODERATE, "strong" to Earthquake.STRONG, "severe" to Earthquake.SEVERE)
        const val DEFAULT_STRENGTH = "severe"
        const val WEAK_OPTION = "weak ground storey"
        const val FRAME_OPTION = "frame"
        val FRAMES = linkedMapOf(
            "braced" to particlesim.examples.BracedFrame.Lateral.BRACED,
            "moment" to particlesim.examples.BracedFrame.Lateral.MOMENT,
            "concrete" to particlesim.examples.BracedFrame.Lateral.CONCRETE,
            "concrete, 1960s" to particlesim.examples.BracedFrame.Lateral.OLD_CONCRETE,
        )
        const val DEFAULT_FRAME = "braced"
        const val SHAKING_OPTION = "shaking"
        val SHAKINGS = linkedMapOf("three-way" to Earthquake.Record.SYNTHETIC, "x only" to Earthquake.Record.ONE_WAY, "El Centro 1940" to Earthquake.Record.EL_CENTRO)
        const val DEFAULT_SHAKING = "three-way"
        const val HINGES_READOUT = "plastic hinges"
        const val HINGE_RADIUS = 0.45
        val HINGE_COLOR = Color(0.9, 0.15, 0.1)
        const val COLOURS_OPTION = "colours"
        val COLOUR_MODES = listOf("damage", "stress", "paint")
        const val COUNTDOWN_READOUT = "shaking starts in"
        const val TIME_READOUT = "shaking for"
        const val GROUND_READOUT = "ground acceleration"
        const val DRIFT_READOUT = "roof sway"
        const val ROOF_READOUT = "roof height"
        const val DAMAGED_READOUT = "members damaged"
        /** Permanent strain drawn fully red: 2%, some ten times the strain steel yields at. */
        const val FULL_SCALE_STRAIN = 0.02
        const val FULL_SCALE_STRESS = 200e6
        /** Grey (undamaged), yellow, red - display values, like [ColorRamp.SIGNED_STOPS]. */
        val DAMAGE_STOPS = listOf(Color(0.62, 0.64, 0.68), Color(0.98, 0.8, 0.1), Color(0.86, 0.12, 0.1))
        /** From the side, looking along z, so the sway along x shows. */
        val CAMERA = CameraPose(position = Vector3(30.0, 22.0, 72.0), lookAt = Vector3(12.0, 15.0, 9.0))
    }
}
