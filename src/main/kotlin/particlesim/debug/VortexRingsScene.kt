package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.VortexRings
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.ConnectionShape
import particlesim.render.ConnectionStyle
import particlesim.render.Light
import particlesim.render.Material
import particlesim.render.Puff
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry

/**
 * §9.6 scene-library demo of [VortexRings]: smoke rings in still air, the smoke drawn as soft puffs
 * carried by the flow, the vortex particles that make the flow hidden to begin with (show them
 * from their group's panel). The camera follows the rings, from behind and to one side. Smoke
 * just outside a ring's core is left behind as a faint wake.
 *
 * Options, each starting again: `rings` - `one` travelling steadily at Kelvin's speed, `leapfrog`
 * (two on one axis passing through each other in turn), or `wall` (one heading for a wall, drawn
 * as a frame, where it slows and spreads) - and `speed` (live: real time or slower).
 * Readouts: time, the rings' speed and Kelvin's prediction for one alone, and each ring's radius.
 */
class VortexRingsScene : DemoScene {
    private inner class Built(val setupName: String) {
        val rings = VortexRings(SETUPS.getValue(setupName))
        val wallLinks: List<Pair<Int, Int>> = if (rings.setup != VortexRings.Setup.WALL) emptyList() else {
            val x = VortexRings.WALL_X; val h = WALL_HALF
            val corners = listOf(Vector3(x, -h, -h), Vector3(x, h, -h), Vector3(x, h, h), Vector3(x, -h, h)).map { rings.store.create(position = it) }
            corners.indices.map { corners[it] to corners[(it + 1) % 4] }
        }
        val registry = SceneRegistry.build(groups = rings.groups, lights = LIGHTS)
        var lastX = DoubleArray(rings.rings.size) { rings.centre(it).x }
        var lastT = 0.0
        var speeds = DoubleArray(rings.rings.size)
        /** Where the camera's looking along the axis: following the rings, eased. */
        var followX = (0 until rings.rings.size).sumOf { rings.centre(it).x } / rings.rings.size
    }

    private var built = Built(DEFAULT_SETUP)
    private var speed = DEFAULT_SPEED
    private var owed = 0.0

    override val dt = FRAME_DT
    override val store: ParticleStore get() = built.rings.store
    override fun ids(): List<Int> = built.rings.store.liveIds()

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (message is SceneControlMessage.SetSceneOption) when (message.name) {
            RINGS_OPTION -> if (message.choice in SETUPS) built = Built(message.choice)
            SPEED_OPTION -> if (message.choice in SPEEDS) speed = message.choice
        }
    }

    override fun step(t: Double) {
        owed += SPEEDS.getValue(speed) * FRAME_DT
        while (owed >= VortexRings.DT * 0.999) { built.rings.step(); owed -= VortexRings.DT }
    }

    override fun frame(t: Double): SceneFrame {
        val b = built
        val r = b.rings
        // The rings' speeds, over the last half second.
        if (r.time - b.lastT >= 0.5) {
            b.speeds = DoubleArray(r.rings.size) { (r.centre(it).x - b.lastX[it]) / (r.time - b.lastT) }
            b.lastX = DoubleArray(r.rings.size) { r.centre(it).x }; b.lastT = r.time
        }
        val target = r.rings.indices.sumOf { r.centre(it).x } / r.rings.size
        b.followX += (target - b.followX) * FOLLOW
        val smoke = r.groups.membersOf(VortexRings.SMOKE)
        val vortices = r.groups.membersOf(VortexRings.VORTICES)
        return SceneFrame(
            camera = CameraPose(position = CAMERA_OFFSET + Vector3(b.followX, 0.0, 0.0), lookAt = Vector3(b.followX + LOOK_AHEAD, 0.0, 0.0)),
            connections = b.wallLinks,
            connectionStyles = b.wallLinks.associateWith { WALL_STYLE },
            visibleIds = vortices.toSet(),
            hiddenByDefaultGroups = setOf(VortexRings.VORTICES),
            sphereRadii = vortices.associateWith { VORTEX_RADIUS },
            particleColors = vortices.associateWith { VORTEX_COLOR },
            puffs = smoke.associateWith { SMOKE_PUFF },
            lights = LIGHTS,
            skyColor = SKY,
            options = listOf(
                SceneOption(RINGS_OPTION, SETUPS.keys.toList(), b.setupName),
                SceneOption(SPEED_OPTION, SPEEDS.keys.toList(), speed),
            ),
            readouts = listOf(
                SceneReadout(TIME_READOUT, "s", r.time),
                SceneReadout(SPEED_READOUT, "m/s", b.speeds.average(), note = "Kelvin's, for one alone: %.3f".format(VortexRings.KELVIN_SPEED)),
            ) + r.rings.indices.map { SceneReadout(if (r.rings.size == 1) RADIUS_READOUT else "$RADIUS_READOUT ${it + 1}", "m", r.radius(it)) },
            registry = b.registry,
        )
    }

    companion object {
        const val RINGS_OPTION = "rings"
        val SETUPS = linkedMapOf("one" to VortexRings.Setup.ONE, "leapfrog" to VortexRings.Setup.LEAPFROG, "wall" to VortexRings.Setup.WALL)
        const val DEFAULT_SETUP = "leapfrog"
        const val SPEED_OPTION = "speed"
        val SPEEDS = linkedMapOf("real time" to 1.0, "half speed" to 0.5)
        const val DEFAULT_SPEED = "real time"
        const val TIME_READOUT = "time"
        const val SPEED_READOUT = "ring speed"
        const val RADIUS_READOUT = "radius"

        const val FRAME_DT = 1.0 / 60
        const val WALL_HALF = 2.5
        const val VORTEX_RADIUS = 0.008
        val VORTEX_COLOR = Color(0.3, 0.7, 1.0)
        val SMOKE_PUFF = Puff(0.035, 0.12, Color(0.85, 0.85, 0.88))
        val SKY = Color(0.06, 0.07, 0.1)
        private val WALL_STYLE = ConnectionStyle("wall", ConnectionShape.LINE, material = Material(color = Color(0.6, 0.6, 0.7)))
        val LIGHTS = listOf(
            Light.Ambient(color = Color(1.0, 1.0, 1.0), intensity = 0.6, name = "ambient"),
            Light.Directional(position = Vector3(1.0, 3.0, 2.0), intensity = 0.8, name = "lamp"),
        )
        /** The camera, behind and to one side of the rings, following them along their axis. */
        val CAMERA_OFFSET = Vector3(-1.6, 0.7, 2.0)
        const val LOOK_AHEAD = 0.4
        /** How much of the way to the rings the camera goes each frame. */
        const val FOLLOW = 0.05
    }
}
