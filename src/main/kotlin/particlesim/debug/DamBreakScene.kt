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
 *
 * Options: `particles` (about 800, 1600, 3200 or 6400 - more is finer water, and slower: 3200 runs
 * at about a sixth of real time) starts the dam break again with that many; `obstacle` puts the
 * block in or takes it out at any time.
 *
 * The flume's floor, back wall, end walls and the gate are drawn as solid panels just outside
 * the colliders they stand for; the front (glass) side isn't drawn, so nothing hides the water.
 */
class DamBreakScene : DemoScene {
    /** One dam break and the panels drawn on its store; a new particle count builds a new one. */
    private inner class Built(val particles: Int, obstacle: Boolean) {
        val dam = DamBreak(particleCount = particles, obstacle = obstacle)
        private val panel = 0.02
        private val l = DamBreak.FLUME_LENGTH
        private val w = DamBreak.FLUME_WIDTH
        private val wallHeight = 1.0
        private val flume = listOf(
            FixedBox(dam.store, Vector3(-panel, -panel, -w / 2 - panel), Vector3(l + panel, 0.0, w / 2), "flume floor"),
            FixedBox(dam.store, Vector3(-panel, 0.0, -w / 2 - panel), Vector3(l + panel, wallHeight, -w / 2), "flume side"),
            FixedBox(dam.store, Vector3(-panel, 0.0, -w / 2), Vector3(0.0, wallHeight, w / 2), "back wall"),
            FixedBox(dam.store, Vector3(l, 0.0, -w / 2), Vector3(l + panel, wallHeight, w / 2), "far wall"),
        )
        private val gateBox = FixedBox(
            dam.store, Vector3(DamBreak.COLUMN_WIDTH, 0.0, -w / 2), Vector3(DamBreak.COLUMN_WIDTH + panel, wallHeight, w / 2), "gate",
        )
        private val obstacleBox = FixedBox(
            dam.store,
            Vector3(DamBreak.OBSTACLE_X - DamBreak.OBSTACLE_LENGTH / 2, 0.0, -w / 2),
            Vector3(DamBreak.OBSTACLE_X + DamBreak.OBSTACLE_LENGTH / 2, DamBreak.OBSTACLE_HEIGHT, w / 2),
            "obstacle",
        )
        val flumeMeshes = flume.map { craneMesh(it.surface, FLUME_COLOR) }
        val gateMesh = craneMesh(gateBox.surface, GATE_COLOR)
        val obstacleMesh = craneMesh(obstacleBox.surface, OBSTACLE_COLOR)
        val waterRadii = dam.ids.associateWith { dam.spacing / 2 }
        val waterIds = dam.ids.toSet()
        val registry = SceneRegistry.build(forces = dam.forces, groups = dam.groups)
        /** The water and the panels' corners (meshes need their vertices sent); only the water
         * is drawn as dots ([SceneFrame.visibleIds]). */
        val allIds = dam.store.liveIds()
    }

    private var built = Built(DEFAULT_PARTICLES, obstacle = true)
    private var startT = 0.0

    /** The current dam break's own step (finer for 6400 particles); the server reads it each frame. */
    override val dt: Double get() = built.dam.dt
    override val store: ParticleStore get() = built.dam.store

    override fun ids(): List<Int> = built.allIds

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (applyEditableFieldMessage(message, built.dam.forces, emptyList(), built.dam.store, t)) return
        when (message) {
            is SceneControlMessage.SetSceneOption -> when (message.name) {
                OBSTACLE_OPTION -> if (message.choice in SceneOption.ON_OFF) built.dam.obstacleIn = message.choice == "on"
                PARTICLES_OPTION -> message.choice.toIntOrNull()?.takeIf { it in PARTICLE_COUNTS }?.let {
                    built = Built(it, built.dam.obstacleIn)
                    startT = t
                }
            }
            else -> {}
        }
    }

    /** The dam break runs on its own clock, from when this particle count started it. */
    override fun step(t: Double) = built.dam.step(t - startT)

    override fun frame(t: Double): SceneFrame {
        val dam = built.dam
        val local = t - startT
        return SceneFrame(
            camera = CAMERA,
            sphereRadii = built.waterRadii,
            particleColors = dam.ids.associateWith { waterColor(dam.store.velocity(it).length()) },
            solidParticleColors = true,
            meshes = built.flumeMeshes + (if (dam.released) emptyList() else listOf(built.gateMesh)) +
                (if (dam.obstacleIn) listOf(built.obstacleMesh) else emptyList()),
            visibleIds = built.waterIds,
            options = listOf(
                SceneOption(PARTICLES_OPTION, PARTICLE_COUNTS.map { it.toString() }, built.particles.toString()),
                SceneOption.toggle(OBSTACLE_OPTION, dam.obstacleIn),
            ),
            readouts = listOf(
                SceneReadout(if (dam.released) SINCE_RELEASE_READOUT else GATE_READOUT, "s", kotlin.math.abs(local - dam.releaseTime)),
                SceneReadout(FRONT_READOUT, "m", dam.front()),
                SceneReadout(PARTICLES_READOUT, "", dam.ids.size.toDouble()),
            ),
            skyColor = SKY,
            registry = built.registry,
        )
    }

    companion object {
        const val OBSTACLE_OPTION = "obstacle"
        const val PARTICLES_OPTION = "particles"
        val PARTICLE_COUNTS = listOf(800, 1600, 3200, 6400)
        const val DEFAULT_PARTICLES = DamBreak.DEFAULT_PARTICLES
        const val GATE_READOUT = "gate opens in"
        const val SINCE_RELEASE_READOUT = "since the gate opened"
        const val FRONT_READOUT = "front"
        const val PARTICLES_READOUT = "water particles"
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
