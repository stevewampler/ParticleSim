package particlesim.examples

import particlesim.core.Vector3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [GuyDerrick]: a mast pinned at its foot and held at its top by guys, swung by a bull wheel,
 * its boom luffed by a topping lift - carrying what statics says. */
class GuyDerrickTest {
    private fun runUntil(d: GuyDerrick, from: Double, until: Double, each: (Double) -> Unit = {}): Double {
        var t = from
        while (t < until) { d.step(t); t += d.dt; each(t) }
        return t
    }

    private fun settled(d: GuyDerrick): Double = runUntil(d, 0.0, d.readyAt + d.easeSeconds + 2.0)

    /** [sample] averaged over [seconds] from [t]. */
    private fun averaged(d: GuyDerrick, t: Double, seconds: Double = 3.0, sample: () -> List<Vector3>): List<Vector3> {
        var sum: List<Vector3>? = null
        var n = 0
        runUntil(d, t, t + seconds) { val s = sample(); sum = sum?.zip(s) { a, b -> a + b } ?: s; n++ }
        return sum!!.map { it * (1.0 / n) }
    }

    @Test
    fun `a straight boom's geometry, the topping lift's length, the guys all round, and a slewed start`() {
        val spec = GuyDerrickSpec()
        val d = GuyDerrick(spec, boomAngle = 40.0)
        val tip = d.store.position(d.boomTip)
        assertEquals(spec.tipRadius(40.0), tip.x, 1e-9)
        assertEquals(spec.tipHeight(40.0), tip.y, 1e-9)
        assertEquals(40.0, d.boomAngle, 1e-9)
        assertEquals(spec.toppingLiftLength(40.0), (d.store.position(d.topPin) - tip).length(), 1e-9)
        for (r in listOf(8.0, 20.0, 28.0)) assertEquals(r, spec.tipRadius(spec.boomAngleFor(r)), 1e-9)
        assertEquals(spec.minBoomAngle, spec.boomAngleFor(500.0))
        assertEquals(Vector3.ZERO, d.store.position(d.foot))
        assertEquals(spec.mastHeight, d.store.position(d.topPin).y)
        assertEquals(spec.guyCount, d.anchors.size)
        assertTrue(d.anchors.all { abs(hypot(d.store.position(it).x, d.store.position(it).z) - spec.guyAnchorRadius) < 1e-9 })
        // Swung 90 degrees, the boom points along -z.
        val turned = GuyDerrick(spec, slewDegrees = 90.0, boomAngle = 40.0)
        val p = turned.store.position(turned.boomTip)
        assertEquals(-spec.tipRadius(40.0), p.z, 1e-9)
        assertEquals(0.0, p.x, 1e-9)
    }

    @Test
    fun `the boom clears every guy across its whole luff, swung any way`() {
        val spec = GuyDerrickSpec()
        val top = Vector3(0.0, spec.mastHeight, 0.0)
        fun distanceToGuy(p: Vector3, k: Int): Double {
            val a = spec.anchor(k)
            val u = (a - top).normalized()
            val w = p - top
            return (w - u * w.dot(u)).length()
        }
        var least = Double.POSITIVE_INFINITY
        var angle = spec.minBoomAngle
        while (angle <= spec.maxBoomAngle + 1e-9) {
            val a = angle * PI / 180
            for (slew in 0 until 360 step 3) {
                val s = slew * PI / 180
                // The boom's upper chords (the side facing the guys), from foot to tip.
                for (i in 0..30) {
                    val along = spec.boomLength * i / 30
                    for (side in listOf(-spec.boomWidth / 2, spec.boomWidth / 2)) {
                        val x = spec.halfWidth + along * cos(a)
                        val y = spec.boomFootHeight + along * sin(a)
                        val p = Vector3(x * cos(s) + side * sin(s), y, -x * sin(s) + side * cos(s))
                        for (k in 0 until spec.guyCount) least = minOf(least, distanceToGuy(p, k))
                    }
                }
            }
            angle += 1.0
        }
        assertTrue(least > 2.0, "the boom comes within ${"%.2f".format(least)} m of a guy")
    }

