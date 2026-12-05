package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.examples.Avalanche
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.Light
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneRegistry
import particlesim.surface.Surface
import particlesim.surface.Triangle

/**
 * §9.6 scene-library demo of [Avalanche]: a 40° mountainside above a valley with three houses.
 * In `avalanche` mode a slab of rock behind a fence on the upper slope is let go three seconds in
 * and pours down into the valley; in `rockfall` mode rocks drop onto the top of the slope one by
 * one and build a scree fan at the foot. See [Avalanche] for the model.
 *
 * Options, each starting again: `release` (avalanche / rockfall) and `friction` (icy 0.2, wet
 * 0.4, rough 0.6) - watch how much farther the icy one runs out, and how the rough one stops in a
 * steep heap at the foot. Readouts: the countdown (or time since release), how far out the
 * farthest rock has run, the rocks' mean speed, how many are still on the slope, and how many
 * are asleep (§12.7: at rest, frozen and skipped until something disturbs them).
 *
 * Rocks are drawn at their own size in a few greys and browns; the fence stands until release.
 */
class AvalancheScene : DemoScene {
    private inner class Built(val release: Avalanche.Release, val friction: Avalanche.Friction) {
        val avalanche = Avalanche(release, friction.mu)
        private val store = avalanche.store
        private fun quad(a: Vector3, b: Vector3, c: Vector3, d: Vector3, name: String): Surface {
            val ids = listOf(a, b, c, d).map { store.create(position = it, mass = ScalarExpr.of(1.0)) }
            return Surface(listOf(Triangle(ids[0], ids[1], ids[2]), Triangle(ids[0], ids[2], ids[3])), name = name)
        }
        private val fx = avalanche.footX
        private val h = Avalanche.HEIGHT
        val slope = quad(Vector3(0.0, h, -SIDE), Vector3(0.0, h, SIDE), Vector3(fx, 0.0, SIDE), Vector3(fx, 0.0, -SIDE), "slope")
        val summit = quad(Vector3(-40.0, h, -SIDE), Vector3(-40.0, h, SIDE), Vector3(0.0, h, SIDE), Vector3(0.0, h, -SIDE), "summit")
        val valley = quad(Vector3(fx, 0.0, -SIDE), Vector3(fx, 0.0, SIDE), Vector3(fx + 90.0, 0.0, SIDE), Vector3(fx + 90.0, 0.0, -SIDE), "valley floor")
        val houses = avalanche.houses.map { FixedBox(store, it.position - it.halfExtents, it.position + it.halfExtents, it.name!!) }
        val fence = avalanche.fence.let { FixedBox(store, it.position - it.halfExtents, it.position + it.halfExtents, "fence") }
        val groundMeshes = listOf(craneMesh(slope, ROCK_FACE, 1.0), craneMesh(summit, SNOW, 1.0), craneMesh(valley, GRASS, 1.0)) +
            houses.map { craneMesh(it.surface, HOUSE, 0.8) }
        val fenceMesh = craneMesh(fence.surface, TIMBER, 0.9)
    }

    private var built = Built(Avalanche.Release.AVALANCHE, Avalanche.Friction.WET)
    private var startT = 0.0

    override val dt = Avalanche.DT
    override val store: ParticleStore get() = built.avalanche.store

    override fun ids(): List<Int> = built.avalanche.store.liveIds()

    override fun handleControl(message: SceneControlMessage, t: Double) {
        // Anything edited could disturb rock that's asleep (§12.7).
        if (applyEditableFieldMessage(message, built.avalanche.forces, emptyList(), built.avalanche.store, t)) {
            built.avalanche.sleep.wakeAll(built.avalanche.store)
            return
        }
        if (message is SceneControlMessage.SetSceneOption) when (message.name) {
            RELEASE_OPTION -> RELEASES[message.choice]?.let { built = Built(it, built.friction); startT = t }
            FRICTION_OPTION -> FRICTIONS[message.choice]?.let { built = Built(built.release, it); startT = t }
        }
    }

