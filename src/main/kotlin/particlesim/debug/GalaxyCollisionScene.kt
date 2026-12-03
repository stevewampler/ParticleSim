package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.GalaxyCollision
import particlesim.physics.Integrator
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry
import kotlin.math.cos
import kotlin.math.sin

/**
 * §9.6 scene-library demo of [GalaxyCollision]: two disc galaxies of 1500 stars each swinging
 * past each other, the first one's stars blue-white, the second's warm yellow, their cores
 * bright. The `encounter` option (prograde / retrograde) starts the passage again with the first
 * disc turning the other way - prograde tears out long tails, retrograde hardly any. The camera
 * circles slowly and draws back as the galaxies separate.
 */
class GalaxyCollisionScene : DemoScene {
    private val galaxy = GalaxyCollision()
    private val integrator = Integrator()
    private val ids = listOf(galaxy.coreA, galaxy.coreB) + galaxy.starsA + galaxy.starsB
    /** When the current passage started - an option change starts it again. */
    private var startT = 0.0

    private val sphereRadii = mapOf(galaxy.coreA to CORE_RADIUS, galaxy.coreB to CORE_RADIUS) +
        galaxy.starsA.associateWith { STAR_RADIUS } + galaxy.starsB.associateWith { STAR_RADIUS }
    private val particleColors = mapOf(galaxy.coreA to CORE_A_COLOR, galaxy.coreB to CORE_B_COLOR) +
        galaxy.starsA.associateWith { STAR_A_COLOR } + galaxy.starsB.associateWith { STAR_B_COLOR }
    private val registry = SceneRegistry.build(forces = galaxy.forces, groups = galaxy.groups)

    override val dt = GalaxyCollision.DT
    override val store: ParticleStore = galaxy.store

    override fun ids(): List<Int> = ids

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (applyEditableFieldMessage(message, galaxy.forces, emptyList(), galaxy.store, t)) return
        when (message) {
            is SceneControlMessage.SetGroupEnabled -> galaxy.groups.setEnabled(message.name, message.enabled)
            is SceneControlMessage.SetSceneOption -> if (message.name == ENCOUNTER_OPTION) {
                val spin = ENCOUNTERS[message.choice] ?: return
                galaxy.reset(spin)
                startT = t
            }
            else -> {}
        }
    }

    override fun step(t: Double) {
        integrator.step(galaxy.store, galaxy.groups, galaxy.forces, emptyList(), t, dt)
    }

    override fun frame(t: Double): SceneFrame {
        val elapsed = t - startT
        val separation = galaxy.coreSeparation()
        // Far enough back to hold both galaxies and their tails as they draw apart.
        val distance = maxOf(MIN_CAMERA_DISTANCE, 1.3 * separation + 30.0)
        val angle = CAMERA_TURN_RATE * elapsed
        val centre = (galaxy.store.position(galaxy.coreA) + galaxy.store.position(galaxy.coreB)) * 0.5
        val camera = CameraPose(
            position = centre + Vector3(sin(angle), CAMERA_ELEVATION, cos(angle)).normalized() * distance,
            lookAt = centre,
        )
        return SceneFrame(
            camera = camera,
            sphereRadii = sphereRadii,
            particleColors = particleColors,
            skyColor = SKY,
            trailSeconds = TRAIL_SECONDS,
            options = listOf(SceneOption(ENCOUNTER_OPTION, ENCOUNTERS.keys.toList(), ENCOUNTERS.entries.first { it.value == galaxy.spin }.key)),
            readouts = listOf(
                SceneReadout(TIME_READOUT, "s", elapsed),
                SceneReadout(SEPARATION_READOUT, "", separation),
            ),
            registry = registry,
        )
    }

    companion object {
        const val ENCOUNTER_OPTION = "encounter"
        val ENCOUNTERS = linkedMapOf("prograde" to GalaxyCollision.Spin.PROGRADE, "retrograde" to GalaxyCollision.Spin.RETROGRADE)
        const val TIME_READOUT = "time"
        const val SEPARATION_READOUT = "core separation"

        const val STAR_RADIUS = 0.25
        const val CORE_RADIUS = 0.6
        val STAR_A_COLOR = Color(0.55, 0.7, 1.0)
        val STAR_B_COLOR = Color(1.0, 0.78, 0.45)
        val CORE_A_COLOR = Color(0.85, 0.92, 1.0)
        val CORE_B_COLOR = Color(1.0, 0.92, 0.75)
        val SKY = Color(0.01, 0.01, 0.025)
        const val TRAIL_SECONDS = 0.25

        const val MIN_CAMERA_DISTANCE = 90.0
        /** Height over horizontal distance of the camera's direction from the centre. */
        const val CAMERA_ELEVATION = 0.8
        /** Radians a second the camera circles. */
        const val CAMERA_TURN_RATE = 0.03
    }
}
