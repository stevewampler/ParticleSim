package particlesim.examples

import particlesim.physics.Integrator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [Waterfall]: the falls land where and as fast as free fall says, throw up spray and mist,
 * and the mist drifts out on the waterfall wind. */
class WaterfallTest {
    private fun run(w: Waterfall, seconds: Double, each: (Double) -> Unit = {}): Double {
        var t = 0.0
        repeat((seconds / Waterfall.DT).toInt()) { w.step(t); t += Waterfall.DT; each(t) }
        return t
    }

    @Test
    fun `water lands after the free-fall time, nearly as fast as free fall, as far out as the river's speed carries it`() {
        val w = Waterfall()
        var firstLanding = -1.0
        run(w, 4.0) { t -> if (firstLanding < 0 && w.landed > 0) firstLanding = t }
        // From the lip's top, h = HEIGHT + depth, down to a parcel's radius above the pool.
        val fallTime = kotlin.math.sqrt(2 * (Waterfall.HEIGHT) / STANDARD_GRAVITY)
        assertEquals(fallTime, firstLanding, 0.1)
        assertTrue(w.landingSpeed in 0.9 * Waterfall.LANDING_SPEED..1.03 * Waterfall.LANDING_SPEED, "landing speed ${w.landingSpeed}")
        // In flight: the parcels near the pool are about RIVER_SPEED * fallTime out from the lip.
        val low = w.groups.membersOf(Waterfall.WATER_GROUP).filter { w.store.position(it).y < 1.0 }
        assertTrue(low.isNotEmpty())
        val meanX = low.sumOf { w.store.position(it).x } / low.size
        assertEquals(Waterfall.RIVER_SPEED * fallTime, meanX, 0.8)
    }

    @Test
    fun `the falls reach a steady state at flow times fall time, and every parcel ends in the pool`() {
        val w = Waterfall()
        run(w, 6.0)
        val expected = Waterfall.DEFAULT_FLOW * kotlin.math.sqrt(2 * Waterfall.HEIGHT / STANDARD_GRAVITY)
        assertEquals(expected, w.parcelsInFlight().toDouble(), 0.12 * expected)
        assertTrue(w.groups.membersOf(Waterfall.WATER_GROUP).all { w.store.position(it).y > 0.0 })
        w.setFlow(0.0)
        run(w, 4.0)
        assertEquals(0, w.parcelsInFlight())
    }

    @Test
    fun `landings throw up spray in proportion and mist that drifts out on the waterfall wind and rises`() {
        val w = Waterfall()
        run(w, 10.0)
        assertTrue(w.sprayDrops().isNotEmpty())
        assertTrue(w.sprayDrops().all { w.store.position(it).y > 0.0 })
        val mist = w.mistPuffs().map { w.store.position(it) }
        // About MIST_PER_PARCEL of the landings, minus the ones that have evaporated.
        assertTrue(mist.size in 300..1000, "${mist.size} puffs")
        val meanX = mist.sumOf { it.x } / mist.size
        val meanY = mist.sumOf { it.y } / mist.size
        assertTrue(meanX > Waterfall.RIVER_SPEED * 1.75 + 2.0, "mist drifted out to x = $meanX")
        assertTrue(meanY > 1.0, "mist rose to y = $meanY")
    }

    @Test
    fun `the same with and without the thread pool, and the splash's checkpoint state resumes its stream`() {
        val a = Waterfall(integrator = Integrator(chunkCount = 4))
        val b = Waterfall(integrator = Integrator(chunkCount = 4, executor = Integrator.sharedPool))
        run(a, 4.0)
        run(b, 4.0)
        assertEquals(a.store.liveIds(), b.store.liveIds())
        for (id in a.store.liveIds()) assertEquals(a.store.position(id), b.store.position(id))
        val state = a.splash.captureState()
        val c = Waterfall()
        c.splash.restoreState(state)
        assertEquals(state, c.splash.captureState())
    }
}
