package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [ColumnShear]: a column in double curvature, pushed sideways, carries its end moments' shear; it
 * fails in shear when that's weaker than bending, hinges when it isn't, and drops its load later. */
class ColumnShearTest {
    private val h = 3.0
    private val plasticMoment = 1e5 // N·m: it hinges at a shear of 2 Mp / h, 66.7 kN

    /** A column, base fixed and held square, its top held square by a beam stub that only slides
     * sideways, dragged along x at [speed] by a stiff spring. */
    private inner class Rig(strength: Double, axialFailureDrift: Double? = null, private val speed: Double = 0.005) {
        val store = ParticleStore(); val groups = Groups()
        val base = store.create(position = Vector3(0.0, 0.0, 0.0), mass = ScalarExpr.of(100.0))
        val baseStub = store.create(position = Vector3(1.0, 0.0, 0.0), mass = ScalarExpr.of(100.0))
        val mid = store.create(position = Vector3(0.0, h / 2, 0.0), mass = ScalarExpr.of(100.0))
        val top = store.create(position = Vector3(0.0, h, 0.0), mass = ScalarExpr.of(100.0))
        val topStub = store.create(position = Vector3(1.0, h, 0.0), mass = ScalarExpr.of(100.0))
        val truss = Truss(store, listOf(Truss.Member(base, mid, 1e9, 1.0), Truss.Member(mid, top, 1e9, 1.0), Truss.Member(top, topStub, 1e9, 1.0)))
        val joints = MomentJoints(store, listOf(
            MomentJoints.Joint(mid, base, baseStub, 1e7, plasticMoment),
            MomentJoints.Joint(mid, top, topStub, 1e7, plasticMoment),
        ))
        val bending = BeamBending(store, listOf(BeamBending.Bend.of(base, mid, top, 1e7, h / 2)))
        val shear = ColumnShear(truss, joints, bending, listOf(ColumnShear.Column(
            base, mid, top, listOf(0), listOf(1), 0, 0, 1,
            shearStrength = { strength }, axialFailureDrift = axialFailureDrift?.let { d -> { _: Double -> d } },
        )))
        inner class Drive : Force {
            override val name: String? = null
            var target = 0.0
            var pull = 0.0
            override fun accumulate(store: ParticleStore, groups: Groups, t: Double, chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int) {
                if (chunkIndex != 0) return
                pull = 1e8 * (target - store.position(top).x)
                chunk.add(store.slotOf(top), pull, 0.0, 0.0)
            }
        }
        val drive = Drive()
        val constraints: List<Constraint>
        val forces: List<Force>
        val dt = 1e-4
        var t = 0.0
        init {
            groups.add("held", base); groups.add("held", baseStub)
            listOf(mid, top, topStub).forEach { groups.add("free", it) }
            groups.add("stub", topStub)
            constraints = listOf(
                FixedPosition.atCurrentPositions("held", store, groups),
                FixedAxis("stub", Vector3(0.0, 1.0, 0.0), store, groups),
                FixedAxis("free", Vector3(0.0, 0.0, 1.0), store, groups),
            )
            forces = listOf(truss, joints, bending, drive, Drag("free", 2e4))
            joints.failure = true; bending.failure = true; shear.failure = true
        }
        val integrator = Integrator()

        /** Drags the top to [x], resolving failures each step; [each] after every step. */
        fun pushTo(x: Double, each: () -> Unit = {}) {
            while (drive.target < x) {
                drive.target += speed * dt
                integrator.step(store, groups, forces, constraints, t, dt); t += dt
                shear.resolve(store)
                each()
            }
        }
    }

    @Test
    fun `its shear is the sideways force on it, two end moments over its height`() {
        val rig = Rig(strength = Double.POSITIVE_INFINITY)
        rig.pushTo(0.01) // elastic: the joints carry 2/3 of their plastic moment
        val v = rig.shear.shear(rig.store, 0)
        // The pull, less the drag on the top, its stub and the middle (moving at half the speed).
        val drag = 2e4 * 0.005 * (1 + 1 + 0.5)
        assertEquals(rig.drive.pull - drag, v, 0.01 * abs(rig.drive.pull))
        val m = (abs(rig.joints.moment(rig.store, 0)) + abs(rig.joints.moment(rig.store, 1)))
        assertEquals(m / h, v, 0.01 * v)
        assertTrue(rig.joints.plasticRotation(0) == 0.0)
    }

