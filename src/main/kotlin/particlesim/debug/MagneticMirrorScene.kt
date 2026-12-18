package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.MagneticMirror
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.ConnectionShape
import particlesim.render.ConnectionStyle
import particlesim.render.Light
import particlesim.render.Material
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * §9.6 scene-library demo of [MagneticMirror]: a cloud of 1 keV protons let go between two copper
 * coils, in slow motion. Trails show each one spiralling round the field lines (drawn faint blue)
 * and bouncing back before the coils; those moving too nearly along the axis - in the loss cone -
 * shoot out through the ends and are gone.
 *
 * Options, each starting again: `mirror` (deep: coils 1.2 m apart, mirror ratio about 5.7, so
 * about 9% escape; shallow: 0.6 m apart, ratio about 1.5, about 41%), and `electric field` (a
 * field across the bottle: the trapped cloud drifts sideways at E/B), `space charge` (the protons
 * repel each other: the cloud spreads, turns faster round the axis and pushes more out of the ends)
 * and `collisions` (Coulomb scattering, sped up: the bottle keeps leaking; on to begin with), and
 * `protons` (300, 1000 or 3000: the same cloud split finer; with space charge on, the viewer
 * keeps up with 1000 at 1 µs/s, and falls behind with 3000).
 * `speed` (live): how many microseconds pass each second. Readouts: time, protons trapped, escaped, and the loss cone's
 * prediction.
 */
class MagneticMirrorScene : DemoScene {
    private inner class Built(
        val mirrorName: String,
        val electric: Boolean = false,
        val spaceCharge: Boolean = false,
        val collisions: Boolean = false,
        val protonsName: String = DEFAULT_PROTONS,
    ) {
        val mirror = MagneticMirror(
            protons = PROTONS.getValue(protonsName),
            spacing = MIRRORS.getValue(mirrorName), electricField = electric,
            spaceCharge = spaceCharge, collisions = collisions,
        )
        val store get() = mirror.store
        val coilLinks: List<Pair<Int, Int>> = mirror.coils.flatMap { coil ->
            val ring = (0 until COIL_SEGMENTS).map { k ->
                val a = 2 * PI * k / COIL_SEGMENTS
                mirror.store.create(position = Vector3(coil.radius * cos(a), coil.radius * sin(a), coil.z))
            }
            ring.indices.map { ring[it] to ring[(it + 1) % ring.size] }
        }
        val fieldLines: List<Pair<Int, Int>> = traceFieldLines()
        val registry = SceneRegistry.build(forces = mirror.forces, groups = mirror.groups, lights = LIGHTS)
        var clock = 0.0

        /** Field lines through a ring of points round the middle, followed both ways to the ends. */
        private fun traceFieldLines(): List<Pair<Int, Int>> {
            val links = ArrayList<Pair<Int, Int>>()
            for (r0 in FIELD_LINE_RADII) for (k in 0 until FIELD_LINE_AZIMUTHS) {
                val a = 2 * PI * k / FIELD_LINE_AZIMUTHS
                val start = Vector3(r0 * cos(a), r0 * sin(a), 0.0)
                for (dir in listOf(1.0, -1.0)) {
                    var p = start
                    var prev = mirror.store.create(position = p)
                    while (abs(p.z) < MagneticMirror.ESCAPE_Z && hypot(p.x, p.y) < 0.8) {
                        repeat(4) {
                            val b = mirror.field(p)
                            p += b * (dir * FIELD_LINE_STEP / 4 / b.length())
                        }
                        val id = mirror.store.create(position = p)
                        links += prev to id
                        prev = id
                    }
                }
            }
            return links
        }
    }

    private var built = Built(DEFAULT_MIRROR, collisions = true)
    private var speed = DEFAULT_SPEED

    override val dt = FRAME_DT
    override val store: ParticleStore get() = built.store

