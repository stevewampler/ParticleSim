package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [ElasticLattice]: springs assembled cube by cube, calibrated to a Young's modulus, with
 * stress read back from the spring tensions. */
class ElasticLatticeTest {
    private val e = 200e9
    private val a = 0.05

    private fun box(nx: Int, ny: Int, nz: Int): Set<LatticeIndex> =
        (0 until nx).flatMap { i -> (0 until ny).flatMap { j -> (0 until nz).map { k -> LatticeIndex(i, j, k) } } }.toSet()

    private fun lattice(cells: Set<LatticeIndex>, store: ParticleStore = ParticleStore(), groups: Groups = Groups()) =
        ElasticLattice(store, groups, "solid", cells, a, Vector3(1.0, 2.0, 3.0), e, nodeMass = 1.0)

    /** Moves every node to where the uniform strain (exx, eyy, ezz) takes it. */
    private fun strain(lattice: ElasticLattice, store: ParticleStore, exx: Double, eyy: Double, ezz: Double) {
        for ((id, rest) in lattice.restPositions) {
            val d = rest - lattice.origin
            store.setPosition(id, lattice.origin + Vector3(d.x * (1 + exx), d.y * (1 + eyy), d.z * (1 + ezz)))
        }
    }

    private fun netForces(lattice: ElasticLattice, store: ParticleStore, groups: Groups): Map<Int, Vector3> {
        val chunk = ChunkAccumulator(store.capacity)
        lattice.accumulate(store, groups, 0.0, chunk, 0, 1)
        return lattice.nodeIds.associateWith { chunk.at(store.slotOf(it)) }
    }

    @Test
    fun `a spring's stiffness is the sum of the shares of the cubes it borders`() {
        val k = ElasticLattice.bulkStiffness(e, a)
        val one = lattice(box(1, 1, 1))
        assertEquals(8, one.nodeIds.size)
        assertEquals(24, one.springCount)
        val byLength = one.springs().groupBy { (p, q, _) -> (one.restPositions.getValue(p) - one.restPositions.getValue(q)).length() > a * 1.2 }
        assertTrue(byLength.getValue(false).all { abs(it.third - k / 4) < 1e-6 * k }, "edges get a quarter")
        assertTrue(byLength.getValue(true).all { abs(it.third - k / 2) < 1e-6 * k }, "face diagonals get a half")

        // Deep inside a 3x3x3 block, every spring around the middle node is full strength.
        val block = lattice(box(3, 3, 3))
        val middle = block.nodeId(1, 1, 1)!!
        val around = block.springs().filter { it.first == middle || it.second == middle }
        assertEquals(ElasticLattice.MAX_SPRINGS_PER_NODE, around.size)
        assertTrue(around.all { abs(it.third - k) < 1e-6 * k })
    }

    @Test
    fun `stretched evenly along x and free to narrow, every node balances and the stress is E times the strain`() {
        val store = ParticleStore(); val groups = Groups()
        val bar = lattice(box(6, 3, 4), store, groups)
        val eps = 1e-4
        // Poisson's ratio 1/4: free sides narrow by a quarter of the stretch.
        strain(bar, store, eps, -0.25 * eps, -0.25 * eps)
        val forces = netForces(bar, store, groups)
        val endFace = bar.nodeIds.filter { bar.indexOf(it)!!.i == 0 || bar.indexOf(it)!!.i == 6 }.toSet()
        val k = ElasticLattice.bulkStiffness(e, a)
        // Every node off the stretched ends carries no net force (to first order in the strain):
        // the sides really are free.
        for ((id, f) in forces) if (id !in endFace) assertTrue(f.length() < 1e-3 * k * a * eps, "node ${bar.indexOf(id)} has $f")
        // The pull on one end face, over its area, is E times the strain.
        val pull = forces.filterKeys { bar.indexOf(it)!!.i == 6 }.values.fold(Vector3.ZERO) { s, f -> s + f }
        val area = (3 * a) * (4 * a)
        assertEquals(-e * eps, pull.x / area, e * eps * 1e-3)
        assertEquals(0.0, pull.y, 1e-6 * e * eps * area)

        // Stress read back from the springs, per cube and at every node, inside and on the skin.
        for (s in bar.cellStresses(store)) {
            assertEquals(e * eps, s.xx, e * eps * 1e-3)
            assertEquals(0.0, s.yy, e * eps * 1e-3)
            assertEquals(0.0, s.zz, e * eps * 1e-3)
            assertEquals(0.0, s.xy, e * eps * 1e-3)
        }
        for (s in bar.nodeStresses(store).values) {
            assertEquals(e * eps, s.xx, e * eps * 1e-3)
            assertEquals(e * eps, s.vonMises, e * eps * 1e-3)
        }
    }

