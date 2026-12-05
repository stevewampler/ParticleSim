package particlesim.debug

import particlesim.examples.Snowfall
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [SnowfallScene]: snow drawn as white dots, wind and snow options changing live. */
class SnowfallSceneTest {
    @Test
    fun `snow falls and is drawn as dots, with readouts`() {
        val scene = SnowfallScene()
        var t = 0.0
        repeat((2.0 / scene.dt).toInt()) { scene.step(t); t += scene.dt }
        val frame = scene.frame(t)
        assertTrue(frame.visibleIds!!.size > 300)
        assertEquals(frame.visibleIds, frame.sphereRadii.keys)
        assertEquals(listOf("snow parcels", "lying", "deepest drift", "blown out of the yard"), frame.readouts.map { it.name })
        assertTrue(frame.meshes.any { it.surface.name == "house" } && frame.meshes.count { it.surface.name!!.startsWith("fence") } == 15)
    }

    @Test
    fun `wind and snow options change live without restarting`() {
        val scene = SnowfallScene()
        val store = scene.store
        scene.handleControl(SceneControlMessage.SetSceneOption("wind", "gale"), 1.0)
        scene.handleControl(SceneControlMessage.SetSceneOption("snow", "heavy"), 1.0)
        assertEquals(store, scene.store)
        assertEquals(listOf("gale", "heavy"), scene.frame(1.0).options.map { it.selected })
        scene.handleControl(SceneControlMessage.SetSceneOption("wind", "hurricane"), 1.0)
        assertEquals("gale", scene.frame(1.0).options.first().selected)
        assertTrue(Snowfall.DEFAULT_WIND in SnowfallScene.WINDS.values)
    }
}
