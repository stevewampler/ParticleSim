package particlesim.collision

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.physics.Constraint
import particlesim.physics.Force
import particlesim.physics.PairwiseForce

/**
 * Sleeping (§12.7): a particle of one of [sleepGroups] that has stayed slower than [restSpeed]
 * for [restDuration] is put to sleep ([ParticleStore.sleep]) - frozen where it is, skipped by
 * integration ([particlesim.physics.Integrator]) and by the per-particle field forces
 * (gravity, drag, field drag, turbulence, buoyancy), and treated by collisions as fixed - until
 * something disturbs it. It's an engine optimisation, not a constraint (§6): it undoes itself.
 *
 * What wakes a sleeper (and restarts its time at rest, so it must rest a full [restDuration]
 * again before it sleeps):
 * - **Contact** ([ParticleCollisionSystem]): a neighbour moving faster than
 *   [WAKE_SPEED] that touches it or comes within [WAKE_GAP] of touching - landing on it, or
 *   sliding out from under it, so a heap whose support goes falls in a cascade. A neighbour
 *   resting on it doesn't wake it; it rests on the sleeper as on solid ground.
 * - **A moving collider** touching it ([CollisionSystem]); a still one doesn't.
 * - **A spring or damper** ([PairwiseForce], or one of a mesh's springs - a
 *   [particlesim.physics.ConnectionSet]) whose other end is awake and moving faster than
 *   [WAKE_SPEED] - it's being pulled, so it isn't at rest.
 * - **A constraint pinning it** - e.g. the viewer dragging it (§9.4).
 * - **Anything else the scene changes** - a force edited, a collider removed, an option
 *   switched: the scene calls [wakeAll].
 *
 * Call [update] once a step, after the collisions. Single-threaded and in a fixed order, from
 * state the step has already fixed, so which particles sleep is the same for any chunk count
 * (§11). A checkpoint carries it ([captureState]).
 *
 * The rest test is speed alone, not §12.7's "resting contact" test: [restDuration] at under
 * [restSpeed] already rules out a particle merely passing slowly through the top of a throw,
 * and a particle hanging still in mid-air with no contact (forces balanced) is genuinely at
 * rest too.
 */
class SleepSystem(
    private val sleepGroups: List<String>,
    val restSpeed: Double = REST_SPEED,
    val restDuration: Double = REST_DURATION,
    val wakeSpeed: Double = WAKE_SPEED,
    /** Whether a particle may sleep where it is, beyond being at rest. A sleeper feels no field
     * forces, so one that changes over time (gusts) could have moved it again: a scene with one
     * can keep particles awake wherever it could (e.g. [particlesim.examples.Snowfall]'s snow
     * only sleeps where no gust can shift it). */
    private val maySleep: (ParticleStore, Int) -> Boolean = { _, _ -> true },
) {
    fun update(store: ParticleStore, groups: Groups, forces: List<Force>, constraints: List<Constraint>, dt: Double) {
        for (c in constraints) for (id in c.pinnedIds(groups)) {
            if (store.contains(id) && store.isAsleep(id)) store.wake(id)
        }
        fun pulled(a: Int, b: Int) {
            if (!store.contains(a) || !store.contains(b)) return
            val aAsleep = store.isAsleep(a)
            if (aAsleep == store.isAsleep(b)) return
            val (sleeper, mover) = if (aAsleep) a to b else b to a
            if (store.velocity(mover).length() > wakeSpeed) store.wake(sleeper)
        }
        for (f in forces) {
            if (f is PairwiseForce) pulled(f.particleA, f.particleB)
            if (f is particlesim.physics.ConnectionSet) f.forEachActiveConnection(::pulled)
        }
        for (group in sleepGroups) {
            if (!groups.isEnabled(group)) continue
            for (id in groups.membersOf(group)) {
                if (store.isAsleep(id)) continue
                // A rolling particle (§12.5) spinning in place isn't at rest: its rim's speed counts too.
                val spin = store.angularVelocity(id).length() * (store.radius(id) ?: 0.0)
                if (store.velocity(id).length() < restSpeed && spin < restSpeed && maySleep(store, id)) {
                    val rest = store.restTime(id) + dt
                    store.setRestTime(id, rest)
                    if (rest >= restDuration) store.sleep(id)
                } else {
                    store.setRestTime(id, 0.0)
                }
            }
        }
    }

    /** Wakes every particle, and restarts every time at rest - after the scene changes
     * something that could disturb what's asleep. */
    fun wakeAll(store: ParticleStore) {
        for (id in store.liveIds()) store.wake(id)
    }

    /** Which particles are asleep and how long each awake one has been at rest, for a §9.5
     * checkpoint. */
    fun captureState(store: ParticleStore): Map<String, Any?> {
        val ids = store.liveIds()
        return mapOf(
            "asleep" to ids.filter { store.isAsleep(it) },
            "resting" to ids.filter { !store.isAsleep(it) && store.restTime(it) > 0.0 }.associate { it.toString() to store.restTime(it) },
        )
    }

    /** Puts [captureState]'s state back onto the restored particles. */
    fun restoreState(store: ParticleStore, state: Map<String, Any?>) {
        @Suppress("UNCHECKED_CAST")
        for (id in (state["asleep"] as? List<Number>).orEmpty()) store.sleep(id.toInt())
        @Suppress("UNCHECKED_CAST")
        for ((id, rest) in (state["resting"] as? Map<String, Number>).orEmpty()) store.setRestTime(id.toInt(), rest.toDouble())
    }

    companion object {
        /** Slower than this, a particle is at rest, m/s. */
        const val REST_SPEED = 0.05
        /** At rest this long, it sleeps, s. */
        const val REST_DURATION = 0.5
        /** A neighbour or a connected particle moving faster than this wakes a sleeper, m/s. */
        const val WAKE_SPEED = 2 * REST_SPEED
        /** How close (as a fraction of the two radii together) a moving neighbour must come to
         * wake a sleeper - touching, or as good as. */
        const val WAKE_GAP = 0.1
    }
}
