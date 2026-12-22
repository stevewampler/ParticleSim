package particlesim.debug

import particlesim.examples.MolecularDynamics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [MolecularDynamicsScene]: atoms coloured by phase in a drawn box; the temperature control, the
 * heat bath and speed options; the readouts. */
class MolecularDynamicsSceneTest {
    @Test
    fun `it draws the atoms and the box, and reads out time, temperature, phases and energy`() {
        val scene = MolecularDynamicsScene()
        scene.step(0.0)
        val frame = scene.frame(scene.dt)
        assertEquals(381, frame.visibleIds!!.size)
        assertEquals(12, frame.connections.size, "the box's edges")
        assertEquals(listOf("time", "temperature", "crystal", "liquid", "vapour", "energy", "pressure"), frame.readouts.map { it.name })
        assertEquals(381.0, frame.readouts[2].value, "a crystal to begin with")
        assertEquals(36.0, frame.controls.single().value, 1e-9)
        assertTrue(frame.registry!!.forces.keys.containsAll(listOf("Lennard-Jones", "heat bath")))
    }

    @Test
    fun `temperature sets the heat bath's, heat bath off leaves the atoms alone, and speed sets the steps a frame`() {
        val scene = MolecularDynamicsScene()
        scene.handleControl(SceneControlMessage.SetSceneControl("temperature", 120.0), 0.0)
        assertEquals(120.0, scene.frame(0.0).controls.single().value, 1e-9)
        assertEquals(listOf("on", "13 ps/s"), scene.frame(0.0).options.map { it.selected })
        scene.handleControl(SceneControlMessage.SetSceneOption("heat bath", "off"), 0.0)
        assertEquals("off", scene.frame(0.0).options.first().selected)
        val before = scene.stepsPerFrame()
        scene.handleControl(SceneControlMessage.SetSceneOption("speed", "26 ps/s"), 0.0)
        assertEquals(2.0 * before, scene.stepsPerFrame().toDouble(), 1.0)
        assertEquals(26.0 / MolecularDynamics.TAU_PS / 60 / MolecularDynamics.DT, scene.stepsPerFrame().toDouble(), 1.0)
    }
}
