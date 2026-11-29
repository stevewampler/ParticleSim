package particlesim.debug

import particlesim.core.Vector3
import particlesim.examples.BurstFlash
import particlesim.examples.FireworksShow
import particlesim.render.Color
import particlesim.render.Light
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** [FireworksScene]: glowing, trailing fireworks against a night sky, over unpickable ground. */
class FireworksSceneTest {
    @Test
    fun `every shell and star is drawn, coloured and trailing, against a night sky`() {
        val scene = FireworksScene()
        var t = 0.0
        repeat(600) { scene.step(t); t += scene.dt }
        val frame = scene.frame(t)
        assertNotNull(frame.skyColor)
        assertTrue(frame.trailSeconds > 0.0)
        assertTrue(!frame.solidParticleColors, "glowing, not solid")
        val visible = assertNotNull(frame.visibleIds)
        assertTrue(visible.size > 50, "10 s in, there's a display going: ${visible.size}")
        assertTrue(visible.all { it in frame.particleColors && it in frame.sphereRadii })
        // Everything else is the ground's corners or smoke, and the smoke is drawn as puffs, not dots.
        assertEquals(scene.show.smokeIds, frame.puffs.keys)
        assertTrue(frame.puffs.size > 50, "10 s in, smoke hangs about: ${frame.puffs.size} puffs")
        assertTrue(frame.puffs.keys.none { it in visible })
        val ground = scene.ids().filter { scene.store.position(it).y == 0.0 && it !in visible && it !in frame.puffs }.toSet()
        assertEquals(4, ground.size)
        assertEquals(scene.ids().toSet() - visible - frame.puffs.keys, ground)
        assertEquals(listOf("ground"), frame.meshes.map { it.surface.name })
        assertTrue(frame.meshes.none { it.pickable })
        assertTrue(frame.events.isNotEmpty(), "spawns and burn-outs reach the event channel")
    }

    @Test
    fun `a smoke puff fades in, swells, and thins away over the second half of its life`() {
        val start = FireworksScene.puffAt(0.0, 20.0)
        assertEquals(0.0, start.opacity)
        assertEquals(FireworksScene.PUFF_START_RADIUS, start.radius, 1e-12)
        assertEquals(FireworksScene.PUFF_OPACITY, FireworksScene.puffAt(FireworksScene.PUFF_FADE_IN_SECONDS, 20.0).opacity, 1e-12)
        assertEquals(FireworksScene.PUFF_OPACITY, FireworksScene.puffAt(10.0, 20.0).opacity, 1e-12)
        assertEquals(FireworksScene.PUFF_OPACITY / 2, FireworksScene.puffAt(15.0, 20.0).opacity, 1e-12)
        assertEquals(0.0, FireworksScene.puffAt(20.0, 20.0).opacity, 1e-12)
        val radii = (0..20).map { FireworksScene.puffAt(it.toDouble(), 20.0).radius }
        assertTrue(radii.zipWithNext().all { (a, b) -> b > a } && radii.last() < FireworksScene.PUFF_FULL_RADIUS)
        assertEquals(FireworksScene.SMOKE_COLOR, start.color)
    }

    @Test
    fun `a star's trail puff is drawn smaller and thinner than burst smoke, and the scene knows which is which`() {
        val trail = FireworksScene.puffAt(10.0, 20.0, trail = true)
        val burst = FireworksScene.puffAt(10.0, 20.0)
        assertTrue(trail.radius < burst.radius / 2 && trail.radius < FireworksScene.TRAIL_PUFF_FULL_RADIUS)
        assertEquals(FireworksScene.TRAIL_PUFF_OPACITY, trail.opacity, 1e-12)
        assertEquals(FireworksScene.TRAIL_PUFF_START_RADIUS, FireworksScene.puffAt(0.0, 4.0, trail = true).radius, 1e-12)

        val scene = FireworksScene()
        repeat((8.0 / scene.dt).toInt()) { scene.step(it * scene.dt) }
        val frame = scene.frame(8.0)
        val trails = scene.show.trailPuffIds
        assertTrue(trails.isNotEmpty(), "8 s in, stars have left trails")
        assertTrue(trails.all { frame.puffs.getValue(it).radius <= FireworksScene.TRAIL_PUFF_FULL_RADIUS })
    }

    @Test
    fun `a star flashes white as it lights, then shows its colour, then dims as it burns out`() {
        val red = FireworksShow.PALETTE[0]
        assertEquals(Color(1.0, 1.0, 1.0), FireworksScene.starColorAt(red, 0.0, 2.0))
        assertEquals(red, FireworksScene.starColorAt(red, 0.5, 2.0))
        val last = FireworksScene.starColorAt(red, 2.0, 2.0)
        assertEquals(red.r * 0.15, last.r, 1e-9)
    }

