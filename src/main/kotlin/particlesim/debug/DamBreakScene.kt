package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.DamBreak
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry

/**
 * §9.6 scene-library demo of [DamBreak]: a glass-fronted flume seen from the side, the water
 * held behind a gate for its first second, then surging along the floor, over the obstacle and
 * up the far wall. The water is drawn deep blue at rest, paling toward white the faster it moves.
 * The `obstacle` option puts the block in or takes it out; restart to run it again.
 *
 * The flume's floor, back wall, end walls and the gate are drawn as solid panels just outside
 * the colliders they stand for; the front (glass) side isn't drawn, so nothing hides the water.
 */
class DamBreakScene : DemoScene {
    private val dam = DamBreak()

    private val panel = 0.02
    private val l = DamBreak.FLUME_LENGTH
    private val w = DamBreak.FLUME_WIDTH
    private val wallHeight = 1.0
    private val floor = FixedBox(dam.store, Vector3(-panel, -panel, -w / 2 - panel), Vector3(l + panel, 0.0, w / 2), "flume floor")
    private val backSide = FixedBox(dam.store, Vector3(-panel, 0.0, -w / 2 - panel), Vector3(l + panel, wallHeight, -w / 2), "flume side")
    private val backEnd = FixedBox(dam.store, Vector3(-panel, 0.0, -w / 2), Vector3(0.0, wallHeight, w / 2), "back wall")
    private val farEnd = FixedBox(dam.store, Vector3(l, 0.0, -w / 2), Vector3(l + panel, wallHeight, w / 2), "far wall")
    private val gateBox = FixedBox(
        dam.store, Vector3(DamBreak.COLUMN_WIDTH, 0.0, -w / 2), Vector3(DamBreak.COLUMN_WIDTH + panel, wallHeight, w / 2), "gate",
    )
    private val obstacleBox = FixedBox(
        dam.store,
        Vector3(DamBreak.OBSTACLE_X - DamBreak.OBSTACLE_LENGTH / 2, 0.0, -w / 2),
        Vector3(DamBreak.OBSTACLE_X + DamBreak.OBSTACLE_LENGTH / 2, DamBreak.OBSTACLE_HEIGHT, w / 2),
        "obstacle",
    )
    private val flumeMeshes = listOf(floor, backSide, backEnd, farEnd).map { craneMesh(it.surface, FLUME_COLOR) }
    private val gateMesh = craneMesh(gateBox.surface, GATE_COLOR)
    private val obstacleMesh = craneMesh(obstacleBox.surface, OBSTACLE_COLOR)

    private val waterRadii = dam.ids.associateWith { DamBreak.SPACING / 2 }
    private val registry = SceneRegistry.build(forces = dam.forces, groups = dam.groups)

    override val dt = dam.dt
    override val store: ParticleStore = dam.store

    private val allIds = dam.store.liveIds()

    /** The water and the panels' corners (meshes need their vertices sent); only the water is
     * drawn as dots ([SceneFrame.visibleIds]). */
    override fun ids(): List<Int> = allIds

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (applyEditableFieldMessage(message, dam.forces, emptyList(), dam.store, t)) return
        when (message) {
            is SceneControlMessage.SetSceneOption -> if (message.name == OBSTACLE_OPTION && message.choice in SceneOption.ON_OFF) {
                dam.obstacleIn = message.choice == "on"
            }
            else -> {}
        }
    }

    override fun step(t: Double) = dam.step(t)

    override fun frame(t: Double): SceneFrame = SceneFrame(
        camera = CAMERA,
        sphereRadii = waterRadii,
        particleColors = dam.ids.associateWith { waterColor(dam.store.velocity(it).length()) },
        solidParticleColors = true,
        meshes = flumeMeshes + (if (dam.released) emptyList() else listOf(gateMesh)) + (if (dam.obstacleIn) listOf(obstacleMesh) else emptyList()),
        visibleIds = dam.ids.toSet(),
        options = listOf(SceneOption.toggle(OBSTACLE_OPTION, dam.obstacleIn)),
        readouts = listOf(
            SceneReadout(if (dam.released) SINCE_RELEASE_READOUT else GATE_READOUT, "s", kotlin.math.abs(t - dam.releaseTime)),
            SceneReadout(FRONT_READOUT, "m", dam.front()),
        ),
        skyColor = SKY,
        registry = registry,
    )

    companion object {
        const val OBSTACLE_OPTION = "obstacle"
        const val GATE_READOUT = "gate opens in"
        const val SINCE_RELEASE_READOUT = "since the gate opened"
        const val FRONT_READOUT = "front"
        /** Speed at which the water is drawn palest, m/s. */
        const val PALE_SPEED = 3.0

        val DEEP = Color(0.05, 0.25, 0.65)
        val PALE = Color(0.85, 0.93, 1.0)
        val FLUME_COLOR = Color(0.55, 0.57, 0.6)
        val GATE_COLOR = Color(0.75, 0.35, 0.15)
        val OBSTACLE_COLOR = Color(0.35, 0.33, 0.3)
        val SKY = Color(0.82, 0.86, 0.9)
        val CAMERA = CameraPose(position = Vector3(1.0, 1.1, 2.6), lookAt = Vector3(1.0, 0.3, 0.0))

        /** Deep blue at rest, toward white at [PALE_SPEED] and faster. */
        fun waterColor(speed: Double): Color {
            val f = (speed / PALE_SPEED).coerceIn(0.0, 1.0)
            return Color(DEEP.r + (PALE.r - DEEP.r) * f, DEEP.g + (PALE.g - DEEP.g) * f, DEEP.b + (PALE.b - DEEP.b) * f)
        }
    }
}
