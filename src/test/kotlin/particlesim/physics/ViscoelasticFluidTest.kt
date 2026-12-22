package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.StickyFluid
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [ViscoelasticFluid]: surface tension rounds a blob; springs
 * form, yield and break; viscosity slows a slump; walls hold it and sticky ones hold it up. */
class ViscoelasticFluidTest {
    private val s = 0.02

    private fun block(store: ParticleStore, groups: Groups, nx: Int, ny: Int, nz: Int, base: Vector3 = Vector3.ZERO, seed: Long = 1): List<Int> {
        val random = java.util.Random(seed)
        val ids = ArrayList<Int>()
        for (j in 0 until ny) for (i in 0 until nx) for (k in 0 until nz) {
            val jitter = Vector3(random.nextGaussian(), random.nextGaussian(), random.nextGaussian()) * (0.05 * s)
            ids += store.create(position = base + Vector3((i - (nx - 1) / 2.0) * s, (j - (ny - 1) / 2.0) * s, (k - (nz - 1) / 2.0) * s) + jitter).also { groups.add("f", it) }
        }
        return ids
    }

    private fun centre(store: ParticleStore, ids: List<Int>) = ids.fold(Vector3.ZERO) { a, id -> a + store.position(id) } * (1.0 / ids.size)

    /** Clusters: particles joined through neighbours closer than [reach]. */
    private fun clusters(store: ParticleStore, ids: List<Int>, reach: Double): List<Int> {
        val left = ids.toMutableSet(); val sizes = ArrayList<Int>()
        while (left.isNotEmpty()) {
            val queue = ArrayDeque(listOf(left.first())); left.remove(queue.first()); var size = 0
            while (queue.isNotEmpty()) {
                val p = store.position(queue.removeFirst()); size++
                val near = left.filter { (store.position(it) - p).length() < reach }
                left.removeAll(near.toSet()); queue.addAll(near)
            }
            sizes += size
        }
        return sizes.sortedDescending()
    }

    @Test
    fun `with no gravity surface tension pulls a cube of water round`() {
        val store = ParticleStore(); val groups = Groups()
        val ids = block(store, groups, 8, 8, 8)
        val fluid = ViscoelasticFluid("f", s, StickyFluid.WATER, gravity = Vector3.ZERO)
        fun corners(): Double { val c = centre(store, ids); val d = ids.map { (store.position(it) - c).length() }; return d.max() / sqrt(d.sumOf { it * it } / d.size) }
        val cube = corners()
        repeat(120) { fluid.step(store, groups, 1.0 / 60, 8) }
        val c = centre(store, ids)
        val extents = listOf<(Vector3) -> Double>({ it.x }, { it.y }, { it.z }).map { f -> ids.maxOf { f(store.position(it) - c) } - ids.minOf { f(store.position(it) - c) } }
        // A cube's corners stand out at 1.6 times its rms radius; a ball's surface at 1.3.
        assertTrue(corners() < cube - 0.15, "max over rms radius: cube $cube, now ${corners()}")
        assertTrue(extents.max() < 1.1 * extents.min(), "as wide every way: $extents")
        assertEquals(1, clusters(store, ids, fluid.interactionRadius).size, "in one piece")
    }

    @Test
    fun `springs form at neighbours' distance, give way when stretched past the yield, and break past h`() {
        val store = ParticleStore(); val groups = Groups()
        val a = store.create(position = Vector3.ZERO).also { groups.add("f", it) }
        val b = store.create(position = Vector3(s, 0.0, 0.0)).also { groups.add("f", it) }
        val slime = StickyFluid.SLIME.copy(stiffness = 0.0, nearStiffness = 0.0, linearViscosity = 0.0, quadraticViscosity = 0.0, yieldRatio = 0.1, plasticity = 3.0)
        val fluid = ViscoelasticFluid("f", s, slime, gravity = Vector3.ZERO)
        fluid.step(store, groups, 0.001)
        assertTrue(fluid.hasSpring(a, b))
        assertEquals(s, fluid.springRestLength(a, b), 1e-9)
        // Pulled apart slowly, a bit at a time: within the yield the rest length holds...
        fun pull(to: Double) { store.setPosition(b, Vector3(to, 0.0, 0.0)); store.setVelocity(a, Vector3.ZERO); store.setVelocity(b, Vector3.ZERO); store.setPosition(a, Vector3.ZERO); fluid.step(store, groups, 0.001) }
        pull(1.05 * s)
        assertEquals(s, fluid.springRestLength(a, b), 1e-9, "within the yield")
        // ...past it the spring gives, toward the stretch...
        repeat(200) { pull(1.5 * s) }
        assertTrue(fluid.springRestLength(a, b) > 1.1 * s, "given way to ${fluid.springRestLength(a, b) / s} spacings")
        // ...and once its rest length passes h it's gone.
        var at = 1.5 * s
        while (fluid.hasSpring(a, b) && at < 10 * s) { at += 0.002 * s; pull(at) }
        assertTrue(!fluid.hasSpring(a, b), "broken")
        assertTrue(at > fluid.interactionRadius, "not before h: at ${at / s} spacings")
    }

