package particlesim.debug

import particlesim.examples.Waterfall
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [WaterfallScene]: water and spray as dots, mist as puffs, the flow option changing the flow live. */
class WaterfallSceneTest {
    @Test
    fun `water and spray are dots, mist is puffs that are not also dots`() {
        val scene = WaterfallScene()
        var t = 0.0
        repeat((4.0 / scene.dt).toInt()) { scene.step(t); t += scene.dt }
        val frame = scene.frame(t)
        assertTrue(frame.puffs.isNotEmpty())
        assertTrue(frame.puffs.keys.none { it in frame.visibleIds!! })
        assertTrue(frame.visibleIds!!.size > 1000)
        assertTrue(frame.puffs.values.all { it.opacity in 0.0..WaterfallScene.MIST_OPACITY })
        assertEquals(listOf("flow", "water parcels falling", "landing speed", "mist puffs"), frame.readouts.map { it.name })
    }

    @Test
    fun `the flow option changes the flow without restarting`() {
        val scene = WaterfallScene()
        val store = scene.store
        scene.handleControl(SceneControlMessage.SetSceneOption("flow", "flood"), 1.0)
        val frame = scene.frame(1.0)
        assertEquals(store, scene.store)
        assertEquals("flood", frame.options.single().selected)
        assertEquals(5000.0 * Waterfall.PARCEL_VOLUME, frame.readouts.first().value, 1e-9)
    }

    @Test
    fun `a mist puff swells and fades in, then thins away`() {
        val young = WaterfallScene.puffAt(0.1, 6.0)
        val middle = WaterfallScene.puffAt(2.0, 6.0)
        val old = WaterfallScene.puffAt(5.9, 6.0)
        assertTrue(young.radius < middle.radius && middle.radius < old.radius)
        assertTrue(young.opacity < middle.opacity && old.opacity < middle.opacity)
    }
}