    @Test
    fun `weaker in shear than in bending, it fails in shear at its strength before it hinges, and stands`() {
        val rig = Rig(strength = 40e3)
        var failedAt = -1.0
        rig.pushTo(0.05) { if (failedAt < 0 && rig.shear.hasFailedInShear(0)) failedAt = rig.drive.pull }
        assertTrue(failedAt > 0, "failed in shear")
        assertEquals(40e3, failedAt, 0.03 * 40e3)
        assertTrue(rig.joints.plasticRotation(0) == 0.0 && rig.joints.plasticRotation(1) == 0.0, "before either end hinged")
        assertTrue(rig.joints.isFractured(0) && rig.joints.isFractured(1) && rig.bending.isReleased(0), "carries no moment")
        assertTrue(abs(rig.shear.shear(rig.store, 0)) < 1.0 && abs(rig.drive.pull) < 1e3, "nor shear")
        assertTrue(!rig.truss.isTorn(0) && !rig.truss.isTorn(1), "still standing on its pieces")
    }

    @Test
    fun `stronger in shear than in bending, it hinges and never fails in shear`() {
        val rig = Rig(strength = 80e3)
        rig.pushTo(0.1)
        assertTrue(rig.joints.plasticRotation(0) > 0.01 && rig.joints.plasticRotation(1) > 0.01, "hinged at both ends")
        assertTrue(!rig.shear.hasFailedInShear(0))
        assertEquals(2 * plasticMoment / h, rig.shear.shear(rig.store, 0), 0.02 * 2 * plasticMoment / h)
    }

    @Test
    fun `failed in shear, it loses its axial load once it has drifted past its limit, and not before`() {
        val rig = Rig(strength = 40e3, axialFailureDrift = 0.02)
        var failedX = -1.0
        rig.pushTo(0.2) { if (failedX < 0 && rig.shear.hasFailedInShear(0)) failedX = rig.store.position(rig.top).x }
        assertTrue(rig.shear.hasFailedAxially(0) && rig.truss.isTorn(0) && rig.truss.isTorn(1))
        // Exactly at its limit: run again to just short of it.
        val short = Rig(strength = 40e3, axialFailureDrift = 0.02)
        short.pushTo(failedX + 0.02 * h * 0.9)
        assertTrue(short.shear.hasFailedInShear(0) && !short.shear.hasFailedAxially(0))
    }

    @Test
    fun `ACI's strength and Elwood and Moehle's drift for a 1960s column and a modern one`() {
        // 700 mm square, 30 MPa, 3 MN on it: Vc about 0.60 MN.
        val old = ColumnShear.aciShearStrength(30e6, 0.7, 0.7, 0.64, 2 * 71e-6, 280e6, 0.3)(3e6)
        val modern = ColumnShear.aciShearStrength(30e6, 0.7, 0.7, 0.64, 4 * 129e-6, 420e6, 0.1)(3e6)
        val vc = 0.17e6 * (1 + 3e6 / 0.49 / 14e6) * kotlin.math.sqrt(30.0) * 0.7 * 0.64
        assertEquals(vc + 2 * 71e-6 * 280e6 * 0.64 / 0.3, old, 1.0)
        assertTrue(old < 0.7e6 && modern > 1.9e6, "old $old, modern $modern")
        // Drift at axial failure: about 1% heavily loaded, more when lightly loaded.
        val drift = ColumnShear.elwoodMoehleDrift(2 * 71e-6, 280e6, 0.6, 0.3)
        assertTrue(drift(3e6) in 0.008..0.015, "${drift(3e6)}")
        assertTrue(drift(0.5e6) > 2 * drift(3e6))
    }
}
