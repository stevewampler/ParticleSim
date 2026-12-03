package particlesim.debug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** [GalaxyCollisionScene]: every star drawn, the encounter option restarting the passage. */
class GalaxyCollisionSceneTest {
    @Test
    fun `every star and core is drawn and coloured, against a dark sky, with time and separation readouts`() {
        val scene = GalaxyCollisionScene()
        val frame = scene.frame(0.0)
        assertEquals(3002, scene.ids().size)
        assertTrue(scene.ids().all { it in frame.particleColors && it in frame.sphereRadii })
        assertTrue(frame.trailSeconds > 0.0)
        assertEquals(listOf("time", "core separation"), frame.readouts.map { it.name })
        assertEquals("prograde", frame.options.single().selected)
    }

    @Test
    fun `choosing an encounter starts the passage again with that spin`() {
        val scene = GalaxyCollisionScene()
        val start = scene.ids().map { scene.store.position(it) }
        repeat(500) { scene.step(it * scene.dt) }
        val t = 500 * scene.dt
        scene.handleControl(SceneControlMessage.SetSceneOption("encounter", "retrograde"), t)
        val frame = scene.frame(t)
        assertEquals("retrograde", frame.options.single().selected)
        assertEquals(0.0, frame.readouts.first { it.name == "time" }.value, 1e-12)
        val now = scene.ids().map { scene.store.position(it) }
        assertEquals(start.take(2), now.take(2), "the cores start where they did")
        assertNotEquals(start, now, "the first disc's stars now turn the other way")
        scene.handleControl(SceneControlMessage.SetSceneOption("encounter", "sideways"), t)
        assertEquals("retrograde", scene.frame(t).options.single().selected, "an unknown choice is ignored")
    }
}
