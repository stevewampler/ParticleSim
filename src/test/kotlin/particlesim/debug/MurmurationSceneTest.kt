package particlesim.debug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** [MurmurationScene]: dark birds drawn solid against a dusk gradient sky, the field hidden. */
class MurmurationSceneTest {
    @Test
    fun `the birds are drawn as solid silhouettes against the sky, and the ground's particles aren't drawn`() {
        val scene = MurmurationScene()
        val frame = scene.frame(0.0)
        assertNotNull(frame.skyColor)
        assertNotNull(frame.skyHorizonColor, "a dusk gradient, not a flat sky")
        assertTrue(frame.solidParticleColors)
        val visible = assertNotNull(frame.visibleIds)
        assertEquals(1501, visible.size, "1500 starlings and the falcon")
        assertTrue(visible.all { it in frame.particleColors && it in frame.sphereRadii })
        assertEquals(4, scene.ids().size - visible.size, "the field's four corners")
        assertEquals(listOf("ground"), frame.meshes.map { it.surface.name })
        assertTrue(frame.meshes.none { it.pickable }, "the ground is scenery - the mouse can't grab it")
    }

    @Test
    fun `every bird is drawn as a bird glyph rolled to its bank, the falcon to its turn`() {
        val scene = MurmurationScene()
        repeat(240) { scene.step(it * scene.dt) }
        val frame = scene.frame(240 * scene.dt)
        assertEquals(frame.visibleIds, frame.birdGlyphs.keys)
        assertTrue(frame.birdGlyphs.values.any { kotlin.math.abs(it) > 0.1 }, "some birds are banked")
        assertTrue(frame.birdGlyphs.values.all { kotlin.math.abs(it) <= Math.toRadians(70.0) })
    }

    @Test
    fun `the falcon can be called off from its group's panel`() {
        val scene = MurmurationScene()
        scene.handleControl(SceneControlMessage.SetGroupEnabled("falcon", false), 0.0)
        assertTrue("falcon" in scene.frame(0.0).registry.groupEnabled.filterValues { !it }.keys)
    }
}
