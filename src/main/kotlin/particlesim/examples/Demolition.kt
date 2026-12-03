package particlesim.examples

import particlesim.collision.CollisionSystem
import particlesim.collision.ParticleColliderRule
import particlesim.collision.ParticleCollisionRule
import particlesim.collision.ParticleCollisionSystem
import particlesim.collision.PlaneCollider
import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.core.VectorExpr
import particlesim.physics.Constraint
import particlesim.physics.FixedPosition
import particlesim.physics.Force
import particlesim.physics.Integrator
import particlesim.physics.Truss

/**
 * A steel-framed office block brought down by explosive charges (§5.1, §5.4).
 *
 * The frame is a [Truss] (pin-jointed, axial members only), so it's braced the way a real braced
 * frame is: every bay of every outside wall has an X of diagonal braces, and every floor has a
 * diagonal across each bay, so each floor is a stiff plate and the braced walls carry it
 * sideways. (Columns and beams alone would be a mechanism, folding under their own weight.)
 * [BAYS_X] × [BAYS_Z] bays of [BAY] m, [STOREYS] storeys of [STOREY] m. Each floor's weight -
 * slab, finishes, fit-out: [FLOOR_LOAD] per square metre - is lumped at its nodes by tributary
 * area. The column bases are pinned to the ground. Every member yields at [YIELD_STRESS],
 * buckles at its Rankine stress (taking it as a round tube of its area), and tears past
 * [RUPTURE_STRAIN], so the frame fails as steel does; it's elastic until the charges fire, and
 * failure is on from then.
 *
 * Gravity comes on over [GRAVITY_RAMP] seconds so the frame settles without a jolt; from
 * [FIRE_TIME] the charges cut columns and wall braces ([Pattern]):
 * - **implode**: in each of [chargedStoreys], bottom first and [STOREY_DELAY] s apart - the
 *   interior's columns, then the outside walls' columns and braces [wallDelay] s later. Each
 *   cut storey drops and the floors above it crush the floors below, so the building comes
 *   down into its own footprint. (Cutting the ground storey alone isn't enough: the frame
 *   drops one storey, some columns above buckle, and it stops - which is why real demolitions
 *   charge several floors.)
 * - **topple**: the ground storey's columns and braces past the middle column line only; the
 *   building leans onto that side, pivots on the columns left standing, and falls over.
 *
 * Once it's moving, its nodes collide with the ground and with each other ([NODE_RADIUS]),
 * which is what stops one floor falling straight through the next. A buckled member keeps a
 * third of its strength ([Truss.BUCKLED_RESIDUAL]); members don't tear in compression, so the
 * pile stays one tangled frame rather than scattering.
 */