    override fun ids(): List<Int> = built.store.liveIds()

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (applyEditableFieldMessage(message, built.mirror.forces, emptyList(), built.store, t)) return
        if (message is SceneControlMessage.SetSceneOption) when (message.name) {
            MIRROR_OPTION -> if (message.choice in MIRRORS) built = built.copy(mirrorName = message.choice)
            ELECTRIC_OPTION -> if (message.choice in SceneOption.ON_OFF) built = built.copy(electric = message.choice == "on")
            SPACE_CHARGE_OPTION -> if (message.choice in SceneOption.ON_OFF) built = built.copy(spaceCharge = message.choice == "on")
            COLLISIONS_OPTION -> if (message.choice in SceneOption.ON_OFF) built = built.copy(collisions = message.choice == "on")
            PROTONS_OPTION -> if (message.choice in PROTONS) built = built.copy(protonsName = message.choice)
            SPEED_OPTION -> if (message.choice in SPEEDS) speed = message.choice
        }
    }

    private fun Built.copy(
        mirrorName: String = this.mirrorName, electric: Boolean = this.electric,
        spaceCharge: Boolean = this.spaceCharge, collisions: Boolean = this.collisions,
        protonsName: String = this.protonsName,
    ) = Built(mirrorName, electric, spaceCharge, collisions, protonsName)

    /** Each viewer step runs as many of the bottle's 1 ns steps as [speed] asks. */
    override fun step(t: Double) {
        repeat(stepsPerFrame()) {
            built.mirror.step(built.clock)
            built.clock += MagneticMirror.DT
        }
    }

    internal fun stepsPerFrame(): Int = Math.round(SPEEDS.getValue(speed) * 1e-6 * FRAME_DT / MagneticMirror.DT).toInt()

    override fun frame(t: Double): SceneFrame {
        val b = built
        val mirror = b.mirror
        val protons = mirror.groups.membersOf(MagneticMirror.PROTON_GROUP)
        val links = b.coilLinks + b.fieldLines
        return SceneFrame(
            camera = CAMERA,
            connections = links,
            connectionStyles = b.coilLinks.associateWith { COIL_STYLE } + b.fieldLines.associateWith { FIELD_STYLE },
            visibleIds = protons,
            sphereRadii = protons.associateWith { PROTON_RADIUS },
            particleColors = protons.associateWith { PROTON },
            trailSeconds = TRAIL_SECONDS,
            lights = LIGHTS,
            skyColor = SKY,
            options = listOf(
                SceneOption(MIRROR_OPTION, MIRRORS.keys.toList(), b.mirrorName),
                SceneOption.toggle(ELECTRIC_OPTION, b.electric),
                SceneOption.toggle(SPACE_CHARGE_OPTION, b.spaceCharge),
                SceneOption.toggle(COLLISIONS_OPTION, b.collisions),
                SceneOption(PROTONS_OPTION, PROTONS.keys.toList(), b.protonsName),
                SceneOption(SPEED_OPTION, SPEEDS.keys.toList(), speed),
            ),
            readouts = listOf(
                SceneReadout(TIME_READOUT, "µs", b.clock * 1e6),
                SceneReadout(TRAPPED_READOUT, "", mirror.trapped().toDouble(), note = "of ${mirror.protons}"),
                SceneReadout(ESCAPED_READOUT, "%", 100.0 * mirror.escaped / mirror.protons),
                SceneReadout(LOSS_CONE_READOUT, "%", 100 * mirror.lossConeFraction, note = "1 - cos θc, mirror ratio ${"%.1f".format(mirror.mirrorRatio)}"),
            ),
            registry = b.registry,
        )
    }

    companion object {
        const val MIRROR_OPTION = "mirror"
        val MIRRORS = linkedMapOf("deep" to MagneticMirror.WIDE, "shallow" to MagneticMirror.NARROW)
        const val DEFAULT_MIRROR = "deep"
        const val ELECTRIC_OPTION = "electric field"
        const val SPACE_CHARGE_OPTION = "space charge"
        const val COLLISIONS_OPTION = "collisions"
        const val SPEED_OPTION = "speed"
        const val PROTONS_OPTION = "protons"
        /** How many protons the cloud is split into - the same charge however many. */
        val PROTONS = linkedMapOf("300" to MagneticMirror.DEFAULT_PROTONS, "1000" to 1000, "3000" to 3000)
        const val DEFAULT_PROTONS = "300"
        /** Microseconds of the bottle a second. */
        val SPEEDS = linkedMapOf("1 µs/s" to 1.0, "3 µs/s" to 3.0, "10 µs/s" to 10.0)
        const val DEFAULT_SPEED = "3 µs/s"
        const val TIME_READOUT = "time"
        const val TRAPPED_READOUT = "trapped"
        const val ESCAPED_READOUT = "escaped"
        const val LOSS_CONE_READOUT = "loss cone predicts"

        const val FRAME_DT = 1.0 / 120
        const val COIL_SEGMENTS = 48
        val FIELD_LINE_RADII = listOf(0.04, 0.09)
        const val FIELD_LINE_AZIMUTHS = 6
        const val FIELD_LINE_STEP = 0.04
        const val PROTON_RADIUS = 0.006
        const val TRAIL_SECONDS = 0.5
        val PROTON = Color(1.0, 0.55, 0.15)
        val SKY = Color(0.03, 0.04, 0.07)
        private val COIL_STYLE = ConnectionStyle("coil", ConnectionShape.CYLINDER, radius = 0.03, material = Material(color = Color(0.85, 0.45, 0.25), roughness = 0.35))
        private val FIELD_STYLE = ConnectionStyle("field line", ConnectionShape.LINE, material = Material(color = Color(0.3, 0.45, 0.9)))
        val LIGHTS = listOf(
            Light.Ambient(color = Color(0.8, 0.85, 1.0), intensity = 0.5, name = "lab light"),
            Light.Directional(position = Vector3(2.0, 3.0, 2.0), intensity = 0.9, name = "lamp"),
        )
        val CAMERA = CameraPose(position = Vector3(1.5, 0.7, 1.5), lookAt = Vector3(0.0, 0.0, 0.0))
    }
}