    @Test
    fun `stress read at the nodes follows a stress that varies across the solid, right out to the surface`() {
        // Bending-like strain: stretch along x growing linearly with height, through a block.
        val store = ParticleStore(); val groups = Groups()
        val block = lattice(box(4, 6, 3), store, groups)
        val curvature = 1e-3 // strain per metre of height
        val midY = block.origin.y + 3 * a
        for ((id, rest) in block.restPositions) {
            val d = rest - block.origin
            val exx = curvature * (rest.y - midY)
            // Each node moved by its own local strain - fine for the small strains here.
            store.setPosition(id, block.origin + Vector3(d.x * (1 + exx), d.y, d.z))
        }
        val top = block.nodeIds.filter { block.indexOf(it)!!.j == 6 && block.indexOf(it)!!.i == 2 }
        val stresses = block.nodeStresses(store, top)
        // At the top surface; averaging the cubes the node touches would read it half a cube low.
        val expected = e * curvature * (3 * a)
        // With no sideways narrowing allowed, a straight stretch reads (C11/E) higher: C11 = 1.2 E.
        for (id in top) assertEquals(1.2 * expected, stresses.getValue(id).xx, 0.03 * expected)
    }

    @Test
    fun `the skin is every outer cube face, wound to face outward`() {
        val one = lattice(box(1, 1, 1))
        val skin = one.boundarySurface("skin")
        assertEquals(12, skin.triangles.size)
        val centre = one.cellCentre(LatticeIndex(0, 0, 0))
        for (tri in skin.triangles) {
            val pa = one.restPositions.getValue(tri.a); val pb = one.restPositions.getValue(tri.b); val pc = one.restPositions.getValue(tri.c)
            val normal = (pb - pa).cross(pc - pa)
            assertTrue(normal.dot(pa - centre) > 0.0, "faces outward")
        }
        // Two cubes side by side: the face between them isn't skin.
        assertEquals(20, lattice(box(2, 1, 1)).boundarySurface().triangles.size)
    }

    @Test
    fun `a skin keeping only some cubes caps the cut with the interior face, wound outward`() {
        val bar = lattice(box(3, 1, 1))
        val cut = bar.boundarySurface { it.i < 2 }
        // Two cubes' worth of skin: 4 sides x 2 cubes + both ends.
        assertEquals(20, cut.triangles.size)
        val capNodes = bar.nodeIds.filter { bar.indexOf(it)!!.i == 2 }.toSet()
        val cap = cut.triangles.filter { setOf(it.a, it.b, it.c).all { id -> id in capNodes } }
        assertEquals(2, cap.size)
        for (tri in cap) {
            val pa = bar.restPositions.getValue(tri.a)
            val normal = (bar.restPositions.getValue(tri.b) - pa).cross(bar.restPositions.getValue(tri.c) - pa)
            assertTrue(normal.x > 0.0, "faces out of the cut, along +x")
        }
        // Nothing beyond the cut.
        assertTrue(cut.triangles.none { t -> listOf(t.a, t.b, t.c).any { bar.indexOf(it)!!.i == 3 } })
    }

    @Test
    fun `node volume is an eighth of each cube it touches`() {
        val block = lattice(box(2, 2, 2))
        val v = a * a * a
        assertEquals(v, block.nodeVolume(block.nodeId(1, 1, 1)!!), 1e-15)
        assertEquals(v / 8, block.nodeVolume(block.nodeId(0, 0, 0)!!), 1e-15)
        assertEquals(v / 2, block.nodeVolume(block.nodeId(1, 0, 1)!!), 1e-15)
        assertEquals(8 * v, block.nodeIds.sumOf { block.nodeVolume(it) }, 1e-12)
    }

