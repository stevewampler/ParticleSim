package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.ClothTearing
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.Light
import particlesim.render.Material
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry
import particlesim.render.SurfaceRenderer
import particlesim.render.TextureAssets

/**
 * §9.6 scene-library demo of [ClothTearing]: a big flag on a six-metre pole in wind that rises
 * over six seconds. In a gale or a storm it starts to rip - at the fly end where it whips, and
 * along the hoist where it pulls hardest - and pieces tear off, blow away downwind and fall;
 * pieces at rest on the ground sleep.
 *
 * Options, each starting it again: `wind` (breeze 8 m/s, gale 18, storm 26) and `cloth`
 * (strong: tears at 35% stretch; ordinary 25%; worn 15%). Readouts: the wind now, how much of
 * the flag is still on the pole, springs torn, cloth lying asleep, cloth blown away.
 *
 * The cloth is drawn textured with the flag image, its torn parts gone; the pole as a cylinder.
 */
class ClothTearingScene : DemoScene {
    private inner class Built(val windName: String, val clothName: String) {
        val flag = ClothTearing(WINDS.getValue(windName), CLOTHS.getValue(clothName))
        val poleTop = flag.store.create(position = Vector3(-0.04, ClothTearing.POLE_HEIGHT + 0.15, 0.0))
        val poleFoot = flag.store.create(position = Vector3(-0.04, 0.0, 0.0))
        val ground = FixedBox(flag.store, Vector3(-30.0, -0.1, -40.0), Vector3(ClothTearing.FAR + 30.0, 0.0, 40.0), "ground")
        val groundMesh = craneMesh(ground.surface, GRASS, 1.0)
        val registry = SceneRegistry.build(forces = flag.forces, constraints = flag.constraints, groups = flag.groups, lights = LIGHTS)
    }

    private var built = Built(DEFAULT_WIND, DEFAULT_CLOTH)
    private var startT = 0.0
    // Where the camera looks: at the flag, then following what tears off, eased so it pans.
    private var look = FLAG_VIEW
    private var lookT = 0.0

    override val dt = ClothTearing.DT
    override val store: ParticleStore get() = built.flag.store

    override fun ids(): List<Int> = built.flag.store.liveIds()

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (applyEditableFieldMessage(message, built.flag.forces, built.flag.constraints, built.flag.store, t)) {
            built.flag.sleep.wakeAll(built.flag.store)
            return
        }
        if (message is SceneControlMessage.SetSceneOption) when (message.name) {
            WIND_OPTION -> if (message.choice in WINDS) { built = Built(message.choice, built.clothName); restart(t) }
            CLOTH_OPTION -> if (message.choice in CLOTHS) { built = Built(built.windName, message.choice); restart(t) }
        }
    }

    private fun restart(t: Double) { startT = t; look = FLAG_VIEW; lookT = t }

    override fun step(t: Double) = built.flag.step(t - startT)

    /** The flag, or once a piece is torn off, the piece (what's left of it in view). */
    private fun cameraTarget(): Vector3 {
        val flag = built.flag
        val piece = flag.loose.filter { flag.store.contains(it) && flag.store.position(it).x < MAX_FOLLOW }
        if (piece.isEmpty()) return FLAG_VIEW
        val c = piece.fold(Vector3.ZERO) { s, id -> s + flag.store.position(id) } * (1.0 / piece.size)
        return Vector3(c.x, maxOf(c.y, 1.0), 0.0)
    }

    private fun camera(t: Double): CameraPose {
        val ease = ((t - lookT) * PAN_RATE).coerceIn(0.0, 1.0)
        lookT = t
        look += (cameraTarget() - look) * ease
        return CameraPose(position = look + CAMERA_OFFSET, lookAt = look)
    }

    override fun frame(t: Double): SceneFrame {
        val flag = built.flag
        val local = t - startT
        val pole = built.poleFoot to built.poleTop
        val cloth = flag.groups.membersOf(ClothTearing.CLOTH_GROUP)
        return SceneFrame(
            camera = camera(t),
            connections = listOf(pole),
            connectionStyles = mapOf(pole to POLE_STYLE),
            meshes = listOf(
                SurfaceRenderer(flag.surface, material = Material(color = Color(1.0, 1.0, 1.0), roughness = 0.8), textureName = TextureAssets.USA_FLAG, pickable = false),
                built.groundMesh,
            ),
            visibleIds = emptySet(),
            lights = LIGHTS,
            skyColor = SKY,
            skyHorizonColor = SKY_HORIZON,
            options = listOf(
                SceneOption(WIND_OPTION, WINDS.keys.toList(), built.windName),
                SceneOption(CLOTH_OPTION, CLOTHS.keys.toList(), built.clothName),
            ),
            readouts = listOf(
                SceneReadout(WIND_READOUT, "m/s", flag.windAt(local).length()),
                SceneReadout(REMAINING_READOUT, "%", 100 * flag.remaining()),
                SceneReadout(TORN_READOUT, "", flag.tornEdges.toDouble()),
                SceneReadout(ASLEEP_READOUT, "", cloth.count { flag.store.isAsleep(it) }.toDouble(), note = "lying still, skipped until disturbed"),
                SceneReadout(GONE_READOUT, "", flag.blownAway.toDouble(), note = "particles past ${ClothTearing.FAR.toInt()} m"),
            ),
            registry = built.registry,
        )
    }

    companion object {
        const val WIND_OPTION = "wind"
        val WINDS = linkedMapOf("breeze" to ClothTearing.BREEZE, "gale" to ClothTearing.GALE, "storm" to ClothTearing.STORM)
        const val DEFAULT_WIND = "gale"
        const val CLOTH_OPTION = "cloth"
        val CLOTHS = linkedMapOf("strong" to ClothTearing.STRONG, "ordinary" to ClothTearing.TEAR_STRAIN, "worn" to ClothTearing.WORN)
        const val DEFAULT_CLOTH = "ordinary"
        const val WIND_READOUT = "wind"
        const val REMAINING_READOUT = "flag on the pole"
        const val TORN_READOUT = "springs torn"
        const val ASLEEP_READOUT = "cloth asleep"
        const val GONE_READOUT = "cloth blown away"

        private val POLE_STYLE = ConnectionStyles.aluminium("flagpole", radius = 0.05)
        val GRASS = Color(0.3, 0.42, 0.2)
        val SKY = Color(0.38, 0.45, 0.55)
        val SKY_HORIZON = Color(0.7, 0.72, 0.75)
        val LIGHTS = listOf(
            Light.Ambient(color = Color(0.85, 0.9, 1.0), intensity = 0.55, name = "sky light"),
            Light.Directional(position = Vector3(4.0, 10.0, 8.0), color = Color(1.0, 0.97, 0.92), intensity = 1.0, name = "sun"),
        )
        /** Looking just upwind of the flag, so it sits right of the panels. */
        val FLAG_VIEW = Vector3(0.5, 4.0, 0.0)
        val CAMERA_OFFSET = Vector3(1.0, 1.0, 10.0)
        /** Per second: how fast the camera turns to what it follows. */
        const val PAN_RATE = 1.5
        /** The camera follows a torn piece no further than this downwind, m. */
        const val MAX_FOLLOW = 30.0
    }
}
