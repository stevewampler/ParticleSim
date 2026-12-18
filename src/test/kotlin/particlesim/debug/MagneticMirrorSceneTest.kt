package particlesim.debug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** [MagneticMirrorScene]: coils, field lines and protons; options; slow motion. */
class MagneticMirrorSceneTest {
    @Test
    fun `it draws coils and field lines and the protons with trails, and reads out the loss cone`() {
        val scene = MagneticMirrorScene()
        scene.step(0.0)
        val frame = scene.frame(scene.dt)
        assertEquals(300, frame.visibleIds!!.size)
        assertTrue(frame.trailSeconds > 0)
        assertTrue(frame.connectionStyles.values.map { it.name }.toSet() == setOf("coil", "field line"))
        assertEquals(listOf("time", "trapped", "escaped", "loss cone predicts"), frame.readouts.map { it.name })
        assertEquals(3e-6 * scene.dt * 1e6, frame.readouts.first().value, 1e-9, "3 µs a second")
    }

    @Test
    fun `mirror, electric field, space charge, collisions and protons start it again, speed changes how far a step goes`() {
        val scene = MagneticMirrorScene()
        assertEquals(listOf("deep", "off", "off", "on", "300", "3 µs/s"), scene.frame(0.0).options.map { it.selected })
        val before = scene.stepsPerFrame()
        scene.handleControl(SceneControlMessage.SetSceneOption("speed", "10 µs/s"), 0.0)
        assertTrue(scene.stepsPerFrame() > 3 * before)
        val store = scene.store
        scene.handleControl(SceneControlMessage.SetSceneOption("mirror", "shallow"), 0.0)
        assertNotSame(store, scene.store)
        scene.handleControl(SceneControlMessage.SetSceneOption("electric field", "on"), 0.0)
        scene.handleControl(SceneControlMessage.SetSceneOption("space charge", "on"), 0.0)
        val charged = scene.store
        scene.handleControl(SceneControlMessage.SetSceneOption("collisions", "off"), 0.0)
        assertNotSame(charged, scene.store)
        assertEquals(listOf("shallow", "on", "on", "off", "300", "10 µs/s"), scene.frame(0.0).options.map { it.selected })
        assertTrue(scene.frame(0.0).registry!!.forces.containsKey("space charge"))
        scene.handleControl(SceneControlMessage.SetSceneOption("protons", "1000"), 0.0)
        assertEquals(1000, scene.frame(0.0).visibleIds!!.size)
        assertEquals("1000", scene.frame(0.0).options.single { it.name == "protons" }.selected)
    }
}
