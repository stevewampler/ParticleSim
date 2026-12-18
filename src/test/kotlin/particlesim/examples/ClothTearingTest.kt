package particlesim.examples

import particlesim.physics.Integrator
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [ClothTearing]: a breeze leaves the flag whole; a gale frays it from the fly in to its heading,
 * the scraps blowing downwind to land and sleep; a storm frays it fast and blows scraps away;
 * the cloth wraps round the pole rather than through it. */
class ClothTearingTest {
    private fun ClothTearing.runTo(seconds: Double, from: Double = 0.0, each: (ClothTearing) -> Unit = {}): ClothTearing {
        var t = from
        while (t < seconds - 1e-9) { step(t); t += ClothTearing.DT; each(this) }
        return this
    }

    /** The columns (0 at the hoist) of the cloth still on the pole. */
    private fun ClothTearing.heldColumns(): Set<Int> =
        grid.flatMap { row -> row.withIndex().filter { (_, id) -> store.contains(id) && id !in loose }.map { it.index } }.toSet()

    @Test
    fun `in a breeze the flag flies whole`() {
        val flag = ClothTearing(ClothTearing.BREEZE).runTo(14.0)
        assertEquals(0, flag.tornEdges)
        assertEquals(1.0, flag.remaining())
        assertEquals(flag.fullSurface.triangles.size, flag.surface.triangles.size)
    }

    @Test
    fun `a gale frays the flag from the fly in to its heading, and the scraps blow downwind, land and sleep`() {
        val flag = ClothTearing(ClothTearing.GALE).runTo(10.0)
        // Ten seconds in: the fly is going, the cloth by the pole whole.
        assertTrue(flag.frayed > 50, "frayed ${flag.frayed}")
        assertTrue(flag.remaining() in 0.4..0.9, "remaining ${flag.remaining()}")
        val held = flag.heldColumns()
        assertTrue((0..8).all { it in held } && ClothTearing.COLS - 1 !in held, "held columns $held")
        // By 26 s only the heading is left; the scraps are down 10-40 m downwind and asleep.
        flag.runTo(26.0, from = 10.0)
        assertTrue(flag.remaining() <= 3.0 / ClothTearing.COLS, "remaining ${flag.remaining()}")
        val landed = flag.loose.filter { flag.store.position(it).y < 0.1 }
        assertTrue(landed.size > 0.9 * flag.loose.size, "${landed.size} of ${flag.loose.size} on the ground")
        assertTrue(flag.loose.count { flag.store.isAsleep(it) } > 0.9 * flag.loose.size)
        val downwind = flag.loose.map { flag.store.position(it).x }.average()
        assertTrue(downwind in 10.0..ClothTearing.FAR, "landed $downwind m downwind")
    }

    @Test
    fun `strong cloth frays more slowly`() {
        val ordinary = ClothTearing(ClothTearing.GALE).runTo(18.0)
        val strong = ClothTearing(ClothTearing.GALE, ClothTearing.STRONG).runTo(18.0)
        assertTrue(strong.remaining() > ordinary.remaining() + 0.15, "strong ${strong.remaining()}, ordinary ${ordinary.remaining()}")
    }

    @Test
    fun `a storm blows scraps past the far line, where their vertices are destroyed and nothing dangles`() {
        val flag = ClothTearing(ClothTearing.STORM).runTo(16.0)
        assertTrue(flag.remaining() <= 3.0 / ClothTearing.COLS, "remaining ${flag.remaining()}")
        assertTrue(flag.blownAway > 20, "blown away ${flag.blownAway}")
        assertTrue(flag.surface.triangles.all { t -> listOf(t.a, t.b, t.c).all { flag.store.contains(it) } })
        assertTrue(flag.structural.activeConnections().all { (a, b) -> flag.store.contains(a) && flag.store.contains(b) })
    }

    @Test
    fun `blown back against the pole, the flag wraps round it rather than through it`() {
        var nearest = Double.POSITIVE_INFINITY
        val free = ClothTearing(-ClothTearing.BREEZE).groups.membersOf(ClothTearing.FREE_GROUP)
        val flag = ClothTearing(-ClothTearing.BREEZE).runTo(10.0) { f ->
            for (id in free) { val p = f.store.position(id); nearest = minOf(nearest, hypot(p.x + ClothTearing.POLE_RADIUS, p.z)) }
        }
        assertTrue(nearest > ClothTearing.POLE_RADIUS + ClothTearing.RADIUS / 2, "came within $nearest m of the pole's axis")
        assertTrue(flag.grid.map { flag.store.position(it.last()).x }.average() < -3.0, "the fly went round to the far side")
    }

    @Test
    fun `the thread pool changes nothing`() {
        val one = ClothTearing(ClothTearing.GALE, ClothTearing.WORN, integrator = Integrator()).runTo(7.0)
        val many = ClothTearing(ClothTearing.GALE, ClothTearing.WORN).runTo(7.0)
        assertTrue(one.tornEdges > 0)
        assertEquals(one.tornEdges, many.tornEdges)
        assertEquals(one.loose, many.loose)
        for (id in one.store.liveIds()) assertEquals(one.store.position(id), many.store.position(id))
    }
}
