package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import kotlin.math.sqrt

/**
 * Coulomb's law among charged particles of several kinds (§5.2) - e.g. ions and electrons, which
 * attract each other and repel their own kind: on each particle `k qᵢ Σ qⱼ r / (r² + ε²)^{3/2}`,
 * softened at [softening]. Each [Species] is a group whose members all carry [Species.charge]
 * (a macroparticle's whole charge).
 *
 * Summed by Barnes and Hut's tree ([BarnesHutGravity.Octree]) over all the charges together, a far
 * cell standing in with its net charge and its dipole moment about its centre: in a plasma, near
 * neutral, the force on a charge is the small difference of large pulls and pushes, and a cell
 * of ions and electrons acts mostly by how its charges are displaced - its dipole - not their
 * sum, which nearly cancels. (A tree per species, each cell as its charge at its centre, got the
 * force on an electron in a neutral ball wrong by tens of percent at θ 0.5: each tree's small
 * relative error is of a force fifty times the net one.) Near cells are summed pair by pair; a far
 * cell's charge and dipole are softened as the pairs are, so a softening as wide as the spacing
 * (which makes a lattice of charges act as a continuum) is treated alike near and far.
 *
 * Each chunk builds the same tree and works out the force on its own share of the particles (all
 * species, in order), so the result is the same for any thread count (§11).
 */
class Coulomb(
    val species: List<Species>,
    private val k: Double = CoulombCollisions.COULOMB,
    private val softening: Double,
    private val theta: Double = DEFAULT_THETA,
    override val name: String? = null,
) : Force {
    data class Species(val group: String, val charge: Double)

    override fun accumulate(store: ParticleStore, groups: Groups, t: Double, chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int) {
        val ids = ArrayList<Int>(); val charges = ArrayList<Double>()
        for (s in species) if (groups.isEnabled(s.group)) for (id in groups.membersOf(s.group)) { ids += id; charges += s.charge }
        val n = ids.size
        if (n < 2 || chunkIndex >= n) return
        val x = DoubleArray(n); val y = DoubleArray(n); val z = DoubleArray(n)
        for ((j, id) in ids.withIndex()) { val s = store.slotOf(id); x[j] = store.xAt(s); y[j] = store.yAt(s); z[j] = store.zAt(s) }
        val q = DoubleArray(n) { charges[it] }
        val tree = BarnesHutGravity.Octree(x, y, z, DoubleArray(n) { 1.0 })
        // Each node's net charge, and its dipole about its centre (the centre of its points).
        val nodes = tree.nodeCount
        val netQ = DoubleArray(nodes); val px = DoubleArray(nodes); val py = DoubleArray(nodes); val pz = DoubleArray(nodes)
        for (node in 0 until nodes) {
            for (a in tree.start[node] until tree.end[node]) {
                val j = tree.order[a]
                netQ[node] += q[j]
                px[node] += q[j] * (x[j] - tree.comX[node]); py[node] += q[j] * (y[j] - tree.comY[node]); pz[node] += q[j] * (z[j] - tree.comZ[node])
            }
        }
        val eps2 = softening * softening
        val theta2 = theta * theta
        val stack = IntArray(8 * BarnesHutGravity.MAX_DEPTH + 8)
        var i = chunkIndex
        while (i < n) {
            val tx = x[i]; val ty = y[i]; val tz = z[i]
            var ex = 0.0; var ey = 0.0; var ez = 0.0
            var top = 0
            stack[top++] = 0
            while (top > 0) {
                val node = stack[--top]
                val c = tree.firstChild[node]
                if (c < 0) {
                    for (a in tree.start[node] until tree.end[node]) {
                        val j = tree.order[a]
                        if (j == i) continue
                        val dx = tx - x[j]; val dy = ty - y[j]; val dz = tz - z[j]
                        val d2 = dx * dx + dy * dy + dz * dz + eps2
                        val w = q[j] / (d2 * sqrt(d2))
                        ex += w * dx; ey += w * dy; ez += w * dz
                    }
                    continue
                }
                val dx = tx - tree.comX[node]; val dy = ty - tree.comY[node]; val dz = tz - tree.comZ[node]
                val r2 = dx * dx + dy * dy + dz * dz
                val size = 2 * tree.half[node]
                if (size * size < theta2 * r2 && !tree.inside(node, tx, ty, tz)) {
                    // Its net charge and its dipole, both softened as the pairs are (the dipole's field is
                    // the gradient of the softened potential): (3 (p·d) d / (r² + ε²) - p) / (r² + ε²)^{3/2}.
                    val d2 = r2 + eps2
                    val inv3 = 1 / (d2 * sqrt(d2))
                    val w = netQ[node] * inv3
                    val pd = (px[node] * dx + py[node] * dy + pz[node] * dz) * 3 / d2
                    ex += w * dx + (pd * dx - px[node]) * inv3
                    ey += w * dy + (pd * dy - py[node]) * inv3
                    ez += w * dz + (pd * dz - pz[node]) * inv3
                } else {
                    for (kid in c until c + tree.children[node]) stack[top++] = kid
                }
            }
            val f = k * q[i]
            chunk.add(store.slotOf(ids[i]), Vector3(ex * f, ey * f, ez * f))
            i += chunkCount
        }
    }

    companion object {
        /**
         * Tighter than gravity's 0.5: in a neutral ball of 4000 ions and 4000 electrons (softened at
         * their spacing) the force on an interior electron, displaced 1% of the ball's size, comes
         * within 10% of the continuum's at 0.3, within 40-50% at 0.5 - the net force is a small
         * difference.
         */
        const val DEFAULT_THETA = 0.3
    }
}
