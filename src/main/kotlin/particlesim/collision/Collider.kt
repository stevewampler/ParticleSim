package particlesim.collision

import particlesim.core.Vector3
import particlesim.core.VectorExpr
import kotlin.math.abs

/**
 * Narrow-phase result: the surface normal to push a penetrating sphere along, and how far it
 * currently penetrates. [normal] always points away from the collider, toward the particle —
 * the direction that separates them (§12.4).
 */
data class Contact(val normal: Vector3, val penetration: Double)

/**
 * A static or moving collision primitive (§12.2). Only its position is expression-capable —
 * shape parameters (a plane's normal, a sphere's radius, a box's half-extents) are fixed at
 * construction, matching what §12.2 actually marks expression-capable.
 *
 * [advance] must be called exactly once per physics step, before any [contact] queries that
 * step, so [velocity] reflects `(pos_now - pos_prev) / dt` (§12.5) rather than symbolic
 * differentiation of [position]'s expression. It defaults to zero on the very first call,
 * before a previous position exists to difference against.
 *
 * [active] is §10.4's live-editable activation state: a deactivated collider is fully inert
 * ([contact] always returns `null`, so nothing resting on it is held up — including an already
 * -settled pile, which falls straight through the instant it's deactivated, not a case this
 * guards against) and hidden (the debug renderer's wireframe draw list filters it out — see
 * [particlesim.debug.DebugRenderer]). Defaults to `true` so every collider built before this
 * behaves exactly as before. A restart rebuilds colliders from scratch, so a deactivated
 * collider comes back active on restart — the same "back to the authored scene" behavior
 * every other restart-affected piece of state already has.
 */
sealed class Collider(private val positionExpr: VectorExpr, val name: String? = null) {
    var position: Vector3 = positionExpr.evaluate(0.0)
        private set
    var velocity: Vector3 = Vector3.ZERO
        private set
    private var hasPrevious = false
    var active: Boolean = true

    fun advance(t: Double, dt: Double) {
        val newPosition = positionExpr.evaluate(t)
        velocity = if (hasPrevious) (newPosition - position) * (1.0 / dt) else Vector3.ZERO
        position = newPosition
        hasPrevious = true
    }

    /** Narrow-phase sphere-vs-this-shape test (§12.4) — pure geometry, no [ParticleStore]
     * needed. Returns `null` unconditionally while [active] is `false`, without even reaching
     * [computeContact] — a single choke point so every existing caller (there's no separate
     * "is this collider on" check anywhere else) gets deactivation for free. */
    fun contact(sphereCenter: Vector3, sphereRadius: Double): Contact? =
        if (active) computeContact(sphereCenter, sphereRadius) else null

    protected abstract fun computeContact(sphereCenter: Vector3, sphereRadius: Double): Contact?
}

/** An infinite plane through [position] (the "point") with a fixed outward [normal]. */
class PlaneCollider(
    positionExpr: VectorExpr,
    normal: Vector3,
    name: String? = null,
) : Collider(positionExpr, name) {
    // Public, matching SphereCollider's/BoxCollider's own shape fields (radius/halfExtents) -
    // the debug renderer (§10.2's "every collider as wireframe") needs it to orient a plane's
    // visual quad, the same way it already reads those other two colliders' shape fields.
    val unitNormal = normal.normalized()

    override fun computeContact(sphereCenter: Vector3, sphereRadius: Double): Contact? {
        val distance = (sphereCenter - position).dot(unitNormal)
        val penetration = sphereRadius - distance
        return if (penetration > 0.0) Contact(unitNormal, penetration) else null
    }
}

/** A solid sphere centered at [position] with fixed [radius]. */
class SphereCollider(
    positionExpr: VectorExpr,
    val radius: Double,
    name: String? = null,
) : Collider(positionExpr, name) {
    override fun computeContact(sphereCenter: Vector3, sphereRadius: Double): Contact? {
        val delta = sphereCenter - position
        val dist = delta.length()
        val penetration = (sphereRadius + radius) - dist
        if (penetration <= 0.0) return null
        // Centers coincide (dist ~ 0): no well-defined separating direction, pick an arbitrary one.
        val normal = if (dist > 1e-12) delta * (1.0 / dist) else Vector3(0.0, 1.0, 0.0)
        return Contact(normal, penetration)
    }
}

/** An axis-aligned box centered at [position] with [halfExtents] along each axis — §12.2 allows
 * "axis-aligned or oriented"; nothing else in this project has an orientation representation
 * yet, so only the axis-aligned case is implemented. */
