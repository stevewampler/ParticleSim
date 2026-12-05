package particlesim.examples

import particlesim.physics.Integrator
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [Demolition]: stands under its own weight, falls freely once cut, implodes or topples. */
class DemolitionTest {
    private fun runTo(d: Demolition, until: Double, from: Double = 0.0): Double {
        var t = from
        while (t < until - 1e-9) { d.step(t); t += Demolition.DT }
        return t
    }

    @Test
    fun `it stands elastically, the ground storey carrying the whole weight, each column its tributary floors`() {
        val d = Demolition()
        runTo(d, Demolition.FIRE_TIME - 0.01)
        assertTrue(d.frameNodes.all { d.store.velocity(it).length() < 0.05 }, "settled")
        assertTrue(abs(d.roofHeight() - Demolition.STOREYS * Demolition.STOREY) < 0.05, "roof sags ${36.0 - d.roofHeight()} m")
        assertTrue((0 until d.parts.size).none { d.truss.isTorn(it) })
        // Vertical reactions of every ground-storey column and brace add up to the weight.
        val ground = d.parts.indices.filter { d.storeys[it] == 1 && (d.parts[it] == BracedFrame.Part.COLUMN || d.parts[it] == BracedFrame.Part.WALL_BRACE) }
        val vertical = ground.sumOf { m ->
            val a = d.members[m].a; val b = d.members[m].b
            val dir = (d.store.position(b) - d.store.position(a)).normalized()
            -d.truss.axialForce(d.store, m) * dir.y
        }
        assertEquals(d.weight(), vertical, 0.01 * d.weight())
        // An interior column holds about its 36 m² of each of the ten floors (the braces take a
        // little; the frame isn't statically determinate).
        val interior = d.parts.indices.single {
            d.storeys[it] == 1 && d.parts[it] == BracedFrame.Part.COLUMN && d.members[it].a == d.node(1, 1, 0)
        }
        val tributary = Demolition.FLOOR_LOAD * 36.0 * Demolition.STOREYS * STANDARD_GRAVITY
        assertEquals(tributary, -d.truss.axialForce(d.store, interior), 0.1 * tributary)
    }

    @Test
    fun `cut through, the building above falls at g`() {
        val d = Demolition(chargedStoreys = listOf(1), wallDelay = 0.0)
        var t = runTo(d, Demolition.FIRE_TIME)
        val start = d.roofHeight()
        t = runTo(d, Demolition.FIRE_TIME + 0.4, t)
        val fall = start - d.roofHeight()
        val freeFall = 0.5 * STANDARD_GRAVITY * 0.4 * 0.4
        assertEquals(freeFall, fall, 0.05 * freeFall)
    }

    @Test
    fun `imploded, it comes down into its own footprint, and toppled it falls over to the cut side`() {
        val implode = Demolition()
        runTo(implode, 12.0)
        assertTrue(implode.roofHeight() < 15.0, "roof down to ${implode.roofHeight()} m")
        val com = implode.centreOfMass()
        assertTrue(abs(com.x - 12.0) < 1.0 && abs(com.z - 9.0) < 1.0, "stays in its footprint: $com")
        assertTrue(implode.frameNodes.all { implode.store.position(it).y > -0.01 }, "nothing through the ground")

        val topple = Demolition(Demolition.Pattern.TOPPLE)
        runTo(topple, 12.0)
        assertTrue(topple.roofHeight() < 10.0, "roof down to ${topple.roofHeight()} m")
        assertTrue(topple.centreOfMass().x > 20.0, "fell toward +x: ${topple.centreOfMass()}")
    }

    @Test
    fun `the same on one thread or a pool, through the collapse`() {
        fun run(pool: Boolean): List<particlesim.core.Vector3> {
            val d = Demolition(integrator = Integrator(chunkCount = 4, executor = if (pool) Integrator.sharedPool else null))
            runTo(d, Demolition.FIRE_TIME + 2.0)
            assertTrue(d.dust().isNotEmpty() && d.debris().isNotEmpty())
            return (d.frameNodes + d.dust() + d.debris()).map { d.store.position(it) }
        }
        assertEquals(run(false), run(true))
    }

    @Test
    fun `imploded, crushed members tear and the pile comes apart, bays of floor break, and it raises dust and debris`() {
        val d = Demolition()
        runTo(d, Demolition.FIRE_TIME)
        assertEquals(1, d.pieces())
        assertTrue(d.dust().isEmpty() && d.debris().isEmpty())
        runTo(d, 12.0, Demolition.FIRE_TIME)
        val cut = d.charges.sumOf { it.second.size }
        val crushed = d.members.indices.count { d.truss.isTorn(it) && d.truss.hasBuckled(it) }
        assertTrue(crushed > 50, "$crushed crushed")
        assertTrue(d.members.indices.count { d.truss.isTorn(it) } > cut + 50)
        assertTrue(d.pieces() > 1, "${d.pieces()} pieces")
        assertTrue(d.baysIntact in 1 until 120, "${d.baysIntact} bays whole")
        assertTrue(d.dust().size in 1..Demolition.MAX_DUST && d.debris().size in 1..Demolition.MAX_DEBRIS)
        assertTrue(d.debris().all { d.store.position(it).y > -0.01 }, "no debris through the ground")
        // The floors still standing hold the storeys apart: ten storeys don't pile lower than
        // about a metre each.
        assertTrue(d.roofHeight() > 8.0, "roof down to ${d.roofHeight()} m")
    }
}
