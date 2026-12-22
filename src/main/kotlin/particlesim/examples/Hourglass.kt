package particlesim.examples

import particlesim.collision.BoxCollider
import particlesim.collision.Collider
import particlesim.collision.CollisionSystem
import particlesim.collision.ParticleColliderRule
import particlesim.collision.ParticleCollisionRule
import particlesim.collision.ParticleCollisionSystem
import particlesim.collision.PlaneCollider
import particlesim.collision.RevolvedWallCollider
import particlesim.collision.SleepSystem
import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.core.VectorExpr
import particlesim.physics.Force
import particlesim.physics.Integrator
import particlesim.physics.UniformGravity
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.random.Random

/**
 * Granular flow through a narrow opening (§12.3-§12.5's particle contacts and Coulomb friction,
 * §12.7's sleeping): [grainCount] glass beads [GRAIN_RADIUS] across, draining either through the
 * neck of an hourglass or out of the hopper at the foot of a silo onto the floor ([Vessel]).
 *
 * What grain does that water doesn't:
 * - **It drains at a steady rate.** Water from a tank slows as the level drops (Torricelli: the
 *   speed goes with the square root of the head). Grain doesn't: friction carries the weight of
 *   what's above onto the walls (the Janssen effect), and the flow is set by the opening alone.
 *   So an hourglass keeps time.
 * - **The rate goes with the opening's size to the 5/2 power** - Beverloo's law,
 *   `W = C ρ_b √g (D − k d)^{5/2}` ([beverlooRate]): `D` the opening, `d` a grain, `ρ_b` the
 *   packed grain's density, and `C` about 0.58, `k` about 1.5. The `− k d` is the empty annulus
 *   at the edge of the opening, about a grain wide, that grain doesn't flow through.
 *
 * How close it gets, the grains rolling: through the medium neck (4 grains) about 149 grains a
 * second (Beverloo: 145); through the wide (5 grains) about 304 (337); through the narrow (3
 * grains) about 53 (41). The heap below stands at sand's angle of repose, 32-35° on the silo's
 * floor - the grains roll (§12.5) against rough sand's rolling resistance. Sliding without
 * turning ([rolling] off), it stands at 57°.
 *
 * **Jamming.** An opening only a few grains across jams: grains wedge into an arch over it and
 * the flow stops for good ([jammed]; an hourglass that has jammed isn't turned over). An arch
 * stands on the glass, so once the flow pauses ([ARCHING_AFTER]) the glass meets the grain at the
 * neck after every contact pass, not once after them all; once it has stopped
 * ([STALL_SLEEP]), the grain over the neck carries the support sweep and may sleep, so the arch
 * stands still. The tight neck (2 grains) jams within a few seconds, usually (5 seeds of 6); a
 * real one of three grains would jam within a few hundred grains, but here 2.5 and 3 keep
 * flowing.
 *
 * Grain only behaves like grain, not a liquid, with four things in the contacts:
 * - stiff grain contacts (6 passes pushing out 80% of an overlap a pass, [CONTACT_PASSES],
 *   [CORRECTION]), so the deep pack doesn't squeeze through the neck;
 * - glass that pushes a grain fully out each step, after the grain contacts
 *   ([WALL_CORRECTION]) - at the usual fifth, the pack's weight drove grains half through it;
 * - the support sweep ([ParticleCollisionSystem.propagateSupport]), which takes away the
 *   standing downward velocity a pack this deep otherwise carries - a head of pressure on the
 *   neck, like water's - everywhere but just over the opening ([FLOW_ZONE]);
 * - Coulomb's limit on resting friction ([STATIC_LIMIT]), so grain holds only on slopes gentler
 *   than its angle of repose.
 *
 * The vessels are [RevolvedWallCollider]s, with a floor (and an hourglass's lid) as
 * [PlaneCollider]s; a plug ([BoxCollider]) holds the neck shut until [releaseTime], while the
 * grain settles. When nothing has come through for [TURN_DELAY], and next to nothing is left
 * above ([JAMMED_ABOVE]), the hourglass is turned over
 * ([turnOver]) and runs again - the glass is symmetric, so turning it is mirroring the grain top
 * to bottom.
 *
 * Grain that has come to rest below the neck - the heap in the lower bulb or on the floor -
 * sleeps (§12.7, [sleep]); its surface, where the stream lands, stays awake. The grain above
 * the neck is kept awake ([SLEEP_CLEARANCE]).
 */
