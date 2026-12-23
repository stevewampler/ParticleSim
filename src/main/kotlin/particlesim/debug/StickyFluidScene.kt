package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.StickyFluid
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.ConnectionShape
import particlesim.render.ConnectionStyle
import particlesim.render.Light
import particlesim.render.LiquidSurface
import particlesim.render.Material
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry

/**
 * §9.6 scene-library demo of [StickyFluid]: water, honey or slime, drawn as a liquid surface.
 *
 * Options, each starting again: `liquid` (water, honey, slime) and `setup` - `drip`, a layer stuck
 * under a shelf (water falls straight off in drops, honey hangs a second and then pours, slime
 * stretches into a long strand and lets go), or `drop`, a block dropped into a box (water
 * splashes and spreads, honey splats and stays put, slime lands in one wobbling piece), or
 * `stream`, poured from a nozzle into a drain (water's jet holds together a few tenths of a metre
 * and then pinches into drops; honey and slime break off at the nozzle in gobs).
 * Readouts: time, how much has fallen from the shelf, the drops in the air, and slime's springs.
 */
class StickyFluidScene : DemoScene {
    private inner class Built(val liquidName: String, val setupName: String) {
        val fluid = StickyFluid(LIQUIDS.getValue(liquidName), SETUPS.getValue(setupName))
        val outline: List<Pair<Int, Int>> = when (fluid.setup) {
            StickyFluid.Setup.DRIP -> square(StickyFluid.SHELF_Y, SHELF_HALF) + square(0.0, FLOOR_HALF)
            StickyFluid.Setup.DROP -> square(0.0, StickyFluid.BOX_HALF) + square(BOX_TOP, StickyFluid.BOX_HALF) +
                listOf(-1.0, 1.0).flatMap { sx -> listOf(-1.0, 1.0).map { sz -> post(sx, sz) } }
            StickyFluid.Setup.STREAM -> square(StickyFluid.NOZZLE_Y + StickyFluid.SPACING, NOZZLE_HALF) + square(StickyFluid.DRAIN_Y, DRAIN_HALF)
        }
        val registry = SceneRegistry.build(groups = fluid.groups, lights = LIGHTS)

        /** A square of edges at height [y], [half] each way, from corners made for it. */
        private fun square(y: Double, half: Double): List<Pair<Int, Int>> {
            val c = listOf(Vector3(-half, y, -half), Vector3(half, y, -half), Vector3(half, y, half), Vector3(-half, y, half)).map { fluid.store.create(position = it) }
            return c.indices.map { c[it] to c[(it + 1) % 4] }
        }

        private fun post(sx: Double, sz: Double): Pair<Int, Int> {
            val b = StickyFluid.BOX_HALF
            return fluid.store.create(position = Vector3(sx * b, 0.0, sz * b)) to fluid.store.create(position = Vector3(sx * b, BOX_TOP, sz * b))
        }
    }

    private var built = Built(DEFAULT_LIQUID, DEFAULT_SETUP)

    override val dt = StickyFluid.DT
    override val store: ParticleStore get() = built.fluid.store
    override fun ids(): List<Int> = built.fluid.store.liveIds()

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (message is SceneControlMessage.SetSceneOption) when (message.name) {
            LIQUID_OPTION -> if (message.choice in LIQUIDS) built = Built(message.choice, built.setupName)
            SETUP_OPTION -> if (message.choice in SETUPS) built = Built(built.liquidName, message.choice)
        }
    }

    override fun step(t: Double) = built.fluid.step()

    override fun frame(t: Double): SceneFrame {
        val b = built
        val f = b.fluid
        return SceneFrame(
            camera = if (f.setup == StickyFluid.Setup.DROP) DROP_CAMERA else DRIP_CAMERA,
            connections = b.outline,
            connectionStyles = b.outline.associateWith { FRAME_STYLE },
            visibleIds = emptySet(),
            liquid = LiquidSurface(f.ids, COLORS.getValue(b.liquidName), StickyFluid.SPACING * SURFACE_RADIUS, opacity = if (b.liquidName == "water") 0.75 else 1.0),
            lights = LIGHTS,
            skyColor = SKY,
            options = listOf(
                SceneOption(LIQUID_OPTION, LIQUIDS.keys.toList(), b.liquidName),
                SceneOption(SETUP_OPTION, SETUPS.keys.toList(), b.setupName),
            ),
            readouts = listOfNotNull(
                SceneReadout(TIME_READOUT, "s", f.time),
                if (f.setup == StickyFluid.Setup.DRIP) SceneReadout(FALLEN_READOUT, "%", 100.0 * f.fallen() / f.ids.size, note = "of the layer, fallen from the shelf") else null,
                if (f.setup == StickyFluid.Setup.STREAM) SceneReadout(DROPS_READOUT, "", f.streamAndDrops().second.size.toDouble(), note = "pinched off the stream, falling") else null,
                if (f.material.springStiffness > 0) SceneReadout(SPRINGS_READOUT, "", f.fluid.springCount.toDouble(), note = "between neighbours: form, stretch, give and snap") else null,
            ),
            registry = b.registry,
        )
    }

    companion object {
        const val LIQUID_OPTION = "liquid"
        val LIQUIDS = linkedMapOf("water" to StickyFluid.WATER, "honey" to StickyFluid.HONEY, "slime" to StickyFluid.SLIME)
        const val DEFAULT_LIQUID = "slime"
        const val SETUP_OPTION = "setup"
        val SETUPS = linkedMapOf("drip" to StickyFluid.Setup.DRIP, "drop" to StickyFluid.Setup.DROP, "stream" to StickyFluid.Setup.STREAM)
        const val DEFAULT_SETUP = "drip"
        const val TIME_READOUT = "time"
        const val FALLEN_READOUT = "fallen"
        const val SPRINGS_READOUT = "springs"
        const val DROPS_READOUT = "drops"

        /** The surface's blobs, in particle spacings. */
        const val SURFACE_RADIUS = 1.3
        const val SHELF_HALF = 0.25
        const val FLOOR_HALF = 0.6
        const val BOX_TOP = 0.3
        const val NOZZLE_HALF = 0.06
        const val DRAIN_HALF = 0.25
        val COLORS = mapOf(
            "water" to Color(0.25, 0.5, 0.9),
            "honey" to Color(0.85, 0.55, 0.1),
            "slime" to Color(0.35, 0.85, 0.25),
        )
        val SKY = Color(0.12, 0.13, 0.16)
        private val FRAME_STYLE = ConnectionStyle("frame", ConnectionShape.LINE, material = Material(color = Color(0.6, 0.6, 0.65)))
        val LIGHTS = listOf(
            Light.Ambient(color = Color(1.0, 1.0, 1.0), intensity = 0.45, name = "ambient"),
            Light.Directional(position = Vector3(1.5, 3.0, 2.0), intensity = 1.0, name = "lamp"),
        )
        val DRIP_CAMERA = CameraPose(position = Vector3(0.9, 0.8, 1.4), lookAt = Vector3(0.0, 0.5, 0.0))
        val DROP_CAMERA = CameraPose(position = Vector3(0.6, 0.55, 0.9), lookAt = Vector3(0.0, 0.1, 0.0))
    }
}
