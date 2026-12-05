package particlesim.examples

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.physics.Truss
import particlesim.surface.Triangle

/**
 * A steel-framed office block as a pin-jointed [Truss] (axial members only), built into [store]
 * and [groups] - the building of [Demolition] and [Earthquake].
 *
 * Braced the way a real braced frame is: every bay of every outside wall has an X of diagonal
 * braces, and every floor has a diagonal across each bay, so each floor is a stiff plate and the
 * braced walls carry it sideways. (Columns and beams alone would be a mechanism, folding under
 * their own weight.) [BAYS_X] × [BAYS_Z] bays of [BAY] m, [STOREYS] storeys of [STOREY] m. Each
 * floor's weight - slab, finishes, fit-out: [FLOOR_LOAD] per square metre - is lumped at its
 * nodes by tributary area. Every member yields at [YIELD_STRESS], buckles at its Rankine stress
 * (taking it as a round tube of its area), and tears past [RUPTURE_STRAIN] once the truss's
 * failure is on - and, given a [crushStrain], tears when it has folded that far too.
 *
 * Each floor is its [bays]: a bay of slab holds together while its four beams do, and breaks
 * once any of them has torn ([isIntact]) - the slab spans between the beams.
 *
 * The level-0 nodes ([baseNodes], group [BASE_GROUP]) are the column bases, for the owner to pin
 * or drive; the rest are [frameNodes] ([FRAME_GROUP]); both are in [BUILDING_GROUP]. Each node
 * collides as a sphere of [nodeRadius]. [wallBraceArea] gives each storey's wall braces their
 * area (storey 1 is the ground storey).
 */
class BracedFrame(
    val store: ParticleStore,
    val groups: Groups,
    nodeRadius: Double = NODE_RADIUS,
    stiffnessDamping: Double = STIFFNESS_DAMPING,
    wallBraceArea: (storey: Int) -> Double = { WALL_BRACE_AREA },
    private val crushStrain: Double? = null,
) {
    /** What each member is, for drawing. */
    enum class Part { COLUMN, BEAM, FLOOR_BRACE, WALL_BRACE }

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
    /** Each member's index by its two ends (either order). */
    private val memberIndex = HashMap<Pair<Int, Int>, Int>()

    private fun member(a: Int, b: Int, area: Double, part: Part, storey: Int) {
        memberIndex[a to b] = memberList.size; memberIndex[b to a] = memberList.size
        val length = (store.position(b) - store.position(a)).length()
        memberList += Truss.Member(
            a, b, area, STEEL_YOUNGS_MODULUS,
            yieldStress = YIELD_STRESS,
            bucklingStress = Truss.rankineBucklingStress(YIELD_STRESS, STEEL_YOUNGS_MODULUS, length, Truss.tubeRadiusOfGyration(area)),
            ruptureStrain = RUPTURE_STRAIN,
            crushStrain = crushStrain,
        )
        partList += part
        storeyList += storey
    }

    init {
        for (level in 1..STOREYS) {
            val braceArea = wallBraceArea(level)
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
                member(node[ix][iz][level - 1], node[ix + 1][iz][level], braceArea, Part.WALL_BRACE, level)
                member(node[ix + 1][iz][level - 1], node[ix][iz][level], braceArea, Part.WALL_BRACE, level)
            }
            for (ix in listOf(0, BAYS_X)) for (iz in 0 until BAYS_Z) {
                member(node[ix][iz][level - 1], node[ix][iz + 1][level], braceArea, Part.WALL_BRACE, level)
                member(node[ix][iz + 1][level - 1], node[ix][iz][level], braceArea, Part.WALL_BRACE, level)
            }
        }
    }

    val truss = Truss(store, memberList, stiffnessDamping = stiffnessDamping, name = "steel")
    val members: List<Truss.Member> = memberList
    val parts: List<Part> = partList
    val storeys: List<Int> = storeyList

    /** One bay of one floor: its corners `a` `b` `c` `d` around it, split into two triangles along
     * its diagonal brace, and the beams it spans between. */
    class Bay(val level: Int, val ix: Int, val iz: Int, val corners: List<Int>, val triangles: List<Triangle>, val members: List<Int>)

    val bays: List<Bay> = (1..STOREYS).flatMap { level ->
        (0 until BAYS_X).flatMap { ix ->
            (0 until BAYS_Z).map { iz ->
                val a = node[ix][iz][level]; val b = node[ix + 1][iz][level]
                val c = node[ix + 1][iz + 1][level]; val d = node[ix][iz + 1][level]
                // The diagonal brace runs a-c on even bays and b-d on odd ones (see above).
                val triangles = if ((ix + iz) % 2 == 0) listOf(Triangle(a, b, c), Triangle(a, c, d)) else listOf(Triangle(a, b, d), Triangle(b, c, d))
                val edges = listOf(a to b, b to c, c to d, d to a).map { memberIndex.getValue(it) }
                Bay(level, ix, iz, listOf(a, b, c, d), triangles, edges)
            }
        }
    }

    /** Whether [bay]'s slab still holds together: none of its beams torn. */
    fun isIntact(bay: Bay): Boolean = bay.members.none { truss.isTorn(it) }

    /** The mean height of the roof's nodes. */
    fun roofHeight(): Double = roofNodes.sumOf { store.position(it).y } / roofNodes.size

    /** The mean x of the roof's nodes. */
    fun roofX(): Double = roofNodes.sumOf { store.position(it).x } / roofNodes.size

    /** The frame's centre of mass. */
    fun centreOfMass(): Vector3 {
        var m = 0.0; var c = Vector3.ZERO
        for (id in frameNodes) { val mi = store.mass(id); m += mi; c += store.position(id) * mi }
        return c * (1.0 / m)
    }

    /** Everything the frame weighs once gravity is fully on, newtons. */
    fun weight(): Double = frameNodes.sumOf { store.mass(it) } * STANDARD_GRAVITY

    companion object {
        const val BAYS_X = 4
        const val BAYS_Z = 3
        const val BAY = 6.0
        const val STOREYS = 10
        const val STOREY = 3.6
        /** kg per square metre of floor: a concrete slab on steel deck, finishes and fit-out
         * (about 6 kPa). */
        const val FLOOR_LOAD = 600.0
        /** The bases' mass - it doesn't matter; they're pinned or driven. */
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

        const val BUILDING_GROUP = "building"
        const val FRAME_GROUP = "frame"
        const val BASE_GROUP = "column bases"
    }
}