    @Test
    fun `the guys hold the top against the moment of everything about the foot pin, and the foot carries the rest`() {
        // The mast is pinned at its foot, so about the foot pin the only moments are the weights'
        // and the guys' pull at the top pin; and the foot pin, the guys and the weights balance.
        for ((slew, tonnes) in listOf(0.0 to 0.0, 0.0 to 20.0, 60.0 to 12.0)) {
            val d = GuyDerrick(slewDegrees = slew, boomAngle = 30.0, hookHeight = 5.0, loadTonnes = tonnes)
            val weighed = d.groups.membersOf(GuyDerrick.DERRICK_GROUP) + d.groups.membersOf(GuyDerrick.HOOK_GROUP)
            val sampled = averaged(d, settled(d)) {
                var m = Vector3.ZERO; var w = Vector3.ZERO
                for (id in weighed) {
                    val f = Vector3(0.0, -d.store.mass(id) * STANDARD_GRAVITY, 0.0)
                    m += d.store.position(id).cross(f); w += f
                }
                listOf(m, d.guyForce, d.store.position(d.topPin), d.footThrust, w, d.leadPull)
            }
            val (gravityMoment, guys, top, foot, weight) = sampled
            val leads = sampled[5]
            // The lead lines run down to the foot pin itself, so they have no moment about it.
            val guyMoment = top.cross(guys)
            val horizontal = { v: Vector3 -> hypot(v.x, v.z) }
            val residual = gravityMoment + guyMoment
            assertTrue(horizontal(residual) < 0.01 * horizontal(gravityMoment), "slew $slew, $tonnes t: moments ${gravityMoment} and $guyMoment")
            val balance = foot + guys + weight + leads
            assertTrue(balance.length() < 0.005 * foot.length(), "slew $slew, $tonnes t: forces foot $foot guys $guys weight $weight leads $leads")
            assertTrue(foot.y > -weight.y - leads.y, "the guys pull the mast down onto its foot too")
            assertTrue(leads.y < 0.0, "and so do the ropes' lead lines: $leads")
        }
    }

    @Test
    fun `a load's thrust on the boom is the triangle of forces at the tip, nearly the same at any radius, while the topping lift's grows`() {
        val ratios = ArrayList<Double>()
        val lifts = ArrayList<Double>()
        for (angle in listOf(25.0, 70.0)) {
            fun measure(tonnes: Double): List<Vector3> {
                val d = GuyDerrick(boomAngle = angle, hookHeight = 5.0, loadTonnes = tonnes)
                return averaged(d, settled(d)) {
                    val pins = (d.store.position(d.boomFoot[0]) + d.store.position(d.boomFoot[1])) * 0.5
                    listOf(d.boomThrust, pins, d.store.position(d.boomTip), d.store.position(d.topPin), Vector3(d.truss.axialForce(d.store, d.toppingLift), 0.0, 0.0))
                }
            }
            val empty = measure(0.0)
            val loaded = measure(20.0)
            val dw = 20e3 * STANDARD_GRAVITY
            // At the tip: the extra load (down), the hoist rope's lead pulling a quarter of it
            // back toward the foot (four falls), the extra topping-lift pull (toward the top pin)
            // and the boom's extra thrust (out along it from its pins) balance.
            val (_, pins, tip, top) = loaded
            val boom = (tip - pins).normalized()
            val lift = (top - tip).normalized()
            val toFoot = (Vector3.ZERO - tip).normalized()
            // Solve dw*(0,-1) + dw/4*toFoot + T*lift + C*boom = 0 in the boom's vertical plane.
            val bh = hypot(boom.x, boom.z); val lh = -hypot(lift.x, lift.z)
            val px = -hypot(toFoot.x, toFoot.z) * dw / 4; val py = -dw + toFoot.y * dw / 4
            val det = lh * boom.y - lift.y * bh
            val c = (lift.y * px - lh * py) / det
            val t = (bh * py - boom.y * px) / det
            val thrust = loaded[0] - empty[0]
            assertEquals(c, thrust.length(), 0.03 * c, "boom at $angle: thrust")
            assertTrue(thrust.normalized().dot(boom * -1.0) > 0.999, "along the boom, onto its pins")
            assertEquals(t, loaded[4].x - empty[4].x, 0.03 * t, "boom at $angle: topping lift")
            ratios += c / dw
            lifts += t
        }
        assertEquals(ratios[0], ratios[1], 0.05 * ratios[0], "thrust per tonne the same at 25 and 70 degrees")
        assertTrue(lifts[0] > 2 * lifts[1], "the topping lift works far harder with the boom down: ${lifts[0]} vs ${lifts[1]}")
    }

