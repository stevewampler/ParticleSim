package particlesim.examples

import particlesim.physics.Integrator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [PheromoneField] and [AntColony]: a fading, spreading trail; ants that find food and bring it home. */
class AntColonyTest {
    @Test
    fun `a pheromone evaporates with its half-life and diffusion only spreads it`() {
        val field = PheromoneField(halfSize = 0.1, cell = 0.01, halfLife = 10.0, diffusion = 0.0)
        field.deposit(0.0, 0.0, 2.0)
        assertEquals(2.0, field.at(0.0, 0.0), 1e-12)
        repeat(300) { field.advance(1.0 / 30) } // 10 s
        assertEquals(1.0, field.at(0.0, 0.0), 1e-9)

        val spreading = PheromoneField(halfSize = 0.1, cell = 0.01, halfLife = 1e12, diffusion = 2e-6)
        spreading.deposit(0.0, 0.0, 1.0)
        val before = spreading.total()
        repeat(1800) { spreading.advance(1.0 / 30) } // 60 s
        assertEquals(before, spreading.total(), 1e-9 * before, "zero-flux edges: nothing lost")
        assertTrue(spreading.at(0.03, 0.0) > 0.0)
        // Spread in 2D for time t: variance 2 D t per axis, so the peak has fallen to cell² / (4π D t).
        val t = 60.0
        assertEquals(0.01 * 0.01 / (4 * Math.PI * 2e-6 * t), spreading.at(0.0, 0.0), 0.15 * spreading.at(0.0, 0.0))
        assertEquals(0.0, spreading.at(5.0, 0.0), "outside the grid")
    }

    @Test
    fun `ants walk at their walking speed and bring food home, the nearest pile first`() {
        val colony = AntColony(rock = false, newFood = false)
        var t = 0.0
        while (t < 240.0) { colony.step(t); t += AntColony.DT }
        val speeds = colony.ids.map { colony.store.velocity(it).length() }
        assertEquals(AntColony.WALK, speeds.average(), 0.1 * AntColony.WALK)
        assertTrue(colony.ids.all { colony.store.position(it).y == AntColony.ANT_RADIUS }, "on the ground")
        assertTrue(colony.delivered > 1000, "delivered ${colony.delivered}")
        val taken = colony.piles.map { AntColony.PILE_FOOD - it.food }
        assertTrue(taken[0] > taken[1] && taken[0] > taken[2], "taken $taken")
        assertEquals(colony.delivered + colony.carriers(), taken.sum(), "every crumb taken is home or carried")
        assertTrue(colony.toFood.total() > 0 && colony.toHome.total() > 0)
    }

    @Test
    fun `with the rock across its way the nearest pile is worked more slowly`() {
        fun taken(rock: Boolean): Int {
            val colony = AntColony(rock = rock, newFood = false)
            var t = 0.0
            while (t < 180.0) { colony.step(t); t += AntColony.DT }
            assertTrue(colony.ids.none { kotlin.math.hypot(colony.store.position(it).x - AntColony.ROCK.x, colony.store.position(it).z - AntColony.ROCK.z) < AntColony.ROCK_RADIUS - 1e-9 } || !rock)
            return AntColony.PILE_FOOD - colony.piles[0].food
        }
        val open = taken(false); val blocked = taken(true)
        assertTrue(blocked < 0.7 * open, "nearest pile: $blocked with the rock, $open without")
    }

    @Test
    fun `ants that find a pile eaten up go home marking the way, and don't crowd its empty spot`() {
        fun crowd(withNoEntry: Boolean): Pair<AntColony, Int> {
            // One small pile: soon eaten up, its trail still strong.
            val colony = AntColony(rock = false, newFood = false)
            colony.piles.retainAll { it === colony.piles[0] }
            colony.piles[0].food = 300
            var t = 0.0
            var marked = false
            while (colony.piles[0].food > 0) { colony.step(t); t += AntColony.DT }
            val spot = colony.piles[0].position
            val end = t + 120.0
            if (!withNoEntry) colony.piles.clear() // nothing remembered: no ant turns back
            while (t < end) {
                colony.step(t); t += AntColony.DT
                if (colony.ids.any { colony.isReturningEmpty(it) }) marked = true
            }
            assertEquals(withNoEntry, marked)
            return colony to colony.ids.count { kotlin.math.hypot(colony.store.position(it).x - spot.x, colony.store.position(it).z - spot.z) < 0.08 }
        }
        val (colony, near) = crowd(true)
        val (_, nearWithout) = crowd(false)
        assertTrue(colony.noEntry.total() > 0)
        assertTrue(near < nearWithout / 2, "near the empty spot: $near marked, $nearWithout not")
    }

    @Test
    fun `new piles turn up at random places, spaced out and clear of the nest, and get eaten`() {
        val colony = AntColony()
        var t = 0.0
        var most = 0
        val seen = HashSet<AntColony.Pile>()
        while (t < 1200.0) {
            colony.step(t); t += AntColony.DT
            most = maxOf(most, colony.livePiles().size)
            seen += colony.piles
        }
        assertTrue(colony.pilesAppeared >= 5, "appeared ${colony.pilesAppeared}")
        assertTrue(most <= AntColony.MAX_PILES)
        assertTrue(colony.pilesEaten >= 4, "eaten ${colony.pilesEaten}")
        for (pile in seen) {
            val r = kotlin.math.hypot(pile.position.x, pile.position.z)
            assertTrue(r >= AntColony.NEW_PILE_MIN_DISTANCE - 1e-9 && kotlin.math.abs(pile.position.x) < AntColony.ARENA && kotlin.math.abs(pile.position.z) < AntColony.ARENA)
            assertTrue(pile.size in AntColony.NEW_PILE_MIN..AntColony.PILE_FOOD)
        }
        assertTrue(colony.carriers() > 0, "still foraging at 20 minutes")
        assertEquals(colony.delivered + colony.carriers(), seen.sumOf { it.size - it.food }, "every crumb taken is home or carried")
    }

    @Test
    fun `the thread pool changes nothing`() {
        val pooled = AntColony()
        val single = AntColony(integrator = Integrator())
        var t = 0.0
        while (t < 30.0) { pooled.step(t); single.step(t); t += AntColony.DT }
        assertEquals(single.delivered, pooled.delivered)
        for ((a, b) in pooled.ids.zip(single.ids)) assertEquals(single.store.position(b), pooled.store.position(a))
    }
}
