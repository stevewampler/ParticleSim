package particlesim.debug

import particlesim.examples.Bacteria
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** [BacteriaScene]: cells coloured by kind and sized by mass on agar tinted by nutrient; options; speed. */
class BacteriaSceneTest {
    @Test
    fun `it draws the cells by kind and mass on agar coloured by the nutrient left, and reads out the culture`() {
        val scene = BacteriaScene()
        repeat(120) { scene.step(it * scene.dt) }
        val frame = scene.frame(2.0)
        val culture = Bacteria(hunters = 6) // the same seed: the scene's culture
        val cells = frame.visibleIds!!
        assertTrue(cells.size >= 36)
        assertTrue(frame.particleColors.values.any { it == BacteriaScene.GRAZER } && frame.particleColors.values.any { it == BacteriaScene.HUNTER || it == BacteriaScene.DIGESTING })
        assertTrue(cells.all { frame.sphereRadii.getValue(it) >= Bacteria.radiusOf(Bacteria.STARVED) })
        assertEquals(1, frame.meshes.size)
        assertTrue(scene.agarColor(0.0) != scene.agarColor(1.0))
        assertEquals(listOf("time", "grazers", "hunters", "cysts", "divisions", "eaten", "starved", "nutrient left"), frame.readouts.map { it.name })
        assertEquals(120 * scene.stepsPerFrame() * Bacteria.DT, frame.readouts.first().value, 1e-6)
        assertTrue(culture.cells().isNotEmpty())
    }

    @Test
    fun `hunters and feeding start it again, speed changes how far a step goes`() {
        val scene = BacteriaScene()
        assertEquals(listOf("a few", "on", "15 min/s"), scene.frame(0.0).options.map { it.selected })
        val before = scene.stepsPerFrame()
        scene.handleControl(SceneControlMessage.SetSceneOption("speed", "30 min/s"), 0.0)
        assertEquals(2 * before, scene.stepsPerFrame())
        val store = scene.store
        scene.handleControl(SceneControlMessage.SetSceneOption("hunters", "none"), 0.0)
        assertNotSame(store, scene.store)
        assertEquals(0.0, scene.frame(0.0).readouts.single { it.name == "hunters" }.value)
        scene.handleControl(SceneControlMessage.SetSceneOption("feeding", "off"), 0.0)
        assertEquals(listOf("none", "off", "30 min/s"), scene.frame(0.0).options.map { it.selected })
    }
}
