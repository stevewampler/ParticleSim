package particlesim.lifecycle

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.core.VectorExpr
import particlesim.physics.ChunkAccumulator
import particlesim.physics.MeshSprings
import particlesim.physics.MomentJoints
import particlesim.physics.Truss
import particlesim.physics.UniformGravity
import particlesim.physics.Wind
import particlesim.surface.Grid
import particlesim.surface.Surface
import particlesim.surface.repaired
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** §14.3: destroying a surface's vertices - the forces holding them let go, and the mesh is repaired. */
class SurfaceVertexDestructionTest {
    private class Cloth {
        val store = ParticleStore()
        val groups = Groups()
        val grid = (0 until 3).map { r -> (0 until 3).map { c ->
            store.create(position = Vector3(c * 1.0, -r * 1.0, 0.0), mass = ScalarExpr.of(1.0)).also { groups.add("cloth", it) }
        } }
        val springs = MeshSprings(Grid.structuralEdges(grid), store, stiffness = 10.0)
        val surface = Surface(Grid.triangles(grid), name = "cloth")
        val wind = Wind(surface.triangles, VectorExpr.of(Vector3(0.0, 0.0, 5.0)))
        val forces: List<particlesim.physics.Force> = listOf(UniformGravity("cloth", Vector3(0.0, -9.8, 0.0)), wind, springs)

        fun accumulate() {
            val chunk = ChunkAccumulator(store.capacity)
            for (f in forces) f.accumulate(store, groups, 0.0, chunk, 0, 1)
        }
    }

    @Test
    fun `destroying a cloth's centre vertex breaks its springs, drops its triangles from the wind, and the forces still run`() {
        val cloth = Cloth()
        val centre = cloth.grid[1][1]
        val system = DestructionSystem(destroyConditions = listOf(DestroyCondition("cloth") { _, id, _ -> id == centre }))
        val before = cloth.springs.activeConnections().size
        val result = system.resolve(cloth.store, cloth.groups, cloth.forces, 0.0, 0.01)
        assertEquals(listOf(centre), result.destroyedIds)
        assertFalse(cloth.store.contains(centre))
        assertEquals(before - 4, cloth.springs.activeConnections().size, "the centre's four structural springs broken")
        assertTrue(cloth.springs.activeConnections().none { (a, b) -> a == centre || b == centre })
        cloth.accumulate() // no dangling id
        val repaired = cloth.surface.repaired(cloth.store)
        assertTrue(repaired.triangles.none { centre in listOf(it.a, it.b, it.c) })
        assertEquals(8 - 6, repaired.triangles.size, "the centre is a corner of six of the eight triangles")
        assertEquals("cloth", repaired.name)
    }

    @Test
    fun `mesh repair drops the triangles across a torn edge and keeps an intact surface as it is`() {
        val cloth = Cloth()
        assertTrue(cloth.surface.repaired(cloth.store) === cloth.surface)
        val a = cloth.grid[0][0]; val b = cloth.grid[1][0]
        val repaired = cloth.surface.repaired(cloth.store) { x, y -> !(setOf(x, y) == setOf(a, b)) }
        assertTrue(repaired.triangles.none { t -> listOf(t.a to t.b, t.b to t.c, t.c to t.a).any { (x, y) -> setOf(x, y) == setOf(a, b) } })
        assertEquals(7, repaired.triangles.size, "an edge on the border belongs to one triangle")
    }

    @Test
    fun `a truss tears, and moment joints fracture, where a particle is destroyed`() {
        val store = ParticleStore()
        val groups = Groups()
        val a = store.create(position = Vector3(0.0, 1.0, 0.0)); val n = store.create(position = Vector3.ZERO); val b = store.create(position = Vector3(1.0, 0.0, 0.0))
        listOf(a, n, b).forEach { groups.add("frame", it) }
        val truss = Truss(store, listOf(Truss.Member(a, n, 1e-4, 200e9), Truss.Member(n, b, 1e-4, 200e9)))
        val joints = MomentJoints(store, listOf(MomentJoints.Joint(a, n, b, 1e6)))
        val system = DestructionSystem(destroyConditions = listOf(DestroyCondition("frame") { _, id, _ -> id == b }))
        system.resolve(store, groups, listOf(truss, joints), 0.0, 0.01)
        assertFalse(truss.isTorn(0))
        assertTrue(truss.isTorn(1))
        assertTrue(joints.isFractured(0))
        val chunk = ChunkAccumulator(store.capacity)
        truss.accumulate(store, groups, 0.0, chunk, 0, 1)
        joints.accumulate(store, groups, 0.0, chunk, 0, 1)
    }
}
