package particlesim.debug

import particlesim.render.SceneReadout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Every crane scene's load moment indicator ([loadChartReadouts]). */
class CraneReadoutsTest {
    private fun run(scene: DemoScene, seconds: Double): Double {
        var t = 0.0
        while (t < seconds) { scene.step(t); t += scene.dt }
        return t
    }

    private fun List<SceneReadout>.named(name: String) = single { it.name == name }

    @Test
    fun `the readouts give the rated load and the hook's share of it, warning past 90 percent and over 100`() {
        val half = loadChartReadouts(8.0, 4.0)
        assertEquals(8.0, half.named(RATED_LOAD).value)
        assertEquals(50.0, half.named(LOAD_MOMENT).value, 1e-12)
        assertEquals(0.5, half.named(LOAD_MOMENT).fraction!!, 1e-12)
        assertEquals("", half.named(LOAD_MOMENT).note)
        val over = loadChartReadouts(8.0, 9.0)
        assertEquals(1.125, over.named(LOAD_MOMENT).fraction!!, 1e-12)
        assertEquals("over the load chart", over.named(LOAD_MOMENT).note)
        assertEquals("luffing out stopped", loadChartReadouts(8.0, 9.0, "luffing out stopped").named(LOAD_MOMENT).note)
        // Nothing rated (a crane that would tip as it stands) with a load on: off the scale, capped.
        assertEquals(9.99, loadChartReadouts(0.0, 1.0).named(LOAD_MOMENT).fraction!!, 1e-12)
        assertEquals(0.0, loadChartReadouts(0.0, 0.0).named(LOAD_MOMENT).fraction!!)
    }

    @Test
    fun `the tower crane reads its chart at the trolley's radius and the load as it comes on`() {
        val scene = TowerCraneScene()
        val crane = scene.model
        scene.setControl(TowerCraneScene.LOAD, 10.0)
        val t = run(scene, 4.0)
        val readouts = scene.frame(t).readouts
        assertEquals(crane.loadChart.ratedTonnes(crane.radius), readouts.named(RATED_LOAD).value, 1e-12)
        assertEquals(8.0, readouts.named(RATED_LOAD).value, 1e-12, "inside 16.5 m")
        assertEquals(125.0, readouts.named(LOAD_MOMENT).value, 1e-6)
        assertEquals("over the load chart", readouts.named(LOAD_MOMENT).note)
    }

    @Test
    fun `the gantry, crawler and guy derrick read their own ratings`() {
        val gantry = GantryCraneScene()
        gantry.setControl(GantryCraneScene.LOAD, 20.0)
        val gt = run(gantry, 6.0)
        assertEquals(40.0, gantry.frame(gt).readouts.named(RATED_LOAD).value)
        assertEquals(50.0, gantry.frame(gt).readouts.named(LOAD_MOMENT).value, 1e-6)

        val crawler = CrawlerCraneScene()
        val ct = run(crawler, 1.0)
        assertEquals(crawler.model.ratedLoadTonnes(ct), crawler.frame(ct).readouts.named(RATED_LOAD).value, 1e-9)

        val derrick = GuyDerrickScene()
        val dt = run(derrick, 1.0)
        assertEquals(20.0, derrick.frame(dt).readouts.named(RATED_LOAD).value)
        assertTrue(derrick.frame(dt).readouts.named(LOAD_MOMENT).value == 0.0)
    }
}
