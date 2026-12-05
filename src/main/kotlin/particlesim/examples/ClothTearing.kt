package particlesim.examples

import particlesim.collision.CollisionSystem
import particlesim.collision.ParticleColliderRule
import particlesim.collision.PlaneCollider
import particlesim.collision.SleepSystem
import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.core.VectorExpr
import particlesim.lifecycle.DestroyCondition
import particlesim.lifecycle.DestructionSystem
import particlesim.physics.Constraint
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
        heightProfile = Wind.logProfile(ROUGHNESS, POLE_HEIGHT))
    val gravity = UniformGravity(CLOTH_GROUP, Vector3(0.0, -STANDARD_GRAVITY, 0.0), name = "gravity")
    val forces: List<Force> = listOf(gravity, wind, structural, shear, bend)
    val constraints: List<Constraint> = listOf(FixedPosition.atCurrentPositions(HOIST_GROUP, store, groups, name = "pole"))

    val ground = PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(0.0, 1.0, 0.0), name = "ground")
    private val collisions = CollisionSystem(listOf(
        ParticleColliderRule(CLOTH_GROUP, ground, restitution = 0.0, staticFriction = 0.8, kineticFriction = 0.6),
    ))
    private val destruction = DestructionSystem(destroyConditions = listOf(
        DestroyCondition(CLOTH_GROUP) { s, id, _ -> s.position(id).x > FAR },
    ))
    /** Only a loose piece lying on the ground sleeps: the flag itself never rests in a gale. */
    val sleep = SleepSystem(listOf(CLOTH_GROUP), maySleep = { s, id -> id in looseSet && s.position(id).y < 2 * RADIUS })

    /** For each bend spring, the two structural edges it bridges. */
    private val bridged: List<Pair<Int, Int>>
    init {
        val at = HashMap<Int, Pair<Int, Int>>()
        for ((r, row) in grid.withIndex()) for ((c, id) in row.withIndex()) at[id] = r to c
        bridged = (0 until bend.edgeCount).map { i ->
            val (a, b) = bend.edgeEndpoints(i)
            val (ra, ca) = at.getValue(a); val (rb, cb) = at.getValue(b)
            val mid = grid[(ra + rb) / 2][(ca + cb) / 2]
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

    private var looseSet: Set<Int> = emptySet()
    /** Cloth particles torn off the flag - no longer joined to the pole. */
    val loose: Set<Int> get() = looseSet

    /** Particles destroyed so far, downwind. */
    var blownAway = 0
        private set

    private var brokenSeen = 0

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
        val now = t + DT
        collisions.resolve(store, groups, now, DT)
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
            surface = surface.repaired(store) { a, b -> !structural.isBroken(a, b) && !shear.isBroken(a, b) }
            val live = surface.triangles.toHashSet()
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
        /** Downwind of this the blown-off cloth is gone, m. */
        const val FAR = 40.0

        const val CLOTH_GROUP = "flag"
        const val HOIST_GROUP = "hoist"
    }
}
