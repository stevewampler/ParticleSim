package particlesim.debug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** [RingRoadScene]: cars drawn as speed-coloured bodies, readouts, options starting it again. */
class RingRoadSceneTest {
    @Test
    fun `cars are drawn as speed-coloured bodies a car's length long`() {
        val scene = RingRoadScene()
        var t = 0.0
        repeat(50) { scene.step(t); t += scene.dt }
        val frame = scene.frame(t)
        assertEquals(22, frame.connections.size)
        assertEquals(22, frame.lineColors.size)
        for ((front, back) in frame.connections) {
            val length = (scene.store.position(front) - scene.store.position(back)).length()
            assertEquals(particlesim.examples.Traffic.CAR_LENGTH - 2 * RingRoadScene.CAR_RADIUS, length, 1e-6)
        }
        assertEquals(listOf("time", "average speed", "slowest car", "cars stopped"), frame.readouts.map { it.name })
        assertTrue(frame.meshes.any { it.surface.name == "road" })
    }

    @Test
    fun `options start it again, and the smart car carries a light`() {
        val scene = RingRoadScene()
        assertEquals(listOf("22", "human", "off"), scene.frame(0.0).options.map { it.selected })
        val store = scene.store
        scene.handleControl(SceneControlMessage.SetSceneOption("smart car", "on"), 0.0)
        assertNotSame(store, scene.store)
        scene.handleControl(SceneControlMessage.SetSceneOption("cars", "30"), 0.0)
        scene.handleControl(SceneControlMessage.SetSceneOption("drivers", "attentive"), 0.0)
        val frame = scene.frame(0.0)
        assertEquals(listOf("30", "attentive", "on"), frame.options.map { it.selected })
        assertEquals(30, frame.connections.size)
        assertEquals(1, frame.visibleIds!!.size)
    }
}
