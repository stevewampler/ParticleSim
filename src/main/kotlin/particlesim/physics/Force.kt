package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3

/**
 * A force contributes to particles' net force each step (§5). `accumulate` is called once
 * per logical chunk (§9.3): a force with many independent work items (a group's members for
 * a field force, or all pairs for N-body gravity, §5.2) must stride its *own* work by
 * `chunkIndex`/`chunkCount` so the work is actually split across chunks — striding at the
 * force-declaration level instead would leave a single expensive force (N-body gravity, or
 * a mesh's worth of structural springs in Phase 4) entirely unparallelized, which defeats
 * the point. A force with only one atomic unit of work (a single spring between two named
 * particles) has nothing to usefully subdivide and should just contribute on `chunkIndex ==
 * 0` — see `Spring`/`Damper`.
 *
 * Iteration order matters for determinism (§11): summing floating-point forces in a
 * different order can change the bit-exact result, so any force that iterates a group's
 * members must do so in [Groups.membersOf]'s (insertion-ordered) iteration order, not
 * re-sort or use an unordered set.
 */
interface Force {
    val name: String?

    fun accumulate(
        store: ParticleStore,
        groups: Groups,
        t: Double,
        chunk: ChunkAccumulator,
        chunkIndex: Int,
        chunkCount: Int,
    )
}

/**
 * A [Force] carrying state of its own that moves as the simulation runs (e.g. [Flocking]'s
 * per-bird bank angles) - a checkpoint (§9.5) saves it by the force's [name], so a stateful
 * force needs one, and puts it back into a freshly built force on resume. The state is plain
 * YAML-writable data: numbers, strings, booleans, lists and maps.
 */
interface StatefulForce : Force {
    fun captureState(): Map<String, Any?>
    fun restoreState(state: Map<String, Any?>)
}

/**
 * A [Force] that can permanently remove itself from the simulation once some threshold is
 * exceeded (§5.4) — currently [Spring] and [Damper]. Checked once per physics step against
 * the state at the *start* of that step, before integration moves anything — never
 * re-evaluated mid-step, so which connections break in a given step doesn't depend on the
 * order they're checked in.
 */
interface Breakable {
    fun shouldBreak(store: ParticleStore): Boolean

    /** The ratio of current deformation to whichever break threshold currently applies
     * (extension- or compression-side, same direction-dependent logic [shouldBreak] uses) —
     * `0` at rest, `1` the instant before breaking, possibly transiently `>1` the one step a
     * connection actually breaks on (its force still applies that step — §5.4). Powers
     * §10.2's `breakProximity` line-renderer coloring; a connection with an infinite
     * (default, never-breaks) threshold always returns `0.0` rather than dividing by
     * infinity into a value that's technically correct but meaningless to color by.
     */
    fun breakProximity(store: ParticleStore): Double
}

/**
 * A [Force] that connects exactly two named particles — currently [Spring] and [Damper].
 * Lets generic code (the debug renderer's line-per-connection view, §10.2; later the real
 * pairwise-force renderer) find a connection's endpoints without knowing which concrete
 * force type it is.
 */
interface PairwiseForce {
    val particleA: Int
    val particleB: Int
}

/**
 * A [Force] holding many particles by id - a mesh's springs, a truss, wind on a surface's
 * triangles - that can let go of some of them (§14.3): when particles are destroyed,
 * [particlesim.lifecycle.DestructionSystem] tells it first, and it drops every connection,
 * member or triangle that reaches one, as if that part had broken. The same cleanup a broken
 * spring already gets (§5.4), for forces that aren't one pair a [Force].
 */
interface ParticleReferences {
    /** Stops referring to [ids], between steps. */
    fun forgetParticles(ids: Set<Int>)
}

/**
 * A [Force] made of many two-particle connections - a mesh's springs - that a sleeping particle
 * at one end can be woken through (§12.7), as a single [PairwiseForce] can.
 */
interface ConnectionSet {
    /** Calls [action] with the two ends of every connection that hasn't broken. */
    fun forEachActiveConnection(action: (a: Int, b: Int) -> Unit)
}

/**
 * A [Force] whose vector value can be sampled at an arbitrary point in space — [UniformGravity]
 * and [Wind], which are the same everywhere, and [TrussWind], whose wind grows with height
 * (§10.2's arrow renderer samples a field force on a grid over a region). Deliberately
 * not exposed on [Force] itself: N-body gravity and pairwise forces have no single "value at a
 * point" to report, so this is an opt-in capability, not part of the base contract.
 */
interface UniformFieldForce {
    fun sampleAt(position: Vector3, t: Double): Vector3

    /** How long an arrow to draw per unit of [sampleAt]'s value, or null for the shared default
     * (`particlesim.render.DEFAULT_ARROW_VISUAL_SCALE`, sized for scenes a few metres across). A
     * force acting on something much bigger - wind on a 60 m crane - sets its own. */
    val arrowScale: Double? get() = null

    /** The particles whose bounding box its arrows should cover, or null for every particle in
     * the scene. A crane's wind frames the crane, not the 240 m of ground it stands on. */
    val arrowRegionIds: Collection<Int>? get() = null
}

/** A field value §10.4's live editing can carry over the wire — either a bare scalar or a
 * [Vector3], depending on what the field actually is (a spring's stiffness vs. gravity's
 * acceleration). Deliberately just these two: nothing editable in this codebase today is a
 * string, an id, or an expression string itself (expression-capable fields stay editable only
 * as their currently-evaluated numeric snapshot, not as a live-editable expression source). */
sealed class FieldValue {
    data class Scalar(val value: Double) : FieldValue()
    data class Vector(val value: Vector3) : FieldValue()
}

/** Opt-in capability (like [UniformFieldForce]) for a [Force] or
 * [particlesim.physics.Constraint] that exposes some of its own numeric fields for §10.4's live
 * editing — most forces/constraints have none (a spring's two particle ids aren't "editable" in
 * this sense) so this stays a separate interface rather than bloating [Force]/[Constraint]
 * themselves. [editableFields] is read every frame (the wire's registry section, §10.4), so it
 * must be cheap and side-effect-free. [setField] is the write side: returns `false` for an
 * unrecognized field name or a value of the wrong kind (a client typo, or an older/newer client
 * disagreeing on field shape) rather than silently doing nothing — the same "malformed input is
 * detectable, not swallowed" stance [SceneControlMessage.parse] already takes one layer up. */
interface EditableFields {
    fun editableFields(): Map<String, FieldValue>
    fun setField(field: String, value: FieldValue): Boolean
}
