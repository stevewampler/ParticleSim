package particlesim.debug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** [VortexRingsScene]: smoke as puffs, the vortex particles hidden to begin with, the options and readouts. */
class VortexRingsSceneTest {
    @Test
    fun `it draws the smoke as puffs, hides the vortex particles to begin with, and reads out speeds and radii`() {
        val scene = VortexRingsScene()
        scene.step(0.0)
        val frame = scene.frame(scene.dt)
        assertEquals(5000, frame.puffs.size, "two rings' smoke")
        assertEquals(setOf("vortex particles"), frame.hiddenByDefaultGroups)
        assertEquals(listOf("time", "ring speed", "radius 1", "radius 2"), frame.readouts.map { it.name })
        assertTrue(frame.readouts[1].note.startsWith("Kelvin"))
    }

    @Test
    fun `rings starts it again, with a wall for the wall, and speed slows it`() {
        val scene = VortexRingsScene()
        assertEquals(listOf("leapfrog", "real time"), scene.frame(0.0).options.map { it.selected })
        val store = scene.store
        scene.handleControl(SceneControlMessage.SetSceneOption("rings", "wall"), 0.0)
        assertNotSame(store, scene.store)
        val frame = scene.frame(0.0)
        assertEquals(4, frame.connections.size, "the wall's frame")
        assertEquals(listOf("time", "ring speed", "radius"), frame.readouts.map { it.name })
        scene.handleControl(SceneControlMessage.SetSceneOption("speed", "half speed"), 0.0)
        repeat(60) { scene.step(it * scene.dt) }
        assertEquals(0.5, scene.frame(1.0).readouts[0].value, 1e-9, "half a second in a second")
    }
}
