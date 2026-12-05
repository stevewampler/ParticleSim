package particlesim.debug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** [DemolitionScene]: members drawn until cut, the countdown, the pattern option. */
class DemolitionSceneTest {
    @Test
    fun `cut members stop being drawn once the charges fire, and the readout counts down then up`() {
        val scene = DemolitionScene()
        val before = scene.frame(0.0)
        assertEquals("charges fire in", before.readouts.first().name)
        assertEquals(4.0, before.readouts.first().value, 1e-9)
        assertEquals(10, before.meshes.count { it.surface.name?.startsWith("floor") == true })
        var t = 0.0
        while (t < 4.1) { scene.step(t); t += scene.dt }
        val after = scene.frame(t)
        assertTrue(after.connections.size < before.connections.size, "${after.connections.size} of ${before.connections.size} drawn")
        assertEquals("since the charges fired", after.readouts.first().name)
        assertEquals(after.connections.size, after.lineColors.size)
    }

    @Test
    fun `the pattern option starts again with the other pattern, on its own clock`() {
        val scene = DemolitionScene()
        val first = scene.store
        repeat(100) { scene.step(it * scene.dt) }
        scene.handleControl(SceneControlMessage.SetSceneOption("pattern", "topple"), 5.0)
        assertNotSame(first, scene.store)
        val frame = scene.frame(5.0)
        assertEquals("topple", frame.options.first().selected)
        assertEquals(4.0, frame.readouts.first().value, 1e-9)
        scene.handleControl(SceneControlMessage.SetSceneOption("colours", "paint"), 5.0)
        assertTrue(scene.frame(5.0).lineColors.isEmpty())
    }

    @Test
    fun `dust is drawn as puffs, debris at its own size, and a broken bay's slab is no longer drawn`() {
        val scene = DemolitionScene()
        fun slabTriangles(f: SceneFrame) = f.meshes.filter { it.surface.name?.startsWith("floor") == true }.sumOf { it.surface.triangles.size }
        val whole = slabTriangles(scene.frame(0.0))
        assertEquals(120 * 4, whole, "two triangles a bay, both ways round")
        assertTrue(scene.frame(0.0).puffs.isEmpty() && scene.frame(0.0).visibleIds!!.isEmpty(), "no rubble before the charges")
        var t = 0.0
        while (t < 6.0) { scene.step(t); t += scene.dt }
        val frame = scene.frame(t)
        assertTrue(frame.puffs.isNotEmpty(), "dust")
        assertTrue(frame.puffs.values.all { it.opacity in 0.0..DemolitionScene.DUST_OPACITY })
        assertTrue(frame.visibleIds!!.isNotEmpty(), "debris")
        assertEquals(frame.visibleIds, frame.sphereRadii.keys)
        assertTrue(scene.ids().containsAll(frame.visibleIds!!) && scene.ids().containsAll(frame.puffs.keys))
        val bays = frame.readouts.first { it.name == DemolitionScene.BAYS_READOUT }.value.toInt()
        assertTrue(bays < 120)
        assertEquals(bays * 4, slabTriangles(frame))
    }
}
