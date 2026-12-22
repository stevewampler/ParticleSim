package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import kotlin.math.floor

/**
 * A box whose opposite faces are the same place (periodic boundaries, §5.1): a particle leaving
 * through one face comes back in through the opposite one, and two particles are as far apart as
 * their nearest images - the minimum-image convention. With it a few hundred atoms stand for a
 * piece of bulk matter, with no walls. [min] is the box's low corner and [size] its edges.
 *
 * A force that reaches across the box (e.g. [LennardJones]) must reach less than half its
 * narrowest edge, so each pair has one nearest image.
 */
class PeriodicBox(val min: Vector3, val size: Vector3) {
    init {
        require(size.x > 0 && size.y > 0 && size.z > 0) { "box edges must be positive, were $size" }
    }

    val max: Vector3 get() = min + size

    /** [v] brought into the box along each axis. */
    fun wrap(v: Vector3): Vector3 = Vector3(wrap(v.x, min.x, size.x), wrap(v.y, min.y, size.y), wrap(v.z, min.z, size.z))

    /** The shortest of the displacements equal to [d] across the box. */
    fun nearestImage(d: Vector3): Vector3 =
        Vector3(d.x - size.x * Math.rint(d.x / size.x), d.y - size.y * Math.rint(d.y / size.y), d.z - size.z * Math.rint(d.z / size.z))

    /** Moves every member of [group] that has left the box back into it, through the opposite face. */
    fun wrapAll(store: ParticleStore, groups: Groups, group: String) {
        for (id in groups.membersOf(group)) {
            val s = store.slotOf(id)
            val x = store.xAt(s); val y = store.yAt(s); val z = store.zAt(s)
            val wx = wrap(x, min.x, size.x); val wy = wrap(y, min.y, size.y); val wz = wrap(z, min.z, size.z)
            if (wx != x || wy != y || wz != z) store.setPositionAt(s, wx, wy, wz)
        }
    }

    internal companion object {
        fun wrap(v: Double, lo: Double, edge: Double): Double {
            if (v >= lo && v < lo + edge) return v
            val w = v - edge * floor((v - lo) / edge)
            // Rounding can land exactly on the far face; that is the near one.
            return if (w >= lo + edge) lo else w
        }
    }
}
