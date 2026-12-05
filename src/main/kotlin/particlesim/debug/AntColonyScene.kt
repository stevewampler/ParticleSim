package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.examples.AntColony
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.Light
import particlesim.render.Material
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry
import particlesim.render.SurfaceRenderer
import particlesim.surface.Grid
import particlesim.surface.Surface
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * §9.6 scene-library demo of [AntColony]: ants leave a nest in the middle of a 1.6 m square of
 * bare earth and forage at three piles of food. The ground is tinted by the two trail pheromones -
 * blue where searching ants have marked the way home, orange where carrying ants have marked the
 * way to food - so the trails can be watched forming, being worked, and fading once a pile is
 * eaten up - and red where ants that found a pile gone have marked the way "no entry". Ants
 * carrying a crumb are drawn pale, ants coming home empty-handed reddish. New piles turn up from
 * time to time, drawn shrinking as they are eaten.
 *
 * Options: `ants` (100 / 300 / 1000), `rock` (a rock across the way to the nearest pile) and
 * `new food` (piles turning up), each restarting, and `speed` (real time, or a time-lapse 5 or 20
 * times faster - real ants are slow). Readouts: ant time, crumbs home, ants carrying, piles with
 * food, crumbs left, piles eaten up.
 */
class AntColonyScene : DemoScene {
    private inner class Built(val antsName: String, val rock: Boolean, val newFood: Boolean) {
        val colony = AntColony(ANTS.getValue(antsName), rock = rock, newFood = newFood)
        val store get() = colony.store
        val ground: List<List<Int>> = (0 until GROUND_N).map { j ->
            (0 until GROUND_N).map { i ->
                val step = 2 * AntColony.ARENA / (GROUND_N - 1)
                colony.store.create(position = Vector3(-AntColony.ARENA + i * step, 0.0, -AntColony.ARENA + j * step))
            }
        }
        val groundSurface = Surface(Grid.triangles(ground), name = "ground")
        val nest = colony.store.create(position = Vector3(0.0, -0.02, 0.0), radius = ScalarExpr.of(0.035))
        val rockId = if (rock) colony.store.create(position = AntColony.ROCK, radius = ScalarExpr.of(AntColony.ROCK_RADIUS)) else null
        /** A drawn particle for each pile, made as it turns up and destroyed once it's gone. */
        val pileIds = HashMap<AntColony.Pile, Int>()
        fun syncPiles() {
            val live = colony.livePiles().toSet()
            for (pile in live) pileIds.getOrPut(pile) { colony.store.create(position = pile.position) }
            for (pile in pileIds.keys.filter { it !in live }) colony.store.destroy(pileIds.remove(pile)!!)
        }
        init { syncPiles() }
        val registry = SceneRegistry.build(forces = colony.forces, groups = colony.groups, lights = LIGHTS)
        var clock = 0.0
    }

    private var built = Built(DEFAULT_ANTS, rock = true, newFood = true)
    private var speed = DEFAULT_SPEED

    override val dt = AntColony.DT
    override val store: ParticleStore get() = built.store

