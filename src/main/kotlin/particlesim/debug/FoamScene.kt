package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.examples.Foam
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.Light
import particlesim.render.Material
import particlesim.render.Puff
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry
import particlesim.render.SurfaceRenderer
import particlesim.surface.Surface
import particlesim.surface.Triangle
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * §9.6 scene-library demo of [Foam]: a straw blows bubbles into a glass of soapy water for twenty
 * seconds; they rise, pile up into a head of foam, and the foam ages - small bubbles shrinking
 * into large ones, films breaking so neighbours merge, and the bubbles on top popping - until it
 * is gone. Bubbles are drawn as translucent spheres at their size (silvery under water) and the
 * glass see-through; the water itself isn't drawn - a translucent mesh in front of the rising
 * bubbles hid them - so the foam's bottom marks its surface.
 *
 * Options: `soap` (strong, or weak - films that break and drain four times as fast; restarts) and
 * `straw` (blowing or stopped, live). Readouts: bubbles, foam height, merged, popped, shrunk away.
 */
class FoamScene : DemoScene {
    private inner class Built(val soap: String) {
        val foam = Foam(strongSoap = soap == "strong")
        val store get() = foam.store
        val glass = cylinder(foam.store, Foam.GLASS_RADIUS + 0.001, 0.0, Foam.GLASS_HEIGHT, "glass", bottom = true)
        val strawTop = foam.store.create(position = Vector3(Foam.STRAW.x + 0.03, Foam.GLASS_HEIGHT + 0.04, -0.03))
        val strawFoot = foam.store.create(position = Foam.STRAW - Vector3(0.0, 0.002, 0.0))
        val table = FixedBox(foam.store, Vector3(-0.4, -0.02, -0.3), Vector3(0.4, -0.001, 0.3), "table")
        val tableMesh = craneMesh(table.surface, WOOD, 0.6)
        val registry = SceneRegistry.build(forces = foam.forces, groups = foam.groups, lights = LIGHTS)
        var clock = 0.0
    }

    private var built = Built(DEFAULT_SOAP)

    override val dt = Foam.DT
    override val store: ParticleStore get() = built.store

    override fun ids(): List<Int> = built.store.liveIds()

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (applyEditableFieldMessage(message, built.foam.forces, emptyList(), built.store, t)) return
        if (message is SceneControlMessage.SetSceneOption) when (message.name) {
            SOAP_OPTION -> if (message.choice in SOAPS) built = Built(message.choice)
            STRAW_OPTION -> if (message.choice in STRAW_CHOICES) built.foam.blowing = message.choice == "blowing"
        }
    }

    override fun step(t: Double) {
        built.foam.step(built.clock)
        built.clock += Foam.DT
    }

    override fun frame(t: Double): SceneFrame {
        val b = built
        val foam = b.foam
        val ids = foam.bubbles()
        val straw = b.strawFoot to b.strawTop
        return SceneFrame(
            camera = CAMERA,
            connections = listOf(straw),
            connectionStyles = mapOf(straw to STRAW_STYLE),
            puffs = ids.associateWith { Puff(foam.radius(it), if (foam.submerged(it) > 0.99) UNDERWATER_OPACITY else BUBBLE_OPACITY, BUBBLE) },
            visibleIds = emptySet(),
            meshes = listOf(
                SurfaceRenderer(b.glass, material = Material(color = GLASS, roughness = 0.05, opacity = 0.12), pickable = false),
                b.tableMesh,
            ),
            lights = LIGHTS,
            skyColor = SKY,
            options = listOf(
                SceneOption(SOAP_OPTION, SOAPS, b.soap),
                SceneOption(STRAW_OPTION, STRAW_CHOICES, if (foam.blowing && b.clock < foam.blowTime) "blowing" else "stopped"),
            ),
            readouts = listOf(
                SceneReadout(BUBBLES_READOUT, "", ids.size.toDouble()),
                SceneReadout(HEIGHT_READOUT, "mm", foam.foamHeight() * 1000),
                SceneReadout(MERGED_READOUT, "", foam.merged.toDouble()),
                SceneReadout(POPPED_READOUT, "", foam.popped.toDouble()),
                SceneReadout(DISSOLVED_READOUT, "", foam.dissolved.toDouble(), note = "gas diffused into bigger bubbles"),
            ),
            registry = b.registry,
        )
    }

    companion object {
        const val SOAP_OPTION = "soap"
        val SOAPS = listOf("strong", "weak")
        const val DEFAULT_SOAP = "strong"
        const val STRAW_OPTION = "straw"
        val STRAW_CHOICES = listOf("blowing", "stopped")
        const val BUBBLES_READOUT = "bubbles"
        const val HEIGHT_READOUT = "foam height"
        const val MERGED_READOUT = "merged"
        const val POPPED_READOUT = "popped"
        const val DISSOLVED_READOUT = "shrunk away"

        const val BUBBLE_OPACITY = 0.35
        /** A bubble under water looks silvery - light totally reflected at its surface. */
        const val UNDERWATER_OPACITY = 0.8
        val BUBBLE = Color(0.92, 0.96, 1.0)
        val GLASS = Color(0.9, 0.95, 1.0)
        val WOOD = Color(0.45, 0.3, 0.18)
        val SKY = Color(0.32, 0.34, 0.38)
        private val STRAW_STYLE = particlesim.render.ConnectionStyle("straw", particlesim.render.ConnectionShape.CYLINDER, radius = 0.003, material = Material(color = Color(0.9, 0.25, 0.2), roughness = 0.5))
        val LIGHTS = listOf(
            Light.Ambient(color = Color(0.95, 0.95, 1.0), intensity = 0.6, name = "room light"),
            Light.Directional(position = Vector3(0.3, 0.6, 0.5), color = Color(1.0, 0.98, 0.94), intensity = 1.0, name = "lamp"),
        )
        val CAMERA = CameraPose(position = Vector3(0.0, 0.11, 0.18), lookAt = Vector3(0.0, 0.065, 0.0))

        /** An upright cylinder's side from [y0] to [y1], with its bottom or top disc. */
        private fun cylinder(store: ParticleStore, r: Double, y0: Double, y1: Double, name: String, bottom: Boolean = false): Surface {
            val n = 48
            fun ring(y: Double) = (0 until n).map { k -> val a = 2 * PI * k / n; store.create(position = Vector3(r * cos(a), y, r * sin(a)), mass = ScalarExpr.of(1.0)) }
            val lo = ring(y0); val hi = ring(y1)
            val triangles = ArrayList<Triangle>()
            for (k in 0 until n) {
                val k2 = (k + 1) % n
                triangles += Triangle(lo[k], lo[k2], hi[k2]); triangles += Triangle(lo[k], hi[k2], hi[k])
            }
            fun disc(ring: List<Int>, y: Double) {
                val centre = store.create(position = Vector3(0.0, y, 0.0), mass = ScalarExpr.of(1.0))
                for (k in 0 until n) triangles += Triangle(centre, ring[(k + 1) % n], ring[k])
            }
            if (bottom) disc(lo, y0)
            return Surface(triangles, name = name)
        }
    }
}