    @Test
    fun `a burst lights the ground with a brief flash in its colour, over a faint moonlight`() {
        val red = FireworksShow.PALETTE[0]
        val flash = BurstFlash(Vector3(3.0, 110.0, -4.0), time = 2.0, color = red)
        assertEquals(null, FireworksScene.flashLight(flash, 1.99))
        val peak = assertNotNull(FireworksScene.flashLight(flash, 2.0))
        assertEquals(flash.position, peak.position)
        assertEquals(FireworksScene.FLASH_PEAK_INTENSITY, peak.intensity, 1e-9)
        assertEquals(Color((red.r + 1) / 2, (red.g + 1) / 2, (red.b + 1) / 2), peak.color)
        val later = assertNotNull(FireworksScene.flashLight(flash, 2.0 + FireworksScene.FLASH_DECAY_SECONDS))
        assertEquals(FireworksScene.FLASH_PEAK_INTENSITY / Math.E, later.intensity, 1e-6)
        assertEquals(null, FireworksScene.flashLight(flash, 2.0 + FireworksShow.FLASH_MEMORY))

        // In the running scene: moonlight always, plus a point light per burst still glowing.
        val scene = FireworksScene()
        var t = 0.0
        var sawFlash = false
        repeat(900) {
            scene.step(t); t += scene.dt
            val lights = scene.frame(t).lights
            assertTrue(lights.first() is Light.Ambient && lights.first().name == "moonlight")
            assertTrue(lights.drop(1).all { it is Light.Point && it.intensity > 0.0 })
            if (lights.size > 1) sawFlash = true
        }
        assertTrue(sawFlash)
    }

    @Test
    fun `the launcher is listed with the emitters, and edits to it and to the drags take effect`() {
        val scene = FireworksScene()
        val registry = scene.frame(0.0).registry
        assertEquals(listOf("launcher"), registry.customEmitters.keys.toList())
        assertTrue(registry.emitters.isEmpty())
        scene.handleControl(SceneControlMessage.SetScalarField("emitter", "launcher", "maxBreakHeight", 160.0), 0.0)
        assertEquals(160.0, scene.show.maxBreakHeight)
        scene.handleControl(SceneControlMessage.SetScalarField("force", "star-drag", "coefficient", 0.02), 0.0)
        assertEquals(particlesim.physics.FieldValue.Scalar(0.02), scene.show.drag.editableFields()["coefficient"])
        scene.handleControl(SceneControlMessage.SetVectorField("force", "smoke-drift", "wind", Vector3(0.0, 0.0, 3.0)), 0.0)
        assertEquals(particlesim.physics.FieldValue.Vector(Vector3(0.0, 0.0, 3.0)), scene.show.smokeDrift.editableFields()["wind"])
    }

    @Test
    fun `launches and bursts reach the event channel as sounds`() {
        val scene = FireworksScene()
        val sounds = mutableListOf<SimEvent.Sound>()
        var t = 0.0
        repeat(600) {
            scene.step(t); t += scene.dt
            sounds += scene.frame(t).events.filterIsInstance<SimEvent.Sound>()
        }
        assertTrue(sounds.any { it.kind == SoundKind.LAUNCH })
        assertTrue(sounds.any { it.kind == SoundKind.BOOM })
        assertTrue(sounds.all { it.time in 0.0..t })
        // Each frame passes its sounds on once, then forgets them.
        assertTrue(scene.frame(t).events.isEmpty())
    }

    @Test
    fun `glitter twinkles between a quarter and full brightness, the same at the same time`() {
        val gold = FireworksShow.GLITTER_GOLD
        val levels = (0 until 200).map { FireworksScene.twinkle(gold, 17, it / FireworksScene.TWINKLE_RATE).r / gold.r }
        assertTrue(levels.all { it in 0.25..1.0 })
        assertTrue(levels.max() - levels.min() > 0.5, "it actually flickers")
        assertEquals(FireworksScene.twinkle(gold, 17, 3.01), FireworksScene.twinkle(gold, 17, 3.01))
    }

    @Test
    fun `strobes blink, lit about 30% of the time, each at its own phase`() {
        val white = FireworksShow.STROBE_WHITE
        fun lit(id: Int, t: Double) = FireworksScene.strobe(white, id, t) == white
        val samples = (0 until 7000).map { it / 7000.0 * 10.0 }
        val litFraction = samples.count { lit(5, it) }.toDouble() / samples.size
        assertEquals(FireworksScene.STROBE_DUTY, litFraction, 0.02)
        val dark = FireworksScene.strobe(white, 5, samples.first { !lit(5, it) })
        assertEquals(white.r * FireworksScene.STROBE_OFF_LEVEL, dark.r, 1e-12)
        // Different stars blink out of step.
        // Each star's switch-on time within the first cycle, found by a fine scan.
        val fine = (1..20000).map { it * 1e-5 }
        val phases = (1..20).map { id -> fine.first { lit(id, it) && !lit(id, it - 1e-5) } }
        assertTrue(phases.max() - phases.min() > 0.05, "phases $phases")
    }

    @Test
    fun `palm fronds are drawn larger than other stars`() {
        val scene = FireworksScene()
        val show = scene.show
        show.launch(0.0, particlesim.examples.BurstType.PALM)
        var t = 0.0
        while (show.palmFrondIds.isEmpty()) { scene.step(t); t += scene.dt }
        val frame = scene.frame(t)
        assertTrue(show.palmFrondIds.all { frame.sphereRadii[it] == FireworksScene.FROND_DRAW_RADIUS })
        assertTrue(show.starColorsById.keys.filter { it !in show.palmFrondIds }.all { frame.sphereRadii[it] == FireworksScene.STAR_DRAW_RADIUS })
    }
}
