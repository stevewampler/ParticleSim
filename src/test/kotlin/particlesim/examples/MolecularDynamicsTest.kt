package particlesim.examples

import particlesim.examples.MolecularDynamics.Phase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [MolecularDynamics]: an argon cluster stays a crystal when cold, melts into a droplet when
 * warmed, and boils away when hot; with no heat bath its energy holds. */
class MolecularDynamicsTest {
    private fun run(md: MolecularDynamics, tau: Double) { repeat((tau / MolecularDynamics.DT).toInt()) { md.step() } }
    private fun count(md: MolecularDynamics, phase: Phase) = md.phases().count { it == phase }

    @Test
    fun `cold it stays a crystal, at 60 K it melts, and at 120 K it boils away`() {
        val cold = MolecularDynamics(temperature = 0.3)
        run(cold, 30.0)
        assertTrue(count(cold, Phase.SOLID) > 0.9 * cold.ids.size, "${count(cold, Phase.SOLID)} crystal at 36 K")
        assertEquals(0.3, cold.temperature(), 0.05)

        val warm = MolecularDynamics(temperature = 0.5)
        run(warm, 40.0)
        assertTrue(count(warm, Phase.LIQUID) > 0.5 * warm.ids.size, "${count(warm, Phase.LIQUID)} liquid at 60 K")
        assertTrue(count(warm, Phase.VAPOUR) < 0.05 * warm.ids.size, "${count(warm, Phase.VAPOUR)} vapour at 60 K")

        val hot = MolecularDynamics(temperature = 1.0)
        run(hot, 60.0)
        assertTrue(count(hot, Phase.VAPOUR) > 0.9 * hot.ids.size, "${count(hot, Phase.VAPOUR)} vapour at 120 K")
    }

    @Test
    fun `with the heat bath off the energy holds, and atoms leaving the box come back in the other side`() {
        val md = MolecularDynamics(temperature = 0.5, thermostat = false)
        val e0 = md.totalEnergy()
        val ke = md.kineticEnergy()
        run(md, 20.0)
        assertEquals(e0, md.totalEnergy(), 0.01 * ke, "energy against the kinetic ${"%.1f".format(ke)}")
        val half = md.boxEdge / 2
        assertTrue(md.ids.all { val p = md.store.position(it); maxOf(kotlin.math.abs(p.x), kotlin.math.abs(p.y), kotlin.math.abs(p.z)) <= half })
    }

    @Test
    fun `boiled to a thin hot vapour its pressure is the ideal gas's, N k T over V`() {
        // At 240 K (2 ε/k) the cluster is all vapour within a few τ; at this density the second
        // virial coefficient (about -0.6 σ³ at this temperature) moves it under 2% from ideal.
        val md = MolecularDynamics(temperature = 2.0)
        repeat((30 / MolecularDynamics.DT).toInt()) { md.step() }
        var temperature = 0.0; var n = 0
        repeat((MolecularDynamics.PRESSURE_WINDOW / MolecularDynamics.DT).toInt()) { md.step(); if (it % 20 == 0) { temperature += md.temperature(); n++ } }
        val ideal = md.ids.size * (temperature / n) / (md.boxEdge * md.boxEdge * md.boxEdge)
        assertEquals(ideal, md.averagePressure(), 0.1 * ideal, "pressure against N k T / V")
    }
}
