package particlesim.examples

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.physics.ChunkAccumulator
import particlesim.physics.Integrator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** [GroundMotion], the [Shaking]s, [Accelerogram], [GroundMotionConstraint], [GroundRelativeDamping]
 * and the [Earthquake]. */
class EarthquakeTest {
    @Test
    fun `ground motion is still before and after, peaks at the acceleration asked for, and is seeded`() {
        val m = GroundMotion(3.0, seed = 5, start = 2.0)
        assertEquals(0.0, m.displacement(1.9))
        assertEquals(0.0, m.displacement(m.end + 0.1))
        var peak = 0.0; var t = 2.0
        while (t < m.end) { peak = maxOf(peak, abs(m.acceleration(t))); t += GroundMotion.SAMPLE_STEP }
        assertEquals(3.0, peak, 1e-9)
        assertEquals(m.displacement(6.0), GroundMotion(3.0, seed = 5, start = 2.0).displacement(6.0))
        assertNotEquals(m.displacement(6.0), GroundMotion(3.0, seed = 6, start = 2.0).displacement(6.0))
        // Strong shaking but not runaway ground: well under a metre either way.
        t = 2.0; var reach = 0.0
        while (t < m.end) { reach = maxOf(reach, abs(m.displacement(t))); t += 0.01 }
        assertTrue(reach in 0.01..0.5, "ground moves $reach m")
    }

    @Test
    fun `synthetic shaking goes three ways - x as the one-way motion, z at 0_85 of it, vertical at two thirds`() {
        val s = SyntheticShaking(3.0, seed = 5, start = 2.0)
        val oneWay = GroundMotion(3.0, seed = 5, start = 2.0)
        assertEquals(oneWay.displacement(6.0), s.displacement(6.0).x)
        var px = 0.0; var py = 0.0; var pz = 0.0; var t = 2.0
        while (t < s.end) {
            val a = s.acceleration(t)
            px = maxOf(px, abs(a.x)); py = maxOf(py, abs(a.y)); pz = maxOf(pz, abs(a.z))
            t += GroundMotion.SAMPLE_STEP
        }
        assertEquals(3.0, px, 1e-6)
        assertEquals(3.0 * SyntheticShaking.SECOND_HORIZONTAL, pz, 1e-6)
        assertEquals(3.0 * SyntheticShaking.VERTICAL_RATIO, py, 1e-6)
        assertTrue(abs(s.displacement(6.0).z - s.displacement(6.0).x * SyntheticShaking.SECOND_HORIZONTAL) > 1e-4, "independent, not a copy")
    }

    @Test
    fun `a record's displacement is its corrected acceleration integrated exactly, and it doesn't drift away`() {
        val raw = DoubleArray(1001) { i -> val t = i * 0.01; 2.0 * kotlin.math.cos(7.0 * t) + 0.3 * kotlin.math.cos(19.0 * t) + 0.05 }
        val rec = Accelerogram(0.01, raw)
        assertEquals(10.0, rec.duration, 1e-9)
        assertEquals(0.0, rec.displacementAt(0.0))
        // The second difference of the displacement is the acceleration, straight between samples.
        val h = 1e-4
        for (s in listOf(0.505, 2.0, 3.333, 7.77)) {
            val i = (s / 0.01).toInt(); val f = s / 0.01 - i
            val a = rec.acceleration[i] * (1 - f) + rec.acceleration[i + 1] * f
            val second = (rec.displacementAt(s + h) - 2 * rec.displacementAt(s) + rec.displacementAt(s - h)) / (h * h)
            assertEquals(a, second, 1e-3 * (1 + abs(a)), "at $s s")
        }
        // Continuous across a sample.
        assertEquals(rec.displacementAt(5.0 - 1e-9), rec.displacementAt(5.0 + 1e-9), 1e-9)
        // The shaking alone reaches 2 / 7² = 0.08 m; the offset (0.05 m/s², which uncorrected
        // would carry it 2.5 m in 10 s) is taken off.
        var reach = 0.0; var t = 0.0
        while (t < 10.0) { reach = maxOf(reach, abs(rec.displacementAt(t))); t += 0.01 }
        assertTrue(reach < 0.12, "ground reaches $reach m")
        assertEquals(rec.displacementAt(10.0), rec.displacementAt(12.0), "held after the record ends")
    }

