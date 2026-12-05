package particlesim.debug

import particlesim.examples.ClothTearing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** [ClothTearingScene]: the flag drawn textured, its readouts, options starting it again. */
class ClothTearingSceneTest {
    @Test
    fun `it draws the flag and the ground and reads out the wind and the flag still on the pole`() {
        val scene = ClothTearingScene()
        val frame = scene.frame(0.0)
        assertTrue(frame.meshes.any { it.surface.name == "flag" && it.textureName != null })
        assertEquals(listOf("wind", "flag on the pole", "springs torn", "cloth asleep", "cloth blown away"), frame.readouts.map { it.name })
        assertEquals(100.0, frame.readouts.first { it.name == "flag on the pole" }.value)
        assertEquals(listOf("gale", "ordinary"), frame.options.map { it.selected })
    }

    @Test
    fun `wind and cloth options start it again`() {
        val scene = ClothTearingScene()
        val store = scene.store
        var t = 0.0
        repeat(100) { scene.step(t); t += scene.dt }
        scene.handleControl(SceneControlMessage.SetSceneOption("wind", "storm"), t)
        assertNotSame(store, scene.store)
        scene.handleControl(SceneControlMessage.SetSceneOption("cloth", "worn"), t)
        val frame = scene.frame(t)
        assertEquals(listOf("storm", "worn"), frame.options.map { it.selected })
        assertEquals(ClothTearing(ClothTearing.STORM).windAt(0.0).length(), frame.readouts.first { it.name == "wind" }.value, 1e-9, "its clock started again")
    }
}
