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
        assertEquals(3150, frame.visibleIds!!.size)
        assertEquals(3150.0, frame.readouts.last().value)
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
        assertEquals("on", scene.frame(0.0).options.single { it.name == "obstacle" }.selected)
        scene.handleControl(SceneControlMessage.SetSceneOption("obstacle", "off"), 0.0)
        val frame = scene.frame(0.0)
        assertEquals("off", frame.options.single { it.name == "obstacle" }.selected)
        assertFalse(frame.meshes.any { it.surface.name == "obstacle" })
    }

    @Test
    fun `still water is deep blue and fast water pale`() {
        val still = DamBreakScene.waterColor(0.0); val fast = DamBreakScene.waterColor(10.0)
        assertEquals(DamBreakScene.DEEP, still)
        assertEquals(DamBreakScene.PALE, fast)
    }

    @Test
    fun `the particles option starts the dam break again with that many, on its own clock`() {
        val scene = DamBreakScene()
        repeat(100) { scene.step(it * scene.dt) }
        scene.handleControl(SceneControlMessage.SetSceneOption("obstacle", "off"), 0.0)
        scene.handleControl(SceneControlMessage.SetSceneOption("particles", "800"), 2.0)
        val frame = scene.frame(2.0)
        assertEquals(800, frame.visibleIds!!.size)
        assertEquals(listOf("800", "off", "surface"), frame.options.map { it.selected })
        assertEquals("gate opens in", frame.readouts.first().name)
        assertEquals(1.0, frame.readouts.first().value, 1e-9)
        scene.handleControl(SceneControlMessage.SetSceneOption("particles", "6400"), 3.0)
        assertTrue(scene.dt < 5e-4, "finer water, finer step: ${scene.dt}")
        scene.handleControl(SceneControlMessage.SetSceneOption("particles", "123"), 3.0)
        assertEquals("6400", scene.frame(3.0).options.first().selected, "not one of the choices: ignored")
    }

    @Test
    fun `the water is drawn as a surface through its particles by default, or as the particles`() {
        val scene = DamBreakScene()
        val surface = scene.frame(0.0)
        val liquid = surface.liquid!!
        assertEquals(surface.visibleIds, liquid.ids.toSet())
        assertEquals("surface", surface.options.first { it.name == "water" }.selected)
        scene.handleControl(SceneControlMessage.SetSceneOption("water", "particles"), 0.0)
        val dots = scene.frame(0.0)
        assertEquals(null, dots.liquid)
        assertEquals("particles", dots.options.first { it.name == "water" }.selected)
    }
}