    @Test
    fun `the El Centro record peaks at 0_35 g north-south and 0_21 g east-west and up, and scales to the strength asked for`() {
        assertEquals(0.349 * STANDARD_GRAVITY, Accelerogram.EL_CENTRO_NS.peak, 0.02 * 0.349 * STANDARD_GRAVITY)
        assertEquals(0.214 * STANDARD_GRAVITY, Accelerogram.EL_CENTRO_EW.peak, 0.03 * 0.214 * STANDARD_GRAVITY)
        assertEquals(0.210 * STANDARD_GRAVITY, Accelerogram.EL_CENTRO_UP.peak, 0.03 * 0.210 * STANDARD_GRAVITY)
        assertEquals(53.74, Accelerogram.EL_CENTRO_NS.duration, 1e-6)
        assertEquals(53.78, Accelerogram.EL_CENTRO_UP.duration, 1e-6)
        val scaled = RecordedShaking.elCentro(1.0 * STANDARD_GRAVITY, start = 4.0)
        assertEquals(Vector3.ZERO, scaled.displacement(3.0))
        var px = 0.0; var t = 4.0
        while (t < 4.0 + 12.0) { px = maxOf(px, abs(scaled.acceleration(t).x)); t += GroundMotion.SAMPLE_STEP }
        assertEquals(STANDARD_GRAVITY, px, 0.02 * STANDARD_GRAVITY)
        // The vertical, scaled by the same factor as the horizontals: still 0.21 / 0.35 of them.
        var py = 0.0; t = 4.0
        while (t < 4.0 + 12.0) { py = maxOf(py, abs(scaled.acceleration(t).y)); t += GroundMotion.SAMPLE_STEP }
        assertEquals(STANDARD_GRAVITY * Accelerogram.EL_CENTRO_UP.peak / Accelerogram.EL_CENTRO_NS.peak, py, 0.03 * STANDARD_GRAVITY)
        assertEquals(scaled.scale * Accelerogram.EL_CENTRO_UP.displacementAt(6.0), scaled.displacement(10.0).y, 1e-12)
    }

    @Test
    fun `driven bases follow three-way shaking`() {
        val store = ParticleStore(); val groups = Groups()
        val a = store.create(position = Vector3(1.0, 0.0, 2.0)); groups.add("bases", a)
        val s = SyntheticShaking(5.0, start = 0.0)
        val dt = 1e-3
        val c = GroundMotionConstraint("bases", store, groups, s, dt)
        c.applyPosition(store, groups, 3.0)
        assertEquals(Vector3(1.0, 0.0, 2.0) + s.displacement(3.0 + dt), store.position(a))
        assertTrue((store.velocity(a) - s.velocity(3.0, dt)).length() < 1e-12)
    }

    @Test
    fun `driven bases follow the ground and move at its finite-difference velocity`() {
        val store = ParticleStore(); val groups = Groups()
        val a = store.create(position = Vector3(1.0, 0.0, 2.0)); groups.add("bases", a)
        val m = GroundMotion(5.0, start = 0.0)
        val dt = 1e-3
        val c = GroundMotionConstraint("bases", store, groups, m, dt)
        c.applyPosition(store, groups, 3.0)
        assertEquals(Vector3(1.0 + m.displacement(3.0 + dt), 0.0, 2.0), store.position(a))
        assertEquals((m.displacement(3.0 + dt) - m.displacement(3.0)) / dt, store.velocity(a).x, 1e-12)
        assertEquals(setOf(a), c.pinnedIds(groups))
    }

    @Test
    fun `sway damping pulls each particle toward the ground's velocity in proportion to its mass`() {
        val store = ParticleStore(); val groups = Groups()
        val a = store.create(position = Vector3.ZERO, velocity = Vector3(2.0, -1.0, 0.5), mass = ScalarExpr.of(3.0)); groups.add("frame", a)
        val b = store.create(position = Vector3(1.0, 1.0, 1.0), velocity = Vector3(0.5, 0.0, 0.0), mass = ScalarExpr.of(10.0)); groups.add("frame", b)
        val force = GroundRelativeDamping("frame", 0.8, { Vector3(0.5, 0.0, 0.0) })
        val total = ChunkAccumulator(store.capacity)
        for (c in 0 until 2) { val ch = ChunkAccumulator(store.capacity); force.accumulate(store, groups, 0.0, ch, c, 2); ch.addInto(total) }
        assertEquals(Vector3(1.5, -1.0, 0.5) * (-0.8 * 3.0), total.at(store.slotOf(a)))
        assertEquals(Vector3.ZERO, total.at(store.slotOf(b)), "moving with the ground: no force")
        groups.setEnabled("frame", false)
        val off = ChunkAccumulator(store.capacity); force.accumulate(store, groups, 0.0, off, 0, 1)
        assertEquals(Vector3.ZERO, off.at(store.slotOf(a)))
    }

