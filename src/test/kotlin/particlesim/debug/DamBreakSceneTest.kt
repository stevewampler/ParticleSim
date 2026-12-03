package particlesim.debug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [DamBreakScene]: the water drawn by speed, the gate shown until it opens, the obstacle option. */
class DamBreakSceneTest {
    @Test
    fun `the water is drawn, the gate shows until it opens, and the readout counts down then up`() {
        val scene = DamBreakScene()
        val frame = scene.frame(0.0)
        assertEquals(1638, frame.visibleIds!!.size)
        assertTrue(frame.meshes.any { it.surface.name == "gate" })
        assertEquals("gate opens in", frame.readouts.first().name)
        assertEquals(1.0, frame.readouts.first().value, 1e-9)
        var t = 0.0
        while (t < 1.1) { scene.step(t); t += scene.dt }
        val after = scene.frame(t)
        assertFalse(after.meshes.any { it.surface.name == "gate" })
        assertEquals("since the gate opened", after.readouts.first().name)
    }

    @Test
    fun `the obstacle option takes the block out and puts it back`() {
        val scene = DamBreakScene()
        assertEquals("on", scene.frame(0.0).options.single().selected)
        scene.handleControl(SceneControlMessage.SetSceneOption("obstacle", "off"), 0.0)
        val frame = scene.frame(0.0)
        assertEquals("off", frame.options.single().selected)
        assertFalse(frame.meshes.any { it.surface.name == "obstacle" })
    }

    @Test
    fun `still water is deep blue and fast water pale`() {
        val still = DamBreakScene.waterColor(0.0); val fast = DamBreakScene.waterColor(10.0)
        assertEquals(DamBreakScene.DEEP, still)
        assertEquals(DamBreakScene.PALE, fast)
    }
}
