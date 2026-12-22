package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.examples.Hourglass
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.Light
import particlesim.render.Material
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
 * §9.6 scene-library demo of [Hourglass]: 2000 glass beads in an hourglass, or in a silo with a
 * hopper that empties onto the floor. The grain settles on a plug in the neck for a moment, then
 * runs. An hourglass that has stopped flowing is turned over and runs again.
 *
 * Options, each starting again: `vessel` (hourglass / silo) and `neck` (wide 5 grains, medium 4,
 * narrow 3, tight 2 across - tight usually jams within a few seconds, an arch holding over it)
 * and `grains` (rolling, as sand does - §12.5 - or sliding without turning, whose heap stands far
 * steeper).
 * Readouts: grains through the neck, the flow rate over the last second (with
 * Beverloo's law's rate for this neck alongside - see [Hourglass] for how close it comes), the
 * grain's depth above the neck, how many grains are asleep (§12.7: the heap below, at rest and
 * skipped until grain lands on it), how many times it's been turned over, and - once it has
 * jammed - how many grains the arch holds up.
 *
 * The glass is drawn see-through; the beads at their own size in sand colours.
 */
class HourglassScene : DemoScene {
    private inner class Built(val vessel: Hourglass.Vessel, val neck: Hourglass.Neck, val rolling: Boolean = true) {
        val hourglass = Hourglass(vessel, neck.grains, rolling = rolling)
        private val store = hourglass.store
        val glass = revolve(hourglass.profile, "glass")
        val meshes: List<SurfaceRenderer> = buildList {
            add(SurfaceRenderer(glass, material = Material(color = GLASS, roughness = 0.05, opacity = 0.18), pickable = false))
            if (vessel == Hourglass.Vessel.HOURGLASS) {
                val r = Hourglass.BULB_RADIUS + 0.03
                add(craneMesh(FixedBox(store, Vector3(-r, -0.03, -r), Vector3(r, 0.0, r), "base").surface, WOOD, 0.7))
                add(craneMesh(FixedBox(store, Vector3(-r, hourglass.top, -r), Vector3(r, hourglass.top + 0.03, r), "cap").surface, WOOD, 0.7))
            } else {
                add(craneMesh(FixedBox(store, Vector3(-0.8, -0.02, -0.8), Vector3(0.8, 0.0, 0.8), "floor").surface, FLOOR, 0.9))
            }
        }

        /** The wall's profile spun about the vertical axis into a mesh. */
        private fun revolve(profile: List<Pair<Double, Double>>, name: String): Surface {
            val rings = profile.map { (r, h) ->
                (0 until SEGMENTS).map { k ->
                    val a = 2 * PI * k / SEGMENTS
                    store.create(position = Vector3(r * cos(a), h, r * sin(a)), mass = ScalarExpr.of(1.0))
                }
            }
            val triangles = ArrayList<Triangle>()
            for (i in 1 until rings.size) for (k in 0 until SEGMENTS) {
                val k2 = (k + 1) % SEGMENTS
                triangles += Triangle(rings[i - 1][k], rings[i - 1][k2], rings[i][k2])
                triangles += Triangle(rings[i - 1][k], rings[i][k2], rings[i][k])
            }
            return Surface(triangles, name = name)
        }
    }

    private var built = Built(Hourglass.Vessel.HOURGLASS, Hourglass.Neck.MEDIUM)
    private var startT = 0.0

    override val dt = Hourglass.DT
    override val store: ParticleStore get() = built.hourglass.store

    override fun ids(): List<Int> = built.hourglass.store.liveIds()

    override fun handleControl(message: SceneControlMessage, t: Double) {
        // Anything edited could disturb grain that's asleep (§12.7).
        if (applyEditableFieldMessage(message, built.hourglass.forces, emptyList(), built.hourglass.store, t)) {
            built.hourglass.sleep.wakeAll(built.hourglass.store)
            return
        }
        if (message is SceneControlMessage.SetSceneOption) when (message.name) {
            VESSEL_OPTION -> VESSELS[message.choice]?.let { built = Built(it, built.neck, built.rolling); startT = t }
            NECK_OPTION -> NECKS[message.choice]?.let { built = Built(built.vessel, it, built.rolling); startT = t }
            GRAINS_OPTION -> GRAINS[message.choice]?.let { built = Built(built.vessel, built.neck, it); startT = t }
        }
    }

    override fun step(t: Double) = built.hourglass.step(t - startT)

