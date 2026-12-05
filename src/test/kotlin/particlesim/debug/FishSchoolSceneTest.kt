package particlesim.debug

import particlesim.examples.FishSchool
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** [FishSchoolScene]: fish drawn as fish, the shark option calling it off, the fish option restarting. */
class FishSchoolSceneTest {
    @Test
    fun `every fish and the shark are drawn as fish glyphs, wagging`() {
        val scene = FishSchoolScene()
        val first = scene.frame(0.0)
        assertEquals(FishSchoolScene.DEFAULT_FISH + 1, first.fishGlyphs.size)
        assertEquals(first.fishGlyphs.keys, first.visibleIds)
        var t = 0.0
        repeat(30) { scene.step(t); t += scene.dt }
        val later = scene.frame(t)
        val moved = first.fishGlyphs.keys.count { first.fishGlyphs[it] != later.fishGlyphs[it] }
        assertTrue(moved > FishSchoolScene.DEFAULT_FISH / 2, "$moved tails moved")
        assertEquals(listOf("fish", "eaten", "shark rushing", "swimming together"), later.readouts.map { it.name })
    }

    @Test
    fun `the shark option calls the shark off without restarting, the fish option restarts`() {
        val scene = FishSchoolScene()
        val store = scene.store
        scene.handleControl(SceneControlMessage.SetSceneOption("shark", "off"), 1.0)
        val off = scene.frame(1.0)
        assertEquals(store, scene.store)
        assertEquals(FishSchoolScene.DEFAULT_FISH, off.fishGlyphs.size)
        assertEquals("called off", off.readouts.single { it.name == "shark rushing" }.note)
        scene.handleControl(SceneControlMessage.SetSceneOption("fish", "250"), 2.0)
        assertNotSame(store, scene.store)
        val restarted = scene.frame(2.0)
        assertEquals(listOf("on", "250"), restarted.options.map { it.selected })
        assertEquals(250.0, restarted.readouts.first().value)
        assertTrue(FishSchool.FISH_GROUP in restarted.registry.groups.keys)
    }
}