    override fun ids(): List<Int> = built.store.liveIds()

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (applyEditableFieldMessage(message, built.colony.forces, emptyList(), built.store, t)) return
        if (message is SceneControlMessage.SetSceneOption) when (message.name) {
            ANTS_OPTION -> if (message.choice in ANTS) built = Built(message.choice, built.rock, built.newFood)
            ROCK_OPTION -> if (message.choice in SceneOption.ON_OFF) built = Built(built.antsName, message.choice == "on", built.newFood)
            NEW_FOOD_OPTION -> if (message.choice in SceneOption.ON_OFF) built = Built(built.antsName, built.rock, message.choice == "on")
            SPEED_OPTION -> if (message.choice in SPEEDS) speed = message.choice
        }
    }

    /** The colony runs on its own clock: [SPEEDS] of its steps for each of the viewer's. */
    override fun step(t: Double) {
        repeat(SPEEDS.getValue(speed)) {
            built.colony.step(built.clock)
            built.clock += AntColony.DT
        }
        built.syncPiles()
    }

    /** The ground's colour where the trails are [home] and [food] strong, and marked [noEntry]. */
    internal fun groundColor(home: Double, food: Double, noEntry: Double = 0.0): Color {
        val h = 1 - exp(-home / TRAIL_SCALE)
        val f = 1 - exp(-food / TRAIL_SCALE)
        val n = 1 - exp(-noEntry / TRAIL_SCALE)
        fun mix(base: Double, a: Double, b: Double, c: Double) =
            ((base * (1 - h - f + h * f) + a * h * (1 - f / 2) + b * f * (1 - h / 2)) * (1 - n) + c * n).coerceIn(0.0, 1.0)
        return Color(mix(SOIL.r, HOME_TINT.r, FOOD_TINT.r, NO_ENTRY_TINT.r), mix(SOIL.g, HOME_TINT.g, FOOD_TINT.g, NO_ENTRY_TINT.g), mix(SOIL.b, HOME_TINT.b, FOOD_TINT.b, NO_ENTRY_TINT.b))
    }

    override fun frame(t: Double): SceneFrame {
        val b = built
        val colony = b.colony
        val colors = HashMap<Int, Color>()
        for (row in b.ground) for (id in row) {
            val p = colony.store.position(id)
            colors[id] = groundColor(colony.toHome.at(p.x, p.z), colony.toFood.at(p.x, p.z), colony.noEntry.at(p.x, p.z))
        }
        val radii = HashMap<Int, Double>()
        val particleColors = HashMap<Int, Color>()
        for (id in colony.ids) {
            radii[id] = ANT_DRAWN
            particleColors[id] = when {
                colony.isCarrying(id) -> CARRYING
                colony.isReturningEmpty(id) -> RETURNING_EMPTY
                else -> ANT
            }
        }
        radii[b.nest] = 0.035; particleColors[b.nest] = NEST
        b.rockId?.let { radii[it] = AntColony.ROCK_RADIUS; particleColors[it] = ROCK }
        for ((pile, id) in b.pileIds) {
            radii[id] = PILE_DRAWN * sqrt(pile.food.toDouble() / AntColony.PILE_FOOD).coerceAtLeast(0.2)
            particleColors[id] = FOOD
        }
        val live = colony.livePiles()
        return SceneFrame(
            camera = CAMERA,
            meshes = listOf(SurfaceRenderer(b.groundSurface, material = Material(color = SOIL, roughness = 1.0), vertexColors = colors, pickable = false)),
            sphereRadii = radii,
            particleColors = particleColors,
            solidParticleColors = true,
            visibleIds = radii.keys,
            lights = LIGHTS,
            skyColor = SKY,
            options = listOf(
                SceneOption(ANTS_OPTION, ANTS.keys.toList(), b.antsName),
                SceneOption.toggle(ROCK_OPTION, b.rock),
                SceneOption.toggle(NEW_FOOD_OPTION, b.newFood),
                SceneOption(SPEED_OPTION, SPEEDS.keys.toList(), speed),
            ),
            readouts = listOf(
                SceneReadout(TIME_READOUT, "s", b.clock),
                SceneReadout(DELIVERED_READOUT, "", colony.delivered.toDouble()),
                SceneReadout(CARRYING_READOUT, "", colony.carriers().toDouble(), note = "of ${colony.ants}"),
                SceneReadout(PILES_READOUT, "", live.size.toDouble(), note = "with food"),
                SceneReadout(CRUMBS_LEFT_READOUT, "", live.sumOf { it.food }.toDouble()),
                SceneReadout(EATEN_READOUT, "", colony.pilesEaten.toDouble(), note = "piles eaten up"),
            ),
            registry = b.registry,
        )
    }

    companion object {
        const val ANTS_OPTION = "ants"
        val ANTS = linkedMapOf("100" to 100, "300" to AntColony.DEFAULT_ANTS, "1000" to 1000)
        const val DEFAULT_ANTS = "300"
        const val ROCK_OPTION = "rock"
        const val SPEED_OPTION = "speed"
        val SPEEDS = linkedMapOf("real time" to 1, "5x" to 5, "20x" to 20)
        const val DEFAULT_SPEED = "5x"
        const val TIME_READOUT = "ant time"
        const val DELIVERED_READOUT = "crumbs home"
        const val CARRYING_READOUT = "carrying"
        const val NEW_FOOD_OPTION = "new food"
        const val PILES_READOUT = "piles"
        const val CRUMBS_LEFT_READOUT = "crumbs left"
        const val EATEN_READOUT = "eaten up"

        const val GROUND_N = 41
        /** Trail strength that tints the ground about two-thirds of the way. */
        const val TRAIL_SCALE = 1.5
        /** Ants are drawn larger than life (5 mm) so they show at this distance. */
        const val ANT_DRAWN = 0.006
        const val PILE_DRAWN = 0.03
        val SOIL = Color(0.66, 0.56, 0.42)
        val HOME_TINT = Color(0.3, 0.5, 0.95)
        val FOOD_TINT = Color(1.0, 0.6, 0.15)
        val ANT = Color(0.08, 0.05, 0.04)
        val CARRYING = Color(0.95, 0.92, 0.75)
        val RETURNING_EMPTY = Color(0.7, 0.15, 0.1)
        val NO_ENTRY_TINT = Color(0.8, 0.2, 0.15)
        val NEST = Color(0.2, 0.14, 0.1)
        val ROCK = Color(0.55, 0.55, 0.53)
        val FOOD = Color(0.55, 0.75, 0.3)
        val SKY = Color(0.55, 0.62, 0.7)
        val LIGHTS = listOf(
            Light.Ambient(color = Color(0.9, 0.92, 1.0), intensity = 0.6, name = "sky light"),
            Light.Directional(position = Vector3(1.0, 3.0, 2.0), color = Color(1.0, 0.97, 0.9), intensity = 0.9, name = "sun"),
        )
        val CAMERA = CameraPose(position = Vector3(0.0, 1.35, 1.0), lookAt = Vector3(0.0, 0.0, -0.05))
    }
}
