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
 * is gone. Bubbles are drawn as translucent spheres at their size (silvery under water), and the
 * films between those touching in the foam as flat discs, which make them read as the polyhedra
 * of a foam. The glass is see-through, and the water's surface is drawn (not its body: a
 * translucent side in front of the rising bubbles hid them). Popping bubbles throw droplets.
 *
 * Options: `soap` (strong, or weak - films that break and drain four times as fast; restarts) and
 * `straw` (blowing or stopped, live). Readouts: bubbles, foam height, merged, popped, shrunk away,
 * droplets thrown, and the liquid left in the top of the foam.
 */
class FoamScene : DemoScene {
    private inner class Built(val soap: String) {
        val foam = Foam(strongSoap = soap == "strong")
        val store get() = foam.store
        val glass = cylinder(foam.store, Foam.GLASS_RADIUS + 0.001, 0.0, Foam.GLASS_HEIGHT, "glass", bottom = true)
        val strawTop = foam.store.create(position = Vector3(Foam.STRAW.x + 0.03, Foam.GLASS_HEIGHT + 0.04, -0.03))
        val strawFoot = foam.store.create(position = Foam.STRAW - Vector3(0.0, 0.002, 0.0))
        /** The water's surface alone: a translucent side in front of the rising bubbles hides them. */
        val water = disc(foam.store, Foam.GLASS_RADIUS, Foam.LEVEL, "water")
        /** Particle pairs, two to a film, reused frame to frame: each film drawn as a thin disc between them. */
        val filmEnds = ArrayList<Pair<Int, Int>>()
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
        // The films between bubbles in the foam, each a thin disc of its radius (to the nearest of [FILM_STYLES]).
        val films = foam.films()
        while (b.filmEnds.size < films.size) b.filmEnds += b.store.create(position = Vector3.ZERO) to b.store.create(position = Vector3.ZERO)
        val filmStyles = HashMap<Pair<Int, Int>, particlesim.render.ConnectionStyle>()
        for ((k, film) in films.withIndex()) {
            val ends = b.filmEnds[k]
            b.store.setPosition(ends.first, film.centre - film.normal * (FILM_DRAWN / 2))
            b.store.setPosition(ends.second, film.centre + film.normal * (FILM_DRAWN / 2))
            filmStyles[ends] = filmStyle(film.radius)
        }
        val drops = foam.drops()
        return SceneFrame(
            camera = CAMERA,
            connections = listOf(straw) + filmStyles.keys,
            connectionStyles = mapOf(straw to STRAW_STYLE) + filmStyles,
            sphereRadii = drops.associateWith { DROP_DRAWN },
            particleColors = drops.associateWith { DROP },
            solidParticleColors = true,
            puffs = ids.associateWith { Puff(foam.radius(it), if (foam.submerged(it) > 0.99) UNDERWATER_OPACITY else BUBBLE_OPACITY, BUBBLE) },
            visibleIds = drops.toSet(),
            meshes = listOf(
                SurfaceRenderer(b.water, material = Material(color = WATER, roughness = 0.1, opacity = WATER_OPACITY), pickable = false),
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
                SceneReadout(DROPLETS_READOUT, "", foam.droplets.toDouble(), note = "thrown by popping bubbles"),
                SceneReadout(LIQUID_READOUT, "%", 100 * topLiquid(foam), note = "in the top layer of foam"),
            ),
            registry = b.registry,
        )
    }

    /** The mean liquid fraction of the foam's top layer - its highest fifth of bubbles - or 0 with no foam. */
    internal fun topLiquid(foam: Foam): Double {
        val above = foam.bubbles().filter { foam.submerged(it) < 0.5 }.sortedByDescending { foam.store.position(it).y }
        if (above.isEmpty()) return 0.0
        return above.take(maxOf(1, above.size / 5)).map { foam.liquidFraction(it) }.average()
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
        const val DROPLETS_READOUT = "droplets"
        const val LIQUID_READOUT = "liquid on top"
        /** m: a film's thickness as drawn (a real one is a micron), and a droplet's radius as drawn. */
        const val FILM_DRAWN = 2e-5
        const val DROP_DRAWN = 4e-4
        const val WATER_OPACITY = 0.3
        val WATER = Color(0.75, 0.85, 0.95)
        val DROP = Color(0.85, 0.92, 1.0)
        private val FILM_MATERIAL = Material(color = Color(0.95, 0.97, 1.0), roughness = 0.1, opacity = 0.3)
        /** Films are drawn at the nearest of these radii, m - each a connection style of its own. */
        private val FILM_STYLES = listOf(3e-4, 5e-4, 7e-4, 1e-3, 1.4e-3, 2e-3, 2.8e-3, 4e-3, 5.6e-3, 8e-3).map {
            particlesim.render.ConnectionStyle("film", particlesim.render.ConnectionShape.CYLINDER, radius = it, material = FILM_MATERIAL)
        }
        internal fun filmStyle(r: Double) = FILM_STYLES.minBy { kotlin.math.abs(kotlin.math.ln(it.radius / r)) }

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

        /** A level disc of radius [r] at height [y], facing up. */
        private fun disc(store: ParticleStore, r: Double, y: Double, name: String): Surface {
            val n = 48
            val centre = store.create(position = Vector3(0.0, y, 0.0), mass = ScalarExpr.of(1.0))
            val ring = (0 until n).map { k -> val a = 2 * PI * k / n; store.create(position = Vector3(r * cos(a), y, r * sin(a)), mass = ScalarExpr.of(1.0)) }
            return Surface((0 until n).map { k -> Triangle(centre, ring[k], ring[(k + 1) % n]) }, name = name)
        }

        /** An upright cylinder's side from [y0] to [y1], with its bottom disc. */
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
