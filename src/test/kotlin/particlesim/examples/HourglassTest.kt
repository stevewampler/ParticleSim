package particlesim.examples

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [Hourglass]: the grain settles and sleeps on the plug, then drains at a steady rate that
 * grows with the neck as Beverloo's law says, the heap below sleeps, an emptied hourglass is
 * turned over, a tight neck jams and stays jammed, a silo empties onto the floor, rolling grain
 * heaps at sand's angle where sliding grain stands steep, and the thread pool changes nothing. */
class HourglassTest {
    private fun run(h: Hourglass, until: Double, from: Double = 0.0): Double {
        var t = from
        while (t < until - 1e-9) { h.step(t); t += Hourglass.DT }
        return t
    }

    @Test
    fun `held on the plug the grain settles and falls asleep`() {
        val h = Hourglass(releaseTime = 100.0)
        run(h, 3.0)
        assertEquals(0, h.through())
        assertTrue(h.store.asleepCount > 0.9 * h.grainCount, "${h.store.asleepCount} asleep")
        assertTrue(h.grains().all { h.store.position(it).y < h.top }, "all inside under the lid")
    }

    @Test
    fun `through the narrow neck it drains steadily, and the wide neck far faster, near Beverloo's ratio`() {
        val narrow = Hourglass(neckGrains = Hourglass.Neck.NARROW.grains)
        run(narrow, 4.0)
        val early = narrow.flowRate()
        run(narrow, 9.0, from = 4.0)
        val late = narrow.flowRate()
        assertTrue(early > 15.0, "narrow flowing at $early grains/s")
        assertEquals(early, late, 0.25 * early, "steady: $early then $late grains/s")
        // Within a factor of two of Beverloo's rate.
        assertTrue(early in 0.5 * narrow.beverlooRate()..2.0 * narrow.beverlooRate(), "$early vs Beverloo ${narrow.beverlooRate()}")

        val wide = Hourglass(neckGrains = Hourglass.Neck.WIDE.grains)
        run(wide, 4.0)
        val ratio = wide.flowRate() / early
        val beverloo = wide.beverlooRate() / narrow.beverlooRate()
        assertTrue(ratio > 3.0, "wide over narrow $ratio")
        assertTrue(ratio in 0.5 * beverloo..1.5 * beverloo, "ratio $ratio vs Beverloo's $beverloo")
    }

    @Test
    fun `an hourglass that has run out is turned over and runs again, the heap below having slept`() {
        val h = Hourglass(neckGrains = Hourglass.Neck.WIDE.grains, grainCount = 500)
        var t = 0.0
        var maxAsleep = 0
        while (h.turns == 0 && t < 20.0) { h.step(t); t += Hourglass.DT; if (h.released) maxAsleep = maxOf(maxAsleep, h.store.asleepCount) }
        assertEquals(1, h.turns, "turned over by $t s")
        assertTrue(maxAsleep > 300, "at most $maxAsleep of the heap asleep")
        // Turned over, the grain is above the neck again and flows.
        assertTrue(h.above() > 450, "${h.above()} above after turning")
        t = run(h, t + 2.0, from = t)
        assertTrue(h.through() > 50, "${h.through()} through again")
    }

    @Test
    fun `a silo empties out of its hopper onto the floor, where the heap sleeps`() {
        val h = Hourglass(vessel = Hourglass.Vessel.SILO, neckGrains = Hourglass.Neck.WIDE.grains, grainCount = 800)
        run(h, 9.0)
        assertTrue(h.through() > 700, "${h.through()} out of the silo")
        val onFloor = h.grains().filter { h.store.position(it).y < Hourglass.SILO_OUTLET_HEIGHT - 0.05 }
        assertTrue(onFloor.count { h.store.isAsleep(it) } > onFloor.size / 2, "heap asleep: ${onFloor.count { h.store.isAsleep(it) }} of ${onFloor.size}")
    }

    @Test
    fun `a neck two grains across jams - an arch holds - and isn't turned over, while a wider one goes on`() {
        // Whether and when it jams is chance: most seeds do within a few seconds.
        var jams = 0
        for (seed in 1L..3L) {
            val h = Hourglass(neckGrains = Hourglass.Neck.TIGHT.grains, seed = seed)
            var t = 0.0
            while (t < h.releaseTime + 8.0 && !h.jammed) { h.step(t); t += Hourglass.DT }
            if (!h.jammed) continue
            jams++
            assertTrue(h.above() > 0.9 * h.grainCount, "${h.above()} held up")
            val held = h.through()
            run(h, t + 3.0, from = t)
            assertEquals(held, h.through(), "the arch holds")
            assertTrue(h.jammed)
            assertEquals(0, h.turns, "a jammed hourglass isn't turned over")
        }
        assertTrue(jams >= 2, "$jams of 3 jammed")

        // The narrow neck (3 grains) may stop a moment - an arch that gives way - but goes on.
        val narrow = Hourglass(neckGrains = Hourglass.Neck.NARROW.grains)
        run(narrow, narrow.releaseTime + 6.0)
        assertTrue(narrow.through() > 150, "${narrow.through()} through the narrow neck")
        assertTrue(!narrow.jammed)
    }

    @Test
    fun `the thread pool changes nothing`() {
        val pooled = Hourglass(grainCount = 600)
        val single = Hourglass(grainCount = 600, executor = null)
        run(pooled, 3.0)
        run(single, 3.0)
        for ((a, b) in pooled.grains().zip(single.grains())) {
            assertEquals(single.store.position(b), pooled.store.position(a))
            assertEquals(single.store.isAsleep(b), pooled.store.isAsleep(a))
        }
    }

    @Test
    fun `rolling grain heaps on the silo's floor at sand's angle of repose, sliding grain far steeper`() {
        fun heap(rolling: Boolean): Double {
            val h = Hourglass(vessel = Hourglass.Vessel.SILO, neckGrains = Hourglass.Neck.WIDE.grains, grainCount = 1500, rolling = rolling)
            run(h, h.releaseTime + 9.0)
            assertTrue(h.through() > 1400, "${h.through()} out of the silo")
            return h.heapAngle()
        }
        val rolling = heap(true); val sliding = heap(false)
        assertTrue(rolling in 28.0..40.0, "rolling heap at $rolling°")
        assertTrue(sliding > rolling + 12, "sliding heap at $sliding°, rolling $rolling°")
    }
}
