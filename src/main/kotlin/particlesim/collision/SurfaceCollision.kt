package particlesim.collision

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.surface.Surface
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * One particle-group-vs-[Surface] collision rule (§12.4's stretch goal, promoted out of
 * speculation by §12.8's trampoline). Unlike [ParticleColliderRule]'s [Collider] — always
 * static geometry or, at most, a rigid body moving as a whole — a [Surface]'s triangles are
 * vertices of ordinary simulated particles: they deform under the mesh's own spring forces
 * every step, and a contact here must push back on them too (Newton's third law), not just
 * on the colliding particle. That's the genuinely new mechanics [SurfaceCollisionSystem] adds;
 * everything else (restitution, asymmetric compression/extension damping, the rest-velocity/
 * rest-penetration clamp) reuses [ParticleColliderRule]'s own formulas so a surface contact
 * feels like the same kind of bounce a static collider gives, not a different physical model.
 */
data class SurfaceCollisionRule(
    val group: String,
    val surface: Surface,
    val restitution: Double,
    val compressionDamping: Double = 0.0,
    val extensionDamping: Double = 0.0,
    /** Fraction of penetration corrected per step (§13.4), applied to the particle only — the
     * surface's own vertices are left to the mesh's spring forces to settle, the same way a
     * static [Collider]'s "position" never needs correcting. */
    val correctionFactor: Double = 0.2,
    /** Coulomb friction (§12.5) — see [ParticleColliderRule]'s own doc comment for the
     * static-vs-kinetic split and why static friction is a per-step *fractional* arrest rather
     * than a hard stop. Both default to `0.0` (frictionless). */
    val staticFriction: Double = 0.0,
    val kineticFriction: Double = 0.0,
    /** Whether a particle that is itself a vertex of the surface skips the triangles it's a
     * corner of - a floor's own nodes colliding with the rest of the floor but not with the
     * bays they hold up (they'd always be touching those, at no distance at all). */
    val skipOwnTriangles: Boolean = false,
)

/**
 * Resolves particle-vs-triangulated-surface contacts, mirroring [CollisionSystem]'s own
 * "caller runs this after [particlesim.physics.Integrator.step]" contract and its
 * [restVelocity]/[restPenetration] resting-contact clamp (§12.7) — same constants, same
 * meaning, just measured relative to the contact point's *interpolated* velocity (the
 * barycentric blend of the triangle's three vertex velocities) instead of a rigid collider's.
 *
 * Narrow phase is brute-force over every triangle in the rule's surface, picking whichever one
 * penetrates deepest for a given particle (there is no broad-phase partitioning here —
 * [particlesim.collision.SpatialGrid] accelerates [ParticleCollisionSystem]'s particle-particle
 * broad phase per §9.3/§12.4, but one ball against a few hundred trampoline triangles doesn't
 * need the same treatment; revisit if a surface-heavy scene ever does). The contact
 * normal points from the surface toward the particle regardless of which side it approached
 * from — deliberately two-sided, because a closest-point contact is inherently side-agnostic
 * (there is no well-defined "outward" face once the surface can deform through itself), not
 * because a trampoline specifically needs to catch from both sides.
 */
class SurfaceCollisionSystem(
    private val rules: List<SurfaceCollisionRule>,
    private val restVelocity: Double = 0.01,
    private val restPenetration: Double = 0.005,
) {
    fun resolve(store: ParticleStore, groups: Groups, t: Double, dt: Double) {
        // One grid a surface, shared by every rule against it, padded for the largest particle
        // any of them brings.
        val grids = java.util.IdentityHashMap<Surface, TriangleGrid>()
        for (rule in rules) {
            val surface = rule.surface
            if (surface.triangles.size < GRID_MIN_TRIANGLES || grids.containsKey(surface)) continue
            var maxRadius = 0.0
            for (other in rules) if (other.surface === surface && groups.isEnabled(other.group)) {
                for (id in groups.membersOf(other.group)) maxRadius = maxOf(maxRadius, store.radius(id) ?: 0.0)
            }
            grids[surface] = TriangleGrid(store, surface.triangles, maxRadius)
        }
        for (rule in rules) {
            if (!groups.isEnabled(rule.group)) continue
            val members = groups.membersOf(rule.group)
            val triangles = rule.surface.triangles
            val grid = grids[rule.surface]
            for (id in members) {
                val radius = store.radius(id) ?: continue
                val position = store.position(id)
                val contact = (if (grid != null) grid.deepestContact(store, id, position, radius, rule.skipOwnTriangles)
                else deepestContact(store, triangles, id, position, radius, rule.skipOwnTriangles)) ?: continue
                respond(store, id, contact, rule)
            }
        }
    }

    /**
     * A broad phase for a surface of many triangles: a uniform grid, its cells a third of the
     * largest triangle's bounding box across, each triangle listed in every cell its box overlaps -
     * padded by twice the largest particle radius (one for the particle, one for the vertices a
     * contact earlier in the same pass may have nudged). A particle then looks only at its own
     * cell's triangles, listed in triangle order, so the deepest contact (and which of two equal
     * ones wins) is exactly what looking at them all would give.
     */
    private inner class TriangleGrid(store: ParticleStore, private val triangles: List<particlesim.surface.Triangle>, maxRadius: Double) {
        private val cells = HashMap<Long, IntArray>()
        private val size: Double
        /** Each triangle's three vertex slots, looked up once. */
        private val slots = IntArray(triangles.size * 3).also { s ->
            for ((i, tri) in triangles.withIndex()) { s[i * 3] = store.slotOf(tri.a); s[i * 3 + 1] = store.slotOf(tri.b); s[i * 3 + 2] = store.slotOf(tri.c) }
        }

        init {
            val n = triangles.size
            val box = DoubleArray(n * 6)
            var largest = 0.0
            val pad = 2 * maxRadius
            for ((i, tri) in triangles.withIndex()) {
                val a = store.position(tri.a); val b = store.position(tri.b); val c = store.position(tri.c)
                box[i * 6] = minOf(a.x, b.x, c.x) - pad; box[i * 6 + 1] = maxOf(a.x, b.x, c.x) + pad
                box[i * 6 + 2] = minOf(a.y, b.y, c.y) - pad; box[i * 6 + 3] = maxOf(a.y, b.y, c.y) + pad
                box[i * 6 + 4] = minOf(a.z, b.z, c.z) - pad; box[i * 6 + 5] = maxOf(a.z, b.z, c.z) + pad
                largest = maxOf(largest, box[i * 6 + 1] - box[i * 6], box[i * 6 + 3] - box[i * 6 + 2], box[i * 6 + 5] - box[i * 6 + 4])
            }
            size = maxOf(largest / CELLS_ACROSS_LARGEST, 2 * pad, 1e-6)
            val lists = HashMap<Long, MutableList<Int>>()
            for (i in 0 until n) {
                for (cx in cell(box[i * 6])..cell(box[i * 6 + 1]))
                    for (cy in cell(box[i * 6 + 2])..cell(box[i * 6 + 3]))
                        for (cz in cell(box[i * 6 + 4])..cell(box[i * 6 + 5]))
                            lists.getOrPut(key(cx, cy, cz)) { ArrayList() }.add(i)
            }
            for ((k, list) in lists) cells[k] = list.toIntArray()
        }

        private fun cell(x: Double): Int = kotlin.math.floor(x / size).toInt()
        private fun key(x: Int, y: Int, z: Int): Long =
            ((x.toLong() and 0x1FFFFF) shl 42) or ((y.toLong() and 0x1FFFFF) shl 21) or (z.toLong() and 0x1FFFFF)

        /** The deepest contact among the triangles in [p]'s cell, in triangle order. */
        fun deepestContact(store: ParticleStore, id: Int, p: Vector3, radius: Double, skipOwn: Boolean): TriangleContact? {
            val near = cells[key(cell(p.x), cell(p.y), cell(p.z))] ?: return null
            var best: TriangleContact? = null
            for (i in near) {
                val triangle = triangles[i]
                if (skipOwn && (triangle.a == id || triangle.b == id || triangle.c == id)) continue
                if (outsideSlots(store, slots[i * 3], slots[i * 3 + 1], slots[i * 3 + 2], p, radius)) continue
                best = closer(store, triangle, p, radius, best)
            }
            return best
        }
    }

    private class TriangleContact(
        val normal: Vector3,
        val penetration: Double,
        val a: Int, val b: Int, val c: Int,
        val u: Double, val v: Double, val w: Double,
    )

    private fun deepestContact(store: ParticleStore, triangles: List<particlesim.surface.Triangle>, id: Int, particlePos: Vector3, radius: Double, skipOwn: Boolean): TriangleContact? {
        var best: TriangleContact? = null
        for (triangle in triangles) {
            if (skipOwn && (triangle.a == id || triangle.b == id || triangle.c == id)) continue
            if (outsideSlots(store, store.slotOf(triangle.a), store.slotOf(triangle.b), store.slotOf(triangle.c), particlePos, radius)) continue
            best = closer(store, triangle, particlePos, radius, best)
        }
        return best
    }

    /** [best], or [triangle]'s contact with the particle if it has one and it's deeper. */
    private fun closer(store: ParticleStore, triangle: particlesim.surface.Triangle, particlePos: Vector3, radius: Double, best: TriangleContact?): TriangleContact? {
        val closest = triangle.closestPoint(store, particlePos)
        val delta = particlePos - closest.point
        val dist = delta.length()
        val penetration = radius - dist
        if (penetration <= 0.0) return best
        // Degenerate only when the particle center sits exactly on the surface point; an
        // arbitrary normal here is no worse than SphereCollider's own coincident-centers case.
        val normal = if (dist > 1e-12) delta * (1.0 / dist) else Vector3(0.0, 1.0, 0.0)
        return if (best == null || penetration > best.penetration) {
            TriangleContact(normal, penetration, triangle.a, triangle.b, triangle.c, closest.u, closest.v, closest.w)
        } else best
    }

    /** Whether [p] is clear of the triangle on slots [sa] [sb] [sc]'s bounding box by more than
     * [r] - so it can't be touching it. */
    private fun outsideSlots(store: ParticleStore, sa: Int, sb: Int, sc: Int, p: Vector3, r: Double): Boolean {
        val ax = store.xAt(sa); val bx = store.xAt(sb); val cx = store.xAt(sc)
        if (p.x + r < minOf(ax, bx, cx) || p.x - r > maxOf(ax, bx, cx)) return true
        val ay = store.yAt(sa); val by = store.yAt(sb); val cy = store.yAt(sc)
        if (p.y + r < minOf(ay, by, cy) || p.y - r > maxOf(ay, by, cy)) return true
        val az = store.zAt(sa); val bz = store.zAt(sb); val cz = store.zAt(sc)
        return p.z + r < minOf(az, bz, cz) || p.z - r > maxOf(az, bz, cz)
    }

    private fun respond(store: ParticleStore, id: Int, contact: TriangleContact, rule: SurfaceCollisionRule) {
        val massP = store.mass(id)
        val massA = store.mass(contact.a)
        val massB = store.mass(contact.b)
        val massC = store.mass(contact.c)

        val velP = store.velocity(id)
        val velA = store.velocity(contact.a)
        val velB = store.velocity(contact.b)
        val velC = store.velocity(contact.c)
        val contactVel = velA * contact.u + velB * contact.v + velC * contact.w

        val relVelVector = velP - contactVel
        val relVel = relVelVector.dot(contact.normal)
        val isResting = abs(relVel) < restVelocity && contact.penetration < restPenetration

        val newRelVel = when {
            isResting -> 0.0
            relVel < 0.0 -> -rule.restitution * relVel / sqrt(1.0 + rule.compressionDamping)
            else -> relVel / sqrt(1.0 + rule.extensionDamping)
        }
        val deltaRelVel = newRelVel - relVel

        // Impulse J along the normal that produces exactly deltaRelVel of relative-velocity
        // change: v_p' = v_p + (J/m_p)n, v_i' = v_i - (J*w_i/m_i)n for each vertex i, so
        // relVel' - relVel = J*(1/m_p + sum(w_i^2/m_i)) - solve for J. The same invMassSum
        // scalar is valid for *any* direction, not just the normal (no rotational inertia
        // anywhere in this engine) - friction below reuses it unchanged.
        val invMassSum = (1.0 / massP) +
            (contact.u * contact.u / massA) + (contact.v * contact.v / massB) + (contact.w * contact.w / massC)
        val impulse = deltaRelVel / invMassSum

        val tangentialDelta = relVelVector - contact.normal * relVel
        val tangentialSpeed = tangentialDelta.length()
        val frictionImpulse = if (tangentialSpeed > 1e-9) {
            if (isResting) {
                if (rule.staticFriction > 0.0) {
                    tangentialDelta * (-rule.staticFriction.coerceIn(0.0, 1.0) / invMassSum)
                } else {
                    Vector3.ZERO
                }
            } else if (rule.kineticFriction > 0.0) {
                val tangentDir = tangentialDelta * (1.0 / tangentialSpeed)
                val maxStopImpulse = tangentialSpeed / invMassSum
                val frictionMag = min(rule.kineticFriction * abs(impulse), maxStopImpulse)
                tangentDir * -frictionMag
            } else {
                Vector3.ZERO
            }
        } else {
            Vector3.ZERO
        }
        val totalImpulse = contact.normal * impulse + frictionImpulse

        store.setVelocity(id, velP + totalImpulse * (1.0 / massP))
        store.setVelocity(contact.a, velA - totalImpulse * (contact.u / massA))
        store.setVelocity(contact.b, velB - totalImpulse * (contact.v / massB))
        store.setVelocity(contact.c, velC - totalImpulse * (contact.w / massC))

        store.setPosition(id, store.position(id) + contact.normal * (contact.penetration * rule.correctionFactor))
    }

    private companion object {
        /** Fewer triangles than this are quicker looked at one by one. */
        const val GRID_MIN_TRIANGLES = 32
        /** How many grid cells span the largest triangle's box. */
        const val CELLS_ACROSS_LARGEST = 3.0
    }
}
