package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.MolecularDynamics
import particlesim.examples.MolecularDynamics.Phase
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.ConnectionShape
import particlesim.render.ConnectionStyle
import particlesim.render.Light
import particlesim.render.Material
import particlesim.render.SceneControl
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry

/**
 * §9.6 scene-library demo of [MolecularDynamics]: a cluster of 381 argon atoms in a heat bath,
 * in a box (drawn faint) whose faces wrap round to the opposite ones. Atoms are coloured by phase:
 * crystal pale blue, liquid amber, vapour red.
 *
 * Control (live): `temperature`, 10 to 250 K, the heat bath's. It starts at 36 K, a crystal. From
 * about 50 K its surface melts, and by 60 K it's a droplet; a cluster this small melts well below
 * bulk argon's 84 K. Above about 90 K it boils away, and at 120 K it's all vapour in a couple of
 * hundred picoseconds. Cooled again, the vapour condenses on whatever droplet is left.
 * Options: `heat bath` (live: off, the atoms keep their own energy - the total stays put while
 * the temperature wanders as the phases trade energy), and `speed` (picoseconds a second).
 * Readouts: time, the atoms' temperature, how many are crystal, liquid and vapour, their
 * total energy (per atom, in kelvin as `E/Nk`), and the pressure in the box (the virial's,
 * averaged over the last 21 ps) - with a droplet in it, its vapour's pressure.
 */
class MolecularDynamicsScene : DemoScene {
    private var md = MolecularDynamics(temperature = START_K / MolecularDynamics.EPSILON_K)
    private var speed = DEFAULT_SPEED
    private var heatBath = true
    private val corners: List<Int>
    private val edges: List<Pair<Int, Int>>
    private val registry = SceneRegistry.build(forces = md.forces, groups = md.groups, lights = LIGHTS)

    init {
        // The box's twelve edges, between its corners (not atoms: in no group, so nothing acts on them).
        val lo = md.box.min; val e = md.boxEdge
        corners = (0 until 8).map { k ->
            md.store.create(position = lo + Vector3(if (k and 1 != 0) e else 0.0, if (k and 2 != 0) e else 0.0, if (k and 4 != 0) e else 0.0))
        }
        edges = (0 until 8).flatMap { k -> listOf(1, 2, 4).filter { k and it == 0 }.map { corners[k] to corners[k or it] } }
    }

