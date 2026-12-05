package particlesim.examples

import particlesim.core.Vector3
import particlesim.physics.Integrator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [Snowfall]: snow falls at its fall speed and rides the wind, the wind slackens behind and in
 * front of obstacles, and blown snow drifts there. */
class SnowfallTest {
    private fun run(s: Snowfall, seconds: Double) {
        var t = 0.0
        repeat((seconds / Snowfall.DT).toInt()) { s.step(t); t += Snowfall.DT }
    }

    private fun airborne(s: Snowfall) = s.parcels().filter { s.store.position(it).y in 3.0..6.0 }

    @Test
    fun `in still air snow falls at its fall speed, and in wind it rides along at the wind's speed`() {
        // Without the eddies too, whose updrafts and downdrafts span the whole cloud.
        val still = Snowfall(windSpeed = 0.0)
        still.eddies.setField("intensity", particlesim.physics.FieldValue.Scalar(0.0))
        run(still, 3.0)
        val falling = airborne(still)
        assertTrue(falling.size > 100)
        assertEquals(-Snowfall.FALL_SPEED, falling.sumOf { still.store.velocity(it).y } / falling.size, 0.02)

        val windy = Snowfall()
        run(windy, 3.0)
        val blown = airborne(windy).filter { windy.shelter(windy.store.position(it)) == 1.0 }
        val meanVx = blown.sumOf { windy.store.velocity(it).x } / blown.size
        assertEquals(Snowfall.DEFAULT_WIND, meanVx, 0.1 * Snowfall.DEFAULT_WIND)
    }

    @Test
    fun `the wind slackens just behind an obstacle, recovers along its wake, and is held back in front`() {
        val s = Snowfall()
        val house = s.obstacles.first { it.name == "house" }
        val z = 0.0
        assertEquals(1.0, s.shelter(Vector3(house.min.x - 20.0, 0.5, z)))
        assertEquals(Snowfall.LEE_SLACK, s.shelter(Vector3(house.max.x, 0.5, z)), 1e-9)
        val halfway = s.shelter(Vector3(house.max.x + Snowfall.WAKE_LENGTHS * house.height / 2, 0.5, z))
        assertEquals((1 + Snowfall.LEE_SLACK) / 2, halfway, 1e-9)
        assertEquals(1.0, s.shelter(Vector3(house.max.x + Snowfall.WAKE_LENGTHS * house.height + 0.1, 0.5, z)))
        assertEquals(Snowfall.BOW_SLACK, s.shelter(Vector3(house.min.x, 0.5, z)), 1e-9)
        assertEquals(1.0, s.shelter(Vector3(house.max.x + 1.0, 0.5, house.max.z + 2.0)), "beside the wake")
        assertEquals(1.0, s.shelter(Vector3(house.max.x + 1.0, 10.0, z)), "above the wake")
        // Slower near the ground.
        assertTrue(s.windAt(Vector3(-5.0, 0.1, 10.0)).x < 0.5 * s.windAt(Vector3(-5.0, 3.0, 10.0)).x)
    }

    @Test
    fun `blown snow drifts behind the snow fence and around the house, scouring the open ground between`() {
        val s = Snowfall()
        run(s, 50.0)
        val open = s.cover(-10.0..-2.0, -8.0..8.0)
        val behindFence = s.cover(-13.8..-8.0, -8.0..8.0)
        val behindHouse = s.cover(6.0..14.0, -3.0..3.0)
        val inFrontOfHouse = s.cover(-4.0..0.0, -3.0..3.0)
        assertTrue(behindFence > 2 * open, "behind the fence $behindFence/m², open $open/m²")
        assertTrue(behindHouse > 2 * open, "behind the house $behindHouse/m², open $open/m²")
        assertTrue(inFrontOfHouse > 4 * open, "in front of the house $inFrontOfHouse/m², open $open/m²")
        val house = s.boxes.single()
        for (id in s.parcels()) {
            val local = s.store.position(id) - house.position
            assertTrue(kotlin.math.abs(local.x) > house.halfExtents.x - 0.05 || kotlin.math.abs(local.y) > house.halfExtents.y - 0.05 ||
                kotlin.math.abs(local.z) > house.halfExtents.z - 0.05, "snow inside the house at ${s.store.position(id)}")
        }
    }

    @Test
    fun `the same with and without the thread pool`() {
        val a = Snowfall(integrator = Integrator(chunkCount = 4))
        val b = Snowfall(integrator = Integrator(chunkCount = 4, executor = Integrator.sharedPool))
        run(a, 12.0)
        run(b, 12.0)
        assertEquals(a.parcels(), b.parcels())
        for (id in a.parcels()) assertEquals(a.store.position(id), b.store.position(id))
    }
}
