package particlesim.examples

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.physics.Integrator
import particlesim.physics.VortexParticles
import java.util.concurrent.ExecutorService
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Smoke rings (§5.2): vortex rings in still air, by the vortex particle method ([VortexParticles]).
 * Each ring is [PER_RING] vortex particles round a circle [RADIUS] across its radius, circulation
 * [CIRCULATION], its vorticity spread over a core [CORE] - and a cloud of [smokePerRing] smoke
 * tracers round its core, carried by the flow. The rings travel along +x, the way the flow through
 * their middle goes, at about Kelvin's speed ([VortexParticles.ringSpeed]).
 *
 * - [Setup.ONE]: one ring, travelling steadily.
 * - [Setup.LEAPFROG]: two rings on the same axis, one behind the other: the one behind is drawn
 *   in by the one ahead's flow, shrinks, speeds up and passes through it; then they swap and the
 *   other one does it, again and again.
 * - [Setup.WALL]: one ring heading for a wall ([WALL_X]): it can't push air through the wall, so
 *   the air spreads along it, and the ring slows and grows, wider and wider.
 */
class VortexRings(
    val setup: Setup = Setup.ONE,
    val smokePerRing: Int = DEFAULT_SMOKE,
    seed: Long = 7,
    executor: ExecutorService? = Integrator.sharedPool,
) {
    enum class Setup { ONE, LEAPFROG, WALL }

    val store = ParticleStore()
    val groups = Groups()
    val vortices = VortexParticles(
        VORTICES, CORE, tracers = SMOKE, theta = THETA,
        wall = if (setup == Setup.WALL) VortexParticles.Wall(Vector3(WALL_X, 0.0, 0.0), Vector3(-1.0, 0.0, 0.0)) else null,
        executor = executor,
    )
    private val random = java.util.Random(seed)

    /** Each ring's vortex particles, rearmost first. */
    val rings: List<List<Int>> = when (setup) {
        Setup.ONE, Setup.WALL -> listOf(ring(START_X))
        Setup.LEAPFROG -> listOf(ring(START_X), ring(START_X + LEAPFROG_GAP))
    }

    /** Which ring each smoke tracer started round. */
    val smoke: List<List<Int>> = rings.indices.map { r -> smokeRound(r) }

    var time = 0.0
        private set

    private fun ring(x: Double): List<Int> = List(PER_RING) { k ->
        val a = 2 * PI * k / PER_RING
        val id = store.create(position = Vector3(x, RADIUS * cos(a), RADIUS * sin(a)))
        groups.add(VORTICES, id)
        // Round the circle so the flow through its middle goes along +x.
        vortices.setStrength(id, Vector3(0.0, -sin(a), cos(a)) * VortexParticles.ringStrength(CIRCULATION, RADIUS, PER_RING))
        id
    }

    /** Smoke in a Gaussian cloud round ring [r]'s core, about a core across. */
    private fun smokeRound(r: Int): List<Int> {
        val x0 = store.position(rings[r][0]).x
        return List(smokePerRing) {
            val a = 2 * PI * random.nextDouble()
            val off = Vector3(random.nextGaussian(), random.nextGaussian(), 0.0) * (SMOKE_SPREAD * CORE)
            val rr = RADIUS + off.x
            store.create(position = Vector3(x0 + off.y, rr * cos(a), rr * sin(a))).also { groups.add(SMOKE, it) }
        }
    }

    fun step() {
        vortices.step(store, groups, DT)
        time += DT
    }

    /** Ring [r]'s centre: its particles' mean position. */
    fun centre(r: Int): Vector3 = rings[r].fold(Vector3.ZERO) { s, id -> s + store.position(id) } * (1.0 / rings[r].size)

    /** Ring [r]'s radius: its particles' mean distance from its axis (the x axis). */
    fun radius(r: Int): Double = rings[r].sumOf { val p = store.position(it); hypot(p.y, p.z) } / rings[r].size

    companion object {
        const val VORTICES = "vortex particles"
        const val SMOKE = "smoke"
        /** m. */
        const val RADIUS = 0.3
        /** m: the vorticity's spread - a fifth of the radius. */
        const val CORE = 0.06
        /** m²/s. */
        const val CIRCULATION = 0.4
        const val PER_RING = 120
        const val DEFAULT_SMOKE = 2500
        /** The smoke's spread round a core, in cores. */
        const val SMOKE_SPREAD = 0.4
        /** The tree's opening angle: a ring's strengths cancel, so it opens cells sooner than gravity's. */
        const val THETA = 0.3
        /** s: two steps a frame at the viewer's 60. */
        const val DT = 1.0 / 120
        const val START_X = -1.5
        const val LEAPFROG_GAP = 0.3
        const val WALL_X = 0.5

        /** Kelvin's speed for these rings, m/s. */
        val KELVIN_SPEED = VortexParticles.ringSpeed(CIRCULATION, RADIUS, CORE)
    }
}
