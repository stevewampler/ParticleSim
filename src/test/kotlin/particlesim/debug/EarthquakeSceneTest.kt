package particlesim.debug

import particlesim.examples.Earthquake
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** [EarthquakeScene]: countdown, the ground slab riding the ground, options restarting it. */
class EarthquakeSceneTest {
    @Test
    fun `it counts down to the shaking, then the ground slab moves with the ground`() {
        val scene = EarthquakeScene()
        val first = scene.frame(0.0)
        assertEquals("shaking starts in", first.readouts.first().name)
        assertEquals(Earthquake.QUAKE_START, first.readouts.first().value, 1e-9)
        assertEquals(10, first.meshes.count { it.surface.name?.startsWith("floor") == true })
        val groundCorner = first.meshes.single { it.surface.name == "ground" }.surface.triangles.first().a
        val x0 = scene.store.position(groundCorner).x
        var t = 0.0
        while (t < 6.0) { scene.step(t); t += scene.dt }
        val later = scene.frame(t)
        assertEquals("shaking for", later.readouts.first().name)
        assertTrue(scene.store.position(groundCorner).x != x0, "the ground slab moved")
        assertTrue(later.lineColors.isNotEmpty())
    }

    @Test
    fun `strength and weak-storey options start the quake again, colours don't`() {
        val scene = EarthquakeScene()
        val store = scene.store
        assertEquals(listOf("severe", "on", "braced", "three-way", "damage"), scene.frame(0.0).options.map { it.selected })
        scene.handleControl(SceneControlMessage.SetSceneOption("colours", "paint"), 1.0)
        assertTrue(scene.frame(1.0).lineColors.isEmpty())
        assertEquals(store, scene.store)
        scene.handleControl(SceneControlMessage.SetSceneOption("weak ground storey", "off"), 2.0)
        assertNotSame(store, scene.store)
        scene.handleControl(SceneControlMessage.SetSceneOption("strength", "moderate"), 2.0)
        val frame = scene.frame(2.0)
        assertEquals(listOf("moderate", "off", "braced", "three-way", "paint"), frame.options.map { it.selected })
        assertEquals(Earthquake.QUAKE_START, frame.readouts.first().value, 1e-9)
    }

    @Test
    fun `before the quake every member is drawn undamaged grey`() {
        val colours = EarthquakeScene().damageColours().values.toSet()
        assertEquals(1, colours.size)
    }

    @Test
    fun `the frame and shaking options start it again, and a moment frame's plastic hinges are drawn at their nodes`() {
        val scene = EarthquakeScene()
        scene.handleControl(SceneControlMessage.SetSceneOption("frame", "moment"), 0.0)
        scene.handleControl(SceneControlMessage.SetSceneOption("shaking", "El Centro 1940"), 0.0)
        val start = scene.frame(0.0)
        assertEquals(listOf("severe", "on", "moment", "El Centro 1940", "damage"), start.options.map { it.selected })
        assertTrue(start.visibleIds!!.isEmpty(), "no hinges before the shaking")
        assertTrue(start.readouts.any { it.name == EarthquakeScene.HINGES_READOUT })
        var t = 0.0
        while (t < 7.0) { scene.step(t); t += scene.dt }
        val frame = scene.frame(t)
        assertEquals(scene.hingeNodes(), frame.visibleIds)
        assertTrue(frame.visibleIds!!.isNotEmpty(), "hinges in the weak storey")
        assertEquals(frame.visibleIds, frame.sphereRadii.keys)
        scene.handleControl(SceneControlMessage.SetSceneOption("shaking", "no such record"), t)
        assertEquals("El Centro 1940", scene.frame(t).options[3].selected)
        // A concrete frame: its column nodes drawn among the members, starting again.
        val store = scene.store
        scene.handleControl(SceneControlMessage.SetSceneOption("frame", "concrete"), t)
        assertTrue(store !== scene.store)
        assertEquals("concrete", scene.frame(t).options[2].selected)
    }
}
