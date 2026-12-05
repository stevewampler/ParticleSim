package particlesim.examples

import particlesim.physics.Integrator
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [Driver] (the Intelligent Driver Model) and [Traffic]: Sugiyama's ring road jams; steadier drivers or one smart car keep it flowing. */
class TrafficTest {
    private val d = Traffic.HUMAN

    @Test
    fun `the driver model accelerates on an open road and holds its equilibrium gap`() {
        // Open road: a (1 - (v/v0)^4).
        assertEquals(d.acceleration * (1 - 0.5.pow(4)), d.acceleration(d.desiredSpeed / 2, 1e9, d.desiredSpeed / 2), 1e-9)
        assertEquals(d.acceleration, d.acceleration(0.0, 1e9, 0.0), 1e-9)
        // At the equilibrium speed for a gap: s = (s0 + v T) / sqrt(1 - (v/v0)^4).
        for (gap in listOf(3.0, 6.0, 15.0)) {
            val v = d.equilibriumSpeed(gap)
            assertEquals(gap, (d.minGap + v * d.headway) / kotlin.math.sqrt(1 - (v / d.desiredSpeed).pow(4)), 1e-6)
        }
        // Closing on a slower car brakes harder than following one at the same speed.
        assertTrue(d.acceleration(8.0, 10.0, 4.0) < d.acceleration(8.0, 10.0, 8.0))
    }

    private fun Traffic.run(seconds: Double): Traffic { var t = 0.0; while (t < seconds - 1e-9) { step(t); t += Traffic.DT }; return this }

    private fun spread(tr: Traffic) = (0 until tr.cars).map { tr.speed(it) }.let { s -> val m = s.average(); kotlin.math.sqrt(s.sumOf { (it - m) * (it - m) } / s.size) }

    @Test
    fun `evenly spaced with steady drivers the ring stays at its equilibrium speed, on the circle`() {
        val tr = Traffic(Traffic.SUGIYAMA_CARS).apply { driverNoise = false }.run(60.0)
        val v = Traffic.HUMAN.equilibriumSpeed(Traffic.CIRCUMFERENCE / Traffic.SUGIYAMA_CARS - Traffic.CAR_LENGTH)
        for (i in 0 until tr.cars) assertEquals(v, tr.speed(i), 0.02)
        for (id in tr.ids) assertEquals(tr.radius, hypot(tr.store.position(id).x, tr.store.position(id).z), 0.01)
    }

    @Test
    fun `22 human drivers jam out of nothing, 16 don't`() {
        val jam = Traffic(22).run(450.0)
        assertTrue(jam.stopped() > 0 || jam.slowest() < 1.5, "slowest ${jam.slowest()}")
        assertTrue(jam.meanSpeed() < 0.7 * Traffic.HUMAN.equilibriumSpeed(230.0 / 22 - 4.5), "mean ${jam.meanSpeed()}")
        assertTrue(spread(jam) > 1.5)
        assertTrue((0 until jam.cars).all { jam.gap(it) > 0.5 }, "no crashes")
        val free = Traffic(16).run(300.0)
        assertTrue(spread(free) < 0.3, "16 cars: spread ${spread(free)}")
    }

    @Test
    fun `attentive drivers, or one smart car among human ones, keep 22 cars flowing`() {
        val attentive = Traffic(22, Traffic.ATTENTIVE).run(450.0)
        assertTrue(spread(attentive) < 0.3)
        val smart = Traffic(22, Traffic.HUMAN, smartCar = true).run(450.0)
        assertTrue(spread(smart) < 0.5, "spread ${spread(smart)}")
        assertEquals(0, smart.stopped())
        val human = Traffic(22).run(450.0)
        assertTrue(smart.meanSpeed() > 1.3 * human.meanSpeed(), "smart ${smart.meanSpeed()} vs ${human.meanSpeed()}")
    }

    @Test
    fun `the thread pool changes nothing`() {
        val pooled = Traffic(22).run(30.0)
        val single = Traffic(22, integrator = Integrator()).run(30.0)
        for ((a, b) in pooled.ids.zip(single.ids)) assertEquals(single.store.position(b), pooled.store.position(a))
    }
}
