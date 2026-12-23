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
        // Vertical reactions of every ground-storey column and brace add up to the weight (a bent
        // column's lower piece, the one on its base).
        val bases = d.baseNodes.toSet()
        val ground = d.parts.indices.filter {
            d.storeys[it] == 1 && (d.parts[it] == BracedFrame.Part.COLUMN || d.parts[it] == BracedFrame.Part.WALL_BRACE) &&
                (d.members[it].a in bases || d.members[it].b in bases)
        }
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
        // Moving half the slab onto the beams' middles and some onto the columns' changes nothing in all.
        val floorArea = BracedFrame.BAYS_X * BracedFrame.BAYS_Z * BracedFrame.BAY * BracedFrame.BAY
        assertEquals(Demolition.FLOOR_LOAD * floorArea * Demolition.STOREYS * STANDARD_GRAVITY, d.weight(), 1e-6 * d.weight())
        // An interior beam's middle sags under its slab as a simply supported span: P L³ / 48 EI.
        val beam = d.frame.bendPieces.indices.first { i ->
            val pieces = d.frame.bendPieces[i]
            d.parts[pieces.first] == BracedFrame.Part.BEAM && d.store.mass(d.frame.bending!!.bends[i].mid) > 5000.0
        }
        val bend = d.frame.bending!!.bends[beam]
        val sag = (d.store.position(bend.a).y + d.store.position(bend.b).y) / 2 - d.store.position(bend.mid).y
        val load = d.store.mass(bend.mid) * STANDARD_GRAVITY
        val l = BracedFrame.BAY
        val expected = load * l * l * l / (48 * BracedFrame.STEEL_YOUNGS_MODULUS * BracedFrame.BEAM_SECOND_MOMENT)
        assertEquals(expected, sag, 0.05 * expected)
        assertTrue(d.frame.bending!!.bends.indices.none { d.frame.bending!!.hasHinged(it) }, "nothing hinged while it stands")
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
        // Landing on its side, its columns and beams bend past their hinges and it breaks up.
        assertTrue(topple.pieces() > 3, "${topple.pieces()} pieces")
        assertTrue(topple.columnsBroken > 10, "${topple.columnsBroken} columns broken")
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
        // The floors break up: beams bend past their hinges under their slabs and break, braces'
        // connections let go.
        assertTrue(d.pieces() > 5, "${d.pieces()} pieces")
        assertTrue(d.snapped > 25, "${d.snapped} beams snapped")
        assertTrue(d.baysIntact in 1 until 120, "${d.baysIntact} bays whole")
        assertTrue(d.dust().size in 1..Demolition.MAX_DUST && d.debris().size in 1..Demolition.MAX_DEBRIS)
        assertTrue(d.debris().all { d.store.position(it).y > -0.01 }, "no debris through the ground")
        // The pile still holds the storeys apart: ten storeys don't pile lower than about 0.6 m
        // each (a demolition's rubble is commonly a fifth to a third of the building's height).
        assertTrue(d.roofHeight() > 6.0, "roof down to ${d.roofHeight()} m")
    }

    @Test
    fun `a beam snaps when its end is stopped dead from a storey's fall, not half of one, and none snap while it stands`() {
        val fullStorey = kotlin.math.sqrt(2 * STANDARD_GRAVITY * Demolition.STOREY)
        val halfStorey = kotlin.math.sqrt(STANDARD_GRAVITY * Demolition.STOREY)
        assertTrue(Demolition.BEAM_BREAK_SPEED in halfStorey..fullStorey, "${Demolition.BEAM_BREAK_SPEED} m/s")
        // ½ m v² at the break speed is the beam's plastic energy.
        assertEquals(Demolition.BEAM_BREAK_ENERGY, 0.5 * Demolition.BEAM_SLAB_MASS * Demolition.BEAM_BREAK_SPEED * Demolition.BEAM_BREAK_SPEED, 1e-6)
        val d = Demolition()
        runTo(d, Demolition.FIRE_TIME)
        assertEquals(0, d.snapped)
        // Braces let go sooner than columns once buckled.
        val brace = d.parts.indexOf(BracedFrame.Part.WALL_BRACE)
        val column = d.parts.indexOf(BracedFrame.Part.COLUMN)
        assertEquals(Demolition.BRACE_CRUSH_STRAIN, d.members[brace].crushStrain)
        assertEquals(Demolition.CRUSH_STRAIN, d.members[column].crushStrain)
    }

    @Test
    fun `dust rising under a standing floor stays under it, and debris falling on the frame is stopped by it`() {
        val d = Demolition()
        var t = runTo(d, Demolition.FIRE_TIME + 0.01)
        // Under the roof slab, mid-bay, rising fast; the top storeys are still standing.
        val roofY = d.store.position(d.node(1, 1, Demolition.STOREYS)).y
        val puff = d.store.create(
            position = particlesim.core.Vector3(9.0, roofY - 1.0, 9.0), velocity = particlesim.core.Vector3(0.0, 4.0, 0.0),
            mass = particlesim.core.ScalarExpr.of(Demolition.DUST_MASS), radius = particlesim.core.ScalarExpr.of(0.5), spawnTime = t,
        )
        d.groups.add(Demolition.DUST_GROUP, puff)
        // A chunk of concrete dropped onto a roof beam, a quarter of the way along (its middle is a node).
        val beamY = d.store.position(d.node(0, 0, Demolition.STOREYS)).y
        val chunk = d.store.create(
            position = particlesim.core.Vector3(1.5, beamY + 2.0, 0.0), velocity = particlesim.core.Vector3(0.0, -5.0, 0.0),
            mass = particlesim.core.ScalarExpr.of(100.0), radius = particlesim.core.ScalarExpr.of(0.3), spawnTime = t,
        )
        d.groups.add(Demolition.DEBRIS_GROUP, chunk)
        var highest = Double.NEGATIVE_INFINITY; var lowest = Double.POSITIVE_INFINITY
        t = runTo(d, t + 0.5, t)
        val slab = d.store.position(d.node(1, 1, Demolition.STOREYS)).y
        highest = d.store.position(puff).y
        lowest = d.store.position(chunk).y
        assertTrue(highest < slab, "dust at $highest, the roof at $slab")
        assertTrue(lowest > beamY - 0.5 && d.memberHits.contacts > 0, "the chunk at $lowest, on the beam at $beamY")
    }
}
