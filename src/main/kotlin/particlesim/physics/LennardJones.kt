package particlesim.physics

import particlesim.collision.SpatialGrid
import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import kotlin.math.pow

/**
 * The Lennard-Jones potential between every pair of atoms in [group] (§5.1): a steep repulsion
 * where their electron clouds overlap and a weak van der Waals attraction farther out,
 * `U(r) = 4ε [(σ/r)¹² − (σ/r)⁶]`. The force is zero at `r = 2^(1/6) σ`, where a pair rests, and
 * [epsilon] is the well's depth there. Noble-gas atoms (argon: ε/k = 120 K, σ = 0.34 nm) are
 * close to it, and so are their crystal, liquid and vapour.
 *
 * Cut off at [cutoff] (2.5 σ, as is usual: the attraction there is under 2% of its deepest), and
 * shifted so the potential is zero at the cutoff - so a pair crossing it changes nothing's
 * energy, and a run with no thermostat keeps its energy ([potentialEnergy] is of the shifted
 * potential). Only pairs within the cutoff count, so the neighbours come from the shared spatial
 * grid (§9.3, §12.4), cells a cutoff across.
 *
 * With a [box] the atoms are in periodic boundaries ([PeriodicBox]): each atom feels its
 * neighbours' nearest images. The grid then also holds a copy of each atom within a cutoff of a
 * face, shifted across the box, so the search is the same plain neighbour search.
 *
 * Each chunk builds the same grid and works out the whole force on its own share of the atoms,
 * from all its neighbours in the grid's order - nothing shared between chunks, so the result is
 * the same for any thread count (§11).
 */