    override val dt = FRAME_DT
    override val store: ParticleStore get() = md.store
    override fun ids(): List<Int> = md.store.liveIds()

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (applyEditableFieldMessage(message, md.forces, emptyList(), md.store, t)) {
            heatBath = md.heatBath.damping > 0
            return
        }
        when (message) {
            is SceneControlMessage.SetSceneControl ->
                if (message.name == TEMPERATURE_CONTROL) md.heatBath.temperature = message.value.coerceIn(MIN_K, MAX_K) / MolecularDynamics.EPSILON_K
            is SceneControlMessage.SetSceneOption -> when (message.name) {
                HEAT_BATH_OPTION -> if (message.choice in SceneOption.ON_OFF) {
                    heatBath = message.choice == "on"
                    md.heatBath.damping = if (heatBath) MolecularDynamics.DAMPING else 0.0
                }
                SPEED_OPTION -> if (message.choice in SPEEDS) speed = message.choice
            }
            else -> {}
        }
    }

    override fun step(t: Double) {
        repeat(stepsPerFrame()) { md.step() }
    }

    internal fun stepsPerFrame(): Int =
        Math.round(SPEEDS.getValue(speed) / MolecularDynamics.TAU_PS * FRAME_DT / MolecularDynamics.DT).toInt()

    /** Each atom's phase, worked out once a [PHASE_EVERY] frames (it needs the neighbours found again). */
    private var phases: List<Phase> = List(md.ids.size) { Phase.SOLID }
    private var frames = 0

    override fun frame(t: Double): SceneFrame {
        if (frames++ % PHASE_EVERY == 0) phases = md.phases()
        val atoms = md.ids
        val k = MolecularDynamics.EPSILON_K
        return SceneFrame(
            camera = CAMERA,
            connections = edges,
            connectionStyles = edges.associateWith { BOX_STYLE },
            visibleIds = atoms.toSet(),
            sphereRadii = atoms.associateWith { ATOM_RADIUS },
            particleColors = atoms.withIndex().associate { (i, id) -> id to COLORS.getValue(phases[i]) },
            solidParticleColors = true,
            lights = LIGHTS,
            skyColor = SKY,
            controls = listOf(SceneControl(TEMPERATURE_CONTROL, "K", MIN_K, MAX_K, md.heatBath.temperature * k)),
            options = listOf(
                SceneOption.toggle(HEAT_BATH_OPTION, heatBath),
                SceneOption(SPEED_OPTION, SPEEDS.keys.toList(), speed),
            ),
            readouts = listOf(
                SceneReadout(TIME_READOUT, "ps", md.time * MolecularDynamics.TAU_PS),
                SceneReadout(TEMPERATURE_READOUT, "K", md.temperature() * k, note = "heat bath: %.0f K".format(md.heatBath.temperature * k)),
                SceneReadout(CRYSTAL_READOUT, "", phases.count { it == Phase.SOLID }.toDouble(), note = "of ${atoms.size}"),
                SceneReadout(LIQUID_READOUT, "", phases.count { it == Phase.LIQUID }.toDouble()),
                SceneReadout(VAPOUR_READOUT, "", phases.count { it == Phase.VAPOUR }.toDouble()),
                SceneReadout(ENERGY_READOUT, "K", md.totalEnergy() / atoms.size * k, note = "E / Nk: steady with the heat bath off"),
                SceneReadout(PRESSURE_READOUT, "bar", md.averagePressure() * MolecularDynamics.PRESSURE_BAR,
                    note = "the box's, by the virial, over the last %.0f ps: the vapour's".format(MolecularDynamics.PRESSURE_WINDOW * MolecularDynamics.TAU_PS)),
            ),
            registry = registry,
        )
    }

    companion object {
        const val TEMPERATURE_CONTROL = "temperature"
        const val START_K = 36.0
        const val MIN_K = 10.0
        const val MAX_K = 250.0
        const val HEAT_BATH_OPTION = "heat bath"
        const val SPEED_OPTION = "speed"
        /** Picoseconds of the atoms' time a second. */
        val SPEEDS = linkedMapOf("6 ps/s" to 6.0, "13 ps/s" to 13.0, "26 ps/s" to 26.0)
        const val DEFAULT_SPEED = "13 ps/s"
        const val TIME_READOUT = "time"
        const val TEMPERATURE_READOUT = "temperature"
        const val CRYSTAL_READOUT = "crystal"
        const val LIQUID_READOUT = "liquid"
        const val VAPOUR_READOUT = "vapour"
        const val ENERGY_READOUT = "energy"
        const val PRESSURE_READOUT = "pressure"
        const val PHASE_EVERY = 6

        const val FRAME_DT = 1.0 / 60
        const val ATOM_RADIUS = 0.5
        val COLORS = mapOf(
            Phase.SOLID to Color(0.65, 0.8, 1.0),
            Phase.LIQUID to Color(1.0, 0.7, 0.25),
            Phase.VAPOUR to Color(1.0, 0.3, 0.25),
        )
        val SKY = Color(0.03, 0.03, 0.05)
        private val BOX_STYLE = ConnectionStyle("box", ConnectionShape.LINE, material = Material(color = Color(0.35, 0.4, 0.5)))
        val LIGHTS = listOf(
            Light.Ambient(color = Color(0.9, 0.9, 1.0), intensity = 0.45, name = "ambient"),
            Light.Directional(position = Vector3(20.0, 30.0, 25.0), intensity = 1.0, name = "lamp"),
        )
        val CAMERA = CameraPose(position = Vector3(20.0, 13.0, 26.0), lookAt = Vector3(0.0, 0.0, 0.0))
    }
}
