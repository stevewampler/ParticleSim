package particlesim.debug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** [FoamScene]: bubbles drawn as puffs at their size, readouts, the straw and soap options. */
class FoamSceneTest {
    @Test
    fun `bubbles are drawn as puffs at their size, and the readouts count them`() {
        val scene = FoamScene()
        var t = 0.0
        repeat(2000) { scene.step(t); t += scene.dt }
        val frame = scene.frame(t)
        assertTrue(frame.puffs.isNotEmpty())
        assertEquals(frame.puffs.size.toDouble(), frame.readouts.first { it.name == "bubbles" }.value)
        assertEquals(listOf("bubbles", "foam height", "merged", "popped", "shrunk away"), frame.readouts.map { it.name })
        assertTrue(frame.meshes.any { it.surface.name == "glass" })
    }

    @Test
    fun `the straw stops live, and soap starts it again`() {
        val scene = FoamScene()
        val store = scene.store
        scene.handleControl(SceneControlMessage.SetSceneOption("straw", "stopped"), 0.0)
        assertTrue(store === scene.store)
        var t = 0.0
        repeat(500) { scene.step(t); t += scene.dt }
        assertEquals(0, scene.frame(t).puffs.size)
        assertEquals("stopped", scene.frame(t).options[1].selected)
        scene.handleControl(SceneControlMessage.SetSceneOption("soap", "weak"), t)
        assertNotSame(store, scene.store)
        assertEquals(listOf("weak", "blowing"), scene.frame(t).options.map { it.selected })
    }
}