class LennardJones(
    private val group: String,
    private var epsilon: Double = 1.0,
    private var sigma: Double = 1.0,
    val cutoff: Double = DEFAULT_CUTOFF * sigma,
    val box: PeriodicBox? = null,
    override val name: String? = null,
) : Force, EditableFields {
    init {
        require(cutoff > 0) { "cutoff must be positive, was $cutoff" }
        if (box != null) {
            val narrowest = minOf(box.size.x, box.size.y, box.size.z)
            require(narrowest >= 2 * cutoff) { "the box ($narrowest across) must be at least twice the cutoff ($cutoff)" }
        }
    }

    override fun editableFields(): Map<String, FieldValue> = mapOf(
        "epsilon" to FieldValue.Scalar(epsilon),
        "sigma" to FieldValue.Scalar(sigma),
    )

    override fun setField(field: String, value: FieldValue): Boolean {
        if (value !is FieldValue.Scalar || value.value.isNaN() || value.value <= 0) return false
        when (field) {
            "epsilon" -> epsilon = value.value
            // The cutoff stays where it is, so sigma can't grow past it.
            "sigma" -> sigma = minOf(value.value, cutoff / 1.2)
            else -> return false
        }
        return true
    }

    /** The potential between two atoms [r] apart, shifted to zero at the cutoff; 0 beyond it. */
    fun pairPotential(r: Double): Double = if (r >= cutoff) 0.0 else lj(r * r) - lj(cutoff * cutoff)

    /** The force between two atoms [r] apart, positive pushing them apart; 0 beyond the cutoff. */
    fun pairForce(r: Double): Double {
        if (r >= cutoff) return 0.0
        val s6 = (sigma * sigma / (r * r)).pow(3)
        return 24 * epsilon * (2 * s6 * s6 - s6) / r
    }

    private fun lj(r2: Double): Double {
        val s6 = (sigma * sigma / r2).pow(3)
        return 4 * epsilon * (s6 * s6 - s6)
    }

    override fun accumulate(
        store: ParticleStore, groups: Groups, t: Double,
        chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int,
    ) {
        if (!groups.isEnabled(group)) return
        val members = groups.membersOf(group).toList()
        if (members.size < 2 || chunkIndex >= members.size) return
        val near = Neighbours(store, members, cutoff, box)
        val rc2 = cutoff * cutoff
        val sig2 = sigma * sigma
        var i = chunkIndex
        while (i < members.size) {
            var fx = 0.0; var fy = 0.0; var fz = 0.0
            near.forEach(i) { dx, dy, dz, r2 ->
                if (r2 < rc2) {
                    val inv2 = sig2 / r2
                    val s6 = inv2 * inv2 * inv2
                    val f = 24 * epsilon * (2 * s6 * s6 - s6) / r2
                    fx += f * dx; fy += f * dy; fz += f * dz
                }
            }
            chunk.add(store.slotOf(members[i]), Vector3(fx, fy, fz))
            i += chunkCount
        }
    }

    /** The group's potential energy: the shifted potential summed over every pair within the cutoff. */
    fun potentialEnergy(store: ParticleStore, groups: Groups): Double {
        val members = groups.membersOf(group).toList()
        if (members.size < 2) return 0.0
        val near = Neighbours(store, members, cutoff, box)
        val rc2 = cutoff * cutoff
        val shift = lj(rc2)
        var sum = 0.0
        for (i in members.indices) near.forEach(i) { _, _, _, r2 -> if (r2 < rc2) sum += lj(r2) - shift }
        return sum / 2 // each pair was counted from both ends
    }

    /**
     * The group's virial, `Σ r_ij · f_ij` over every pair within the cutoff (ε) - the force each
     * pair pushes apart with, times how far apart they are, the nearest images across a periodic
     * box's faces. With the kinetic energy it gives the pressure: `P V = N k T + W / 3`.
     */
    fun virial(store: ParticleStore, groups: Groups): Double {
        val members = groups.membersOf(group).toList()
        if (members.size < 2) return 0.0
        val near = Neighbours(store, members, cutoff, box)
        val rc2 = cutoff * cutoff
        val sig2 = sigma * sigma
        var sum = 0.0
        for (i in members.indices) near.forEach(i) { _, _, _, r2 ->
            if (r2 < rc2) { val inv2 = sig2 / r2; val s6 = inv2 * inv2 * inv2; sum += 24 * epsilon * (2 * s6 * s6 - s6) }
        }
        return sum / 2 // each pair was counted from both ends
    }

    /** How many other members are within [radius] (at most the cutoff) of each member, in the group's order. */
    fun neighbourCounts(store: ParticleStore, groups: Groups, radius: Double): IntArray {
        require(radius <= cutoff) { "radius $radius is past the cutoff $cutoff" }
        val members = groups.membersOf(group).toList()
        val near = Neighbours(store, members, cutoff, box)
        val r2max = radius * radius
        return IntArray(members.size) { i -> var n = 0; near.forEach(i) { _, _, _, r2 -> if (r2 < r2max) n++ }; n }
    }

    /**
     * The members' positions (in the box, if there is one) in a grid a cutoff across, with each
     * member's shifted copies near a face alongside - entry `k` in the grid is member `k / 27`
     * shifted by `k % 27` (an offset of -1, 0 or 1 box edges on each axis, 13 being none).
     */
    private class Neighbours(store: ParticleStore, members: List<Int>, cutoff: Double, val box: PeriodicBox?) {
        val x = DoubleArray(members.size); val y = DoubleArray(members.size); val z = DoubleArray(members.size)
        val grid = SpatialGrid(cutoff)
        private val ex = box?.size?.x ?: 0.0; private val ey = box?.size?.y ?: 0.0; private val ez = box?.size?.z ?: 0.0

        init {
            for ((k, id) in members.withIndex()) {
                val s = store.slotOf(id)
                if (box == null) {
                    x[k] = store.xAt(s); y[k] = store.yAt(s); z[k] = store.zAt(s)
                } else {
                    x[k] = PeriodicBox.wrap(store.xAt(s), box.min.x, ex)
                    y[k] = PeriodicBox.wrap(store.yAt(s), box.min.y, ey)
                    z[k] = PeriodicBox.wrap(store.zAt(s), box.min.z, ez)
                }
            }
            for (k in members.indices) {
                if (box == null) { grid.insert(k * 27 + NO_SHIFT, Vector3(x[k], y[k], z[k])); continue }
                for (shift in 0 until 27) {
                    val px = x[k] + (shift % 3 - 1) * ex; val py = y[k] + (shift / 3 % 3 - 1) * ey; val pz = z[k] + (shift / 9 - 1) * ez
                    // Only copies within a cutoff of the box can be anyone's neighbour.
                    if (shift != NO_SHIFT && (px < box.min.x - cutoff || px > box.min.x + ex + cutoff ||
                            py < box.min.y - cutoff || py > box.min.y + ey + cutoff ||
                            pz < box.min.z - cutoff || pz > box.min.z + ez + cutoff)) continue
                    grid.insert(k * 27 + shift, Vector3(px, py, pz))
                }
            }
        }

        /** Calls [action] with the displacement from each neighbour (copy) of member [i] to it, and its square. */
        inline fun forEach(i: Int, action: (dx: Double, dy: Double, dz: Double, r2: Double) -> Unit) {
            grid.forEachNeighbor(Vector3(x[i], y[i], z[i])) { k ->
                val j = k / 27; val shift = k % 27
                if (j != i || shift != NO_SHIFT) {
                    val dx = x[i] - (x[j] + (shift % 3 - 1) * ex)
                    val dy = y[i] - (y[j] + (shift / 3 % 3 - 1) * ey)
                    val dz = z[i] - (z[j] + (shift / 9 - 1) * ez)
                    action(dx, dy, dz, dx * dx + dy * dy + dz * dz)
                }
            }
        }
    }

    companion object {
        /** The usual cutoff, in σ. */
        const val DEFAULT_CUTOFF = 2.5
        /** Where a pair rests, in σ: `2^(1/6)`. */
        val REST_DISTANCE = 2.0.pow(1.0 / 6)
        private const val NO_SHIFT = 13
    }
}
