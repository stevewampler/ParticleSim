package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.core.VectorExpr
import particlesim.surface.Triangle

/**
 * Wind pressure on a surface's triangles (§7.2): force is computed from wind velocity
 * relative to the triangle (accounting for the triangle's own motion), its normal, and its
 * area, then split evenly across the three vertex particles.
 *
 * `F = density * area * (relativeWind · normal) * normal` — quadratic in the normal, which
 * is what makes this **two-sided** for free: flipping a triangle's winding flips its normal
 * (`normal' = -normal`), so `(relativeWind · normal') * normal' = (-(relativeWind·normal)) *
 * (-normal) = (relativeWind·normal) * normal`, identical to the unflipped result. §7.2
 * requires this explicitly — a fluttering flag's triangles face the wind from alternating
 * sides many times a second, so the force can't assume the normal already faces the wind.
 * [WindTest] asserts this invariance directly rather than trusting the algebra.
 *
 * Strides its triangle list across chunks like [NBodyGravity]/[MeshSprings] — a surface can
 * have thousands of triangles, all one `Force`, not one `Wind` per triangle.
 */
class Wind(
    private var triangles: List<Triangle>,
    private var velocity: VectorExpr,
    private var density: Double = 1.0,
    override val name: String? = null,
    /** Drag along the surface, as a fraction of [density]: each triangle also feels
     * `skinFriction · density · area · |w| w`, `w` the relative wind's part along it. A flag
     * streams edge-on to the wind, so the pressure alone hardly pulls on it; this - its skin
     * friction and flutter drag together - is what loads it from the hoist, growing as the
     * wind's square. 0 (the default) leaves it out. */
    private val skinFriction: Double = 0.0,
    /** How the wind's speed varies with height: the wind at height `y` is [velocity] times
     * `heightProfile(y)` (each triangle at its centroid) - e.g. [logProfile]'s slowing toward the
     * ground. null (the default) is the same everywhere. */
    private val heightProfile: ((Double) -> Double)? = null,
    /** A fluctuating part of the wind that varies from place to place - turbulence, eddies carried
     * along by the wind - added to it at each triangle's centroid (after [heightProfile]): the
     * extra velocity at a point and time. null (the default) leaves the wind uniform. */
    private val gusts: ((Vector3, Double) -> Vector3)? = null,
) : Force, UniformFieldForce, EditableFields, ParticleReferences {
    // Per-triangle multipliers on [density], parallel to [triangles]; null = all 1. Lets one wind
    // (one velocity, one editable density) push on surfaces that catch it differently - e.g. an
    // open truss presenting only a fraction of its face.
    private var weights: DoubleArray? = null

    /** Adds [added] to the surfaces this wind pushes on, each at [weight] times [density] (an
     * open truss face, say, at its solidity). Call between steps, not during [accumulate]. */
    fun addTriangles(added: List<Triangle>, weight: Double = 1.0) {
        val old = weights ?: DoubleArray(triangles.size) { 1.0 }
        weights = DoubleArray(old.size + added.size) { if (it < old.size) old[it] else weight }
        triangles = triangles + added
    }

    /** Drops every triangle with a corner among [ids] (§14.3). */
    override fun forgetParticles(ids: Set<Int>) = removeTriangles(triangles.filter { it.a in ids || it.b in ids || it.c in ids }.toSet())

    override fun editableFields(): Map<String, FieldValue> = mapOf("density" to FieldValue.Scalar(density))

    override fun setField(field: String, value: FieldValue): Boolean {
        if (field != "density" || value !is FieldValue.Scalar) return false
        density = value.value
        return true
    }

    /** requirements.md §10.4's `velocity` live-editing read path — the live evaluated vector at
     * [t] (see [currentVelocitySource] below for the companion expression-source read path).
     * Kept off [editableFields]/[FieldValue] deliberately: that mechanism has no `t` to evaluate
     * an expression against (every other `EditableFields` field today is a plain mutable number,
     * not an expression), and the edit UI this needs is a single expression-string input, not
     * the three-number x/y/z boxes a plain `FieldValue.Vector` renders as. */
    fun currentVelocity(t: Double): Vector3 = velocity.evaluate(t)

    /** §10.4's new "show the current expression source" requirement - `null` when [velocity]
     * wasn't set from a parsed expression string (its constructor default, or a native DSL
     * lambda passed directly to [VectorExpr.of]). */
    fun currentVelocitySource(): String? = velocity.source

    /** §10.4's `velocity` live-editing write path - an outright replace, same convention as
     * `ParticleStore.setMass`/`setRadius`/`Emitter.setRate`: a full replace is already the
     * time-variance-preserving option once the replacement can itself be a dynamic expression,
     * so there's no separate override layer to add. `density` is unaffected - it keeps going
     * through [editableFields]/[setField] exactly as before, unrelated to this field. */
    fun setVelocity(expr: VectorExpr) {
        velocity = expr
    }

    /** The wind *velocity* itself (§10.2's arrow renderer target) — not the resulting
     * per-triangle pressure force [accumulate] computes, which depends on each triangle's own
     * orientation/motion and isn't a spatial field in the same sense. It varies with [position]
     * only through [heightProfile] and [gusts]. */
    override fun sampleAt(position: Vector3, t: Double): Vector3 {
        val mean = heightProfile?.let { currentVelocity(t) * it(position.y) } ?: currentVelocity(t)
        return gusts?.let { mean + it(position, t) } ?: mean
    }

    /** Stops pushing on [removed] for good - e.g. the panels of a torn-apart section, whose
     * corners are no longer held together and would otherwise stretch into ever-larger
     * triangles catching ever more wind. Call between steps, not during [accumulate]. */
    fun removeTriangles(removed: Set<Triangle>) {
        if (removed.isEmpty()) return
        val w = weights
        if (w != null) weights = triangles.indices.filter { triangles[it] !in removed }.map { w[it] }.toDoubleArray()
        triangles = triangles.filter { it !in removed }
    }

    override fun accumulate(
        store: ParticleStore, groups: Groups, t: Double,
        chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int,
    ) {
        val wind = currentVelocity(t)
        val w = weights
        var i = chunkIndex
        while (i < triangles.size) {
            val triangle = triangles[i]
            val cross = crossProduct(store, triangle)
            val area = cross.length() * 0.5
            if (area > 0.0) {
                val normal = cross * (1.0 / cross.length())
                val g = gusts
                val centroid = if (heightProfile != null || g != null) triangle.centroid(store) else Vector3.ZERO
                val mean = heightProfile?.let { wind * it(centroid.y) } ?: wind
                val here = if (g != null) mean + g(centroid, t) else mean
                val relativeWind = here - triangle.averageVelocity(store)
                val rho = if (w == null) density else density * w[i]
                val along = relativeWind.dot(normal)
                var push = normal * (rho * area * along)
                if (skinFriction != 0.0) {
                    val tangential = relativeWind - normal * along
                    push += tangential * (skinFriction * rho * area * tangential.length())
                }
                val perVertex = push * (1.0 / 3.0)
                chunk.add(store.slotOf(triangle.a), perVertex)
                chunk.add(store.slotOf(triangle.b), perVertex)
                chunk.add(store.slotOf(triangle.c), perVertex)
            }
            i += chunkCount
        }
    }

    private fun crossProduct(store: ParticleStore, triangle: Triangle) =
        (store.position(triangle.b) - store.position(triangle.a))
            .cross(store.position(triangle.c) - store.position(triangle.a))

    companion object {
        /** The wind's logarithmic slowing toward the ground over terrain of roughness length
         * [roughness] (m: about 0.03 for grass), normalised to 1 at [referenceHeight]: the factor
         * `ln(y / roughness) / ln(referenceHeight / roughness)`, and none at or below [roughness]. */
        fun logProfile(roughness: Double, referenceHeight: Double): (Double) -> Double {
            val norm = kotlin.math.ln(referenceHeight / roughness)
            return { y -> if (y <= roughness) 0.0 else kotlin.math.ln(y / roughness) / norm }
        }
    }
}