    /** Moves every node to where the uniform strain tensor (tensor shear components) takes it. */
    private fun deform(lattice: ElasticLattice, store: ParticleStore, xx: Double, yy: Double, zz: Double, xy: Double = 0.0, yz: Double = 0.0, zx: Double = 0.0) {
        for ((id, rest) in lattice.restPositions) {
            val d = rest - lattice.origin
            store.setPosition(id, lattice.origin + d + Vector3(
                xx * d.x + xy * d.y + zx * d.z,
                xy * d.x + yy * d.y + yz * d.z,
                zx * d.x + yz * d.y + zz * d.z,
            ))
        }
    }

    /** Every cube's von Mises stress. */
    private fun vonMises(lattice: ElasticLattice, store: ParticleStore) = lattice.cellStresses(store).map { it.vonMises }

    @Test
    fun `with failure on, a cube pulled past yield in tension comes back to the yield stress`() {
        val store = ParticleStore(); val groups = Groups()
        val bar = lattice(box(3, 2, 2), store, groups)
        val y = bar.yieldStress / e
        // Plain tension: stretched along x, narrowing by Poisson's ratio 1/4 - von Mises is E times
        // the stretch, 3x the yield stress.
        deform(bar, store, 3 * y, -0.75 * y, -0.75 * y)
        netForces(bar, store, groups)
        assertEquals(0.0, bar.maxPlasticStrain(), "off: nothing yields")
        assertTrue(vonMises(bar, store).all { abs(it / bar.yieldStress - 3.0) < 0.03 }, "elastic: ${vonMises(bar, store).map { it / bar.yieldStress }}")

        bar.failure = true
        netForces(bar, store, groups)
        // (Within 2%: the return measures stress along the springs' unloaded directions, the
        // readout along their stretched ones - a difference of order the strain, here ~0.4%,
        // times the large hydrostatic part this held-sideways pull leaves.)
        assertTrue(vonMises(bar, store).all { abs(it / bar.yieldStress - 1.0) < 0.02 }, "every cube back on the yield surface: ${vonMises(bar, store).map { it / bar.yieldStress }}")
        // The plastic strain grew along the stress deviator - (2, -1, -1)/3 - by (q - yield) / 3G
        // times 3/2: 2 y / 1.2 along x for G = E / 2.5.
        val xEdge = (0 until bar.springCount).first { s ->
            val (p, q) = bar.springEnds(s)
            bar.isEdge(s) && bar.indexOf(p)!!.i != bar.indexOf(q)!!.i
        }
        // (To 0.5%: a spring's strain is its finite stretch, L / L0 - 1, not quite d.strain.d.)
        assertEquals(2 * y / 1.2, bar.plasticStrain(xEdge), 1e-5)
        // Each cube's equivalent plastic strain, sqrt(2/3 ep:ep), is the same along-x amount.
        for (c in bar.cells.indices) assertEquals(2 * y / 1.2, bar.cellPlasticStrain(c), 1e-5)
        // Evaluating again at the same state changes nothing: it's on the surface already.
        val before = bar.plasticStrain(xEdge)
        netForces(bar, store, groups)
        assertEquals(before, bar.plasticStrain(xEdge), 1e-15)

        // Let go: it doesn't spring all the way back - the edges along x are now too long and push.
        deform(bar, store, 0.0, 0.0, 0.0)
        assertTrue(bar.tension(store, xEdge) < 0.0, "tension ${bar.tension(store, xEdge)}")
        assertTrue(bar.nodePlasticStrains(bar.nodeIds).values.max() > 1.6 * y, "node sets ${bar.nodePlasticStrains(bar.nodeIds).values.max() / y}")
    }

    @Test
    fun `in pure shear a cube yields at the von Mises shear stress, yield over root 3 - not early`() {
        val tauYield = 250e6 / kotlin.math.sqrt(3.0)
        val shearModulus = e / 2.5
        fun shearedTo(tau: Double): Pair<Double, Double> {
            val store = ParticleStore(); val groups = Groups()
            val block = lattice(box(2, 2, 2), store, groups)
            block.failure = true
            // Tensor shear strain gamma/2 with tau = G gamma.
            deform(block, store, 0.0, 0.0, 0.0, xy = tau / shearModulus / 2.0)
            netForces(block, store, groups)
            return block.cellStresses(store).maxOf { abs(it.xy) } to block.maxPlasticStrain()
        }
        // Just under: elastic, at the shear stress asked for.
        val (under, underSet) = shearedTo(0.97 * tauYield)
        assertEquals(0.97 * tauYield, under, 0.01 * tauYield)
        assertEquals(0.0, underSet)
        // Past it: held at the shear yield stress, with a permanent set.
        val (over, overSet) = shearedTo(1.5 * tauYield)
        assertEquals(tauYield, over, 0.01 * tauYield)
        assertTrue(overSet > 0.0)
    }

