package particlesim.examples

import particlesim.physics.Integrator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [FishSchool]: the fish school, neutrally buoyant, and the shark eats only on its rushes. */
class FishSchoolTest {
    private fun run(school: FishSchool, seconds: Double, each: (Double, List<Int>) -> Unit = { _, _ -> }): Double {
        var t = 0.0
        repeat((seconds / FishSchool.DT).toInt()) {
            val eaten = school.step(t)
            t += FishSchool.DT
            each(t, eaten)
        }
        return t
    }

    @Test
    fun `without a shark the fish school - together, swimming one way at cruise speed, about a body length apart, over home`() {
        val school = FishSchool(fishCount = 300, withShark = false)
        run(school, 40.0)
        val fish = school.liveFish()
        assertEquals(300, fish.size)
        assertTrue(school.polarisation() > 0.8, "polarisation ${school.polarisation()}")
        val nn = school.meanNearestNeighbour()
        assertTrue(nn in 0.5 * FishSchool.FISH_LENGTH..2.0 * FishSchool.FISH_LENGTH, "nearest neighbour $nn m")
        val meanSpeed = fish.sumOf { school.store.velocity(it).length() } / fish.size
        assertEquals(FishSchool.FISH_CRUISE_SPEED, meanSpeed, 0.1 * FishSchool.FISH_CRUISE_SPEED)
        val c = school.centroid()
        val offHome = kotlin.math.hypot(c.x - school.home.x, c.z - school.home.z)
        assertTrue(offHome < FishSchool.HOME_RADIUS + 3.0, "school ${"%.1f".format(offHome)} m from home")
        // No gravity and no lift: the school neither sinks nor rises away from its depth.
        assertEquals(school.home.y, c.y, 1.0)
        assertTrue(fish.all { school.store.position(it).y < 0.0 && school.store.position(it).y > -FishSchool.SEABED_DEPTH })
    }

    @Test
    fun `the shark eats fish only while rushing, and the fish near it flee faster than they cruise`() {
        val school = FishSchool(fishCount = 300)
        val pursuit = school.pursuit!!
        var fledFaster = false
        run(school, 60.0) { t, eaten ->
            if (eaten.isNotEmpty()) assertTrue(pursuit.isHunting(t - FishSchool.DT), "eaten at ${"%.2f".format(t)} s while circling")
            val shark = school.store.position(school.sharkId!!)
            val near = school.liveFish().filter { (school.store.position(it) - shark).length() < 1.0 }
            if (near.any { school.store.velocity(it).length() > 1.5 * FishSchool.FISH_CRUISE_SPEED }) fledFaster = true
        }
        assertTrue(school.eaten in 1..100, "eaten ${school.eaten}")
        assertEquals(300 - school.eaten, school.liveFish().size)
        assertTrue(fledFaster)
    }

    @Test
    fun `the same with and without the thread pool`() {
        val a = FishSchool(fishCount = 200, integrator = Integrator(chunkCount = 4))
        val b = FishSchool(fishCount = 200, integrator = Integrator(chunkCount = 4, executor = Integrator.sharedPool))
        run(a, 20.0)
        run(b, 20.0)
        assertEquals(a.eaten, b.eaten)
        for (id in a.liveFish()) assertEquals(a.store.position(id), b.store.position(id))
    }
}
