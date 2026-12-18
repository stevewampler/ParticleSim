package particlesim.examples

import particlesim.collision.CollisionSystem
import particlesim.collision.ParticleColliderRule
import particlesim.collision.PlaneCollider
import particlesim.collision.SegmentCollisionRule
import particlesim.collision.SegmentCollisionSystem
import particlesim.collision.SurfaceSelfCollisionRule
import particlesim.collision.SurfaceSelfCollisionSystem
import particlesim.collision.SleepSystem
import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.core.VectorExpr
import particlesim.lifecycle.DestroyCondition
import particlesim.lifecycle.DestructionSystem
import particlesim.physics.Constraint
import particlesim.physics.FieldDrag
import particlesim.physics.FixedPosition
import particlesim.physics.Force
import particlesim.physics.Integrator
import particlesim.physics.MeshSprings
import particlesim.physics.UniformGravity
import particlesim.physics.Wind
import particlesim.surface.Grid
import particlesim.surface.Surface
import particlesim.surface.repaired
import kotlin.math.sin

/**
 * A flag ripping in a gale (§5.4, §7, §14.3): a [ROWS] × [COLS] cloth on a pole [POLE_HEIGHT] m
 * tall, its hoist edge pinned, in wind rising over [RAMP] seconds to [windSpeed] with gusts.
 *
 * The cloth is [buildFlag]'s: structural, shear and bend springs on a grid. Its structural and
 * shear springs tear past [TEAR_STRAIN]; a bend spring is cut as soon as either structural edge
 * it bridges has torn (or it would hold a tear shut). Wherever an edge has torn, the triangles
 * across it come out of the cloth - drawn, and blown on - by mesh repair ([Surface.repaired]),
 * so a tear opens as a gap and runs on as the wind works at it.
 *
 * A piece torn clean off - no longer joined to the pole through springs still whole ([loose]) -
 * blows away downwind and falls; it lands on the ground (each particle collides as a [RADIUS]
 * ball) and, at rest there, sleeps (§12.7), woken through its own springs if wind catches a
 * corner. Once past [FAR] m downwind its particles are destroyed (§14.3) - surface vertices,
 * whose springs, wind and triangles are dropped with them.
 *
 * Deterministic for any thread count: tearing happens in the springs' own chunks, and the
 * bend-spring cuts, mesh repair, loose-piece search and destruction run between steps in a fixed
 * order.
 */