    override fun step(t: Double) {
        built.avalanche.step(t - startT)
    }

    override fun frame(t: Double): SceneFrame {
        val a = built.avalanche
        val local = t - startT
        val rocks = a.rocks()
        return SceneFrame(
            camera = CAMERA,
            particleColors = rocks.associateWith { ROCK_COLORS[it % ROCK_COLORS.size] },
            solidParticleColors = true,
            meshes = built.groundMeshes + listOfNotNull(built.fenceMesh.takeIf { !a.released }),
            visibleIds = rocks.toSet(),
            lights = LIGHTS,
            skyColor = SKY,
            skyHorizonColor = SKY_HORIZON,
            options = listOf(
                SceneOption(RELEASE_OPTION, RELEASES.keys.toList(), RELEASES.entries.first { it.value == built.release }.key),
                SceneOption(FRICTION_OPTION, FRICTIONS.keys.toList(), FRICTIONS.entries.first { it.value == built.friction }.key),
            ),
            readouts = listOf(
                if (local < a.releaseTime) SceneReadout(COUNTDOWN_READOUT, "s", a.releaseTime - local)
                else SceneReadout(SINCE_READOUT, "s", local - a.releaseTime),
                SceneReadout(RUN_OUT_READOUT, "m", a.runOut()),
                SceneReadout(SPEED_READOUT, "m/s", a.meanSpeed()),
                SceneReadout(ON_SLOPE_READOUT, "", a.onSlope().toDouble(), note = "of ${rocks.size}"),
                SceneReadout(ASLEEP_READOUT, "", a.store.asleepCount.toDouble(), note = "at rest, skipped until disturbed"),
            ),
            registry = SceneRegistry.build(forces = a.forces, groups = a.groups, emitters = listOfNotNull(a.emitter), lights = LIGHTS),
        )
    }

    companion object {
        const val RELEASE_OPTION = "release"
        val RELEASES = linkedMapOf("avalanche" to Avalanche.Release.AVALANCHE, "rockfall" to Avalanche.Release.ROCKFALL)
        const val FRICTION_OPTION = "friction"
        val FRICTIONS = linkedMapOf("icy" to Avalanche.Friction.ICY, "wet" to Avalanche.Friction.WET, "rough" to Avalanche.Friction.ROUGH)
        const val COUNTDOWN_READOUT = "release in"
        const val SINCE_READOUT = "since release"
        const val RUN_OUT_READOUT = "run-out past the foot"
        const val SPEED_READOUT = "mean rock speed"
        const val ON_SLOPE_READOUT = "rocks still on the slope"
        const val ASLEEP_READOUT = "rocks asleep"

        /** Half the width of the drawn mountainside, m. */
        const val SIDE = 40.0
        val ROCK_COLORS = listOf(Color(0.45, 0.42, 0.38), Color(0.55, 0.5, 0.44), Color(0.36, 0.34, 0.32), Color(0.5, 0.44, 0.36))
        val ROCK_FACE = Color(0.48, 0.46, 0.43)
        val SNOW = Color(0.92, 0.94, 0.97)
        val GRASS = Color(0.3, 0.4, 0.2)
        val HOUSE = Color(0.75, 0.6, 0.45)
        val TIMBER = Color(0.45, 0.3, 0.18)
        val SKY = Color(0.38, 0.58, 0.86)
        val SKY_HORIZON = Color(0.8, 0.86, 0.92)
        val LIGHTS = listOf(
            Light.Ambient(color = Color(0.85, 0.9, 1.0), intensity = 0.55, name = "sky light"),
            Light.Directional(position = Vector3(50.0, 70.0, 60.0), color = Color(1.0, 0.97, 0.9), intensity = 1.15, name = "sun"),
        )
        /** Out in the valley to one side, looking back up the slope. */
        val CAMERA = CameraPose(position = Vector3(78.0, 16.0, 36.0), lookAt = Vector3(34.0, 6.0, 0.0))
    }
}
