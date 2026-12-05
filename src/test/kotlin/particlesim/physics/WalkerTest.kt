package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [Walker]: walking toward a speed along a heading, plus a walker's footfall and sway. */
class WalkerTest {
    private val g = 9.81

    @Test
    fun `on level ground a walker settles at its speed along its heading and keeps a straight line`() {
        val store = ParticleStore()
        val groups = Groups()
        val id = store.create(position = Vector3.ZERO, velocity = Vector3(0.5, 0.0, 0.0)).also { groups.add("w", it) }
        // Heading has a vertical part, which is ignored: walking is horizontal.
        val walker = Walker("w", Vector3(0.0, 1.0, 2.0), speed = 1.2, gaitAmplitude = 0.0, lateralAmplitude = 0.0)
        val integrator = Integrator()
        var t = 0.0
        repeat(5000) {
            integrator.step(store, groups, listOf(walker), emptyList(), t, 1e-3)
            t += 1e-3
        }
        val v = store.velocity(id)
        assertEquals(1.2, v.z, 1e-3)
        assertEquals(0.0, v.x, 1e-3, "the sideways drift is walked out")
        assertEquals(0.0, v.y, 1e-12)
    }

    @Test
    fun `the push toward walking speed is capped`() {
        val walker = Walker("w", Vector3(0.0, 0.0, 1.0), speed = 10.0, responseTime = 0.1, maxAcceleration = 3.0, gaitAmplitude = 0.0, lateralAmplitude = 0.0)
        assertEquals(3.0, walker.acceleration(Vector3.ZERO, 0.0).length(), 1e-12)
    }

    @Test
    fun `footfall rises and falls once a step and sway swings once a stride`() {
        val walker = Walker("w", Vector3(0.0, 0.0, 1.0), speed = 0.0, stepRate = 2.0, gaitAmplitude = 0.4, lateralAmplitude = 0.04, gravity = g)
        // A quarter step in (t = 1/8 s): footfall at its peak, sway (half the rate) at sin(45°).
        val a = walker.acceleration(Vector3.ZERO, 0.125)
        assertEquals(0.4 * g, a.y, 1e-9)
        // Heading +z, up +y: the side is heading × up = -x.
        assertEquals(-0.04 * g * kotlin.math.sqrt(0.5), a.x, 1e-9)
        // Half a step in: footfall back through zero, sway at its peak.
        val b = walker.acceleration(Vector3.ZERO, 0.25)
        assertTrue(abs(b.y) < 1e-9)
        assertEquals(-0.04 * g, b.x, 1e-9)
        // A whole stride (two steps, 1 s): both back to zero.
        val c = walker.acceleration(Vector3.ZERO, 1.0)
        assertTrue(c.length() < 1e-9)
    }

    @Test
    fun `a falling walker gets no force, and a disabled group none`() {
        val walker = Walker("w", Vector3(0.0, 0.0, 1.0))
        assertEquals(Vector3.ZERO, walker.acceleration(Vector3(0.0, -Walker.FALL_SPEED - 0.1, 0.0), 0.3))
        val store = ParticleStore()
        val groups = Groups()
        val id = store.create(position = Vector3.ZERO, mass = particlesim.core.ScalarExpr.of(2.0)).also { groups.add("w", it) }
        val chunk = ChunkAccumulator(store.capacity)
        walker.accumulate(store, groups, 0.1, chunk, 0, 1)
        // Force is mass times acceleration.
        val expected = walker.acceleration(Vector3.ZERO, 0.1) * 2.0
        assertTrue((chunk.at(store.slotOf(id)) - expected).length() < 1e-12)
        groups.setEnabled("w", false)
        val off = ChunkAccumulator(store.capacity)
        walker.accumulate(store, groups, 0.1, off, 0, 1)
        assertEquals(Vector3.ZERO, off.at(store.slotOf(id)))
    }

    @Test
    fun `its walking fields are editable`() {
        val walker = Walker("w", Vector3(0.0, 0.0, 1.0), responseTime = 1.0, maxAcceleration = 100.0, gaitAmplitude = 0.0, lateralAmplitude = 0.0)
        assertTrue(walker.setField("speed", FieldValue.Scalar(2.0)))
        assertEquals(2.0, walker.acceleration(Vector3.ZERO, 0.0).z, 1e-12)
        assertEquals(FieldValue.Scalar(2.0), walker.editableFields()["speed"])
        assertTrue(!walker.setField("responseTime", FieldValue.Scalar(0.0)))
    }
}