class ClothTearing(
    val windSpeed: Double = GALE,
    val tearStrain: Double = TEAR_STRAIN,
    val seed: Long = 1940,
    /** Whether the cloth collides with itself (on unless comparing). */
    val selfCollision: Boolean = true,
    private val integrator: Integrator = Integrator(executor = Integrator.sharedPool),
) {
    val store = ParticleStore()
    val groups = Groups()

    /** `grid[row][col]`, row 0 at the top, col 0 the hoist (on the pole). */
    val grid: List<List<Int>> = (0 until ROWS).map { r ->
        (0 until COLS).map { c ->
            store.create(
                position = Vector3(c * SPACING, POLE_HEIGHT - r * SPACING, 0.0),
                mass = ScalarExpr.of(MASS), radius = ScalarExpr.of(RADIUS),
            ).also { groups.add(CLOTH_GROUP, it) }
        }
    }
    private val hoist = grid.map { it[0] }.onEach { groups.add(HOIST_GROUP, it) }
    init { for (row in grid) for (id in row.drop(1)) groups.add(FREE_GROUP, id) }

    /** The pole: a capsule of [POLE_RADIUS] between these two (pinned, and too heavy to move),
     * just behind the hoist, that the cloth off the hoist bumps into. */
    val poleFoot = store.create(position = Vector3(-POLE_RADIUS, 0.0, 0.0), mass = ScalarExpr.of(POLE_MASS)).also { groups.add(POLE_GROUP, it) }
    val poleTop = store.create(position = Vector3(-POLE_RADIUS, POLE_HEIGHT + 0.15, 0.0), mass = ScalarExpr.of(POLE_MASS)).also { groups.add(POLE_GROUP, it) }

    val structural = MeshSprings(
        Grid.structuralEdges(grid), store, stiffness = STRUCTURAL_STIFFNESS, damping = STRUCTURAL_STIFFNESS * DAMPING_TIME,
        name = "structural",
    )
    val shear = MeshSprings(
        Grid.shearEdges(grid), store, stiffness = STRUCTURAL_STIFFNESS / 2, damping = STRUCTURAL_STIFFNESS / 2 * DAMPING_TIME,
        name = "shear",
    )
    val bend = MeshSprings(Grid.bendEdges(grid), store, stiffness = STRUCTURAL_STIFFNESS / 40, damping = STRUCTURAL_STIFFNESS / 40 * DAMPING_TIME, name = "bend")

    /** The cloth as built, and as it is now (torn parts taken out). */
    val fullSurface = Surface(Grid.triangles(grid), name = "flag", uvs = Grid.uvs(grid))
    var surface: Surface = fullSurface
        private set

    val wind = Wind(fullSurface.triangles, VectorExpr.of { t -> windAt(t) }, density = 1.2, name = "gale", skinFriction = SKIN_FRICTION,
        heightProfile = Wind.logProfile(ROUGHNESS, POLE_HEIGHT), gusts = { p, t -> eddyAt(p, t) })
    val gravity = UniformGravity(CLOTH_GROUP, Vector3(0.0, -STANDARD_GRAVITY, 0.0), name = "gravity")
    /** Scraps of cloth no longer in any whole triangle - frayed threads, a corner torn free - catch
     * the wind as a drag toward it, each the scrap of cloth round one particle. */
    val shredDrag = FieldDrag(SHRED_GROUP, SHRED_DRAG, air = { p, t -> wind.sampleAt(p, t) }, name = "drag on scraps")
    val forces: List<Force> = listOf(gravity, wind, structural, shear, bend, shredDrag)
    val constraints: List<Constraint> = listOf(
        FixedPosition.atCurrentPositions(HOIST_GROUP, store, groups, name = "hoist"),
        FixedPosition.atCurrentPositions(POLE_GROUP, store, groups, name = "pole"),
    )
    private val poleContacts = SegmentCollisionSystem(listOf(poleFoot to poleTop), POLE_RADIUS, listOf(
        SegmentCollisionRule(FREE_GROUP, friction = 0.3, minCellSize = 1.0),
    ))
    /** The cloth against itself (rebuilt as it tears): a torn piece folding over, or landing on
     * another, stays on top of it. */
    private var selfContacts = selfCollision(fullSurface)
    private var steps = 0

    val ground = PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(0.0, 1.0, 0.0), name = "ground")
    private val collisions = CollisionSystem(listOf(
        ParticleColliderRule(CLOTH_GROUP, ground, restitution = 0.0, staticFriction = 0.8, kineticFriction = 0.6),
    ))
    private val destruction = DestructionSystem(destroyConditions = listOf(
        DestroyCondition(CLOTH_GROUP) { s, id, _ -> s.position(id).x > FAR },
    ))
    /** Only a loose piece lying on the ground sleeps: the flag itself never rests in a gale. */
    val sleep = SleepSystem(listOf(CLOTH_GROUP), maySleep = { s, id -> id in looseSet && s.position(id).y < 2 * RADIUS })

    /** For each bend spring, the two structural edges it bridges, and the particle between them. */
    private val bridged: List<Pair<Int, Int>>
    private val bendMiddle: IntArray
    /** For each shear spring, the four structural springs round its cell. */
    private val cellEdges: Array<IntArray>
    init {
        val at = HashMap<Int, Pair<Int, Int>>()
        for ((r, row) in grid.withIndex()) for ((c, id) in row.withIndex()) at[id] = r to c
        cellEdges = Array(shear.edgeCount) { e ->
            val (a, b) = shear.edgeEndpoints(e)
            val (ra, ca) = at.getValue(a); val (rb, cb) = at.getValue(b)
            val r = minOf(ra, rb); val c = minOf(ca, cb)
            intArrayOf(
                structural.edgeIndexOf(grid[r][c], grid[r][c + 1]), structural.edgeIndexOf(grid[r + 1][c], grid[r + 1][c + 1]),
                structural.edgeIndexOf(grid[r][c], grid[r + 1][c]), structural.edgeIndexOf(grid[r][c + 1], grid[r + 1][c + 1]),
            )
        }
        bendMiddle = IntArray(bend.edgeCount)
        bridged = (0 until bend.edgeCount).map { i ->
            val (a, b) = bend.edgeEndpoints(i)
            val (ra, ca) = at.getValue(a); val (rb, cb) = at.getValue(b)
            val mid = grid[(ra + rb) / 2][(ca + cb) / 2]
            bendMiddle[i] = mid
            structural.edgeIndexOf(a, mid) to structural.edgeIndexOf(mid, b)
        }
    }

    /** Each structural and shear spring's tearing strain: [tearStrain], [HEADING_STRENGTH] times
     * that along the hoist's heading, each varied by up to ±[FLAW] for flaws in the weave. */
    private val strength: List<DoubleArray>
    /** How much each has been overstrained so far: (strain / its tearing strain - 1) × seconds. */
    private val damage: List<DoubleArray>
    init {
        val random = java.util.Random(seed)
        val headingIds = grid.flatMap { it.take(2) }.toSet()
        strength = listOf(structural, shear).map { springs ->
            DoubleArray(springs.edgeCount) { e ->
                val (a, b) = springs.edgeEndpoints(e)
                val heading = if (a in headingIds && b in headingIds) HEADING_STRENGTH else 1.0
                tearStrain * heading * (1.0 + FLAW * (2 * random.nextDouble() - 1))
            }
        }
        damage = listOf(DoubleArray(structural.edgeCount), DoubleArray(shear.edgeCount))
    }

    /** Each bend spring's fold angle last step (NaN before the first), and the wear each structural
     * spring has taken at a free edge, rad of folding weighted by the wind's strength. */
    private val lastFold = DoubleArray(bend.edgeCount) { Double.NaN }
    private val wear = DoubleArray(structural.edgeCount)
    /** The cloth's free edges' particles: on the edge of the cloth as it is now, not on the pole. */
    private var exposed: Set<Int> = freeEdge(fullSurface)

    /** Structural springs worn through at a free edge so far. */
    var frayed = 0
        private set

    private var looseSet: Set<Int> = emptySet()
    /** Cloth particles torn off the flag - no longer joined to the pole. */
    val loose: Set<Int> get() = looseSet

    /** Particles destroyed so far, downwind. */
    var blownAway = 0
        private set

    private var brokenSeen = 0

    /** Eddies in the wind, carried downwind with it (Taylor's frozen turbulence): each a wave of
     * wavelength [EDDIES] across and up the wind, with seeded phases and heights. */
    private class Eddy(val k: Double, val ky: Double, val phaseZ: Double, val phaseY: Double, val amplitude: Double)
    private val eddies: List<Eddy> = run {
        val random = java.util.Random(seed + 1)
        // Kolmogorov's spectrum: energy ∝ k^-5/3, so each mode's amplitude ∝ λ^(1/3) for modes
        // spaced evenly in log k; scaled so the sum's rms is 1.
        val raw = EDDIES.map { Math.cbrt(it) }
        val rms = kotlin.math.sqrt(raw.sumOf { it * it } / 2)
        EDDIES.mapIndexed { j, lambda ->
            val k = 2 * Math.PI / lambda
            Eddy(k, k * (2 * random.nextDouble() - 1) * 0.7, 2 * Math.PI * random.nextDouble(), 2 * Math.PI * random.nextDouble(), raw[j] / rms)
        }
    }

    private val profile = Wind.logProfile(ROUGHNESS, POLE_HEIGHT)

    /** How far the wind has carried an eddy by [t]: the steady wind's speed integrated. */
    private fun carried(t: Double): Double {
        val start = minOf(BREEZE, windSpeed)
        return if (t <= RAMP) start * t + (windSpeed - start) * t * t / (2 * RAMP)
        else start * RAMP + (windSpeed - start) * RAMP / 2 + windSpeed * (t - RAMP)
    }

    /** The eddies' wind at [p] at [t]: across the wind ([TURBULENCE] of the steady speed, rms) and
     * up and down (two thirds of that), slowing toward the ground as the wind does. */
    fun eddyAt(p: Vector3, t: Double): Vector3 {
        val ramp = (t / RAMP).coerceIn(0.0, 1.0)
        val speed = minOf(BREEZE, windSpeed) + (windSpeed - minOf(BREEZE, windSpeed)) * ramp
        val xi = p.x - carried(t)
        var z = 0.0; var y = 0.0
        for (e in eddies) {
            val arg = e.k * xi + e.ky * p.y
            z += e.amplitude * sin(arg + e.phaseZ)
            y += e.amplitude * sin(arg + e.phaseY)
        }
        // Eddies die away toward the ground with the wind itself.
        val sigma = TURBULENCE * speed * profile(p.y)
        return Vector3(0.0, sigma * VERTICAL * y, sigma * z)
    }

    /** The wind at [t]: along x, rising from a [BREEZE] over [RAMP] seconds to [windSpeed], gusting ±[GUST]. */
    fun windAt(t: Double): Vector3 {
        val ramp = (t / RAMP).coerceIn(0.0, 1.0)
        val steady = minOf(BREEZE, windSpeed) + (windSpeed - minOf(BREEZE, windSpeed)) * ramp
        val speed = steady * (1.0 + GUST * (0.6 * sin(1.7 * t) + 0.4 * sin(4.3 * t + 1.0)))
        return Vector3(speed, 0.08 * speed * sin(1.3 * t), 0.15 * speed * sin(0.9 * t))
    }

    fun step(t: Double) {
        integrator.step(store, groups, forces, constraints, t, DT)
        tear()
        fray(t + DT)
        val now = t + DT
        collisions.resolve(store, groups, now, DT)
        poleContacts.resolve(store, groups)
        if (selfCollision && ++steps % SELF_EVERY == 0) selfContacts.resolve(store, groups, constraints)
        val destroyed = destruction.resolve(store, groups, forces, now, DT).destroyedIds
        blownAway += destroyed.size
        val broken = brokenEdges()
        if (broken != brokenSeen || destroyed.isNotEmpty()) {
            brokenSeen = broken
            // A tear lets go of the bend springs across it.
            for ((i, pair) in bridged.withIndex()) {
                if (!bend.isActive(i)) continue
                val (e1, e2) = pair
                if ((e1 >= 0 && !structural.isActive(e1)) || (e2 >= 0 && !structural.isActive(e2))) bend.breakEdge(i)
            }
            // A cell with a yarn gone has no weave left to resist shear: its diagonals go too.
            for ((i, cell) in cellEdges.withIndex()) {
                if (shear.isActive(i) && cell.any { it >= 0 && !structural.isActive(it) }) shear.breakEdge(i)
            }
            surface = surface.repaired(store) { a, b -> !structural.isBroken(a, b) && !shear.isBroken(a, b) }
            exposed = freeEdge(surface)
            selfContacts = selfCollision(surface)
            val live = surface.triangles.toHashSet()
            val inCloth = HashSet<Int>()
            for (tri in live) { inCloth += tri.a; inCloth += tri.b; inCloth += tri.c }
            for (id in groups.membersOf(FREE_GROUP).toList()) if (id !in inCloth) groups.add(SHRED_GROUP, id)
            wind.removeTriangles(fullSurface.triangles.filterTo(HashSet()) { it !in live })
            looseSet = findLoose()
        }
        sleep.update(store, groups, forces, constraints, DT)
    }

    /** Tears each spring overstrained for long enough: it tears once its [damage] reaches [TOUGHNESS]. */
    private fun tear() {
        for ((k, springs) in listOf(structural, shear).withIndex()) {
            val limit = strength[k]; val done = damage[k]
            for (e in 0 until springs.edgeCount) {
                if (!springs.isActive(e)) continue
                val over = springs.edgeStrain(store, e) / limit[e] - 1.0
                if (over <= 0.0) continue
                done[e] += over * DT
                if (done[e] >= TOUGHNESS) { springs.breakEdge(e); torn++ }
            }
        }
    }

    /**
     * Wears the yarns at the cloth's free edges as it flaps. A free edge's yarns aren't held by
     * crossing yarns on both sides, and each fold works them loose; the snapping that does it
     * grows with the wind's strength. Each bend spring's change of fold angle this step, times
     * ([windAt]'s steady speed / [GALE])⁴ - the snap's load is the wind's dynamic pressure, and
     * the wear goes as its square - wears both structural springs it bridges, if either
     * end of that spring is on a free edge. A spring frays through once its wear reaches
     * [WEAR_LIFE] (scaled by the cloth's strength and its flaws). Tearing leaves new free edges,
     * so a frayed fly works its way in toward the pole.
     */
    private fun fray(t: Double) {
        val ramp = (t / RAMP).coerceIn(0.0, 1.0)
        val speed = minOf(BREEZE, windSpeed) + (windSpeed - minOf(BREEZE, windSpeed)) * ramp
        val severity = (speed / GALE).let { it * it * it * it }
        val life = WEAR_LIFE * tearStrain / TEAR_STRAIN
        for (i in 0 until bend.edgeCount) {
            if (!bend.isActive(i)) { lastFold[i] = Double.NaN; continue }
            val (a, b) = bend.edgeEndpoints(i)
            val (e1, e2) = bridged[i]
            val mid = bendMiddle[i]
            val pa = store.position(a) - store.position(mid); val pb = store.position(b) - store.position(mid)
            val fold = Math.PI - kotlin.math.acos((pa.dot(pb) / (pa.length() * pb.length())).coerceIn(-1.0, 1.0))
            val was = lastFold[i]
            lastFold[i] = fold
            if (was.isNaN()) continue
            val worn = kotlin.math.abs(fold - was) * severity
            for (e in intArrayOf(e1, e2)) {
                if (e < 0 || !structural.isActive(e)) continue
                val (x, y) = structural.edgeEndpoints(e)
                if (x !in exposed && y !in exposed) continue
                wear[e] += worn
                if (wear[e] >= life * strength[0][e] / tearStrain) { structural.breakEdge(e); torn++; frayed++ }
            }
        }
    }

    private fun selfCollision(surface: Surface) =
        SurfaceSelfCollisionSystem(listOf(SurfaceSelfCollisionRule(surface, thickness = THICKNESS, excludeRings = 2)))

    /** The particles on [surface]'s boundary (edges of only one triangle), less the hoist's. */
    private fun freeEdge(surface: Surface): Set<Int> {
        val count = HashMap<Long, Int>()
        fun key(a: Int, b: Int) = minOf(a, b).toLong() shl 32 or maxOf(a, b).toLong()
        for (tri in surface.triangles) for ((a, b) in listOf(tri.a to tri.b, tri.b to tri.c, tri.c to tri.a)) count.merge(key(a, b), 1, Int::plus)
        val out = HashSet<Int>()
        for ((k, n) in count) if (n == 1) { out += (k shr 32).toInt(); out += (k and 0xffffffffL).toInt() }
        return out - hoist.toSet()
    }

    private fun brokenEdges(): Int =
        (0 until structural.edgeCount).count { !structural.isActive(it) } + (0 until shear.edgeCount).count { !shear.isActive(it) }

    /** The cloth particles not joined to the hoist through unbroken structural or shear springs. */
    private fun findLoose(): Set<Int> {
        val neighbours = HashMap<Int, MutableList<Int>>()
        for (springs in listOf(structural, shear)) springs.forEachActiveConnection { a, b ->
            neighbours.getOrPut(a) { ArrayList() }.add(b)
            neighbours.getOrPut(b) { ArrayList() }.add(a)
        }
        val held = HashSet<Int>()
        val queue = ArrayDeque<Int>()
        for (id in hoist) if (store.contains(id)) { held += id; queue += id }
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            for (n in neighbours[id].orEmpty()) if (held.add(n)) queue += n
        }
        return groups.membersOf(CLOTH_GROUP).filter { it !in held }.toSet()
    }

    /** The fraction of the flag's cloth still joined to the pole. */
    fun remaining(): Double = (groups.membersOf(CLOTH_GROUP).size - looseSet.size).toDouble() / (ROWS * COLS)

    /** Structural and shear springs torn so far (not counting those dropped with destroyed cloth). */
    var tornEdges = 0
        private set
    private var torn: Int
        get() = tornEdges
        set(v) { tornEdges = v }

    companion object {
        const val DT = 3e-4
        const val ROWS = 12
        const val COLS = 20
        const val SPACING = 0.15
        /** N/m: a structural spring; shear half that, bend a fortieth. */
        const val STRUCTURAL_STIFFNESS = 2000.0
        /** s: each spring's damping over its stiffness. */
        const val DAMPING_TIME = 1e-3
        /** kg a particle: about 0.3 kg/m² of cloth - a heavy flag. */
        const val MASS = 0.007
        const val RADIUS = 0.03
        const val POLE_HEIGHT = 6.0
        /** m/s: wind speeds - a fresh breeze, a gale, a storm. */
        const val BREEZE = 8.0
        const val GALE = 18.0
        const val STORM = 26.0
        const val RAMP = 6.0
        const val GUST = 0.35
        /** The eddies' wind across the wind, rms, as a fraction of its speed - about the turbulence
         * intensity a few metres up over open grass; up and down it's [VERTICAL] of that. */
        const val TURBULENCE = 0.2
        const val VERTICAL = 0.67
        /** m: the eddies' wavelengths, from a fifth of the flag's length to twice it. */
        val EDDIES = doubleArrayOf(0.6, 1.0, 1.7, 2.9, 5.0)
        /** [Wind]'s drag along the cloth, as a fraction of its density. */
        const val SKIN_FRICTION = 0.1
        /** m: the grass's roughness length - the wind dies away toward the ground ([Wind.logProfile]). */
        const val ROUGHNESS = 0.03
        /** How far a structural or shear spring stretches before it starts to tear. */
        const val TEAR_STRAIN = 0.07
        /** Tearing strains of a stronger and a worn cloth. */
        const val STRONG = 0.11
        const val WORN = 0.05
        /** How much stronger the hoist's heading - its doubled, reinforced strip - is. */
        const val HEADING_STRENGTH = 3.0
        /** Flaws vary each spring's strength by up to this fraction either way. */
        const val FLAW = 0.15
        /** Seconds at double its tearing strain (or longer, less overstrained) for a spring to tear. */
        const val TOUGHNESS = 0.05
        /** rad of folding at a free edge, in a gale (more in a lighter wind), that wears through a
         * yarn of ordinary cloth - minutes of a real flag's life squeezed into seconds. */
        const val WEAR_LIFE = 20.0
        /** Downwind of this the blown-off cloth is gone, m. */
        const val FAR = 40.0

        /** m: how close the cloth comes to itself - a torn piece's layers stay this far apart. */
        const val THICKNESS = 0.04
        /** Self-contacts are resolved every this many steps (1.2 ms): cloth moving 10 m/s closes
         * about a centimetre in that, well inside [THICKNESS]. */
        const val SELF_EVERY = 4
        const val POLE_RADIUS = 0.05
        const val POLE_MASS = 1e6

        const val CLOTH_GROUP = "flag"
        const val HOIST_GROUP = "hoist"
        /** The cloth off the hoist: what bumps into the pole. */
        const val FREE_GROUP = "flag off the hoist"
        const val POLE_GROUP = "pole"
        /** Cloth particles in no whole triangle, blown by [shredDrag]. */
        const val SHRED_GROUP = "scraps"
        /** N·s/m: a scrap's drag toward the wind - it falls at about 3 m/s and takes up the
         * wind's speed in about a quarter of a second. */
        const val SHRED_DRAG = 0.025
    }
}
