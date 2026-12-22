package particlesim.debug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** [StickyFluidScene]: a liquid surface, the shelf or box drawn, options and readouts. */
class StickyFluidSceneTest {
    @Test
    fun `it draws slime under a shelf as a liquid surface, and reads out time, what's fallen and the springs`() {
        val scene = StickyFluidScene()
        scene.step(0.0)
        val frame = scene.frame(scene.dt)
        assertNotNull(frame.liquid)
        assertEquals(784, frame.liquid!!.ids.size)
        assertEquals(8, frame.connections.size, "the shelf and the floor")
        assertEquals(listOf("time", "fallen", "springs"), frame.readouts.map { it.name })
        assertTrue(frame.readouts[2].value > 0)
    }

    @Test
    fun `liquid and setup start it again`() {
        val scene = StickyFluidScene()
        assertEquals(listOf("slime", "drip"), scene.frame(0.0).options.map { it.selected })
        val store = scene.store
        scene.handleControl(SceneControlMessage.SetSceneOption("liquid", "water"), 0.0)
        assertNotSame(store, scene.store)
        scene.handleControl(SceneControlMessage.SetSceneOption("setup", "drop"), 0.0)
        val frame = scene.frame(0.0)
        assertEquals(listOf("water", "drop"), frame.options.map { it.selected })
        assertEquals(listOf("time"), frame.readouts.map { it.name })
        assertEquals(12, frame.connections.size, "the box")
    }

    @Test
    fun `the stream setup pours from a nozzle and counts the drops`() {
        val scene = StickyFluidScene()
        scene.handleControl(SceneControlMessage.SetSceneOption("setup", "stream"), 0.0)
        scene.handleControl(SceneControlMessage.SetSceneOption("liquid", "water"), 0.0)
        repeat(60) { scene.step(it * scene.dt) }
        val frame = scene.frame(1.0)
        assertTrue(frame.liquid!!.ids.isNotEmpty(), "poured")
        assertEquals(listOf("time", "drops"), frame.readouts.map { it.name })
        assertEquals(8, frame.connections.size, "the nozzle and the drain")
    }
}