    @Test
    fun `plucked, the frame sways at 0_70 s damped 5 percent`() {
        val q = Earthquake(peakAcceleration = 0.0, weakStorey = false)
        var t = 0.0
        while (t < 3.9) { q.step(t); t += Earthquake.DT }
        for (id in q.frame.frameNodes) q.store.setVelocity(id, Vector3(0.2 * q.store.position(id).y / 36.0, 0.0, 0.0))
        val xs = ArrayList<Pair<Double, Double>>()
        val t0 = t
        while (t < t0 + 4.0) { q.step(t); t += Earthquake.DT; xs += t to q.drift(t) }
        val peaks = (1 until xs.size - 1).filter { xs[it].second > xs[it - 1].second && xs[it].second >= xs[it + 1].second && xs[it].second > 0 }.map { xs[it] }
        val period = (peaks[3].first - peaks[0].first) / 3
        val zeta = ln(peaks[0].second / peaks[3].second) / (3 * 2 * PI)
        assertEquals(0.70, period, 0.02)
        assertEquals(0.05, zeta, 0.005)
    }

    private fun quake(
        pga: Double, weak: Boolean, until: Double = 22.0, integrator: Integrator = Integrator(),
        record: Earthquake.Record = Earthquake.Record.SYNTHETIC, lateral: BracedFrame.Lateral = BracedFrame.Lateral.BRACED,
    ): Earthquake {
        val q = Earthquake(pga, weak, integrator = integrator, record = record, lateral = lateral)
        var t = 0.0
        while (t < until) { q.step(t); t += Earthquake.DT }
        return q
    }

    @Test
    fun `it yields where it's weakest`() {
        // Along x only, as the scene first shook (three ways, below, everything is worse).
        val oneWay = Earthquake.Record.ONE_WAY
        assertTrue(quake(0.1, weak = false, record = oneWay).damageByStorey().all { it == 0 }, "a regular frame stays elastic at 0.1 g")
        val weak = quake(0.1, weak = true, record = oneWay).damageByStorey()
        assertTrue(weak[0] > 0 && weak.drop(1).all { it == 0 }, "a weak ground storey yields, and only there: ${weak.toList()}")
        val moderate = quake(Earthquake.MODERATE, weak = true, record = oneWay).damageByStorey()
        assertTrue(moderate[0] > moderate.drop(1).sum(), "mostly in the weak storey at 0.3 g: ${moderate.toList()}")
    }

    @Test
    fun `a severe quake along x brings down the weak-storey building and not the regular one`() {
        val regular = quake(Earthquake.SEVERE, weak = false, record = Earthquake.Record.ONE_WAY)
        assertTrue(regular.frame.roofHeight() > 35.0 && !regular.frame.truss.hasTorn, "regular roof at ${regular.frame.roofHeight()} m")
        val weak = quake(Earthquake.SEVERE, weak = true, record = Earthquake.Record.ONE_WAY)
        assertTrue(weak.frame.roofHeight() < 30.0, "weak-storey roof at ${weak.frame.roofHeight()} m")
        assertTrue(weak.frame.frameNodes.all { weak.store.position(it).y > -0.01 }, "nothing through the ground")
    }

    @Test
    fun `the same on one thread or a pool, through yielding`() {
        fun positions(pool: Boolean): List<Vector3> {
            val q = quake(Earthquake.MODERATE, weak = true, until = 8.0, integrator = Integrator(chunkCount = 4, executor = if (pool) Integrator.sharedPool else null))
            return q.frame.frameNodes.map { q.store.position(it) }
        }
        assertEquals(positions(false), positions(true))
    }

