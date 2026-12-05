package particlesim.examples

import particlesim.physics.Integrator
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [MagneticMirror]: the loss cone empties as theory says, the rest stays trapped, energy and magnetic moment kept. */
class MagneticMirrorTest {
    private fun MagneticMirror.run(seconds: Double) { var t = 0.0; while (t < seconds) { step(t); t += MagneticMirror.DT } }

    @Test
    fun `the fraction that escapes is the loss cone's, deep or shallow, and the trapped keep their energy and moment`() {
        for (spacing in listOf(MagneticMirror.WIDE, MagneticMirror.NARROW)) {
            val n = 800
            val m = MagneticMirror(protons = n, spacing = spacing)
            val moments = m.ids.take(40).associateWith { m.magneticMoment(it) }
            m.run(20e-6)
            val p = m.lossConeFraction
            val sigma = sqrt(p * (1 - p) / n)
            assertEquals(p, m.escaped.toDouble() / n, 3 * sigma + 0.01, "spacing $spacing, mirror ratio ${m.mirrorRatio}")
            for (id in m.ids.filter { m.store.contains(it) }) assertEquals(MagneticMirror.SPEED, m.store.velocity(id).length(), 1e-9 * MagneticMirror.SPEED)
            for ((id, mu) in moments) if (m.store.contains(id)) assertEquals(mu, m.magneticMoment(id), 0.06 * mu)
        }
        val deep = MagneticMirror(protons = 1, spacing = MagneticMirror.WIDE)
        val shallow = MagneticMirror(protons = 1, spacing = MagneticMirror.NARROW)
        assertTrue(deep.mirrorRatio > 5 && shallow.mirrorRatio < 2)
    }

    @Test
    fun `an electric field across the bottle drifts the trapped cloud sideways at E over B`() {
        val m = MagneticMirror(protons = 200, electricField = true)
        val start = m.ids.associateWith { m.store.position(it) }
        val time = 10e-6
        m.run(time)
        val drift = m.ids.filter { m.store.contains(it) }.map { (m.store.position(it).y - start.getValue(it).y) / time }.average()
        val b0 = m.field(particlesim.core.Vector3.ZERO).length()
        // E along x, B along +z in the middle: the drift E × B is along -y; the cloud sees a field a bit stronger than B0 off the middle.
        assertTrue(drift < 0 && -drift in 0.6 * MagneticMirror.E_FIELD / b0..1.1 * MagneticMirror.E_FIELD / b0, "drift $drift, E/B0 ${MagneticMirror.E_FIELD / b0}")
    }

    @Test
    fun `the thread pool changes nothing`() {
        val pooled = MagneticMirror(protons = 100)
        val single = MagneticMirror(protons = 100, integrator = Integrator())
        pooled.run(3e-6); single.run(3e-6)
        assertEquals(single.escaped, pooled.escaped)
        for (id in single.ids.filter { single.store.contains(it) }) assertEquals(single.store.position(id), pooled.store.position(id))
    }
}
