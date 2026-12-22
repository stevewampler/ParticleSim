package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Inverse-square attraction (or, with a negative [g], repulsion - Coulomb's law between like
 * charges) between every pair of particles in [group], as [NBodyGravity] but by Barnes and Hut's
 * tree ("A hierarchical O(N log N) force-calculation algorithm", Nature 324, 1986): space is cut
 * into an octree, each cell knowing its mass and centre of mass, and a cell seen from a particle
 * at an angle under [theta] (its size over its centre of mass's distance) acts as one particle at
 * that centre. The force on each particle then costs about `log n` cells, not `n` particles - the
 * cost goes as `n log n`, against the pair sum's `n²`. [theta] 0 opens every cell (the exact pair
 * sum, in a different order); 0.5 is accurate to a few parts in a thousand (rms) on a typical cloud.
 *
 * A long-range force can't use the shared collision grid (§9.3, §12.4), which only finds near
 * neighbours: the tree is its own index. Softened like [NBodyGravity]: `g mA mB r / (r² + ε²)^{3/2}`.
 *
 * Each chunk builds the same tree (deterministically, from the group's members in order) and
 * works out the force on its own share of the particles, one by one - nothing shared between
 * chunks, so the result is the same for any thread count (§11). Unlike the pair sum, a pair's
 * two forces aren't computed together, so momentum is kept only to the tree's accuracy.
 */
class BarnesHutGravity(
    private val group: String,
    private var g: Double = 6.674e-11,
    private var softening: Double = NBodyGravity.DEFAULT_SOFTENING,
    private var theta: Double = DEFAULT_THETA,
    override val name: String? = null,
) : Force, EditableFields {
    override fun editableFields(): Map<String, FieldValue> = mapOf(
        "g" to FieldValue.Scalar(g),
        "softening" to FieldValue.Scalar(softening),
        "theta" to FieldValue.Scalar(theta),
    )

    override fun setField(field: String, value: FieldValue): Boolean {
        if (value !is FieldValue.Scalar || value.value.isNaN()) return false
        when (field) {
            "g" -> g = value.value
            "softening" -> softening = value.value
            "theta" -> theta = max(value.value, 0.0)
            else -> return false
        }
        return true
    }

    override fun accumulate(
        store: ParticleStore, groups: Groups, t: Double,
        chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int,
    ) {
        if (!groups.isEnabled(group)) return
        val members = groups.membersOf(group).toList()
        if (members.size < 2 || chunkIndex >= members.size) return
        val tree = Octree(store, members)
        val eps2 = softening * softening
        val theta2 = theta * theta
        var i = chunkIndex
        while (i < members.size) {
            val f = tree.forceOn(i, g, eps2, theta2)
            chunk.add(store.slotOf(members[i]), f)
            i += chunkCount
        }
    }

    /**
     * An octree over points [x], [y], [z] weighted [m], in flat arrays. Each node covers a range of
     * [order] (the points sorted into it, octant by octant), and is a leaf - its points summed
     * directly - at [LEAF_SIZE] or fewer, or [MAX_DEPTH] deep (points on top of each other). Each
     * node knows its total weight and its centre of weight; with [strengths] (a vector per point,
     * three arrays), their sum over the node too - e.g. vortex particles' vorticity
     * ([VortexParticles]), whose sum can cancel, weighted by its size for the centre.
     */
    internal class Octree(
        internal val x: DoubleArray, internal val y: DoubleArray, internal val z: DoubleArray,
        internal val m: DoubleArray,
        private val strengths: Array<DoubleArray>? = null,
    ) {
        private val n = x.size
        internal val order = IntArray(n) { it }
        private val scratch = IntArray(n)

        private var nodes = 0
        private var cx = DoubleArray(64); private var cy = DoubleArray(64); private var cz = DoubleArray(64)
        internal var half = DoubleArray(64); private set
        internal var mass = DoubleArray(64); private set
        internal var comX = DoubleArray(64); private set
        internal var comY = DoubleArray(64); private set
        internal var comZ = DoubleArray(64); private set
        /** Each node's sum of [strengths] (empty without them). */
        internal var sumX = DoubleArray(if (strengths != null) 64 else 0); private set
        internal var sumY = DoubleArray(if (strengths != null) 64 else 0); private set
        internal var sumZ = DoubleArray(if (strengths != null) 64 else 0); private set
        internal var start = IntArray(64); private set
        internal var end = IntArray(64); private set
        internal var firstChild = IntArray(64); private set
        internal var children = IntArray(64); private set

        init {
            var minX = Double.POSITIVE_INFINITY; var minY = minX; var minZ = minX
            var maxX = Double.NEGATIVE_INFINITY; var maxY = maxX; var maxZ = maxX
            for (k in 0 until n) {
                minX = minOf(minX, x[k]); minY = minOf(minY, y[k]); minZ = minOf(minZ, z[k])
                maxX = maxOf(maxX, x[k]); maxY = maxOf(maxY, y[k]); maxZ = maxOf(maxZ, z[k])
            }
            val h = max(max(maxX - minX, maxY - minY), max(maxZ - minZ, 1e-300)) / 2 * (1 + 1e-9)
            val root = newNode((minX + maxX) / 2, (minY + maxY) / 2, (minZ + maxZ) / 2, h, 0, n)
            build(root, 0)
        }

        companion object {
            /** The [members]' positions, weighted by their masses. */
            operator fun invoke(store: ParticleStore, members: List<Int>): Octree {
                val n = members.size
                val x = DoubleArray(n); val y = DoubleArray(n); val z = DoubleArray(n); val m = DoubleArray(n)
                for ((k, id) in members.withIndex()) {
                    val s = store.slotOf(id)
                    x[k] = store.xAt(s); y[k] = store.yAt(s); z[k] = store.zAt(s); m[k] = store.massAt(s)
                }
                return Octree(x, y, z, m)
            }
        }

        private fun newNode(x0: Double, y0: Double, z0: Double, h: Double, s: Int, e: Int): Int {
            if (nodes == cx.size) grow()
            val k = nodes++
            cx[k] = x0; cy[k] = y0; cz[k] = z0; half[k] = h; start[k] = s; end[k] = e
            firstChild[k] = -1; children[k] = 0
            return k
        }

        private fun grow() {
            val size = cx.size * 2
            cx = cx.copyOf(size); cy = cy.copyOf(size); cz = cz.copyOf(size); half = half.copyOf(size)
            mass = mass.copyOf(size); comX = comX.copyOf(size); comY = comY.copyOf(size); comZ = comZ.copyOf(size)
            start = start.copyOf(size); end = end.copyOf(size); firstChild = firstChild.copyOf(size); children = children.copyOf(size)
            if (strengths != null) { sumX = sumX.copyOf(size); sumY = sumY.copyOf(size); sumZ = sumZ.copyOf(size) }
        }

        private fun octant(k: Int, node: Int): Int =
            (if (x[k] >= cx[node]) 1 else 0) or (if (y[k] >= cy[node]) 2 else 0) or (if (z[k] >= cz[node]) 4 else 0)

        private fun build(node: Int, depth: Int) {
            val s = start[node]; val e = end[node]
            var mt = 0.0; var sx = 0.0; var sy = 0.0; var sz = 0.0
            for (a in s until e) { val k = order[a]; mt += m[k]; sx += m[k] * x[k]; sy += m[k] * y[k]; sz += m[k] * z[k] }
            mass[node] = mt
            if (mt != 0.0) { comX[node] = sx / mt; comY[node] = sy / mt; comZ[node] = sz / mt }
            else { comX[node] = cx[node]; comY[node] = cy[node]; comZ[node] = cz[node] }
            if (strengths != null) {
                var ax = 0.0; var ay = 0.0; var az = 0.0
                for (a in s until e) { val k = order[a]; ax += strengths[0][k]; ay += strengths[1][k]; az += strengths[2][k] }
                sumX[node] = ax; sumY[node] = ay; sumZ[node] = az
            }
            if (e - s <= LEAF_SIZE || depth >= MAX_DEPTH) return
            // Sort the range into octants (a counting sort, stable: the same tree every time).
            val counts = IntArray(8)
            for (a in s until e) counts[octant(order[a], node)]++
            val at = IntArray(8); var sum = s
            for (o in 0 until 8) { at[o] = sum; sum += counts[o] }
            for (a in s until e) { val k = order[a]; scratch[at[octant(k, node)]++] = k }
            System.arraycopy(scratch, s, order, s, e - s)
            // The non-empty children, side by side, then each built in turn.
            val h = half[node] / 2
            var from = s; var first = -1; var made = 0
            for (o in 0 until 8) {
                if (counts[o] == 0) continue
                val c = newNode(
                    cx[node] + if (o and 1 != 0) h else -h,
                    cy[node] + if (o and 2 != 0) h else -h,
                    cz[node] + if (o and 4 != 0) h else -h,
                    h, from, from + counts[o],
                )
                if (first < 0) first = c
                made++; from += counts[o]
            }
            firstChild[node] = first; children[node] = made
            for (c in first until first + made) build(c, depth + 1)
        }

        private val stack = IntArray(8 * MAX_DEPTH + 8)

        /** The force on member [i] from all the others. */
        fun forceOn(i: Int, g: Double, eps2: Double, theta2: Double): Vector3 {
            val px = x[i]; val py = y[i]; val pz = z[i]
            var fx = 0.0; var fy = 0.0; var fz = 0.0
            var top = 0
            stack[top++] = 0
            while (top > 0) {
                val node = stack[--top]
                val c = firstChild[node]
                if (c < 0) {
                    for (a in start[node] until end[node]) {
                        val k = order[a]
                        if (k == i) continue
                        val dx = x[k] - px; val dy = y[k] - py; val dz = z[k] - pz
                        val d2 = dx * dx + dy * dy + dz * dz + eps2
                        val w = m[k] / (d2 * sqrt(d2))
                        fx += w * dx; fy += w * dy; fz += w * dz
                    }
                    continue
                }
                val dx = comX[node] - px; val dy = comY[node] - py; val dz = comZ[node] - pz
                val r2 = dx * dx + dy * dy + dz * dz
                val size = 2 * half[node]
                // Far enough, and not inside the cell: the whole cell as one particle at its centre of mass.
                if (size * size < theta2 * r2 && !inside(node, px, py, pz)) {
                    val d2 = r2 + eps2
                    val w = mass[node] / (d2 * sqrt(d2))
                    fx += w * dx; fy += w * dy; fz += w * dz
                } else {
                    for (k in c until c + children[node]) stack[top++] = k
                }
            }
            val s = g * m[i]
            return Vector3(fx * s, fy * s, fz * s)
        }

        /** How many particles and cells the force on member [i] is summed from. */
        fun interactions(i: Int, theta2: Double): Int {
            var count = 0; var top = 0
            stack[top++] = 0
            while (top > 0) {
                val node = stack[--top]
                val c = firstChild[node]
                if (c < 0) { count += end[node] - start[node]; continue }
                val dx = comX[node] - x[i]; val dy = comY[node] - y[i]; val dz = comZ[node] - z[i]
                val size = 2 * half[node]
                if (size * size < theta2 * (dx * dx + dy * dy + dz * dz) && !inside(node, x[i], y[i], z[i])) count++
                else for (k in c until c + children[node]) stack[top++] = k
            }
            return count
        }

        internal fun inside(node: Int, px: Double, py: Double, pz: Double): Boolean {
            val h = half[node]
            return kotlin.math.abs(px - cx[node]) <= h && kotlin.math.abs(py - cy[node]) <= h && kotlin.math.abs(pz - cz[node]) <= h
        }

        val nodeCount get() = nodes
    }

    companion object {
        const val DEFAULT_THETA = 0.5
        const val LEAF_SIZE = 4
        const val MAX_DEPTH = 32
    }
}