    @Test
    fun `honey slumps far slower than water, and nothing goes through the floor`() {
        fun slump(material: ViscoelasticFluid.Material): Double {
            val store = ParticleStore(); val groups = Groups()
            val ids = block(store, groups, 8, 8, 8, base = Vector3(0.0, 0.08, 0.0))
            val fluid = ViscoelasticFluid("f", s, material, walls = listOf(ViscoelasticFluid.Wall(Vector3.ZERO, Vector3(0.0, 1.0, 0.0))))
            repeat(15) { fluid.step(store, groups, 1.0 / 60, 8) }
            assertTrue(ids.all { store.position(it).y >= s / 2 - 1e-9 }, "all above the floor")
            return ids.maxOf { store.position(it).y }
        }
        val water = slump(StickyFluid.WATER); val honey = slump(StickyFluid.HONEY)
        assertTrue(honey > 1.5 * water, "top after a quarter second: honey $honey, water $water")
    }

    @Test
    fun `sticky walls hold honey up a while, water falls straight off`() {
        val water = StickyFluid(StickyFluid.WATER); val honey = StickyFluid(StickyFluid.HONEY)
        repeat(30) { water.step(); honey.step() }
        assertTrue(water.fallen() > 0.9 * water.ids.size, "${water.fallen()} water fallen in half a second")
        assertTrue(honey.fallen() < 0.1 * honey.ids.size, "${honey.fallen()} honey fallen")
    }

    @Test
    fun `slime under a shelf creeps into a long strand and drips, leaving a film - and dropped, keeps its shape`() {
        val drip = StickyFluid(StickyFluid.SLIME)
        var firstDrip = -1.0; var longest = 0.0
        while (drip.time < 10.0) {
            drip.step()
            longest = maxOf(longest, drip.hangingDepth())
            if (firstDrip < 0 && drip.fallen() > 20) firstDrip = drip.time
        }
        assertTrue(firstDrip > 2.0, "not peeled straight off: first drip at ${"%.2f".format(firstDrip)} s")
        assertTrue(drip.fallen() > 0.2 * drip.ids.size, "it drips: ${drip.fallen()} fallen in 10 s")
        assertTrue(drip.fallen() < 0.8 * drip.ids.size, "a film stays: ${drip.fallen()} fallen")
        assertTrue(longest > 0.5, "on a strand ${"%.2f".format(longest)} m long")

        // Dropped, it lands in a mound - over half again as tall as water's puddle and twice the
        // height of springs that give way fast (the old slime: stiffness 1500, plasticity 3).
        fun top(material: ViscoelasticFluid.Material): Double {
            val f = StickyFluid(material, StickyFluid.Setup.DROP)
            while (f.time < 1.5) f.step()
            return f.ids.maxOf { f.store.position(it).y }
        }
        val slime = top(StickyFluid.SLIME); val water = top(StickyFluid.WATER)
        val soft = top(StickyFluid.SLIME.copy(springStiffness = 1500.0, yieldRatio = 0.1, plasticity = 3.0, stickiness = 20000.0))
        assertTrue(slime > 0.08 && slime > 2.5 * water && slime > 1.5 * soft, "tops a second after landing: slime $slime, soft slime $soft, water $water")
    }

    @Test
    fun `a stream of water poured from a nozzle pinches off into drops below it`() {
        val f = StickyFluid(StickyFluid.WATER, StickyFluid.Setup.STREAM)
        repeat(60) { f.step() }
        var withDrops = 0; var length = 0.0; var samples = 0
        repeat(60) {
            repeat(3) { f.step() }
            if (f.streamAndDrops().second.isNotEmpty()) withDrops++
            length += f.streamLength(); samples++
        }
        assertTrue(withDrops > samples / 2, "drops falling in $withDrops of $samples looks")
        assertTrue(length / samples < 0.6, "the jet holds together ${"%.2f".format(length / samples)} m on average, not to the drain")
        assertTrue(f.ids.all { f.store.position(it).y >= StickyFluid.DRAIN_Y }, "the drain takes what reaches it")
    }
}