    @Test
    fun `at its rated load, the boom right down and swung any way, no guy goes slack and nothing works near its strength`() {
        val spec = GuyDerrickSpec()
        for ((slew, angle) in listOf(0.0 to spec.minBoomAngle, 22.5 to spec.minBoomAngle, 135.0 to spec.minBoomAngle, 0.0 to 50.0, 0.0 to spec.maxBoomAngle)) {
            val d = GuyDerrick(spec, slewDegrees = slew, boomAngle = angle, hookHeight = 5.0)
            val t = settled(d)
            d.loadTonnes = d.ratedLoadTonnes()
            var slackest = Double.POSITIVE_INFINITY
            runUntil(d, t, t + 10.0) { slackest = minOf(slackest, d.guyTensions.min()) }
            assertTrue(slackest > 5e3, "slew $slew, boom $angle: a guy down to ${slackest / 1e3} kN")
            val worst = (0 until d.truss.size).maxBy { d.truss.utilisation(d.store, it) }
            assertTrue(d.truss.utilisation(d.store, worst) < 0.6, "slew $slew, boom $angle: member $worst (${d.parts[worst]}) at ${d.truss.utilisation(d.store, worst)}")
        }
    }

    @Test
    fun `the bull wheel swings mast and boom together, the hook following`() {
        val d = GuyDerrick(boomAngle = 50.0, hookHeight = 10.0, loadTonnes = 5.0)
        val t = settled(d)
        d.slew.target = 90.0
        runUntil(d, t, t + 45.0)
        assertEquals(90.0, d.slewDegrees, 1e-9)
        val tip = d.store.position(d.boomTip)
        assertEquals(-90.0, atan2(tip.z, tip.x) * 180 / PI, 0.3, "the boom swung toward -z")
        // Across opposite corners, so the mast's lean doesn't count.
        val across = d.store.position(d.mast[5][1]) - d.store.position(d.mast[5][3])
        assertEquals(-45.0 - 90.0, atan2(across.z, across.x) * 180 / PI, 0.3, "and the mast with it")
        val hook = d.store.position(d.hookNode)
        assertTrue(hypot(hook.x - tip.x, hook.z - tip.z) < 0.5, "the hook under the tip: $hook, $tip")
        assertTrue(abs(d.bullWheel.lag(d.store)) < 1e-3, "the bull wheel holds it there")
    }

    @Test
    fun `it luffs to where it's told with the hook held level`() {
        val d = GuyDerrick(boomAngle = 60.0, hookHeight = 10.0, loadTonnes = 5.0)
        var t = settled(d)
        d.radiusTarget = 25.0
        var lowest = Double.POSITIVE_INFINITY; var highest = 0.0
        t = runUntil(d, t, t + 40.0) {
            val y = d.store.position(d.hookNode).y
            lowest = minOf(lowest, y); highest = maxOf(highest, y)
        }
        assertTrue(lowest > 9.0 && highest < 11.0, "the hook held near 10 m: $lowest..$highest")
        val (r) = averaged(d, runUntil(d, t, t + 25.0), 6.0) { listOf(Vector3(d.radius, d.boomAngle, d.store.position(d.hookNode).y)) }
        assertEquals(25.0, r.x, 0.5)
        assertEquals(d.spec.boomAngleFor(25.0), r.y, 0.3)
        assertEquals(10.0, r.z, 0.2)
    }

    @Test
    fun `targets are clamped to the derrick's reach`() {
        val spec = GuyDerrickSpec()
        val d = GuyDerrick(spec)
        d.luff.target = 120.0
        assertEquals(spec.maxBoomAngle, d.luff.target)
        d.radiusTarget = 500.0
        assertEquals(spec.minBoomAngle, d.luff.target)
        d.hookHeightTarget = 500.0
        assertEquals(spec.tipHeight(spec.maxBoomAngle) - GuyDerrick.MIN_ROPE, d.hookHeightTarget)
        d.hookHeightTarget = -5.0
        assertEquals(spec.minHookHeight, d.hookHeightTarget)
    }