    @Test
    fun `squeezed or stretched evenly all round, a cube never yields`() {
        val store = ParticleStore(); val groups = Groups()
        val block = lattice(box(2, 2, 2), store, groups)
        block.failure = true
        val y = block.yieldStress / e
        deform(block, store, 5 * y, 5 * y, 5 * y)
        netForces(block, store, groups)
        deform(block, store, -5 * y, -5 * y, -5 * y)
        netForces(block, store, groups)
        assertEquals(0.0, block.maxPlasticStrain())
    }

    @Test
    fun `a yielding lattice steps the same on one thread or a pool`() {
        fun run(executor: java.util.concurrent.ExecutorService?): List<Vector3> {
            val store = ParticleStore(); val groups = Groups()
            val bar = ElasticLattice(store, groups, "solid", box(6, 2, 2), a, Vector3.ZERO, e,
                nodeMass = ElasticLattice.stableNodeMass(e, a, 1e-4), stiffnessDamping = 1e-5)
            bar.failure = true
            // Pull one end far past yield, hold the other.
            for (id in bar.nodeIds) when (bar.indexOf(id)!!.i) {
                0 -> groups.add("held", id)
                6 -> groups.add("pulled", id)
            }
            val constraints = listOf(
                FixedPosition.atCurrentPositions("held", store, groups),
                FixedVelocity("pulled", Vector3(0.5, 0.2, 0.0)),
            )
            val integrator = Integrator(chunkCount = 4, executor = executor)
            var t = 0.0
            repeat(400) { integrator.step(store, groups, listOf(bar), constraints, t, 1e-4); t += 1e-4 }
            assertTrue(bar.maxPlasticStrain() > 0.0)
            return bar.nodeIds.map { store.position(it) }
        }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
        try {
            assertEquals(run(null), run(pool))
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun `stretched past the rupture strain, springs tear, their cubes fail and the skin opens up`() {
        val store = ParticleStore(); val groups = Groups()
        val bar = lattice(box(3, 2, 2), store, groups)
        bar.failure = true
        val intactSkin = bar.boundarySurface().triangles.size
        // Stretch only the middle cube column (nodes at i = 2 and 3 pulled along) by 25%.
        for ((id, rest) in bar.restPositions) if (bar.indexOf(id)!!.i >= 2) store.setPosition(id, rest + Vector3(0.25 * a, 0.0, 0.0))
        netForces(bar, store, groups)
        assertTrue(bar.hasTorn)
        val torn = (0 until bar.springCount).filter { bar.isTorn(it) }
        assertTrue(torn.all { s -> val (p, q) = bar.springEnds(s); setOf(bar.indexOf(p)!!.i, bar.indexOf(q)!!.i) == setOf(1, 2) })
        assertEquals(0.0, bar.tension(store, torn.first()))
        assertEquals((0 until 2).flatMap { j -> (0 until 2).map { k -> LatticeIndex(1, j, k) } }.toSet(), bar.failedCells())
        // The failed middle cubes drop out; the two 1x2x2 end blocks each show a closed skin of
        // 16 squares, including the faces where the middle used to be.
        assertEquals(2 * 16 * 2, bar.boundarySurface().triangles.size)
        assertEquals(64, intactSkin)
        // Tearing is for good, even with failure switched off again.
        bar.failure = false
        netForces(bar, store, groups)
        assertTrue(torn.all { bar.isTorn(it) })
    }

    @Test
    fun `yield stress and rupture strain are live-editable`() {
        val bar = lattice(box(1, 1, 1))
        assertEquals(mapOf("yieldStressMPa" to FieldValue.Scalar(250.0), "ruptureStrainPercent" to FieldValue.Scalar(20.0)), bar.editableFields())
        assertTrue(bar.setField("yieldStressMPa", FieldValue.Scalar(355.0)))
        assertEquals(355e6, bar.yieldStress)
        assertTrue(bar.setField("ruptureStrainPercent", FieldValue.Scalar(10.0)))
        assertEquals(0.1, bar.ruptureStrain, 1e-12)
        assertTrue(!bar.setField("yieldStressMPa", FieldValue.Scalar(-1.0)))
    }
}
