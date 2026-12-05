package particlesim.debug

import particlesim.examples.Avalanche
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** [AvalancheScene]: counts down to the release, the fence drawn until then, options restarting it. */
class AvalancheSceneTest {
    @Test
    fun `it counts down, draws the fence until release, then counts the time since`() {
        val scene = AvalancheScene()
        val first = scene.frame(0.0)
        assertEquals("release in", first.readouts.first().name)
        assertEquals(Avalanche.DEFAULT_ROCKS, first.visibleIds!!.size)
        assertTrue(first.meshes.any { it.surface.name == "fence" })
        var t = 0.0
        while (t < Avalanche.RELEASE_TIME + 0.1) { scene.step(t); t += scene.dt }
        val later = scene.frame(t)
        assertEquals("since release", later.readouts.first().name)
        assertTrue(later.meshes.none { it.surface.name == "fence" })
    }

    @Test
    fun `release and friction options start again`() {
        val scene = AvalancheScene()
        val store = scene.store
        assertEquals(listOf("avalanche", "wet"), scene.frame(0.0).options.map { it.selected })
        scene.handleControl(SceneControlMessage.SetSceneOption("friction", "icy"), 1.0)
        assertNotSame(store, scene.store)
        scene.handleControl(SceneControlMessage.SetSceneOption("release", "rockfall"), 2.0)
        val frame = scene.frame(2.0)
        assertEquals(listOf("rockfall", "icy"), frame.options.map { it.selected })
        assertEquals(0, frame.visibleIds!!.size)
        assertEquals(Avalanche.RELEASE_TIME, frame.readouts.first().value, 1e-9)
    }
}
