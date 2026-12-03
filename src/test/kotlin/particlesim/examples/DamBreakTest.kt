package particlesim.examples

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [DamBreak]: held still behind the gate, a surge on release, water kept in the flume, settling. */
class DamBreakTest {
    private class Run(val settledHeight: Double, val peakFrontSpeed: Double, val arrival: Double, val maxSpeedBeforeRelease: Double, val escaped: Int, val finalMeanSpeed: Double, val finalDepth: Double, val count: Int)

    private fun run(obstacle: Boolean): Run {
        val d = DamBreak(obstacle = obstacle)
        val n = d.ids.size
        var t = 0.0
        var settled = 0.0; var maxBefore = 0.0
        var lastFront = d.front(); var lastT = 0.0; var peak = 0.0; var arrival = -1.0
        var escaped = 0
        while (t < 6.0) {
            d.step(t); t += d.dt
            val step = Math.round(t / d.dt)
            if (t in 0.8..d.releaseTime) maxBefore = maxOf(maxBefore, d.ids.map { d.store.velocity(it).length() }.sorted()[(n * 0.95).toInt()])
            if (step % 20 == 0L) {
                if (!d.released) settled = d.ids.maxOf { d.store.position(it).y }
                val front = d.front()
                if (d.released && arrival < 0) {
                    peak = maxOf(peak, (front - lastFront) / (t - lastT))
                    if (front > DamBreak.FLUME_LENGTH - DamBreak.SPACING) arrival = t - d.releaseTime
                }
                lastFront = front; lastT = t
                escaped = maxOf(escaped, d.ids.count {
                    val p = d.store.position(it)
                    p.x < -0.01 || p.x > DamBreak.FLUME_LENGTH + 0.01 || p.y < -0.01 || abs(p.z) > DamBreak.FLUME_WIDTH / 2 + 0.01
                })
            }
        }
        val meanSpeed = d.ids.sumOf { d.store.velocity(it).length() } / n
        val depth = d.ids.map { d.store.position(it).y }.sorted()[(n * 0.95).toInt()]
        return Run(settled, peak, arrival, maxBefore, escaped, meanSpeed, depth, d.store.liveIds().size - n)
    }

    @Test
    fun `the column stands still behind the gate, surges along the flume on release, stays in it, and settles`() {
        val r = run(obstacle = false)
        val ritter = 2 * sqrt(9.8 * r.settledHeight)
        assertEquals(0, r.count, "no particle created or destroyed")
        assertEquals(0, r.escaped, "nothing leaves the flume")
        assertTrue(r.maxSpeedBeforeRelease < 0.4, "settled behind the gate: 95% of it under ${r.maxSpeedBeforeRelease} m/s")
        assertTrue(r.settledHeight in 0.55..0.8, "settled column ${r.settledHeight} m")
        assertTrue(r.arrival in 0.3..1.0, "reaches the far wall ${r.arrival} s after release")
        assertTrue(r.peakFrontSpeed in 0.4 * ritter..ritter, "front ${r.peakFrontSpeed} m/s against Ritter's $ritter")
        assertTrue(r.finalMeanSpeed < 0.1, "calm after 5 s: ${r.finalMeanSpeed} m/s")
    }

    @Test
    fun `with the obstacle the water still crosses it, and stays in the flume`() {
        val r = run(obstacle = true)
        assertEquals(0, r.escaped)
        assertTrue(r.arrival in 0.3..1.2, "reaches the far wall ${r.arrival} s after release")
        assertTrue(r.finalMeanSpeed < 0.1)
    }
}
