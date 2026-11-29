package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.surface.Surface
import particlesim.surface.Triangle
import kotlin.math.abs
import kotlin.math.sqrt

/** One cube of an [ElasticLattice], or one of its corner nodes: cube (i, j, k) spans nodes
 * (i, j, k) to (i+1, j+1, k+1). */
data class LatticeIndex(val i: Int, val j: Int, val k: Int)

/** A symmetric stress tensor in pascals, tension positive. */
data class Stress(val xx: Double, val yy: Double, val zz: Double, val xy: Double, val yz: Double, val zx: Double) {
    /** The von Mises equivalent stress: the single number compared against a ductile metal's
     * yield stress (steel yields when it reaches about 250 MPa, whatever the mix of tension,
     * compression and shear that makes it up). */
    val vonMises: Double
        get() = sqrt(0.5 * ((xx - yy) * (xx - yy) + (yy - zz) * (yy - zz) + (zz - xx) * (zz - xx)) + 3.0 * (xy * xy + yz * yz + zx * zx))

    companion object {
        val ZERO = Stress(0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
    }
}

/**
 * A solid block of elastic material (§5.1, §7) - steel, say - modelled as particles on a cubic
 * lattice joined by springs, built from a set of filled cubes ([cells]) of side [spacing]. One
 * [Force] for every spring in it, striding them across chunks like [MeshSprings].
 *
 * **Springs, cube by cube.** Each filled cube adds a spring share along its 12 edges (`k/4`) and
 * its 12 face diagonals (`k/2`), and a spring's stiffness is the sum of what every cube it
 * borders adds. Deep inside, an edge borders four cubes and a face diagonal two, so every spring
 * there has stiffness `k`; on the outside they border fewer and come out softer, as the half or
 * quarter of material around them should. Equal edge and diagonal stiffness makes the lattice
 * respond the same in every direction, with
 *
 *     E = 2.5 k / spacing,   Poisson's ratio = 1/4
 *
 * (a lattice of central springs can't have any other Poisson's ratio; steel's is 0.3). So
 * `k = E * spacing / 2.5` for a given [youngsModulus].
 *
 * **Stress.** [cellStresses] is each cube's average stress, from the tensions in its own share of
 * its springs: `sigma = (1/V) * sum of T * d (x) d / |d|` over them, `T` a spring share's tension
 * and `d` its current length and direction, `V` the cube's volume. That's exact for a cube
 * stretched evenly. [nodeStresses] carries that to the nodes by fitting a straight-line variation
 * through the cubes around each node and reading it off at the node (superconvergent patch
 * recovery) - unlike averaging the cubes a node touches, which would read the stress half a cube
 * inside, it finds the stress at the surface itself, where bending stress peaks.
 *
 * **Mass.** Every node gets the same [nodeMass]. Static stress doesn't depend on mass at all, so
 * a solid that only needs to settle under its load can use a far heavier mass than the real
 * material's to make its fastest vibration slow enough for a sensible time step ("mass scaling",
 * as explicit finite-element codes do for slow loading) - [stableNodeMass] gives the mass for a
 * given step. Weight from the real material then has to be applied as a force of its own, not
 * by gravity on [nodeMass]; [nodeVolume] gives each node's share of the material for that.
 *
 * [stiffnessDamping] (seconds) adds a dashpot across every spring proportional to its stiffness,
 * which damps the lattice's fast vibrations; damping of the slow, whole-body motion is better
 * done with linear [Drag].
 *
 * **Failure** (off unless [failure] is set). Each cube yields by von Mises, as a ductile metal
 * does: it carries a plastic strain of its own, and every step compares its stress - from its
 * springs, measured along their unloaded directions so a cube that only turns isn't stressed -
 * with [yieldStress]. Past it, the plastic strain grows by just enough to bring the von Mises
 * stress back to [yieldStress] (radial return: elastic-perfectly-plastic, the way mild steel
 * behaves, leaving a permanent set when the load comes off). Each of the cube's springs then
 * pulls toward a rest length stretched by that plastic strain along its own direction. A cube's
 * springs on their own make an isotropic material (Poisson's ratio 1/4), so the return is exact:
 * the cube yields in plain tension at [yieldStress] and in pure shear at `yieldStress / sqrt(3)`
 * (0.58 of it), as von Mises says. (Earlier each spring yielded on its own, which got tension
 * right but let shear yield at about 0.3 [yieldStress].) Forces are summed cube by cube rather
 * than spring by spring - each spring is shared by up to four cubes, each with its own plastic
 * strain - which costs about twice as much per step. A spring stretched past [ruptureStrain] of
 * its original length tears - for good (§5.4) - after contributing its force that step, like
 * [MeshSprings]' breaking; the cubes around it see it torn from the next step on, so the order
 * cubes are visited in doesn't matter.
 * Live-editable: `yieldStressMPa`, `ruptureStrainPercent` (the switch itself is the scene's).
 */
class ElasticLattice(
    store: ParticleStore,
    groups: Groups,
    val group: String,
    cells: Set<LatticeIndex>,
    val spacing: Double,
    val origin: Vector3,
    val youngsModulus: Double,
    nodeMass: Double,
    private val stiffnessDamping: Double = 0.0,
    override val name: String? = null,
    /** Each node's radius, for colliding with [particlesim.collision.Collider]s; null = none. */
    nodeRadius: Double? = null,
    /** Mild structural steel's 250 MPa by default. */
    yieldStress: Double = 250e6,
    /** Mild steel stretches about 20% before it tears. */
    ruptureStrain: Double = 0.2,
) : Force, EditableFields {
    /** Whether springs yield and tear ([yieldStress], [ruptureStrain]); off, the solid stays
     * elastic however hard it's loaded. Yielding and tearing already done stay done. */
    @Volatile var failure: Boolean = false

    var yieldStress: Double = yieldStress
        private set
    var ruptureStrain: Double = ruptureStrain
        private set

    override fun editableFields(): Map<String, FieldValue> = mapOf(
        "yieldStressMPa" to FieldValue.Scalar(yieldStress / 1e6),
        "ruptureStrainPercent" to FieldValue.Scalar(ruptureStrain * 100),
    )

    override fun setField(field: String, value: FieldValue): Boolean {
        if (value !is FieldValue.Scalar || !value.value.isFinite() || value.value <= 0.0) return false
        when (field) {
            "yieldStressMPa" -> yieldStress = value.value * 1e6
            "ruptureStrainPercent" -> ruptureStrain = value.value / 100
            else -> return false
        }
        return true
    }

    /** A spring's stiffness deep inside: [youngsModulus] times [spacing] / 2.5. */
    val bulkStiffness: Double = bulkStiffness(youngsModulus, spacing)

    val cells: List<LatticeIndex> = cells.sortedWith(compareBy({ it.i }, { it.j }, { it.k }))
    private val cellSet = cells.toSet()

    private val nodeIdByIndex = LinkedHashMap<LatticeIndex, Int>()
    private val nodeIndexById = HashMap<Int, LatticeIndex>()

    init {
        require(spacing > 0.0 && youngsModulus > 0.0 && nodeMass > 0.0)
        val corners = sortedSetOf(compareBy<LatticeIndex>({ it.i }, { it.j }, { it.k }))
        for (c in this.cells) for (d in CORNERS) corners += LatticeIndex(c.i + d.i, c.j + d.j, c.k + d.k)
        for (n in corners) {
            val id = store.create(position = restPositionOf(n), mass = ScalarExpr.of(nodeMass), radius = nodeRadius?.let { ScalarExpr.of(it) })
            groups.add(group, id)
            nodeIdByIndex[n] = id
            nodeIndexById[id] = n
        }
    }

    /** Every node's particle id, in lattice order. */
    val nodeIds: List<Int> = nodeIdByIndex.values.toList()

    fun nodeId(index: LatticeIndex): Int? = nodeIdByIndex[index]
    fun nodeId(i: Int, j: Int, k: Int): Int? = nodeIdByIndex[LatticeIndex(i, j, k)]
    fun indexOf(id: Int): LatticeIndex? = nodeIndexById[id]

    fun restPositionOf(index: LatticeIndex): Vector3 =
        origin + Vector3(index.i * spacing, index.j * spacing, index.k * spacing)

    /** Where each node sat when built, before any load. */
    val restPositions: Map<Int, Vector3> = nodeIdByIndex.entries.associate { (n, id) -> id to restPositionOf(n) }

    /** The volume of material a node stands for: an eighth of each filled cube it's a corner of. */
    fun nodeVolume(id: Int): Double {
        val n = nodeIndexById.getValue(id)
        val touching = CORNERS.count { d -> LatticeIndex(n.i - d.i, n.j - d.j, n.k - d.k) in cellSet }
        return touching / 8.0 * spacing * spacing * spacing
    }

    // ---- Springs: one entry per distinct node pair, stiffness summed over the cubes it borders.

    private val bondA: IntArray
    private val bondB: IntArray
    private val bondRest: DoubleArray
    private val bondStiffness: DoubleArray
    /** Per cube, its 24 springs (bond indices) and the stiffness share it gave each. */
    private val cellBonds: IntArray
    private val cellBondShare: DoubleArray

    init {
        val bondIndex = LinkedHashMap<Pair<Int, Int>, Int>()
        val a = ArrayList<Int>(); val b = ArrayList<Int>(); val stiffness = ArrayList<Double>()
        cellBonds = IntArray(this.cells.size * BONDS_PER_CELL)
        cellBondShare = DoubleArray(this.cells.size * BONDS_PER_CELL)
        for ((ci, c) in this.cells.withIndex()) {
            for ((bi, bond) in CELL_BONDS.withIndex()) {
                val (p, q, share) = bond
                val idP = nodeIdByIndex.getValue(LatticeIndex(c.i + p.i, c.j + p.j, c.k + p.k))
                val idQ = nodeIdByIndex.getValue(LatticeIndex(c.i + q.i, c.j + q.j, c.k + q.k))
                val key = if (idP < idQ) idP to idQ else idQ to idP
                val index = bondIndex.getOrPut(key) {
                    a += key.first; b += key.second; stiffness += 0.0
                    a.size - 1
                }
                stiffness[index] = stiffness[index] + share * bulkStiffness
                cellBonds[ci * BONDS_PER_CELL + bi] = index
                cellBondShare[ci * BONDS_PER_CELL + bi] = share * bulkStiffness
            }
        }
        bondA = a.toIntArray()
        bondB = b.toIntArray()
        bondStiffness = stiffness.toDoubleArray()
        bondRest = DoubleArray(bondA.size) { (store.position(bondB[it]) - store.position(bondA[it])).length() }
    }

    /** Each cube's plastic strain, 6 per cube in [cells] order: xx, yy, zz, then the tensor
     * shear components xy, yz, zx. Each is written only while computing its own cube. */
    private val plastic = DoubleArray(this.cells.size * 6)
    /** Each cube share's own extra permanent set, a strain along it - the part of a cube's
     * yielding that isn't an even strain of the whole cube (see the class doc). */
    private val shareSet = DoubleArray(this.cells.size * BONDS_PER_CELL)
    /** Whether each cube has ever yielded (so the others skip the plastic arithmetic). */
    private val yielded = BooleanArray(this.cells.size)
    /** Whether any cube has yielded - set at the end of a step's force pass (see [accumulate]). */
    @Volatile private var anyYielded = false

    /** For each spring, the cube shares it's made of: `cell * BONDS_PER_CELL + bond` slots. */
    private val sharesOfSpring: Array<IntArray> = run {
        val lists = Array(bondA.size) { ArrayList<Int>(4) }
        for (slot in cellBonds.indices) lists[cellBonds[slot]] += slot
        Array(bondA.size) { lists[it].toIntArray() }
    }
    /** The one cube share that checks each spring for tearing: its first. */
    private val tearCheckSlot = IntArray(bondA.size) { sharesOfSpring[it][0] }

    /** Springs that never tear (see [neverTearAt]). */
    private val untearable = BooleanArray(bondA.size)

    /** Springs attached to any of [ids] still yield but never tear - e.g. at a support that
     * bears on a single row of nodes, where the load concentrates far more than on any real
     * bearing and would otherwise tear the solid away from it. */
    fun neverTearAt(ids: Collection<Int>) {
        val set = ids.toSet()
        for (i in bondA.indices) if (bondA[i] in set || bondB[i] in set) untearable[i] = true
    }

    /** When each spring tore (§5.4: permanent); +infinity while whole. A cube counts a spring
     * torn only if it tore at an earlier time than the one being stepped (see the class doc). */
    private val tornAt = DoubleArray(bondA.size) { Double.POSITIVE_INFINITY }
    @Volatile private var anyTorn = false

    val springCount: Int get() = bondA.size

    /** Whether any spring has torn. */
    val hasTorn: Boolean get() = anyTorn

    fun isTorn(spring: Int): Boolean = tornAt[spring] != Double.POSITIVE_INFINITY

    /** The plastic strain of share [slot]'s cube along that share's direction. */
    private fun sharePlasticStrain(slot: Int): Double {
        val c = slot / BONDS_PER_CELL
        if (!yielded[c]) return 0.0
        val b = slot % BONDS_PER_CELL * 6
        val e = c * 6
        return BOND_PROJECTION[b] * plastic[e] + BOND_PROJECTION[b + 1] * plastic[e + 1] + BOND_PROJECTION[b + 2] * plastic[e + 2] +
            BOND_PROJECTION[b + 3] * plastic[e + 3] + BOND_PROJECTION[b + 4] * plastic[e + 4] + BOND_PROJECTION[b + 5] * plastic[e + 5] +
            shareSet[slot]
    }

    /** How far [spring]'s rest length has moved from its original, as a fraction of it: its
     * cubes' plastic strains along it, averaged by the stiffness each gave it. Positive
     * stretched for good, negative squeezed, 0 if none of its cubes has yielded. */
    fun plasticStrain(spring: Int): Double {
        var sum = 0.0
        for (slot in sharesOfSpring[spring]) sum += cellBondShare[slot] * sharePlasticStrain(slot)
        return sum / bondStiffness[spring]
    }

    /** [spring]'s current stretch beyond its (possibly yielded) rest length, as a fraction of
     * its original length - the elastic part, what its force comes from. 0 once torn. */
    fun elasticStrain(store: ParticleStore, spring: Int): Double {
        if (isTorn(spring)) return 0.0
        return (springLength(store, spring) - bondRest[spring]) / bondRest[spring] - plasticStrain(spring)
    }

    /** [spring]'s tension in newtons (negative: compression), elastic part only. 0 once torn. */
    fun tension(store: ParticleStore, spring: Int): Double =
        if (isTorn(spring)) 0.0 else bondStiffness[spring] * bondRest[spring] * elasticStrain(store, spring)

    /** Cube [cell]'s equivalent plastic strain, `sqrt(2/3 εp:εp)` - 0 if it never yielded. */
    fun cellPlasticStrain(cell: Int): Double {
        if (!yielded[cell]) return 0.0
        val e = cell * 6
        val sq = plastic[e] * plastic[e] + plastic[e + 1] * plastic[e + 1] + plastic[e + 2] * plastic[e + 2] +
            2.0 * (plastic[e + 3] * plastic[e + 3] + plastic[e + 4] * plastic[e + 4] + plastic[e + 5] * plastic[e + 5])
        return sqrt(2.0 / 3.0 * sq)
    }

    private fun springLength(store: ParticleStore, spring: Int): Double {
        val a = slotA[spring]; val b = slotB[spring]
        val dx = store.xAt(b) - store.xAt(a); val dy = store.yAt(b) - store.yAt(a); val dz = store.zAt(b) - store.zAt(a)
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /** Whether [spring] runs along a cube edge (rather than a face diagonal). */
    fun isEdge(spring: Int): Boolean = bondRest[spring] < spacing * 1.2

    fun springEnds(spring: Int): Pair<Int, Int> = bondA[spring] to bondB[spring]

    /** The largest permanent set of any spring ([plasticStrain], by size). */
    fun maxPlasticStrain(): Double {
        var max = 0.0
        if (!anyYielded) return 0.0
        for (i in bondA.indices) {
            val p = abs(plasticStrain(i))
            if (p > max) max = p
        }
        return max
    }

    /** For each node, the springs attached to it. */
    private val springsOfNode: Map<Int, IntArray> by lazy {
        val lists = HashMap<Int, MutableList<Int>>()
        for (i in bondA.indices) {
            lists.getOrPut(bondA[i]) { ArrayList() } += i
            lists.getOrPut(bondB[i]) { ArrayList() } += i
        }
        lists.mapValues { it.value.toIntArray() }
    }

    /** Each of [ids]' largest permanent set among the springs attached to it ([plasticStrain],
     * by size), as a fraction. */
    fun nodePlasticStrains(ids: Collection<Int>): Map<Int, Double> =
        ids.associateWith { id -> springsOfNode[id]?.maxOfOrNull { abs(plasticStrain(it)) } ?: 0.0 }

    /** Each spring's endpoints and its stiffness (summed over the cubes it borders). */
    fun springs(): List<Triple<Int, Int, Double>> = bondA.indices.map { Triple(bondA[it], bondB[it], bondStiffness[it]) }

    // Each spring's endpoints' storage slots, looked up once: the nodes live as long as the
    // lattice does, and an id lookup per endpoint per step was most of the cost.
    private val slotA = IntArray(bondA.size) { store.slotOf(bondA[it]) }
    private val slotB = IntArray(bondB.size) { store.slotOf(bondB[it]) }

    // Per-thread scratch for one cube's 24 shares: current length and unit direction.
    private val scratch = ThreadLocal.withInitial { DoubleArray(BONDS_PER_CELL * 4) }

    override fun accumulate(
        store: ParticleStore, groups: Groups, t: Double,
        chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int,
    ) {
        if (!groups.isEnabled(group)) return
        val failing = failure
        // Nothing yielded and nothing to check: each spring's force is just the sum of its cube
        // shares', so summing spring by spring (fewer of them) gives the same.
        if (!failing && !anyYielded) { accumulateElastic(store, t, chunk, chunkIndex, chunkCount); return }
        val damped = stiffnessDamping != 0.0
        val shear = youngsModulus / 2.5 // the shear modulus, at Poisson's ratio 1/4
        val volume = spacing * spacing * spacing
        val geometry = scratch.get()
        var ci = chunkIndex
        while (ci < cells.size) {
            val base = ci * BONDS_PER_CELL
            for (s in 0 until BONDS_PER_CELL) {
                val spring = cellBonds[base + s]
                val a = slotA[spring]; val b = slotB[spring]
                val dx = store.xAt(b) - store.xAt(a)
                val dy = store.yAt(b) - store.yAt(a)
                val dz = store.zAt(b) - store.zAt(a)
                // Floored so a spring crushed to nothing can't divide by zero.
                val length = maxOf(sqrt(dx * dx + dy * dy + dz * dz), MIN_LENGTH_FRACTION * bondRest[spring])
                val inv = 1.0 / length
                geometry[s * 4] = length
                geometry[s * 4 + 1] = dx * inv; geometry[s * 4 + 2] = dy * inv; geometry[s * 4 + 3] = dz * inv
            }
            if (failing) returnToYield(ci, geometry, t, shear, volume)

            val e = ci * 6
            val hasPlastic = yielded[ci]
            for (s in 0 until BONDS_PER_CELL) {
                val spring = cellBonds[base + s]
                if (tornAt[spring] < t) continue
                val length = geometry[s * 4]
                val nx = geometry[s * 4 + 1]; val ny = geometry[s * 4 + 2]; val nz = geometry[s * 4 + 3]
                val rest = bondRest[spring]
                var setStrain = 0.0
                if (hasPlastic) {
                    val pb = s * 6
                    setStrain = BOND_PROJECTION[pb] * plastic[e] + BOND_PROJECTION[pb + 1] * plastic[e + 1] + BOND_PROJECTION[pb + 2] * plastic[e + 2] +
                        BOND_PROJECTION[pb + 3] * plastic[e + 3] + BOND_PROJECTION[pb + 4] * plastic[e + 4] + BOND_PROJECTION[pb + 5] * plastic[e + 5] +
                        shareSet[base + s]
                }
                val k = cellBondShare[base + s]
                var tension = k * (length - rest * (1.0 + setStrain))
                val a = slotA[spring]; val b = slotB[spring]
                if (damped) {
                    val opening = (store.vxAt(b) - store.vxAt(a)) * nx + (store.vyAt(b) - store.vyAt(a)) * ny + (store.vzAt(b) - store.vzAt(a)) * nz
                    tension += stiffnessDamping * k * opening
                }
                chunk.add(a, nx * tension, ny * tension, nz * tension)
                chunk.add(b, -nx * tension, -ny * tension, -nz * tension)
                // Tears after this step's force (§5.4), checked by one share only.
                if (failing && tearCheckSlot[spring] == base + s && !untearable[spring] && length - rest > ruptureStrain * rest) {
                    tornAt[spring] = t
                    anyTorn = true
                }
            }
            if (yielded[ci] && !anyYielded) anyYielded = true
            ci += chunkCount
        }
    }

    /** [accumulate] for a lattice nothing in which has yielded, with failure off: spring by
     * spring, each its full stiffness. */
    private fun accumulateElastic(store: ParticleStore, t: Double, chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int) {
        val damped = stiffnessDamping != 0.0
        var i = chunkIndex
        while (i < bondA.size) {
            if (tornAt[i] < t) { i += chunkCount; continue }
            val a = slotA[i]
            val b = slotB[i]
            val dx = store.xAt(b) - store.xAt(a)
            val dy = store.yAt(b) - store.yAt(a)
            val dz = store.zAt(b) - store.zAt(a)
            val length = maxOf(sqrt(dx * dx + dy * dy + dz * dz), MIN_LENGTH_FRACTION * bondRest[i])
            val inv = 1.0 / length
            val nx = dx * inv; val ny = dy * inv; val nz = dz * inv
            var tension = bondStiffness[i] * (length - bondRest[i])
            if (damped) {
                val opening = (store.vxAt(b) - store.vxAt(a)) * nx + (store.vyAt(b) - store.vyAt(a)) * ny + (store.vzAt(b) - store.vzAt(a)) * nz
                tension += stiffnessDamping * bondStiffness[i] * opening
            }
            chunk.add(a, nx * tension, ny * tension, nz * tension)
            chunk.add(b, -nx * tension, -ny * tension, -nz * tension)
            i += chunkCount
        }
    }

    /**
     * Cube [ci]'s yielding (see the class doc), from its intact shares' elastic strains - each
     * share's total strain ([geometry]'s current length against its original) less its permanent
     * set (the cube's plastic strain along it, plus the share's own [shareSet]):
     *
     * 1. **Von Mises return.** The cube's average stress from those; past [yieldStress], the
     *    plastic strain grows along the stress deviator by just enough to bring it back.
     * 2. **What isn't even.** The shares' elastic strains less the even strain that average stress
     *    corresponds to (`C^-1 : stress`, the least-squares fit, weighted by stiffness, of an even
     *    strain to them) is the part of the cube's deformation that varies across it - bending
     *    within the cube, mostly. A share whose part of that passes the yield strain takes the
     *    excess as a set of its own - with any even part of those sets taken back out, so they
     *    leave the average stress, and step 1, alone. Without this a hinge locks: bending within
     *    each cube stays elastic however far the hinge turns.
     */
    private fun returnToYield(ci: Int, geometry: DoubleArray, t: Double, shear: Double, volume: Double) {
        val base = ci * BONDS_PER_CELL
        val e = ci * 6
        val elastic = elasticScratch.get()
        val live = liveScratch.get()
        var sxx = 0.0; var syy = 0.0; var szz = 0.0; var sxy = 0.0; var syz = 0.0; var szx = 0.0
        val wasYielded = yielded[ci]
        for (s in 0 until BONDS_PER_CELL) {
            val spring = cellBonds[base + s]
            live[s] = tornAt[spring] >= t
            if (!live[s]) continue
            val pb = s * 6
            val total = geometry[s * 4] / bondRest[spring] - 1.0
            val set = if (wasYielded) BOND_PROJECTION[pb] * plastic[e] + BOND_PROJECTION[pb + 1] * plastic[e + 1] + BOND_PROJECTION[pb + 2] * plastic[e + 2] +
                BOND_PROJECTION[pb + 3] * plastic[e + 3] + BOND_PROJECTION[pb + 4] * plastic[e + 4] + BOND_PROJECTION[pb + 5] * plastic[e + 5] +
                shareSet[base + s] else 0.0
            elastic[s] = total - set
            // T * L0 * d0 (x) d0 / V, with T = k * L0 * elastic strain.
            val w = BOND_WEIGHT[s] * elastic[s] * bulkStiffness * spacing * spacing / volume
            sxx += w * BOND_DIRECTION[pb]; syy += w * BOND_DIRECTION[pb + 1]; szz += w * BOND_DIRECTION[pb + 2]
            sxy += w * BOND_DIRECTION[pb + 3]; syz += w * BOND_DIRECTION[pb + 4]; szx += w * BOND_DIRECTION[pb + 5]
        }
        // 1. Von Mises.
        val mean = (sxx + syy + szz) / 3.0
        val dxx = sxx - mean; val dyy = syy - mean; val dzz = szz - mean
        val vonMises = sqrt(1.5 * (dxx * dxx + dyy * dyy + dzz * dzz + 2.0 * (sxy * sxy + syz * syz + szx * szx)))
        if (vonMises > yieldStress) {
            // Plastic strain increment (3/2) * (dq / 3G) * s / q, with dq the excess over yield.
            val f = 1.5 * (vonMises - yieldStress) / (3.0 * shear * vonMises)
            val pxx = f * dxx; val pyy = f * dyy; val pzz = f * dzz; val pxy = f * sxy; val pyz = f * syz; val pzx = f * szx
            plastic[e] += pxx; plastic[e + 1] += pyy; plastic[e + 2] += pzz
            plastic[e + 3] += pxy; plastic[e + 4] += pyz; plastic[e + 5] += pzx
            yielded[ci] = true
            for (s in 0 until BONDS_PER_CELL) if (live[s]) {
                val pb = s * 6
                elastic[s] -= BOND_PROJECTION[pb] * pxx + BOND_PROJECTION[pb + 1] * pyy + BOND_PROJECTION[pb + 2] * pzz +
                    BOND_PROJECTION[pb + 3] * pxy + BOND_PROJECTION[pb + 4] * pyz + BOND_PROJECTION[pb + 5] * pzx
            }
            // The deviator shrinks by 2G times the increment; the mean stress is untouched.
            sxx -= 2.0 * shear * pxx; syy -= 2.0 * shear * pyy; szz -= 2.0 * shear * pzz
            sxy -= 2.0 * shear * pxy; syz -= 2.0 * shear * pyz; szx -= 2.0 * shear * pzx
        }

        // 2. The uneven part, capped at the yield strain.
        val cap = UNEVEN_YIELD_FRACTION * yieldStress / youngsModulus
        val even = evenScratch.get()
        evenStrainOf(sxx, syy, szz, sxy, syz, szx, even)
        val excess = excessScratch.get()
        var any = false
        for (s in 0 until BONDS_PER_CELL) {
            excess[s] = 0.0
            if (!live[s]) continue
            val pb = s * 6
            val uneven = elastic[s] - (BOND_PROJECTION[pb] * even[0] + BOND_PROJECTION[pb + 1] * even[1] + BOND_PROJECTION[pb + 2] * even[2] +
                BOND_PROJECTION[pb + 3] * even[3] + BOND_PROJECTION[pb + 4] * even[4] + BOND_PROJECTION[pb + 5] * even[5])
            if (uneven > cap) { excess[s] = uneven - cap; any = true }
            else if (uneven < -cap) { excess[s] = uneven + cap; any = true }
        }
        if (!any) return
        // Take the excess's own even part back out, so the new sets don't shift the average stress.
        var axx = 0.0; var ayy = 0.0; var azz = 0.0; var axy = 0.0; var ayz = 0.0; var azx = 0.0
        for (s in 0 until BONDS_PER_CELL) if (excess[s] != 0.0) {
            val pb = s * 6
            val w = BOND_WEIGHT[s] * excess[s] * bulkStiffness * spacing * spacing / volume
            axx += w * BOND_DIRECTION[pb]; ayy += w * BOND_DIRECTION[pb + 1]; azz += w * BOND_DIRECTION[pb + 2]
            axy += w * BOND_DIRECTION[pb + 3]; ayz += w * BOND_DIRECTION[pb + 4]; azx += w * BOND_DIRECTION[pb + 5]
        }
        evenStrainOf(axx, ayy, azz, axy, ayz, azx, even)
        for (s in 0 until BONDS_PER_CELL) if (live[s]) {
            val pb = s * 6
            shareSet[base + s] += excess[s] - (BOND_PROJECTION[pb] * even[0] + BOND_PROJECTION[pb + 1] * even[1] + BOND_PROJECTION[pb + 2] * even[2] +
                BOND_PROJECTION[pb + 3] * even[3] + BOND_PROJECTION[pb + 4] * even[4] + BOND_PROJECTION[pb + 5] * even[5])
        }
        yielded[ci] = true
    }

    /** The even strain an isotropic material of [youngsModulus] and Poisson's ratio 1/4 takes
     * under the given stress, `C^-1 : stress`, into [out] (xx, yy, zz, then tensor shears). */
    private fun evenStrainOf(xx: Double, yy: Double, zz: Double, xy: Double, yz: Double, zx: Double, out: DoubleArray) {
        val nu = 0.25
        val trace = xx + yy + zz
        val inv = 1.0 / youngsModulus
        out[0] = ((1 + nu) * xx - nu * trace) * inv
        out[1] = ((1 + nu) * yy - nu * trace) * inv
        out[2] = ((1 + nu) * zz - nu * trace) * inv
        out[3] = (1 + nu) * xy * inv; out[4] = (1 + nu) * yz * inv; out[5] = (1 + nu) * zx * inv
    }

    private val evenScratch = ThreadLocal.withInitial { DoubleArray(6) }
    private val elasticScratch = ThreadLocal.withInitial { DoubleArray(BONDS_PER_CELL) }
    private val excessScratch = ThreadLocal.withInitial { DoubleArray(BONDS_PER_CELL) }
    private val liveScratch = ThreadLocal.withInitial { BooleanArray(BONDS_PER_CELL) }

    // ---- Stress.

    /** Each cube's average stress, in [cells] order. Elastic stress only: the damping
     * dashpots' share (zero once the solid has settled) is left out. */
    fun cellStresses(store: ParticleStore): Array<Stress> {
        val volume = spacing * spacing * spacing
        val positions = HashMap<Int, Vector3>(nodeIds.size * 2)
        for (id in nodeIds) positions[id] = store.position(id)
        return Array(cells.size) { ci ->
            var xx = 0.0; var yy = 0.0; var zz = 0.0; var xy = 0.0; var yz = 0.0; var zx = 0.0
            for (s in 0 until BONDS_PER_CELL) {
                val bond = cellBonds[ci * BONDS_PER_CELL + s]
                val pa = positions.getValue(bondA[bond])
                val pb = positions.getValue(bondB[bond])
                val dx = pb.x - pa.x; val dy = pb.y - pa.y; val dz = pb.z - pa.z
                val length = sqrt(dx * dx + dy * dy + dz * dz)
                // T * d (x) d / |d|
                if (isTorn(bond)) continue
                val rest = bondRest[bond] * (1.0 + sharePlasticStrain(ci * BONDS_PER_CELL + s))
                val w = cellBondShare[ci * BONDS_PER_CELL + s] * (length - rest) / length
                xx += w * dx * dx; yy += w * dy * dy; zz += w * dz * dz
                xy += w * dx * dy; yz += w * dy * dz; zx += w * dz * dx
            }
            Stress(xx / volume, yy / volume, zz / volume, xy / volume, yz / volume, zx / volume)
        }
    }

    /** For each node, the cubes its stress is read from and each one's weight. */
    private val nodeWeights: Map<Int, List<Pair<Int, Double>>> by lazy {
        val cellIndex = this.cells.withIndex().associate { (i, c) -> c to i }
        nodeIdByIndex.entries.associate { (n, id) -> id to recoveryWeights(n, cellIndex) }
    }

    /** Fits `sigma = a0 + a . (x - node)` by least squares through the centres of the cubes in
     * the 4x4x4 block around node [n] and returns the weights giving `a0`, or - where those
     * centres don't span 3D well enough to fit a slope (a solid only one cube thick there) - an
     * even average of the cubes the node touches. */
    private fun recoveryWeights(n: LatticeIndex, cellIndex: Map<LatticeIndex, Int>): List<Pair<Int, Double>> {
        val patch = ArrayList<Pair<Int, DoubleArray>>()
        for (di in -2..1) for (dj in -2..1) for (dk in -2..1) {
            val index = cellIndex[LatticeIndex(n.i + di, n.j + dj, n.k + dk)] ?: continue
            // Cube centre relative to the node, in units of spacing.
            patch += index to doubleArrayOf(1.0, di + 0.5, dj + 0.5, dk + 0.5)
        }
        val m = Array(4) { DoubleArray(4) }
        for ((_, row) in patch) for (r in 0 until 4) for (c in 0 until 4) m[r][c] += row[r] * row[c]
        val inverseRow0 = invertRow0(m)
        if (inverseRow0 != null) {
            return patch.map { (index, row) -> index to (0 until 4).sumOf { inverseRow0[it] * row[it] } }
        }
        val touching = CORNERS.mapNotNull { d -> cellIndex[LatticeIndex(n.i - d.i, n.j - d.j, n.k - d.k)] }
        return touching.map { it to 1.0 / touching.size }
    }

    /** Stress at each of [ids] (default: every node), by the patch fit through [cellStresses]
     * described above. */
    fun nodeStresses(store: ParticleStore, ids: Collection<Int> = nodeIds): Map<Int, Stress> {
        val perCell = cellStresses(store)
        val result = HashMap<Int, Stress>(ids.size * 2)
        for (id in ids) {
            var xx = 0.0; var yy = 0.0; var zz = 0.0; var xy = 0.0; var yz = 0.0; var zx = 0.0
            for ((ci, w) in nodeWeights.getValue(id)) {
                val s = perCell[ci]
                xx += w * s.xx; yy += w * s.yy; zz += w * s.zz; xy += w * s.xy; yz += w * s.yz; zx += w * s.zx
            }
            result[id] = Stress(xx, yy, zz, xy, yz, zx)
        }
        return result
    }

    /** The cube's centre at rest. */
    fun cellCentre(cell: LatticeIndex): Vector3 =
        origin + Vector3((cell.i + 0.5) * spacing, (cell.j + 0.5) * spacing, (cell.k + 0.5) * spacing)

    // ---- Skin.

    /** Cubes with a torn spring: they've come apart, so the skin leaves them out and shows the
     * faces of the cubes around them instead - the crack's two sides. */
    fun failedCells(): Set<LatticeIndex> {
        if (!anyTorn) return emptySet()
        val failed = HashSet<LatticeIndex>()
        for ((ci, c) in cells.withIndex()) {
            for (s in 0 until BONDS_PER_CELL) if (isTorn(cellBonds[ci * BONDS_PER_CELL + s])) { failed += c; break }
        }
        return failed
    }

    /** The solid's outer skin: every face of an intact cube with no intact cube on its other
     * side (none at all, or one in [failedCells]), as two triangles wound to face outward.
     *
     * Only cubes passing [keep] count, as if the rest were cut away: the faces where they meet
     * the cut-away cubes become skin too - a cross-section's cap, its nodes interior ones. */
    fun boundarySurface(name: String? = null, keep: (LatticeIndex) -> Boolean = { true }): Surface {
        val failed = failedCells()
        val triangles = ArrayList<Triangle>()
        for (c in cells) {
            if (c in failed || !keep(c)) continue
            for (axis in 0 until 3) for (sign in intArrayOf(-1, 1)) {
                val neighbour = offset(c, axis, sign)
                if (neighbour in cellSet && neighbour !in failed && keep(neighbour)) continue
                val u = (axis + 1) % 3
                val v = (axis + 2) % 3
                val base = if (sign > 0) offset(c, axis, 1) else c
                val pu = offset(base, u, 1)
                val puv = offset(pu, v, 1)
                val pv = offset(base, v, 1)
                val quad = if (sign > 0) listOf(base, pu, puv, pv) else listOf(base, pv, puv, pu)
                val ids = quad.map { nodeIdByIndex.getValue(it) }
                triangles += Triangle(ids[0], ids[1], ids[2])
                triangles += Triangle(ids[0], ids[2], ids[3])
            }
        }
        return Surface(triangles, name)
    }

    companion object {
        private const val BONDS_PER_CELL = 24
        const val MAX_SPRINGS_PER_NODE = 18
        private const val MIN_LENGTH_FRACTION = 0.05

        private val CORNERS: List<LatticeIndex> =
            (0..1).flatMap { i -> (0..1).flatMap { j -> (0..1).map { k -> LatticeIndex(i, j, k) } } }

        /** A cube's 12 edges (each a quarter share) and 12 face diagonals (each a half share),
         * as corner offsets. */
        private val CELL_BONDS: List<Triple<LatticeIndex, LatticeIndex, Double>> = buildList {
            for ((pi, p) in CORNERS.withIndex()) for (q in CORNERS.drop(pi + 1)) {
                when (abs(p.i - q.i) + abs(p.j - q.j) + abs(p.k - q.k)) {
                    1 -> add(Triple(p, q, 0.25))
                    2 -> add(Triple(p, q, 0.5))
                }
            }
        }

        /** Each of a cube's bonds' unit direction at rest as `d (x) d`: xx, yy, zz, xy, yz, zx. */
        private val BOND_DIRECTION: DoubleArray = DoubleArray(BONDS_PER_CELL * 6).also { out ->
            for ((b, bond) in CELL_BONDS.withIndex()) {
                val (p, q, _) = bond
                val dx = (q.i - p.i).toDouble(); val dy = (q.j - p.j).toDouble(); val dz = (q.k - p.k).toDouble()
                val n2 = dx * dx + dy * dy + dz * dz
                out[b * 6] = dx * dx / n2; out[b * 6 + 1] = dy * dy / n2; out[b * 6 + 2] = dz * dz / n2
                out[b * 6 + 3] = dx * dy / n2; out[b * 6 + 4] = dy * dz / n2; out[b * 6 + 5] = dz * dx / n2
            }
        }

        /** How far a cube's uneven strain (see [returnToYield]) may go before it yields, as a
         * fraction of the yield strain. In elastic bending it reaches about a sixth of the yield
         * strain across a cube of a section six cubes deep by the time the outer fibres yield, so
         * this doesn't touch elastic behaviour; any more, and a hinge's cubes keep up to twice the
         * yield stress at their faces, holding a beam well past its collapse load. */
        const val UNEVEN_YIELD_FRACTION = 0.25

        /** Each bond's stiffness share times its length squared, in units of the bulk stiffness
         * and the spacing squared: an edge's quarter share at length 1, a diagonal's half at 2. */
        private val BOND_WEIGHT: DoubleArray = DoubleArray(BONDS_PER_CELL) { b ->
            val (p, q, share) = CELL_BONDS[b]
            share * (abs(p.i - q.i) + abs(p.j - q.j) + abs(p.k - q.k))
        }

        /** What a strain tensor (xx, yy, zz, xy, yz, zx, tensor shear) dotted with these gives:
         * the strain along each bond, `d . strain . d` - the shear terms counted twice. */
        private val BOND_PROJECTION: DoubleArray = DoubleArray(BONDS_PER_CELL * 6) { i ->
            if (i % 6 < 3) BOND_DIRECTION[i] else 2.0 * BOND_DIRECTION[i]
        }

        private fun offset(c: LatticeIndex, axis: Int, by: Int) = when (axis) {
            0 -> LatticeIndex(c.i + by, c.j, c.k)
            1 -> LatticeIndex(c.i, c.j + by, c.k)
            else -> LatticeIndex(c.i, c.j, c.k + by)
        }

        /** The first row of the inverse of the symmetric 4x4 [m], or null if [m] is too close to
         * singular to trust. */
        private fun invertRow0(m: Array<DoubleArray>): DoubleArray? {
            val n = 4
            val a = Array(n) { r -> DoubleArray(2 * n) { c -> if (c < n) m[r][c] else if (c - n == r) 1.0 else 0.0 } }
            val scale = (0 until n).maxOf { abs(m[it][it]) }
            for (col in 0 until n) {
                val pivot = (col until n).maxBy { abs(a[it][col]) }
                if (abs(a[pivot][col]) < 1e-6 * scale) return null
                val tmp = a[col]; a[col] = a[pivot]; a[pivot] = tmp
                val p = a[col][col]
                for (c in 0 until 2 * n) a[col][c] /= p
                for (r in 0 until n) if (r != col) {
                    val f = a[r][col]
                    if (f != 0.0) for (c in 0 until 2 * n) a[r][c] -= f * a[col][c]
                }
            }
            return DoubleArray(n) { a[0][n + it] }
        }

        /** A spring's stiffness deep inside a lattice of material [youngsModulus] at [spacing]. */
        fun bulkStiffness(youngsModulus: Double, spacing: Double): Double = youngsModulus * spacing / 2.5

        /** The lightest node mass that keeps a lattice of material [youngsModulus] at [spacing]
         * stable at time step [dt], with margin: a node deep inside has 18 springs of
         * [bulkStiffness] on it, and at this mass the lattice's fastest vibration turns about one
         * radian per step (semi-implicit Euler's limit is two). */
        fun stableNodeMass(youngsModulus: Double, spacing: Double, dt: Double): Double =
            2.0 * MAX_SPRINGS_PER_NODE * bulkStiffness(youngsModulus, spacing) * dt * dt
    }
}
