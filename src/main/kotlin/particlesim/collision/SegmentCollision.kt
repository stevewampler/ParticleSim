package particlesim.collision

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import kotlin.math.sqrt

/**
 * Spheres against straight members (§12.4, §12.5): a particle of a rule's [SegmentCollisionRule.group]
 * colliding with the segments between pairs of other particles - debris falling through a steel
 * frame hits its beams and columns, not only its nodes. Each segment is a capsule of [radius]
 * round the line between its two end particles; [active] says which segments are there (a torn
 * member isn't).
 *
 * A contact at the point a fraction `s` along the segment from `a` is a collision between the
 * sphere and that point, the point's mass being the two ends' shared by lever arm: the inverse
 * effective mass is `1/m + (1-s)²/m_a + s²/m_b`. The normal impulse `j` (with restitution) goes
 * to the sphere, and `-j (1-s)` and `-j s` to the two ends, so momentum is kept exactly; kinetic
 * friction acts the same way along the slip, never more than stops it. Overlap is corrected on
 * the sphere alone ([SegmentCollisionRule.correctionFactor] of it a step) - it is the light one.
 *
 * Broad phase: the standing segments go into the shared [SpatialGrid], listed at points along
 * each no more than a cell apart, in cells at least twice as wide as a sphere's radius plus
 * [radius]; each sphere looks only at the segments in the cells round it. The grid is rebuilt each
 * call, so spawned and destroyed spheres and torn members need no bookkeeping. Contacts are
 * resolved sphere by sphere in id order, each sphere's segments in the grid's order (fixed by the
 * order they were listed in), so the result doesn't depend on the thread count.
 */
class SegmentCollisionSystem(
    private val segments: List<Pair<Int, Int>>,
    private val radius: Double,
    private val rules: List<SegmentCollisionRule>,
    private val active: (Int) -> Boolean = { true },
) {
    var contacts = 0L
        private set

    fun resolve(store: ParticleStore, groups: Groups) {
        for (rule in rules) resolve(store, groups, rule)
    }

    private var stamp = IntArray(0)
    private var pass = 0
    // Each segment's ends this call (collisions change the ends' velocities, never their positions).
    private val ax = DoubleArray(segments.size); private val ay = DoubleArray(segments.size); private val az = DoubleArray(segments.size)
    private val bx = DoubleArray(segments.size); private val by = DoubleArray(segments.size); private val bz = DoubleArray(segments.size)

    private fun resolve(store: ParticleStore, groups: Groups, rule: SegmentCollisionRule) {
        val members = groups.membersOf(rule.group)
        if (members.isEmpty()) return
        var maxR = 0.0
        for (id in members) maxR = maxOf(maxR, store.radius(id) ?: 0.0)
        // Each standing segment is listed at points along it no more than a cell apart, so every
        // point of it is within half a cell of one; a sphere that can touch it is then within
        // reach + half a cell of that point, which the 3×3×3 cells round the sphere cover if a
        // cell is at least twice the reach.
        val reach = maxR + radius
        val cell = maxOf(2 * reach, rule.minCellSize)
        val grid = SpatialGrid(cell)
        for ((k, seg) in segments.withIndex()) {
            if (!active(k)) continue
            val (a, b) = seg
            if (!store.contains(a) || !store.contains(b)) continue
            val pa = store.position(a); val pb = store.position(b)
            ax[k] = pa.x; ay[k] = pa.y; az[k] = pa.z; bx[k] = pb.x; by[k] = pb.y; bz[k] = pb.z
            val n = maxOf(1, kotlin.math.ceil((pb - pa).length() / cell).toInt())
            for (i in 0..n) grid.insert(k, pa + (pb - pa) * (i.toDouble() / n))
        }
        if (stamp.size < segments.size) stamp = IntArray(segments.size)
        val candidates = ArrayList<Int>()
        for (id in members.sorted()) {
            pass++
            candidates.clear()
            val p0 = store.position(id)
            grid.forEachNeighbor(p0) { k -> if (stamp[k] != pass) { stamp[k] = pass; candidates += k } }
            if (candidates.isEmpty()) continue
            val contact = (store.radius(id) ?: 0.0) + radius
            for (k in candidates) {
                // Cheap reject on the cached ends, before touching the store.
                val p = if (moved) store.position(id) else p0
                val ex = bx[k] - ax[k]; val ey = by[k] - ay[k]; val ez = bz[k] - az[k]
                val len2 = ex * ex + ey * ey + ez * ez
                val dx = p.x - ax[k]; val dy = p.y - ay[k]; val dz = p.z - az[k]
                val f = if (len2 < 1e-18) 0.0 else ((dx * ex + dy * ey + dz * ez) / len2).coerceIn(0.0, 1.0)
                val qx = dx - ex * f; val qy = dy - ey * f; val qz = dz - ez * f
                if (qx * qx + qy * qy + qz * qz >= contact * contact) continue
                collide(store, rule, id, segments[k].first, segments[k].second)
            }
            moved = false
        }
    }

    private var moved = false

    private fun collide(store: ParticleStore, rule: SegmentCollisionRule, id: Int, a: Int, b: Int) {
        val pa = store.position(a); val pb = store.position(b)
        val p = store.position(id)
        val ab = pb - pa
        val len2 = ab.lengthSquared()
        val s = if (len2 < 1e-18) 0.0 else ((p - pa).dot(ab) / len2).coerceIn(0.0, 1.0)
        val q = pa + ab * s
        val d = p - q
        val dist = sqrt(d.lengthSquared())
        val contact = (store.radius(id) ?: 0.0) + radius
        if (dist >= contact || dist < 1e-12) return
        contacts++
        val n = d * (1.0 / dist)
        val invM = 1.0 / store.mass(id)
        val invA = 1.0 / store.mass(a); val invB = 1.0 / store.mass(b)
        val wa = 1 - s; val wb = s
        val invEff = invM + wa * wa * invA + wb * wb * invB
        val v = store.velocity(id)
        val va = store.velocity(a); val vb = store.velocity(b)
        val rel = v - (va * wa + vb * wb)
        val vn = rel.dot(n)
        var impulse = Vector3.ZERO
        if (vn < 0) {
            val j = -(1 + rule.restitution) * vn / invEff
            impulse = n * j
            // Kinetic friction against the slip, at most what stops it.
            val slip = rel - n * vn
            val slipSpeed = slip.length()
            if (slipSpeed > 1e-12 && rule.friction > 0) {
                val jt = minOf(rule.friction * j, slipSpeed / invEff)
                impulse -= slip * (jt / slipSpeed)
            }
            store.setVelocity(id, v + impulse * invM)
            store.setVelocity(a, va - impulse * (wa * invA))
            store.setVelocity(b, vb - impulse * (wb * invB))
        }
        store.setPosition(id, p + n * ((contact - dist) * rule.correctionFactor))
        moved = true
    }
}

/** How [group]'s spheres meet a [SegmentCollisionSystem]'s members. */
data class SegmentCollisionRule(
    val group: String,
    val restitution: Double = 0.0,
    val friction: Double = 0.0,
    val correctionFactor: Double = 0.5,
    /** Grid cells are at least this wide: wider cells list each long member at fewer points. */
    val minCellSize: Double = 1.0,
)