class Hourglass(
    val vessel: Vessel = Vessel.HOURGLASS,
    /** The neck's (or the outlet's) diameter, in grain diameters. */
    val neckGrains: Double = Neck.MEDIUM.grains,
    val grainCount: Int = DEFAULT_GRAINS,
    val releaseTime: Double = RELEASE_TIME,
    seed: Long = 1L,
    /** Rolling contacts (§12.5): friction spins the grains, and [rollingResistance] resists the
     * roll - rough sand's. Without it (`false`), the grains slide but never turn, and the heap
     * below stands far steeper than sand's (57° on the silo's floor, against 35° rolling). */
    val rolling: Boolean = true,
    val rollingResistance: Double = if (rolling) ROLLING_RESISTANCE else 0.0,
    val staticLimit: Double = STATIC_LIMIT,
    /** Neck diameters over the neck free of the support sweep ([FLOW_ZONE], [SLIDING_FLOW_ZONE]). */
    val flowZone: Double = if (rolling) FLOW_ZONE else SLIDING_FLOW_ZONE,
    val contactPasses: Int = CONTACT_PASSES,
    /** The shared thread pool by default, for the forces and the contacts' pair search: the
     * result is the same with or without it (§9.3). */
    private val executor: java.util.concurrent.ExecutorService? = Integrator.sharedPool,
    private val integrator: Integrator = Integrator(executor = executor),
) {
    enum class Vessel { HOURGLASS, SILO }

    enum class Neck(val grains: Double) { WIDE(5.0), MEDIUM(4.0), NARROW(3.0), TIGHT(2.0) }

    val store = ParticleStore()
    val groups = Groups()

    /** The neck's (outlet's) diameter, m. */
    val neckDiameter = neckGrains * 2 * GRAIN_RADIUS
    private val neckR = neckDiameter / 2
    private val coneRise = tan(Math.toRadians(CONE_DEGREES))

    /** The wall's profile, (radius, height) from the bottom up. */
    val profile: List<Pair<Double, Double>>
    /** Height of the middle of the neck (the outlet, for a silo), m. */
    val neckHeight: Double
    /** The top of the vessel, m. */
    val top: Double

    init {
        if (vessel == Vessel.HOURGLASS) {
            val cone = (BULB_RADIUS - neckR) * coneRise
            val half = BULB_CYLINDER + cone + NECK_LENGTH / 2
            neckHeight = half
            top = 2 * half
            profile = listOf(
                BULB_RADIUS to 0.0,
                BULB_RADIUS to BULB_CYLINDER,
                neckR to BULB_CYLINDER + cone,
                neckR to BULB_CYLINDER + cone + NECK_LENGTH,
                BULB_RADIUS to top - BULB_CYLINDER,
                BULB_RADIUS to top,
            )
        } else {
            val cone = (SILO_RADIUS - neckR) * coneRise
            neckHeight = SILO_OUTLET_HEIGHT
            top = SILO_OUTLET_HEIGHT + cone + SILO_CYLINDER
            profile = listOf(
                neckR to SILO_OUTLET_HEIGHT,
                SILO_RADIUS to SILO_OUTLET_HEIGHT + cone,
                SILO_RADIUS to top,
            )
        }
    }

    val wall = RevolvedWallCollider(VectorExpr.of(Vector3.ZERO), profile, thickness = 2 * GRAIN_RADIUS, name = "glass")
    val floor = PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(0.0, 1.0, 0.0), name = "floor")
    private val lid = PlaneCollider(VectorExpr.of(Vector3(0.0, top, 0.0)), Vector3(0.0, -1.0, 0.0), name = "lid")
    /** Holds the neck shut until [releaseTime]. */
    val plug = BoxCollider(
        VectorExpr.of(Vector3(0.0, neckHeight - (if (vessel == Vessel.HOURGLASS) 0.0 else GRAIN_RADIUS), 0.0)),
        Vector3(neckR + GRAIN_RADIUS, GRAIN_RADIUS, neckR + GRAIN_RADIUS),
        name = "plug",
    )

    val gravity = UniformGravity(GRAIN_GROUP, Vector3(0.0, -STANDARD_GRAVITY, 0.0), name = "gravity")
    val forces: List<Force> = listOf(gravity)

    init { lid.active = false }

    private val colliders: List<Collider> = listOfNotNull(wall, floor, lid.takeIf { vessel == Vessel.HOURGLASS }, plug)
    private val collisions = CollisionSystem(
        colliders.map { ParticleColliderRule(GRAIN_GROUP, it, restitution = RESTITUTION, correctionFactor = WALL_CORRECTION, staticFriction = 1.0, kineticFriction = FRICTION, staticLimit = staticLimit, rolling = rolling, rollingResistance = rollingResistance) },
        restVelocity = REST_CLAMP_SPEED, restPenetration = REST_CLAMP_PENETRATION,
    )
    /** The glass again for the grain at the neck ([NECK_GROUP]), after every pass of the grain
     * contacts, once the flow pauses ([ARCHING_AFTER]): an arch over the opening stands on the
     * glass, and its grains' push on it is only met - and friction there can only hold - if the
     * two are solved together. Once after the passes, the arch's feet slid down the glass. */
    private val neckGlass = CollisionSystem(
        listOf(ParticleColliderRule(NECK_GROUP, wall, restitution = RESTITUTION, correctionFactor = WALL_CORRECTION, staticFriction = 1.0, kineticFriction = FRICTION, staticLimit = staticLimit, rolling = rolling, rollingResistance = rollingResistance)),
        restVelocity = REST_CLAMP_SPEED, restPenetration = REST_CLAMP_PENETRATION,
    )
    private val grainCollisions = ParticleCollisionSystem(
        listOf(ParticleCollisionRule(GRAIN_GROUP, restitution = RESTITUTION, correctionFactor = CORRECTION, staticFriction = 1.0, kineticFriction = FRICTION, staticLimit = staticLimit, rolling = rolling, rollingResistance = rollingResistance)),
        restVelocity = REST_CLAMP_SPEED, restPenetration = REST_CLAMP_PENETRATION,
        iterations = contactPasses, wakeSpeed = WAKE_SPEED, executor = executor,
    )
    /** Puts grain that has come to rest to sleep (§12.7), at speeds scaled to these grains. */
    val sleep = SleepSystem(listOf(GRAIN_GROUP), restSpeed = REST_SPEED, wakeSpeed = WAKE_SPEED) { s, id ->
        !released || stalled || s.position(id).y < neckHeight - SLEEP_CLEARANCE
    }
    /** Nothing has come through the neck for [STALL_SLEEP]: the grain above isn't draining, and
     * may carry the support sweep and sleep. Without that an arch that has formed never stands
     * still - its grains jitter at about a centimetre a second, creep down and give way. */
    private var stalled = false

    init {
        // Fill the upper bulb (the silo) from just above the plug, on a jittered lattice, as
        // many layers up as the grain needs.
        val random = Random(seed)
        val spacing = 2 * GRAIN_RADIUS * 1.08
        var y = neckHeight + 2 * GRAIN_RADIUS + spacing / 2
        var made = 0
        while (made < grainCount) {
            // The loose lattice can stand above the top until it settles (the lid closes at release).
            val r = (wall.radiusAt(y) ?: profile.last().first) - GRAIN_RADIUS * 1.3
            val n = (r / spacing).toInt()
            for (i in -n..n) for (k in -n..n) {
                if (made >= grainCount) break
                val x = i * spacing + random.nextDouble(-0.1, 0.1) * GRAIN_RADIUS
                val z = k * spacing + random.nextDouble(-0.1, 0.1) * GRAIN_RADIUS
                if (x * x + z * z > r * r) continue
                val radius = GRAIN_RADIUS * random.nextDouble(1 - SIZE_SPREAD, 1 + SIZE_SPREAD)
                store.create(position = Vector3(x, y, z), mass = ScalarExpr.of(massOf(radius)), radius = ScalarExpr.of(radius))
                    .also { groups.add(GRAIN_GROUP, it) }
                made++
            }
            y += spacing
        }
    }

    var released = false
        private set

    /** Whether the flow has stopped with grain still above the neck: an arch holds over it. */
    var jammed = false
        private set

    /** How many times an hourglass has been turned over. */
    var turns = 0
        private set

    private var lastThrough = 0
    private var lastPassAt = 0.0
    /** (time, grains through) once a step since release, for [flowRate]. */
    private val history = ArrayDeque<Pair<Double, Int>>()

    /** One step from [t]. */
    fun step(t: Double) {
        if (!released && t >= releaseTime) {
            released = true
            plug.active = false
            lid.active = true
            sleep.wakeAll(store)
            lastPassAt = t
        }
        integrator.step(store, groups, forces, emptyList(), t, DT)
        val now = t + DT
        stalled = released && t - lastPassAt >= STALL_SLEEP
        val arching = released && t - lastPassAt >= ARCHING_AFTER
        if (arching) {
            for (id in groups.membersOf(NECK_GROUP).toList()) groups.remove(NECK_GROUP, id)
            for (id in grains()) if (atNeck(store.yAt(store.slotOf(id)))) groups.add(NECK_GROUP, id)
        }
        grainCollisions.resolve(store, groups, emptyList(), if (arching) ({ neckGlass.resolve(store, groups, now, DT) }) else null)
        // The walls last, so no grain the passes pushed into the glass stays in it; then the
        // support sweep, from the walls up.
        collisions.resolve(store, groups, now, DT)
        grainCollisions.propagateSupport(store, UP) { id -> carriesSupport(store.yAt(store.slotOf(id))) }
        sleep.update(store, groups, forces, emptyList(), DT)
        if (!released) return

        val through = through()
        if (through != lastThrough) { lastThrough = through; lastPassAt = now }
        history.addLast(now to through)
        while (history.size > 1 && history.first().first < now - FLOW_WINDOW) history.removeFirst()

        // Turned over once the flow has stopped: run out, or a few grains left on the cone.
        // Stalled with plenty left above: jammed - an arch over the neck, holding. Stalled with
        // next to nothing left: run out, and an hourglass is turned over.
        jammed = now - lastPassAt >= TURN_DELAY && above() > JAMMED_ABOVE * grainCount
        if (vessel == Vessel.HOURGLASS && now - lastPassAt >= TURN_DELAY && !jammed) turnOver(now)
    }

    /** Whether grain at height [y] carries the support sweep's ([ParticleCollisionSystem.propagateSupport]):
     * all of it while the plug is in, then all but the grain just over the opening, which must
     * be free to flow. */
    private fun carriesSupport(y: Double) =
        !released || stalled || y < neckHeight - SLEEP_CLEARANCE || y > neckHeight + flowZone * neckDiameter

    /** Whether grain at height [y] is at the neck, where arches form: within [ARCH_ZONE] neck
     * widths above it, or one below. */
    private fun atNeck(y: Double) = y > neckHeight - neckDiameter && y < neckHeight + ARCH_ZONE * neckDiameter

    /** Turns the hourglass over: every grain mirrored top to bottom about the neck. */
    fun turnOver(t: Double) {
        for (id in grains()) {
            val p = store.position(id)
            val v = store.velocity(id)
            store.setPosition(id, Vector3(p.x, 2 * neckHeight - p.y, p.z))
            store.setVelocity(id, Vector3(v.x, -v.y, v.z))
            // Spin is an axial vector: mirrored top to bottom, its y part stays and the rest turn.
            val w = store.angularVelocity(id)
            if (w != Vector3.ZERO) store.setAngularVelocity(id, Vector3(-w.x, w.y, -w.z))
        }
        sleep.wakeAll(store)
        turns++
        history.clear()
        lastThrough = through()
        lastPassAt = t
    }

    fun grains(): List<Int> = groups.membersOf(GRAIN_GROUP).toList()

    /** Grains that have gone through the neck (out of the silo). */
    fun through(): Int = grains().count { store.position(it).y < neckHeight }

    /** Grains still above the neck (in the silo). */
    fun above(): Int = grainCount - through()

    /** Grains through the neck a second, over the last [FLOW_WINDOW]. */
    fun flowRate(): Double {
        if (history.size < 2) return 0.0
        val (t0, n0) = history.first()
        val (t1, n1) = history.last()
        return if (t1 > t0) (n1 - n0) / (t1 - t0) else 0.0
    }

    /** The grain's surface height in the middle of the upper bulb (the silo), m above the neck. */
    fun fillHeight(): Double =
        grains().map { store.position(it) }.filter { it.y > neckHeight && it.x * it.x + it.z * it.z < (3 * GRAIN_RADIUS).pow(2) }
            .maxOfOrNull { it.y - neckHeight } ?: 0.0

    /** Beverloo's law's flow rate through this neck, grains a second. */
    fun beverlooRate(): Double = beverlooRate(neckDiameter)

    /** The slope of the heap below the neck, degrees - its outline fitted as
     * [RollingGrains.heapSlope] does, inside the glass (the outer ring, against it, left out). */
    fun heapAngle(): Double {
        val reach = (if (vessel == Vessel.HOURGLASS) BULB_RADIUS else Double.POSITIVE_INFINITY) - 2 * GRAIN_RADIUS
        val below = grains().map { store.position(it) to (store.radius(it) ?: GRAIN_RADIUS) }
            .filter { (p, _) -> p.y < neckHeight - NECK_LENGTH && kotlin.math.hypot(p.x, p.z) < reach }
        return RollingGrains.heapSlope(below)
    }

    companion object {
        /** A grain 2 cm across falling 3 m/s moves under half its radius a step. */
        const val DT = 1.0 / 600.0
        const val GRAIN_GROUP = "grain"
        /** The grain at the neck this step, met by the glass after every contact pass. */
        const val NECK_GROUP = "grain at the neck"
        val UP = Vector3(0.0, 1.0, 0.0)
        /** Glass beads, m. */
        const val GRAIN_RADIUS = 0.01
        /** Sizes vary ± this much, so the beads don't stack into a crystal. */
        const val SIZE_SPREAD = 0.1
        const val GRAIN_DENSITY = 2500.0
        /** Sliding friction, grain on grain and on the glass: rough grains. */
        const val FRICTION = 1.0
        const val RESTITUTION = 0.1
        /** Passes over the grain contacts a step, and the fraction of each overlap pushed out a
         * pass: stiff, so the deep pack doesn't squeeze through the neck. */
        const val CONTACT_PASSES = 6
        const val CORRECTION = 0.8
        /** The glass pushes a grain all the way out of it each step, after the grain contacts:
         * at the usual 0.2 the pack's weight drove grains half through the glass. */
        const val WALL_CORRECTION = 1.0
        /** Coulomb's limit on resting friction (grain on grain and on the glass): grain holds on a
         * slope gentler than about 35° and slides off a steeper one - the angle of repose. Without
         * a limit a resting contact holds on any slope, and the heap below stood in a tower up to
         * the neck. */
        const val STATIC_LIMIT = 0.7
        const val DEFAULT_GRAINS = 2000
        /** Long enough for the grain to settle on the plug. */
        const val RELEASE_TIME = 1.5
        /** The cones' walls, steeper than the grain's angle of repose so it all drains. */
        const val CONE_DEGREES = 60.0
        const val BULB_RADIUS = 0.16
        const val BULB_CYLINDER = 0.14
        const val NECK_LENGTH = 0.02
        const val SILO_RADIUS = 0.2
        const val SILO_CYLINDER = 0.16
        const val SILO_OUTLET_HEIGHT = 0.3
        /** How long an hourglass stands with nothing flowing before it's turned over, s. */
        const val TURN_DELAY = 1.5
        /** Stalled with more than this share of the grain still above the neck, it has jammed. */
        const val JAMMED_ABOVE = 0.05
        /** s with nothing through the neck before the glass meets the grain at the neck after every
         * contact pass ([NECK_GROUP]) - an arch may be forming. Not while grain flows freely: there
         * it slows the flow to about 0.6 of Beverloo's. */
        const val ARCHING_AFTER = 0.02
        /** s with nothing through the neck before the grain above it may carry the support sweep
         * and sleep, like the heap below: it isn't draining. Longer than any pause in a flowing
         * neck of 3 grains or more (at most 0.16 s). */
        const val STALL_SLEEP = 0.3
        const val FLOW_WINDOW = 1.0
        /** §12.7's rest and wake speeds for these grains, m/s. */
        const val REST_SPEED = 0.03
        const val WAKE_SPEED = 0.06
        /** Once the neck is open, only grain this far below it sleeps or carries the support
         * sweep, m. Grain draining in the upper bulb moves only a centimetre or so a second, slow
         * enough to fall asleep, and a sleeper there would hold up what's above it. */
        const val SLEEP_CLEARANCE = 0.05
        /** Neck diameters above the neck within which grain doesn't carry the support sweep. The
         * sweep stops the push of grain above from reaching grain below, which right over the
         * opening throttles the flow to a fifth of Beverloo's; everywhere else it takes away
         * the head of pressure a deep pack otherwise builds (see [ParticleCollisionSystem.propagateSupport]),
         * which made the flow fall off as the level dropped, like water's. For rolling grains,
         * which flow more freely: at 1.5 they ran at 1.34 times Beverloo's rate, at 0.8 at his. */
        const val FLOW_ZONE = 0.8
        /** [FLOW_ZONE] for grains that slide but don't roll: 1.5 brings them to 0.92 of Beverloo's. */
        const val SLIDING_FLOW_ZONE = 1.5
        /** Neck diameters above the neck within which grain may be part of an arch over it, and
         * meets the glass after every contact pass once the flow pauses ([NECK_GROUP]). */
        const val ARCH_ZONE = 1.5
        /** Rolling resistance (§12.5): rough sand's, holding a heap at about 35°. */
        const val ROLLING_RESISTANCE = 0.3
        /** The contacts' resting clamp, scaled to these grains. */
        const val REST_CLAMP_SPEED = 0.01
        const val REST_CLAMP_PENETRATION = 0.005
        /** How densely the beads pack, as a fraction of the space. */
        const val PACKING = 0.6
        const val BEVERLOO_C = 0.58
        const val BEVERLOO_K = 1.5

        fun massOf(radius: Double) = GRAIN_DENSITY * 4.0 / 3.0 * PI * radius * radius * radius

        /** Beverloo's law: grains a second through an opening [diameter] across. */
        fun beverlooRate(diameter: Double): Double {
            val d = 2 * GRAIN_RADIUS
            val open = (diameter - BEVERLOO_K * d).coerceAtLeast(0.0)
            val grainVolume = 4.0 / 3.0 * PI * GRAIN_RADIUS * GRAIN_RADIUS * GRAIN_RADIUS
            return BEVERLOO_C * PACKING * sqrt(STANDARD_GRAVITY) * open.pow(2.5) / grainVolume
        }
    }
}
