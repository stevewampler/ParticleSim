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
    fun `with collisions the bottle keeps leaking after its loss cone has emptied`() {
        val calm = MagneticMirror()
        val stormy = MagneticMirror(collisions = true)
        calm.run(5e-6); stormy.run(5e-6)
        val calmEarly = calm.escaped; val stormyEarly = stormy.escaped
        calm.run(20e-6); stormy.run(20e-6)
        assertTrue(calm.escaped - calmEarly <= 3, "without collisions the loss cone empties once: ${calm.escaped - calmEarly} more")
        assertTrue(stormy.escaped - stormyEarly > 25, "with collisions it leaks on: ${stormy.escaped - stormyEarly} more")
        assertTrue(stormy.collider.collisions > 10000)
    }

    @Test
    fun `with space charge the cloud's own field turns it faster round the axis and pushes more out of the ends`() {
        fun drift(spaceCharge: Boolean): Pair<Double, Int> {
            val m = MagneticMirror(spaceCharge = spaceCharge)
            var t = 0.0
            while (t < 8e-6) { m.step(t); t += MagneticMirror.DT }
            m.driftRotation(t)
            while (t < 12e-6) { m.step(t); t += MagneticMirror.DT }
            return m.driftRotation(t) to m.escaped
        }
        val (plain, plainEscaped) = drift(false)
        val (charged, chargedEscaped) = drift(true)
        // Both clockwise seen from +z: the bottle's gradient drift, and E × B with E outward and B up.
        assertTrue(plain < 0 && charged < 3 * plain, "rotation $plain without, $charged with")
        assertTrue(chargedEscaped > plainEscaped + 15, "escaped $plainEscaped without, $chargedEscaped with")
    }

    @Test
    fun `split ten times finer, the cloud's space charge pushes it out the same`() {
        // The cloud's charge is the same however many macroparticles carry it: in its first
        // nanoseconds, its outward spread - the space charge's push, the field adding nothing
        // outward on average - is the same for 300 and for 3000.
        fun spread(protons: Int): Double {
            val plain = MagneticMirror(protons = protons)
            val charged = MagneticMirror(protons = protons, spaceCharge = true)
            var t = 0.0
            repeat(20) { plain.step(t); charged.step(t); t += MagneticMirror.DT }
            fun outward(m: MagneticMirror) = m.ids.filter { m.store.contains(it) }.map { m.store.position(it).length() }.average()
            return outward(charged) - outward(plain)
        }
        val coarse = spread(300); val fine = spread(3000)
        assertTrue(coarse > 0, "pushed out: $coarse")
        assertEquals(1.0, fine / coarse, 0.15, "$fine m against $coarse m")
    }

    @Test
    fun `the thread pool changes nothing, space charge and collisions included`() {
        val pooledBoth = MagneticMirror(protons = 100, spaceCharge = true, collisions = true)
        val singleBoth = MagneticMirror(protons = 100, spaceCharge = true, collisions = true, integrator = Integrator())
        pooledBoth.run(2e-6); singleBoth.run(2e-6)
        for (id in singleBoth.ids.filter { singleBoth.store.contains(it) }) assertEquals(singleBoth.store.position(id), pooledBoth.store.position(id))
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