    override fun frame(t: Double): SceneFrame {
        val h = built.hourglass
        val local = t - startT
        val grains = h.grains()
        return SceneFrame(
            camera = if (built.vessel == Hourglass.Vessel.HOURGLASS) HOURGLASS_CAMERA else SILO_CAMERA,
            particleColors = grains.associateWith { SAND[it % SAND.size] },
            solidParticleColors = true,
            meshes = built.meshes,
            visibleIds = grains.toSet(),
            lights = LIGHTS,
            skyColor = SKY,
            skyHorizonColor = SKY_HORIZON,
            options = listOf(
                SceneOption(VESSEL_OPTION, VESSELS.keys.toList(), VESSELS.entries.first { it.value == built.vessel }.key),
                SceneOption(NECK_OPTION, NECKS.keys.toList(), NECKS.entries.first { it.value == built.neck }.key),
                SceneOption(GRAINS_OPTION, GRAINS.keys.toList(), GRAINS.entries.first { it.value == built.rolling }.key),
            ),
            readouts = listOfNotNull(
                if (!h.released) SceneReadout(OPENS_READOUT, "s", h.releaseTime - local) else null,
                SceneReadout(THROUGH_READOUT, "", h.through().toDouble(), note = "of ${h.grainCount}"),
                SceneReadout(RATE_READOUT, "grains/s", h.flowRate(), note = "Beverloo's law: %.0f".format(h.beverlooRate())),
                SceneReadout(FILL_READOUT, "m", h.fillHeight()),
                SceneReadout(ASLEEP_READOUT, "", h.store.asleepCount.toDouble(), note = "at rest, skipped until disturbed"),
                if (built.vessel == Hourglass.Vessel.HOURGLASS) SceneReadout(TURNS_READOUT, "", h.turns.toDouble()) else null,
                if (h.jammed) SceneReadout(JAMMED_READOUT, "", h.above().toDouble(), note = "grains held over the neck by an arch") else null,
            ),
            registry = SceneRegistry.build(forces = h.forces, groups = h.groups, lights = LIGHTS),
        )
    }

    companion object {
        const val VESSEL_OPTION = "vessel"
        val VESSELS = linkedMapOf("hourglass" to Hourglass.Vessel.HOURGLASS, "silo" to Hourglass.Vessel.SILO)
        const val NECK_OPTION = "neck"
        /** Whether the grains roll (§12.5) or only slide, starting again. */
        const val GRAINS_OPTION = "grains"
        val GRAINS = linkedMapOf("rolling" to true, "sliding" to false)
        val NECKS = linkedMapOf("wide" to Hourglass.Neck.WIDE, "medium" to Hourglass.Neck.MEDIUM, "narrow" to Hourglass.Neck.NARROW, "tight" to Hourglass.Neck.TIGHT)
        const val OPENS_READOUT = "neck opens in"
        const val THROUGH_READOUT = "grains through"
        const val RATE_READOUT = "flow"
        const val FILL_READOUT = "grain above the neck"
        const val JAMMED_READOUT = "jammed"
        const val ASLEEP_READOUT = "grains asleep"
        const val TURNS_READOUT = "turned over"

        /** Segments around the drawn glass. */
        const val SEGMENTS = 32
        val SAND = listOf(Color(0.86, 0.74, 0.52), Color(0.8, 0.66, 0.44), Color(0.9, 0.8, 0.6), Color(0.74, 0.6, 0.4))
        val GLASS = Color(0.85, 0.92, 0.95)
        val WOOD = Color(0.42, 0.26, 0.14)
        val FLOOR = Color(0.5, 0.5, 0.52)
        val SKY = Color(0.2, 0.22, 0.26)
        val SKY_HORIZON = Color(0.45, 0.45, 0.48)
        val LIGHTS = listOf(
            Light.Ambient(color = Color(0.9, 0.9, 1.0), intensity = 0.6, name = "room light"),
            Light.Directional(position = Vector3(1.0, 2.0, 1.5), color = Color(1.0, 0.96, 0.88), intensity = 1.1, name = "lamp"),
        )
        val HOURGLASS_CAMERA = CameraPose(position = Vector3(0.7, 0.55, 0.95), lookAt = Vector3(0.0, 0.34, 0.0))
        val SILO_CAMERA = CameraPose(position = Vector3(0.95, 0.65, 1.2), lookAt = Vector3(0.0, 0.32, 0.0))
    }
}
