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
 * over six seconds, gusting and eddying. In a gale or a storm the fly frays as it snaps, and the
 * fraying works in toward the pole; scraps blow away downwind and fall, and lie asleep where they
 * land. Worn cloth, or a storm, can also rip along the heading, where it pulls hardest. Blown
 * back, the flag wraps round the pole.
 *
 * Options, each starting it again: `wind` (breeze 8 m/s, gale 18, storm 26) and `cloth`
 * (strong, ordinary, worn). Readouts: the wind now, how much of the flag is still on the pole,
 * springs torn, cloth lying asleep, cloth blown away.
 *
 * The cloth is drawn textured with the flag image, its torn parts gone, and each scrap no longer
 * in a whole triangle as a small ball of its colour; the pole as a cylinder. The camera swings
 * downwind, pulling back, as the cloth blows off.
 */
class ClothTearingScene : DemoScene {
    private inner class Built(val windName: String, val clothName: String) {
        val flag = ClothTearing(WINDS.getValue(windName), CLOTHS.getValue(clothName))
        val poleTop get() = flag.poleTop
        val poleFoot get() = flag.poleFoot
        val ground = FixedBox(flag.store, Vector3(-30.0, -0.1, -40.0), Vector3(ClothTearing.FAR + 30.0, 0.0, 40.0), "ground")
        val groundMesh = craneMesh(ground.surface, GRASS, 1.0)
        /** Each cloth particle's row and column in the flag. */
        val place: Map<Int, Pair<Int, Int>> = flag.grid.withIndex().flatMap { (r, row) -> row.withIndex().map { (c, id) -> id to (r to c) } }.toMap()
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

    /** The flag, and as cloth comes off, swinging downwind to keep what's blown off in view too:
     * halfway from the flag to the middle of the loose cloth, pulling back as it goes. */
    private fun cameraTarget(): Vector3 {
        val flag = built.flag
        val xs = flag.loose.filter { flag.store.contains(it) }.map { flag.store.position(it).x }.sorted()
        if (xs.size < MIN_FOLLOW) return FLAG_VIEW
        val middle = xs[xs.size / 2].coerceAtMost(MAX_FOLLOW)
        return Vector3(FLAG_VIEW.x + (middle - FLAG_VIEW.x) / 2, FLAG_VIEW.y, 0.0)
    }

    private fun camera(t: Double): CameraPose {
        val ease = ((t - lookT) * PAN_RATE).coerceIn(0.0, 1.0)
        lookT = t
        look += (cameraTarget() - look) * ease
        val back = 1.0 + (look.x - FLAG_VIEW.x) * PULL_BACK
        return CameraPose(position = look + CAMERA_OFFSET * back, lookAt = look)
    }

    /** A scrap's colour: the flag image's at its place in the flag - the canton blue, the stripes red and white. */
    internal fun scrapColor(row: Int, col: Int): Color = when {
        row < CANTON_ROWS && col < CANTON_COLS -> CANTON
        (row * 13 / ClothTearing.ROWS) % 2 == 0 -> STRIPE_RED
        else -> STRIPE_WHITE
    }

    override fun frame(t: Double): SceneFrame {
        val flag = built.flag
        val local = t - startT
        val pole = built.poleFoot to built.poleTop
        val cloth = flag.groups.membersOf(ClothTearing.CLOTH_GROUP)
        // Scraps no longer in a whole triangle aren't in the drawn surface: each a small ball of its colour.
        val scraps = flag.groups.membersOf(ClothTearing.SHRED_GROUP).filter { flag.store.contains(it) }.associateWith { SCRAP_RADIUS }
        val scrapColors = scraps.keys.associateWith { id -> built.place.getValue(id).let { (r, c) -> scrapColor(r, c) } }
        return SceneFrame(
            camera = camera(t),
            connections = listOf(pole),
            connectionStyles = mapOf(pole to POLE_STYLE),
            meshes = listOf(
                SurfaceRenderer(flag.surface, material = Material(color = Color(1.0, 1.0, 1.0), roughness = 0.8), textureName = TextureAssets.USA_FLAG, pickable = false),
                built.groundMesh,
            ),
            visibleIds = scraps.keys,
            sphereRadii = scraps,
            particleColors = scrapColors,
            solidParticleColors = true,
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
        /** The camera swings downwind once this many cloth particles are off, toward their middle,
         * no further than [MAX_FOLLOW] m; it pulls back [PULL_BACK] of its offset a metre swung. */
        const val MIN_FOLLOW = 20
        const val MAX_FOLLOW = 30.0
        const val PULL_BACK = 0.06
        const val SCRAP_RADIUS = 0.05
        const val CANTON_ROWS = 7
        const val CANTON_COLS = 8
        val CANTON = Color(0.15, 0.2, 0.45)
        val STRIPE_RED = Color(0.7, 0.12, 0.15)
        val STRIPE_WHITE = Color(0.92, 0.92, 0.9)
    }
}
