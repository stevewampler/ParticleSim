package particlesim.debug

import particlesim.core.Vector3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** [RollingGrainsScene]: grains drawn as turning balls colored by spin, the table, the readouts,
 * and the `grains` option starting again; and the ball glyphs' orientations on the wire. */
class RollingGrainsSceneTest {
    @Test
    fun `grains are balls colored by their spin, with the heap's readouts once the pour is done`() {
        val scene = RollingGrainsScene()
        repeat(120) { scene.step(0.0) }
        val frame = scene.frame(0.0)
        assertTrue(frame.ballGlyphs.isNotEmpty())
        assertEquals(frame.visibleIds, frame.ballGlyphs)
        assertEquals(frame.ballGlyphs, frame.particleColors.keys)
        assertEquals(RollingGrainsScene.TABLE_SEGMENTS, frame.connections.size)
        assertEquals(listOf("time", "rolled off"), frame.readouts.map { it.name }, "no heap measures while pouring")
        assertEquals(RollingGrainsScene.SAND, RollingGrainsScene.spinColor(0.0))
        assertEquals(RollingGrainsScene.SPINNING, RollingGrainsScene.spinColor(10.0))
    }

    @Test
    fun `the grains option starts again`() {
        val scene = RollingGrainsScene()
        assertEquals("rolling + resistance", scene.frame(0.0).options.single().selected)
        val store = scene.store
        scene.handleControl(SceneControlMessage.SetSceneOption("grains", "sliding"), 0.0)
        assertNotSame(store, scene.store)
        assertEquals("sliding", scene.frame(0.0).options.single().selected)
    }

    @Test
    fun `ball glyphs carry their particle's orientation on the wire`() {
        val scene = RollingGrainsScene()
        repeat(120) { scene.step(0.0) }
        val id = scene.frame(0.0).ballGlyphs.first()
        scene.store.setOrientation(id, doubleArrayOf(0.5, 0.5, -0.5, 0.5))
        scene.store.setAngularVelocity(id, Vector3(1.0, 0.0, 0.0))
        val decoded = BinaryFrame.decode(BinaryFrame.encode(0.0, 0, scene.store, scene.ids(), emptyList(), ballGlyphs = setOf(id)))
        assertEquals(listOf(0.5, 0.5, -0.5, 0.5), decoded.ballGlyphs[id])
    }
}
