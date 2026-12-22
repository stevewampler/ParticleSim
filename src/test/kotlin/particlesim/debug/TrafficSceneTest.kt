package particlesim.debug

import particlesim.examples.RoadNetwork
import particlesim.examples.Signal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** [TrafficScene]: cars as speed-coloured bodies, signals showing their light, options, cameras. */
class TrafficSceneTest {
    @Test
    fun `cars and lorries are drawn as bodies coloured by speed, signals show their light`() {
        val scene = TrafficScene()
        repeat(500) { scene.step(it * scene.dt) }
        val frame = scene.frame(10.0)
        val bodies = frame.connectionStyles.filterValues { it.name == "car" || it.name == "lorry" }
        assertEquals(250, bodies.size)
        assertTrue(bodies.keys.all { it in frame.lineColors })
        assertTrue(frame.connectionStyles.values.any { it.name == "lane marking" })
        val lights = frame.visibleIds!!
        assertEquals(20, lights.size, "a light at each signalled road's end, and a left arrow at each crossroads approach")
        val shown = lights.map { frame.particleColors.getValue(it) }.toSet()
        assertTrue(shown.all { it in setOf(TrafficScene.GREEN_LIGHT, TrafficScene.AMBER_LIGHT, TrafficScene.RED_LIGHT) })
        assertEquals(TrafficScene.RED_LIGHT, scene.lightColor(Signal.Light.RED))
        assertEquals(listOf("time", "average speed", "on the highway", "stopped", "lane changes", "missed turns", "cars on the highway"), frame.readouts.map { it.name })
        assertEquals(10.0, frame.readouts.first().value, 1e-6)
        assertEquals(RoadNetwork.DT, scene.dt)
    }

    @Test
    fun `cars restarts it, lane changes and camera don't, and the camera can follow a car`() {
        val scene = TrafficScene()
        assertEquals(listOf("250", "fixed time", "random turns", "on", "map"), scene.frame(0.0).options.map { it.selected })
        val store = scene.store
        scene.handleControl(SceneControlMessage.SetSceneOption("lane changes", "off"), 0.0)
        scene.handleControl(SceneControlMessage.SetSceneOption("camera", "follow a car"), 0.0)
        assertTrue(store === scene.store)
        val first = scene.store.position(scene.store.liveIds().first())
        val pose = scene.frame(0.0).camera!!
        assertTrue((pose.lookAt - first).length() < 40.0 && pose.position.y > first.y + 5)
        scene.handleControl(SceneControlMessage.SetSceneOption("cars", "150"), 0.0)
        assertNotSame(store, scene.store)
        assertEquals(listOf("150", "fixed time", "random turns", "off", "follow a car"), scene.frame(0.0).options.map { it.selected })
        assertEquals(150, scene.frame(0.0).connectionStyles.values.count { it.name == "car" || it.name == "lorry" })
        // Actuated signals restart it too, and the lights read from the network.
        val before = scene.store
        scene.handleControl(SceneControlMessage.SetSceneOption("signals", "actuated"), 0.0)
        assertNotSame(before, scene.store)
        repeat(1000) { scene.step(it * scene.dt) }
        val frame = scene.frame(20.0)
        assertEquals(listOf("150", "actuated", "random turns", "off", "follow a car"), frame.options.map { it.selected })
        assertTrue(frame.visibleIds!!.map { frame.particleColors.getValue(it) }.any { it == TrafficScene.GREEN_LIGHT })
        // Destinations restart it, and count trips.
        scene.handleControl(SceneControlMessage.SetSceneOption("routes", "destinations"), 0.0)
        repeat(3000) { scene.step(it * scene.dt) }
        val routed = scene.frame(60.0)
        assertEquals("destinations", routed.options[2].selected)
        assertTrue(routed.readouts.last().name == "trips" && routed.readouts.last().value > 0, "trips: ${routed.readouts.last()}")
    }
}
