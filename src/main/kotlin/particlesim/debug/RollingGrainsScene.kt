package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.RollingGrains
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
import kotlin.math.cos
import kotlin.math.sin

/**
 * §9.6 scene-library demo of [RollingGrains]: sand poured onto a round table builds a heap.
 * Option `grains`, starting again: `sliding` (friction without spin, as every other grain scene),
 * `rolling` (friction spins the grains, which roll off the heap and the table), or
 * `rolling + resistance` (rough grains: a heap at sand's angle of repose). Each grain is a
 * banded ball turned as it rolls, sandy at rest and brightening toward orange as it spins.
 * Readouts: time, the heap's slope and height, and how many grains rolled off the table.
 */
class RollingGrainsScene : DemoScene {
    private inner class Built(val name: String) {
        val grains = RollingGrains(MODES.getValue(name))
        val table: List<Pair<Int, Int>> = (0 until TABLE_SEGMENTS).map {
            val a = 2 * PI * it / TABLE_SEGMENTS
            grains.store.create(position = Vector3(RollingGrains.TABLE_RADIUS * cos(a), 0.0, RollingGrains.TABLE_RADIUS * sin(a)))
        }.let { rim -> rim.indices.map { rim[it] to rim[(it + 1) % rim.size] } }
        val registry = SceneRegistry.build(groups = grains.groups, lights = LIGHTS)
    }

    private var built = Built(DEFAULT_MODE)

    override val dt = RollingGrains.DT
    override val store: ParticleStore get() = built.grains.store
    override fun ids(): List<Int> = built.grains.store.liveIds()

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (message is SceneControlMessage.SetSceneOption && message.name == GRAINS_OPTION && message.choice in MODES) built = Built(message.choice)
    }

    override fun step(t: Double) = built.grains.step()

    override fun frame(t: Double): SceneFrame {
        val b = built
        val g = b.grains
        val ids = g.ids.toList()
        return SceneFrame(
            camera = CAMERA,
            connections = b.table,
            connectionStyles = b.table.associateWith { TABLE_STYLE },
            visibleIds = ids.toSet(),
            ballGlyphs = ids.toSet(),
            particleColors = ids.associateWith { spinColor(g.store.angularVelocity(it).length() * (g.store.radius(it) ?: 0.0)) },
            solidParticleColors = true,
            lights = LIGHTS,
            skyColor = SKY,
            options = listOf(SceneOption(GRAINS_OPTION, MODES.keys.toList(), b.name)),
            // The heap's measures once the pour is done: until then grain is falling through them.
            readouts = listOfNotNull(
                SceneReadout(TIME_READOUT, "s", g.time),
                if (g.pouring) null else SceneReadout(ANGLE_READOUT, "°", g.angle(), note = "the heap's slope; sand's angle of repose is 30-35°"),
                if (g.pouring) null else SceneReadout(HEIGHT_READOUT, "cm", 100 * g.height()),
                SceneReadout(OFF_READOUT, "", g.rolledOff.toDouble(), note = "grains rolled off the table"),
            ),
            registry = b.registry,
        )
    }

    companion object {
        const val GRAINS_OPTION = "grains"
        val MODES = linkedMapOf(
            "sliding" to RollingGrains.Grains.SLIDING,
            "rolling" to RollingGrains.Grains.ROLLING,
            "rolling + resistance" to RollingGrains.Grains.RESISTING,
        )
        const val DEFAULT_MODE = "rolling + resistance"
        const val TIME_READOUT = "time"
        const val ANGLE_READOUT = "heap angle"
        const val HEIGHT_READOUT = "heap height"
        const val OFF_READOUT = "rolled off"
        const val TABLE_SEGMENTS = 48

        val SAND = Color(0.82, 0.7, 0.48)
        val SPINNING = Color(1.0, 0.45, 0.1)
        /** Rim speed at which a grain shows fully [SPINNING]. */
        const val FULL_SPIN = 0.5
        fun spinColor(rimSpeed: Double): Color {
            val f = (rimSpeed / FULL_SPIN).coerceIn(0.0, 1.0)
            if (f == 1.0) return SPINNING
            return Color(SAND.r + (SPINNING.r - SAND.r) * f, SAND.g + (SPINNING.g - SAND.g) * f, SAND.b + (SPINNING.b - SAND.b) * f)
        }

        val SKY = Color(0.14, 0.15, 0.18)
        private val TABLE_STYLE = ConnectionStyle("table", ConnectionShape.LINE, material = Material(color = Color(0.6, 0.6, 0.65)))
        val LIGHTS = listOf(
            Light.Ambient(color = Color(1.0, 1.0, 1.0), intensity = 0.5, name = "ambient"),
            Light.Directional(position = Vector3(1.0, 2.0, 1.5), intensity = 1.1, name = "lamp"),
        )
        val CAMERA = CameraPose(position = Vector3(0.45, 0.3, 0.6), lookAt = Vector3(0.0, 0.06, 0.0))
    }
}
