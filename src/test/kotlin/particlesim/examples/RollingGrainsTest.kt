package particlesim.examples

import particlesim.core.Vector3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [RollingGrains]: poured sand heaps at its angle of repose with rolling resistance; rolling
 * free, grains roll off the heap and the table; sliding, nothing ever spins. */
class RollingGrainsTest {
    private fun poured(grains: RollingGrains.Grains) = RollingGrains(grains).also { run -> repeat(3600) { run.step() } }

    @Test
    fun `rough grains heap at sand's angle of repose, free-rolling grains roll away, and sliding grains never spin`() {
        val resisting = poured(RollingGrains.Grains.RESISTING)
        val rolling = poured(RollingGrains.Grains.ROLLING)
        val sliding = poured(RollingGrains.Grains.SLIDING)
        for (run in listOf(resisting, rolling, sliding)) assertTrue(!run.pouring)

        assertTrue(resisting.angle() in 28.0..38.0, "rough heap at ${resisting.angle()}°")
        assertEquals(0, resisting.rolledOff)
        assertTrue(resisting.asleep() > 0.95 * resisting.ids.size, "settled: ${resisting.asleep()} of ${resisting.ids.size} asleep")

        assertTrue(rolling.rolledOff > 100, "${rolling.rolledOff} rolled off the table")
        assertTrue(rolling.angle() < resisting.angle() - 5, "free-rolling heap at ${rolling.angle()}°, rough ${resisting.angle()}°")

        assertEquals(0, sliding.rolledOff)
        assertTrue(sliding.ids.all { sliding.store.angularVelocity(it) == Vector3.ZERO })
        assertTrue(sliding.ids.all { sliding.store.orientation(it).contentEquals(doubleArrayOf(1.0, 0.0, 0.0, 0.0)) })
    }
}
