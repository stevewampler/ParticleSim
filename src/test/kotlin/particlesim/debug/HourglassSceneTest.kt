package particlesim.debug

import particlesim.examples.Hourglass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** [HourglassScene]: counts down to the neck opening, draws the glass, options restarting it. */
class HourglassSceneTest {
    @Test
    fun `it counts down to the neck opening, then reads out the flow against Beverloo's`() {
        val scene = HourglassScene()
        val first = scene.frame(0.0)
        assertEquals("neck opens in", first.readouts.first().name)
        assertEquals(Hourglass.DEFAULT_GRAINS, first.visibleIds!!.size)
        assertTrue(first.meshes.any { it.surface.name == "glass" })
        var t = 0.0
        while (t < Hourglass.RELEASE_TIME + 0.5) { scene.step(t); t += scene.dt }
        val later = scene.frame(t)
        assertEquals("grains through", later.readouts.first().name)
        assertTrue(later.readouts.first { it.name == "flow" }.note.startsWith("Beverloo"))
    }

    @Test
    fun `vessel and neck options start again`() {
        val scene = HourglassScene()
        val store = scene.store
        assertEquals(listOf("hourglass", "medium", "rolling"), scene.frame(0.0).options.map { it.selected })
        scene.handleControl(SceneControlMessage.SetSceneOption("neck", "wide"), 1.0)
        assertNotSame(store, scene.store)
        scene.handleControl(SceneControlMessage.SetSceneOption("vessel", "silo"), 2.0)
        val frame = scene.frame(2.0)
        assertEquals(listOf("silo", "wide", "rolling"), frame.options.map { it.selected })
        assertTrue(frame.meshes.any { it.surface.name == "floor" })
        assertTrue(frame.readouts.none { it.name == "turned over" })
    }

    @Test
    fun `the grains option starts again with grain that slides but doesn't roll`() {
        val scene = HourglassScene()
        val store = scene.store
        scene.handleControl(SceneControlMessage.SetSceneOption("grains", "sliding"), 0.0)
        assertNotSame(store, scene.store)
        assertEquals("sliding", scene.frame(0.0).options.single { it.name == "grains" }.selected)
    }
}
