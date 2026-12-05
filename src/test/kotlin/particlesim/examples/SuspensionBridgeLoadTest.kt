package particlesim.examples

import particlesim.core.Vector3
import particlesim.physics.Integrator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The rope bridge under a walker, with breakable ropes (§5.4): one it carries, one it can't. */
class SuspensionBridgeLoadTest {
    private val breakStrain = 0.055

    /** Holds the load at its start for a second, then lets it go; [each] after every step. */
    private fun run(s: SuspensionBridgeScenario, seconds: Double, each: (Double) -> Boolean = { true }) {
        val integrator = Integrator()
        val dt = SUSPENSION_BRIDGE_DT
        var t = 0.0
        while (t < seconds) {
            if (t < 1.0) {
                s.store.setPosition(s.loadId, s.loadStart)
                s.store.setVelocity(s.loadId, Vector3.ZERO)
            }
            integrator.step(s.store, s.groups, s.forces, s.constraints, t, dt)
            s.collisions.resolve(s.store, s.groups, t, dt)
            t += dt
            if (!each(t)) return
        }
    }

    @Test
    fun `a walker crosses breakable ropes without snapping any, bouncing the walkway as it goes`() {
        val s = buildSuspensionBridge(load = BridgeLoad.WALKER, loadMass = 3.0, ropeBreakStrain = breakStrain)
        var acrossAt = Double.NaN
        run(s, 12.0) { t ->
            if (s.store.position(s.loadId).z > s.farEndZ) { acrossAt = t; false } else true
        }
        assertTrue(!acrossAt.isNaN(), "never got across - stuck at z=${s.store.position(s.loadId).z}")
        assertTrue(acrossAt < 11.0, "took until $acrossAt s")
        assertEquals(0, s.snappedRopes())
    }

    @Test
    fun `a walker too heavy for the ropes snaps foot ropes and handrails and falls`() {
        val s = buildSuspensionBridge(load = BridgeLoad.WALKER, loadMass = 15.0, ropeBreakStrain = breakStrain)
        run(s, 6.0)
        val snappedFoot = (0 until s.footRopeSprings.edgeCount).count { !s.footRopeSprings.isActive(it) }
        val snappedRail = (0 until s.handrailSprings.edgeCount).count { !s.handrailSprings.isActive(it) }
        assertTrue(snappedFoot > 0 && snappedRail > 0, "foot $snappedFoot, handrail $snappedRail snapped")
        assertTrue(s.store.position(s.loadId).y < -6.0, "walker still at ${s.store.position(s.loadId)}")
        // A snapped segment is gone; one still holding isn't.
        val r = s.footRopeSprings
        val broken = (0 until r.edgeCount).first { !r.isActive(it) }
        val whole = (0 until r.edgeCount).first { r.isActive(it) }
        assertTrue(!s.isIntact(r.edgeEndpoints(broken).first, r.edgeEndpoints(broken).second))
        assertTrue(s.isIntact(r.edgeEndpoints(whole).first, r.edgeEndpoints(whole).second))
    }

    @Test
    fun `unbreakable ropes stretch past the breaking strain under the same walker and hold`() {
        val s = buildSuspensionBridge(load = BridgeLoad.WALKER, loadMass = 15.0)
        var peak = 0.0
        run(s, 6.0) { peak = maxOf(peak, s.maxRopeStrain()); true }
        assertEquals(0, s.snappedRopes())
        assertTrue(peak > breakStrain, "peak strain $peak")
        assertTrue(s.store.position(s.loadId).y > -1.5, "walker fell to ${s.store.position(s.loadId)}")
    }
}