    @Test
    fun `a moment frame stands on its joints alone and sways slower than the braced one, damped 5 percent`() {
        val q = Earthquake(peakAcceleration = 0.0, weakStorey = false, lateral = BracedFrame.Lateral.MOMENT)
        assertTrue(q.frame.members.indices.none { q.frame.parts[it] == BracedFrame.Part.WALL_BRACE }, "no wall braces")
        var t = 0.0
        while (t < 3.9) { q.step(t); t += Earthquake.DT }
        assertTrue(abs(q.frame.roofHeight() - 36.0) < 0.1, "stands: roof at ${q.frame.roofHeight()} m")
        assertTrue(q.frame.frameNodes.all { q.store.velocity(it).length() < 0.05 }, "settled")
        for (id in q.frame.frameNodes) q.store.setVelocity(id, Vector3(0.2 * q.store.position(id).y / 36.0, 0.0, 0.0))
        val xs = ArrayList<Pair<Double, Double>>()
        val t0 = t
        while (t < t0 + 6.0) { q.step(t); t += Earthquake.DT; xs += t to q.drift(t) }
        val peaks = (1 until xs.size - 1).filter { xs[it].second > xs[it - 1].second && xs[it].second >= xs[it + 1].second && xs[it].second > 0 }.map { xs[it] }
        val period = (peaks[3].first - peaks[0].first) / 3
        val zeta = ln(peaks[0].second / peaks[3].second) / (3 * 2 * PI)
        assertEquals(MOMENT_PERIOD, period, 0.03)
        assertEquals(0.05, zeta, 0.007)
    }

    @Test
    fun `shaken three ways at 1 g the braced frame falls, the moment frame yields in hinges and stands, and its weak storey's joints fracture`() {
        val braced = quake(Earthquake.SEVERE, weak = false)
        assertTrue(braced.frame.roofHeight() < 25.0, "braced roof at ${braced.frame.roofHeight()} m")
        val moment = quake(Earthquake.SEVERE, weak = false, lateral = BracedFrame.Lateral.MOMENT)
        val joints = moment.frame.joints!!
        assertTrue(moment.frame.roofHeight() > 35.0, "moment roof at ${moment.frame.roofHeight()} m")
        assertTrue(joints.joints.indices.count { moment.isJointDamaged(it) } > 50, "plastic hinges")
        assertTrue(joints.joints.indices.none { joints.isFractured(it) }, "none fractured")
        val weak = quake(Earthquake.SEVERE, weak = true, lateral = BracedFrame.Lateral.MOMENT)
        val weakJoints = weak.frame.joints!!
        val fractured = weakJoints.joints.indices.filter { weakJoints.isFractured(it) }
        assertTrue(fractured.isNotEmpty() && fractured.all { weak.frame.jointStoreys[it] == 1 }, "the weak storey's joints fracture, and only there")
        assertTrue(weak.frame.roofHeight() < moment.frame.roofHeight(), "and it sags more")
        // Its columns bend between floors too: those of the weak storey hinge at mid-height.
        val bends = weak.frame.bending!!
        val hinged = bends.bends.indices.filter { bends.hasHinged(it) }
        assertTrue(hinged.isNotEmpty() && hinged.all { weak.frame.bendStoreys[it] == 1 }, "hinged mid-column: ${hinged.map { weak.frame.bendStoreys[it] }}")
        assertTrue(moment.frame.bending!!.bends.indices.none { moment.frame.bending!!.hasHinged(it) })
    }

    @Test
    fun `a moment frame's columns are two pieces bending at mid-height, and the total weight is what the floors weigh`() {
        val store = ParticleStore(); val groups = Groups()
        val braced = BracedFrame(store, groups)
        val moment = BracedFrame(ParticleStore(), Groups(), lateral = BracedFrame.Lateral.MOMENT)
        assertEquals(braced.weight(), moment.weight(), 1e-6 * braced.weight(), "the column nodes' mass comes off the floors")
        assertEquals(BracedFrame.STOREYS * 20, moment.columnNodes.size)
        assertEquals(moment.columnNodes.size, moment.bending!!.bends.size)
        assertEquals(2 * braced.parts.count { it == BracedFrame.Part.COLUMN }, moment.parts.count { it == BracedFrame.Part.COLUMN })
        assertEquals(BracedFrame.STOREY / 2, moment.store.position(moment.columnNode(1, 1, 1)!!).y, 1e-12)
        assertTrue(braced.columnNodes.isEmpty() && braced.bending == null)
    }