class Demolition(
    val pattern: Pattern = Pattern.IMPLODE,
    val chargedStoreys: List<Int> = CHARGED_STOREYS,
    nodeRadius: Double = NODE_RADIUS,
    val wallDelay: Double = DELAY,
    private val integrator: Integrator = Integrator(),
) {
    enum class Pattern { IMPLODE, TOPPLE }

    /** What each member is, for drawing. */
    enum class Part { COLUMN, BEAM, FLOOR_BRACE, WALL_BRACE }

    val store = ParticleStore()
    val groups = Groups()

    /** Node `[ix][iz][level]`, level 0 at the ground. */
    private val node = Array(BAYS_X + 1) { ix ->
        Array(BAYS_Z + 1) { iz ->
            IntArray(STOREYS + 1) { level ->
                val tributaryX = if (ix == 0 || ix == BAYS_X) BAY / 2 else BAY
                val tributaryZ = if (iz == 0 || iz == BAYS_Z) BAY / 2 else BAY
                val mass = if (level == 0) BASE_NODE_MASS else FLOOR_LOAD * tributaryX * tributaryZ
                store.create(
                    position = Vector3(ix * BAY, level * STOREY, iz * BAY),
                    mass = ScalarExpr.of(mass),
                    radius = ScalarExpr.of(nodeRadius),
                )
            }
        }
    }

    fun node(ix: Int, iz: Int, level: Int): Int = node[ix][iz][level]

    val baseNodes: List<Int> = (0..BAYS_X).flatMap { ix -> (0..BAYS_Z).map { iz -> node[ix][iz][0] } }
    val frameNodes: List<Int> = (0..BAYS_X).flatMap { ix -> (0..BAYS_Z).flatMap { iz -> (1..STOREYS).map { node[ix][iz][it] } } }
    val roofNodes: List<Int> = (0..BAYS_X).flatMap { ix -> (0..BAYS_Z).map { iz -> node[ix][iz][STOREYS] } }

    init {
        baseNodes.forEach { groups.add(BASE_GROUP, it); groups.add(BUILDING_GROUP, it) }
        frameNodes.forEach { groups.add(FRAME_GROUP, it); groups.add(BUILDING_GROUP, it) }
    }

    private val memberList = ArrayList<Truss.Member>()
    private val partList = ArrayList<Part>()
    /** Each member's storey (1 = the ground storey; floor members belong to the storey below them). */
    private val storeyList = ArrayList<Int>()

    private fun member(a: Int, b: Int, area: Double, part: Part, storey: Int) {
        val length = (store.position(b) - store.position(a)).length()
        memberList += Truss.Member(
            a, b, area, STEEL_YOUNGS_MODULUS,
            yieldStress = YIELD_STRESS,
            bucklingStress = Truss.rankineBucklingStress(YIELD_STRESS, STEEL_YOUNGS_MODULUS, length, Truss.tubeRadiusOfGyration(area)),
            ruptureStrain = RUPTURE_STRAIN,
        )
        partList += part
        storeyList += storey
    }

    init {
        for (level in 1..STOREYS) {
            // Columns up to this level.
            for (ix in 0..BAYS_X) for (iz in 0..BAYS_Z) member(node[ix][iz][level - 1], node[ix][iz][level], COLUMN_AREA, Part.COLUMN, level)
            // This level's floor: beams both ways and a diagonal across each bay.
            for (ix in 0 until BAYS_X) for (iz in 0..BAYS_Z) member(node[ix][iz][level], node[ix + 1][iz][level], BEAM_AREA, Part.BEAM, level)
            for (ix in 0..BAYS_X) for (iz in 0 until BAYS_Z) member(node[ix][iz][level], node[ix][iz + 1][level], BEAM_AREA, Part.BEAM, level)
            for (ix in 0 until BAYS_X) for (iz in 0 until BAYS_Z) {
                if ((ix + iz) % 2 == 0) member(node[ix][iz][level], node[ix + 1][iz + 1][level], FLOOR_BRACE_AREA, Part.FLOOR_BRACE, level)
                else member(node[ix + 1][iz][level], node[ix][iz + 1][level], FLOOR_BRACE_AREA, Part.FLOOR_BRACE, level)
            }
            // X-braces in every bay of the four outside walls, over this storey.
            for (iz in listOf(0, BAYS_Z)) for (ix in 0 until BAYS_X) {
                member(node[ix][iz][level - 1], node[ix + 1][iz][level], WALL_BRACE_AREA, Part.WALL_BRACE, level)
                member(node[ix + 1][iz][level - 1], node[ix][iz][level], WALL_BRACE_AREA, Part.WALL_BRACE, level)
            }
            for (ix in listOf(0, BAYS_X)) for (iz in 0 until BAYS_Z) {
                member(node[ix][iz][level - 1], node[ix][iz + 1][level], WALL_BRACE_AREA, Part.WALL_BRACE, level)
                member(node[ix][iz + 1][level - 1], node[ix][iz][level], WALL_BRACE_AREA, Part.WALL_BRACE, level)
            }
        }
    }

    val truss = Truss(store, memberList, stiffnessDamping = STIFFNESS_DAMPING, name = "steel")
    val members: List<Truss.Member> = memberList
    val parts: List<Part> = partList
    val storeys: List<Int> = storeyList

    val gravity = RampedGravity(listOf(FRAME_GROUP), groups, GRAVITY_RAMP)
    val forces: List<Force> = listOf(truss, gravity)
    val constraints: List<Constraint> = listOf(FixedPosition.atCurrentPositions(BASE_GROUP, store, groups, name = "column bases"))

    val ground = PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(0.0, 1.0, 0.0), name = "ground")
    private val groundCollisions = CollisionSystem(listOf(
        ParticleColliderRule(FRAME_GROUP, ground, restitution = 0.0, staticFriction = 0.6, kineticFriction = 0.5),
    ))
    private val nodeCollisions = ParticleCollisionSystem(listOf(
        ParticleCollisionRule(groupA = BUILDING_GROUP, restitution = 0.0, staticFriction = 0.5, kineticFriction = 0.4),
    ))

    /** The members each charge cuts, and when: (time, members). */
    val charges: List<Pair<Double, List<Int>>> = run {
        val vertical = { m: Int -> partList[m] == Part.COLUMN || partList[m] == Part.WALL_BRACE }
        fun onOutsideWall(m: Int): Boolean {
            val pa = store.position(memberList[m].a); val pb = store.position(memberList[m].b)
            fun outside(p: Vector3) = p.x < 0.1 || p.x > BAYS_X * BAY - 0.1 || p.z < 0.1 || p.z > BAYS_Z * BAY - 0.1
            return outside(pa) && outside(pb)
        }
        when (pattern) {
            // Bottom storey first; each storey's interior, then its outside walls.
            Pattern.IMPLODE -> chargedStoreys.sorted().flatMapIndexed { i, storey ->
                val members = memberList.indices.filter { storeyList[it] == storey && vertical(it) }
                listOf(
                    FIRE_TIME + i * STOREY_DELAY to members.filterNot { onOutsideWall(it) },
                    FIRE_TIME + i * STOREY_DELAY + wallDelay to members.filter { onOutsideWall(it) },
                )
            }.sortedBy { it.first }
            Pattern.TOPPLE -> {
                // Everything in the ground storey touching the +x half, past the middle column line.
                val half = BAYS_X * BAY / 2
                listOf(FIRE_TIME to memberList.indices.filter { m ->
                    storeyList[m] == 1 && vertical(m) &&
                        maxOf(store.position(memberList[m].a).x, store.position(memberList[m].b).x) > half + 0.1
                })
            }
        }
    }

    private var nextCharge = 0

    /** Whether the first charge has fired. */
    val fired: Boolean get() = nextCharge > 0

    fun step(t: Double, dt: Double = DT) {
        while (nextCharge < charges.size && t >= charges[nextCharge].first) {
            charges[nextCharge].second.forEach { truss.cut(it) }
            truss.failure = true
            nextCharge++
        }
        integrator.step(store, groups, forces, constraints, t, dt)
        if (fired) {
            groundCollisions.resolve(store, groups, t, dt)
            nodeCollisions.resolve(store, groups, constraints)
        }
    }

    /** The mean height of the roof's nodes. */
    fun roofHeight(): Double = roofNodes.sumOf { store.position(it).y } / roofNodes.size

    /** The frame's centre of mass. */
    fun centreOfMass(): Vector3 {
        var m = 0.0; var c = Vector3.ZERO
        for (id in frameNodes) { val mi = store.mass(id); m += mi; c += store.position(id) * mi }
        return c * (1.0 / m)
    }

    /** Everything the frame weighs once gravity is fully on, newtons. */
    fun weight(): Double = frameNodes.sumOf { store.mass(it) } * STANDARD_GRAVITY

    companion object {
        const val DT = 5e-4
        const val BAYS_X = 4
        const val BAYS_Z = 3
        const val BAY = 6.0
        const val STOREYS = 10
        const val STOREY = 3.6
        /** kg per square metre of floor: a concrete slab on steel deck, finishes and fit-out
         * (about 6 kPa). */
        const val FLOOR_LOAD = 600.0
        /** The pinned bases' mass - it doesn't matter; they don't move. */
        const val BASE_NODE_MASS = 1000.0

        const val STEEL_YOUNGS_MODULUS = 200e9
        const val YIELD_STRESS = 355e6
        const val RUPTURE_STRAIN = 0.15
        /** m²: columns carry the floors above (the ground storey's middle ones about 2.1 MN,
         * half their buckling capacity); beams, floor diagonals and wall X-braces. */
        const val COLUMN_AREA = 0.015
        const val BEAM_AREA = 0.008
        const val FLOOR_BRACE_AREA = 0.003
        const val WALL_BRACE_AREA = 0.004
        /** Seconds: damping along each member, `c = this × EA / L`. */
        const val STIFFNESS_DAMPING = 3e-4
        /** Each node's collision radius: a crushed storey stops at a metre - floor, beams and
         * debris between - so ten storeys can't pile lower than about ten metres. */
        const val NODE_RADIUS = 0.5

        const val GRAVITY_RAMP = 2.0
        const val FIRE_TIME = 4.0
        /** Seconds between the interior and outside-wall charges when it implodes. */
        const val DELAY = 0.3
        /** Seconds between one charged storey and the next one up. */
        const val STOREY_DELAY = 0.15
        val CHARGED_STOREYS = listOf(1, 3, 5, 7)

        const val BUILDING_GROUP = "building"
        const val FRAME_GROUP = "frame"
        const val BASE_GROUP = "column bases"
    }
}
