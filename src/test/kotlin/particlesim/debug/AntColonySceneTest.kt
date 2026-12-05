package particlesim.debug

import particlesim.examples.AntColony
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** [AntColonyScene]: trails tinting the ground, carriers drawn pale, options, the time-lapse. */
class AntColonySceneTest {
    @Test
    fun `the ground is tinted where trails are, and carrying ants are drawn pale`() {
        val scene = AntColonyScene()
        val bare = scene.groundColor(0.0, 0.0)
        assertEquals(AntColonyScene.SOIL, bare)
        assertNotEquals(bare, scene.groundColor(5.0, 0.0))
        assertTrue(scene.groundColor(0.0, 5.0).r > scene.groundColor(5.0, 0.0).r, "food trail orange, home trail blue")
        var t = 0.0
        repeat(1800) { scene.step(t); t += scene.dt } // a minute at real time is five of ant time
        val frame = scene.frame(t)
        assertEquals(listOf("ant time", "crumbs home", "carrying", "nearest pile", "middle pile", "farthest pile"), frame.readouts.map { it.name })
        assertEquals(5 * 60.0, frame.readouts.first().value, 1e-6, "5x time-lapse")
        assertTrue(frame.particleColors.values.contains(AntColonyScene.CARRYING))
        assertTrue(frame.meshes.single().vertexColors!!.values.any { it != AntColonyScene.SOIL })
    }

    @Test
    fun `ants and rock options start again, speed doesn't`() {
        val scene = AntColonyScene()
        assertEquals(listOf("300", "on", "5x"), scene.frame(0.0).options.map { it.selected })
        val store = scene.store
        scene.handleControl(SceneControlMessage.SetSceneOption("speed", "20x"), 0.0)
        assertTrue(store === scene.store)
        scene.handleControl(SceneControlMessage.SetSceneOption("ants", "100"), 0.0)
        assertNotSame(store, scene.store)
        scene.handleControl(SceneControlMessage.SetSceneOption("rock", "off"), 0.0)
        val frame = scene.frame(0.0)
        assertEquals(listOf("100", "off", "20x"), frame.options.map { it.selected })
        assertEquals(100 + 3 + 1, frame.visibleIds!!.size, "ants, piles, nest; no rock")
        assertEquals(AntColony.DT, scene.dt)
    }
}