    @Test
    fun `a concrete moment frame stands, sways near the code's estimate of its period damped 5 percent, survives 1 g but not with a weak storey`() {
        val q = Earthquake(peakAcceleration = 0.0, weakStorey = false, lateral = BracedFrame.Lateral.CONCRETE)
        var t = 0.0
        while (t < 3.9) { q.step(t); t += Earthquake.DT }
        assertTrue(abs(q.frame.roofHeight() - 36.0) < 0.1, "stands: roof at ${q.frame.roofHeight()} m")
        for (id in q.frame.frameNodes + q.frame.columnNodes) q.store.setVelocity(id, Vector3(0.2 * q.store.position(id).y / 36.0, 0.0, 0.0))
        val xs = ArrayList<Pair<Double, Double>>()
        val t0 = t
        while (t < t0 + 6.0) { q.step(t); t += Earthquake.DT; xs += t to q.drift(t) }
        val peaks = (1 until xs.size - 1).filter { xs[it].second > xs[it - 1].second && xs[it].second >= xs[it + 1].second && xs[it].second > 0 }.map { xs[it] }
        val period = (peaks[3].first - peaks[0].first) / 3
        val zeta = ln(peaks[0].second / peaks[3].second) / (3 * 2 * PI)
        assertEquals(Earthquake.CONCRETE_PERIOD, period, 0.03)
        assertEquals(0.05, zeta, 0.007)
        // ASCE 7-16 §12.8.2.1's approximate period for a concrete moment frame, 0.0466 h^0.9 (h in
        // m): 1.17 s for 36 m. A model with cracked sections is commonly within about 0.7-1.4 of it.
        val code = 0.0466 * Math.pow(36.0, 0.9)
        assertTrue(period / code in 0.7..1.4, "period $period s against the code's $code s")

        val regular = quake(Earthquake.SEVERE, weak = false, lateral = BracedFrame.Lateral.CONCRETE)
        assertTrue(regular.frame.roofHeight() > 35.0, "regular concrete roof at ${regular.frame.roofHeight()} m")
        assertTrue(regular.frame.joints!!.joints.indices.count { regular.isJointDamaged(it) } > 50, "it hinges")
        val weak = quake(Earthquake.SEVERE, weak = true, lateral = BracedFrame.Lateral.CONCRETE)
        assertTrue(weak.frame.roofHeight() < 33.0, "a soft-storey concrete frame gives way: roof at ${weak.frame.roofHeight()} m")
        assertTrue(weak.frame.truss.hasTorn, "members crushed or torn")
    }

    @Test
    fun `the El Centro record shakes it too, and the same on one thread or a pool for the moment frame`() {
        val elCentro = quake(Earthquake.SEVERE, weak = true, until = 12.0, record = Earthquake.Record.EL_CENTRO)
        assertTrue(elCentro.damageByStorey()[0] > 0, "the weak storey yields: ${elCentro.damageByStorey().toList()}")
        fun positions(pool: Boolean): List<Vector3> {
            val q = quake(Earthquake.STRONG, weak = true, until = 7.0, lateral = BracedFrame.Lateral.MOMENT,
                integrator = Integrator(chunkCount = 4, executor = if (pool) Integrator.sharedPool else null))
            return q.frame.frameNodes.map { q.store.position(it) }
        }
        assertEquals(positions(false), positions(true))
    }

    private companion object {
        /** The moment frame's first sway period, s. */
        const val MOMENT_PERIOD = 0.81
    }

    @Test
    fun `a 1960s concrete frame's columns fail in shear before they hinge, and it comes down at 0,3 g - the modern frame's never do`() {
        fun run(g: Double, lateral: BracedFrame.Lateral, until: Double, each: (Earthquake) -> Unit = {}): Earthquake {
            val e = Earthquake(peakAcceleration = g, weakStorey = false, lateral = lateral)
            var t = 0.0
            while (t < until) { e.step(t); t += Earthquake.DT; each(e) }
            return e
        }
        // Lightly shaken, it's undamaged.
        assertEquals(0 to 0, run(0.1, BracedFrame.Lateral.OLD_CONCRETE, 16.0).shearFailures())
        // At 0.3 g the first column to go fails in shear with neither end hinged; the load it sheds
        // fails the rest, they lose their axial load, and the storeys come down.
        var firstHinged: Boolean? = null
        val old = run(0.3, BracedFrame.Lateral.OLD_CONCRETE, 16.0) { e ->
            val cs = e.frame.columnShear!!
            if (firstHinged == null) cs.columns.indices.firstOrNull { cs.hasFailedInShear(it) }?.let { c ->
                firstHinged = (cs.columns[c].bottomJoints + cs.columns[c].topJoints).any { e.frame.joints!!.plasticRotation(it) > 0.0 }
            }
        }
        assertEquals(false, firstHinged, "the first shear failure came before either end hinged")
        val (sheared, dropped) = old.shearFailures()
        assertTrue(sheared > 100 && dropped > 50, "$sheared sheared, $dropped dropped")
        assertTrue(old.frame.roofHeight() < 10.0, "roof at ${old.frame.roofHeight()} m")
        // The modern frame's close hoops: no shear failure at 0.3 g.
        assertEquals(0 to 0, run(0.3, BracedFrame.Lateral.CONCRETE, 16.0).shearFailures())
    }
}