    @Test
    fun `the hoist rope and topping lift run down to the winch, one tension in their falls and leads`() {
        val d = GuyDerrick(boomAngle = 35.0, hookHeight = 5.0, loadTonnes = 10.0)
        val t = settled(d)
        val truss = d.truss
        val store = d.store
        for ((reeving, falls, lead, fallsMember) in listOf(
            listOf(d.hoistReeving, d.spec.hoistRopeFalls, d.hoistLead, d.hoistRope),
            listOf(d.toppingReeving, d.spec.toppingLiftFalls, d.toppingLead, d.toppingLift),
        )) {
            @Suppress("UNCHECKED_CAST") lead as List<Int>
            val tension = truss.reevedTension(store, reeving as Int)
            assertTrue(tension > 10e3, "taut: $tension N")
            assertEquals((falls as Int) * tension, truss.axialForce(store, fallsMember as Int), 1e-6 * tension)
            for (m in lead) assertEquals(tension, truss.axialForce(store, m), 1e-6 * tension, "the lead: one part")
            assertEquals(d.foot, truss.members[lead[0]].b, "down to the foot")
            assertEquals(d.winch, truss.members[lead[1]].b, "and out to the winch")
        }
        // The hook hangs by four falls: each carries a quarter of its weight.
        assertEquals(store.mass(d.hookNode) * STANDARD_GRAVITY / 4, truss.reevedTension(store, d.hoistReeving), 0.03 * store.mass(d.hookNode) * STANDARD_GRAVITY / 4)
        assertEquals(35.0, d.boomAngle, 0.3, "the trim still lands the boom on its angle")
        assertEquals(5.0, store.position(d.hookNode).y, 0.2, "and the hook at its height")
        runUntil(d, t, t + 1.0)
    }

    @Test
    fun `each guy sags under its own weight as a hanging rope does, deeper as it eases off`() {
        val spec = GuyDerrickSpec()
        val d = GuyDerrick(spec, boomAngle = spec.minBoomAngle, hookHeight = 5.0, loadTonnes = spec.maxLoadTonnes)
        val store = d.store
        // Each guy's mid-span sag below its chord, and its horizontal pull (from its top length's
        // tension and slope), averaged - the guys swing a little on their sag.
        val sampled = averaged(d, settled(d), seconds = 6.0) {
            d.guyJoints.indices.map { k ->
                val top = store.position(d.topPin); val anchor = store.position(d.anchors[k])
                val mid = store.position(d.guyJoints[k][spec.guySegments / 2 - 1])
                val first = store.position(d.guyJoints[k][0]) - top
                // How far along the span (horizontally) the middle joint is, and how far below
                // the chord there.
                val f = hypot(mid.x - top.x, mid.z - top.z) / hypot(anchor.x - top.x, anchor.z - top.z)
                Vector3(top.y + f * (anchor.y - top.y) - mid.y, d.truss.axialForce(store, d.guys[k]) * hypot(first.x, first.z) / first.length(), f)
            }
        }
        for ((k, v) in sampled.withIndex()) {
            val (sag, h, f) = Triple(v.x, v.y, v.z)
            // Its weight w per metre over its length L_c, spread over the horizontal span L_h:
            // a hanging rope sags w L_c L_h / 8 H at mid-span (its weight lumped at the joints
            // too), 4 f (1 - f) of that a fraction f along.
            val chord = store.position(d.anchors[k]) - Vector3(0.0, spec.mastHeight, 0.0)
            val expected = 4 * f * (1 - f) * spec.guyMassPerMetre * STANDARD_GRAVITY * chord.length() * hypot(chord.x, chord.z) / (8 * h)
            assertEquals(expected, sag, 0.05 * expected, "guy $k at ${h / 1e3} kN, $f along")
        }
        // Guy 0 is in front of the boom (eased), guy 4 behind it (taut).
        assertTrue(sampled[0].x > 2 * sampled[4].x, "the eased guy hangs lower: ${sampled[0].x} m against ${sampled[4].x} m")
    }