class BoxCollider(
    positionExpr: VectorExpr,
    val halfExtents: Vector3,
    name: String? = null,
) : Collider(positionExpr, name) {
    override fun computeContact(sphereCenter: Vector3, sphereRadius: Double): Contact? {
        val local = sphereCenter - position
        val clamped = Vector3(
            local.x.coerceIn(-halfExtents.x, halfExtents.x),
            local.y.coerceIn(-halfExtents.y, halfExtents.y),
            local.z.coerceIn(-halfExtents.z, halfExtents.z),
        )
        val delta = local - clamped
        val dist = delta.length()
        if (dist > 1e-12) {
            val penetration = sphereRadius - dist
            return if (penetration > 0.0) Contact(delta * (1.0 / dist), penetration) else null
        }

        // Sphere center is inside the box: push out along whichever face is nearest.
        val faceDistances = doubleArrayOf(
            halfExtents.x - abs(local.x),
            halfExtents.y - abs(local.y),
            halfExtents.z - abs(local.z),
        )
        val axis = faceDistances.indices.minByOrNull { faceDistances[it] }!!
        val normal = when (axis) {
            0 -> Vector3(if (local.x >= 0.0) 1.0 else -1.0, 0.0, 0.0)
            1 -> Vector3(0.0, if (local.y >= 0.0) 1.0 else -1.0, 0.0)
            else -> Vector3(0.0, 0.0, if (local.z >= 0.0) 1.0 else -1.0)
        }
        return Contact(normal, faceDistances[axis] + sphereRadius)
    }
}

/**
 * A thin wall of revolution about the vertical axis through [position], holding particles
 * *inside* it - a glass hourglass, a silo with its hopper, a funnel. Its shape is [profile], the
 * wall's (radius, height above [position]) at points running upward (heights never decreasing;
 * two points at one height make a flat ring, e.g. a shelf). Inside means nearer the axis than the
 * wall at that height.
 *
 * The ends are open: a particle above the top or below the bottom point feels nothing, so a silo's
 * outlet lets grain fall out, and a closed vessel needs its own floor or lid (e.g. a
 * [PlaneCollider]). A particle that has got through the wall (outside it, within [thickness]) is
 * pushed back in; one farther outside is left alone - it isn't in this vessel.
 *
 * Not drawn by the viewer's collider wireframes (a scene draws its own mesh of the wall).
 */
class RevolvedWallCollider(
    positionExpr: VectorExpr,
    profile: List<Pair<Double, Double>>,
    val thickness: Double = 0.02,
    name: String? = null,
) : Collider(positionExpr, name) {
    val radii = DoubleArray(profile.size) { profile[it].first }
    val heights = DoubleArray(profile.size) { profile[it].second }

    init {
        require(profile.size >= 2) { "a wall needs at least two profile points" }
        for (i in 1 until profile.size) require(heights[i] >= heights[i - 1]) { "profile heights must not decrease" }
        require(radii.all { it >= 0.0 }) { "radii must not be negative" }
    }

    /** The wall's radius at height [h] above [position], or null above or below it. */
    fun radiusAt(h: Double): Double? {
        if (h < heights.first() || h > heights.last()) return null
        for (i in 1 until heights.size) {
            if (h <= heights[i] && heights[i] > heights[i - 1]) {
                val s = (h - heights[i - 1]) / (heights[i] - heights[i - 1])
                return radii[i - 1] + s * (radii[i] - radii[i - 1])
            }
        }
        return radii.last()
    }

    override fun computeContact(sphereCenter: Vector3, sphereRadius: Double): Contact? {
        val local = sphereCenter - position
        val h = local.y
        val wallR = radiusAt(h) ?: return null
        val rho = kotlin.math.sqrt(local.x * local.x + local.z * local.z)
        // The nearest point of the wall in this half-plane (rho, h).
        var best = Double.MAX_VALUE
        var bestR = 0.0
        var bestH = 0.0
        for (i in 1 until radii.size) {
            val ar = radii[i - 1]; val ah = heights[i - 1]
            val dr = radii[i] - ar; val dh = heights[i] - ah
            val len2 = dr * dr + dh * dh
            val s = if (len2 > 0.0) (((rho - ar) * dr + (h - ah) * dh) / len2).coerceIn(0.0, 1.0) else 0.0
            val cr = ar + s * dr; val ch = ah + s * dh
            val d2 = (rho - cr) * (rho - cr) + (h - ch) * (h - ch)
            if (d2 < best) { best = d2; bestR = cr; bestH = ch }
        }
        val d = kotlin.math.sqrt(best)
        val inside = rho < wallR
        if (!inside && d > thickness) return null
        val penetration = if (inside) sphereRadius - d else sphereRadius + d
        if (penetration <= 0.0) return null
        // Away from the wall toward the inside, in the half-plane, then back into 3D.
        var nr: Double
        var nh: Double
        if (d > 1e-12) {
            nr = (rho - bestR) / d; nh = (h - bestH) / d
            if (!inside) { nr = -nr; nh = -nh }
        } else {
            nr = -1.0; nh = 0.0
        }
        val radial = if (rho > 1e-12) Vector3(local.x / rho, 0.0, local.z / rho) else Vector3(1.0, 0.0, 0.0)
        return Contact(radial * nr + Vector3(0.0, nh, 0.0), penetration)
    }
}
