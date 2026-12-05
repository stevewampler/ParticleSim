package particlesim.debug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** [SuspensionBridgeScene]'s load and ropes options and its rope readouts. */
class SuspensionBridgeSceneTest {
    @Test
    fun `a walker by default on strong ropes, and the options start a fresh bridge`() {
        val scene = SuspensionBridgeScene()
        val first = scene.frame(0.0)
        assertEquals(listOf("walker", "strong"), first.options.map { it.selected })
        assertEquals(listOf(SuspensionBridgeScene.STRAIN_READOUT, SuspensionBridgeScene.SNAPPED_READOUT), first.readouts.map { it.name })
        assertTrue(scene.scenario.walker != null)
        val store = scene.store
        scene.handleControl(SceneControlMessage.SetSceneOption("load", "ball"), 1.0)
        assertNotSame(store, scene.store)
        assertTrue(scene.scenario.walker == null)
        scene.handleControl(SceneControlMessage.SetSceneOption("ropes", "breakable"), 2.0)
        assertEquals(listOf("ball", "breakable"), scene.frame(2.0).options.map { it.selected })
    }

    @Test
    fun `snapped rope segments drop out of the drawn connections and are counted`() {
        val scene = SuspensionBridgeScene()
        scene.handleControl(SceneControlMessage.SetSceneOption("ropes", "breakable"), 0.0)
        val before = scene.frame(0.0).connections.size
        val rope = scene.scenario.footRopeSprings
        rope.breakEdge(10)
        val frame = scene.frame(0.0)
        assertEquals(before - 1, frame.connections.size)
        assertTrue(rope.edgeEndpoints(10) !in frame.connections)
        assertEquals(1.0, frame.readouts.first { it.name == SuspensionBridgeScene.SNAPPED_READOUT }.value)
    }
}