    @Test
    fun `a stiff-leg derrick swings only between its legs, which hold the top against the moment about the foot`() {
        val legs = StiffLegSpec()
        val d = GuyDerrick(boomAngle = 25.0, hookHeight = 5.0, loadTonnes = 20.0, stiffLegs = legs)
        assertTrue(d.guys.isEmpty() && d.guyJoints.isEmpty() && d.legs.size == 2)
        d.slew.target = 500.0
        assertEquals(legs.swingDegrees / 2, d.slew.target)
        d.slew.target = -500.0
        assertEquals(-legs.swingDegrees / 2, d.slew.target)
        d.slew.target = 0.0
        // The legs' feet behind the boom's slew zero, either side.
        for ((k, a) in d.anchors.withIndex()) {
            val p = d.store.position(a)
            assertTrue(p.x < 0.0, "behind")
            assertEquals(legs.footRadius, hypot(p.x, p.z), 1e-9)
            assertEquals(if (k == 0) -1.0 else 1.0, kotlin.math.sign(p.z), "one either side")
        }
        val weighed = d.groups.membersOf(GuyDerrick.DERRICK_GROUP) + d.groups.membersOf(GuyDerrick.HOOK_GROUP)
        val sampled = averaged(d, settled(d)) {
            var m = Vector3.ZERO
            for (id in weighed) m += d.store.position(id).cross(Vector3(0.0, -d.store.mass(id) * STANDARD_GRAVITY, 0.0))
            listOf(m, d.legForce, d.store.position(d.topPin))
        }
        val (gravityMoment, legForce, top) = sampled
        val residual = gravityMoment + top.cross(legForce)
        assertTrue(hypot(residual.x, residual.z) < 0.01 * hypot(gravityMoment.x, gravityMoment.z), "moments $gravityMoment against ${top.cross(legForce)}")
        // The load in front pulls the top forward: both legs in tension, equally.
        val f = d.legs.map { d.truss.axialForce(d.store, it) }
        assertTrue(f.all { it > 50e3 }, "both pulling: $f")
        assertEquals(f[0], f[1], 0.02 * f[0])
    }

    @Test
    fun `swung beside a leg, the stiff-leg derrick puts it in compression and holds its rated load anywhere in the swing`() {
        val legs = StiffLegSpec()
        for (slew in listOf(0.0, 90.0, legs.swingDegrees / 2)) {
            val d = GuyDerrick(slewDegrees = slew, boomAngle = 20.0, hookHeight = 5.0, stiffLegs = legs)
            val t = settled(d)
            d.loadTonnes = d.ratedLoadTonnes()
            runUntil(d, t, t + 10.0)
            val worst = (0 until d.truss.size).maxBy { d.truss.utilisation(d.store, it) }
            assertTrue(d.truss.utilisation(d.store, worst) < 0.7, "slew $slew: ${d.parts[worst]} at ${d.truss.utilisation(d.store, worst)}")
            val f = d.legs.map { d.truss.axialForce(d.store, it) }
            if (slew > 45.0) assertTrue(f.min() < -50e3, "slew $slew: a leg pushing: $f")
        }
    }

    @Test
    fun `with failure on it holds its rated load, and three times it brings it down`() {
        val spec = GuyDerrickSpec()
        val d = GuyDerrick(spec, boomAngle = spec.minBoomAngle, hookHeight = 5.0)
        d.failure = true
        val t = settled(d)
        d.loadTonnes = d.ratedLoadTonnes()
        runUntil(d, t, t + 12.0)
        assertTrue((0 until d.truss.size).none { d.truss.hasBuckled(it) || d.truss.yieldStrain(it) > 0.0 || d.truss.isTorn(it) }, "nothing fails at the rated load")
        val over = GuyDerrick(spec, boomAngle = spec.minBoomAngle, hookHeight = 5.0)
        over.failure = true
        val t2 = settled(over)
        val tipBefore = over.store.position(over.boomTip).y
        over.loadTonnes = 3 * over.ratedLoadTonnes()
        // 60 t takes 15 s to come on; the mast, carrying the ropes' leads too, goes near the end.
        runUntil(over, t2, t2 + 25.0)
        val failed = (0 until over.truss.size).filter { over.truss.hasBuckled(it) || over.truss.isTorn(it) }
        println("three times the rated load: ${failed.map { over.parts[it] }.distinct()} failed; tip at ${over.store.position(over.boomTip)}")
        assertTrue(failed.isNotEmpty(), "something gives")
        assertTrue(over.store.position(over.boomTip).y < tipBefore - 3.0, "and the boom comes down from $tipBefore m")
    }
}
