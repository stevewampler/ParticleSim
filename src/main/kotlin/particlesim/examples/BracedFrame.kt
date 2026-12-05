package particlesim.examples

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.physics.MomentJoints
import particlesim.physics.Truss
import particlesim.surface.Triangle

/**
 * A steel-framed office block as a pin-jointed [Truss] (axial members only), built into [store]
 * and [groups] - the building of [Demolition] and [Earthquake]. Braced (below) by default; as a
 * moment frame ([Lateral.MOMENT]) it has no wall braces, and rigid beam-to-column joints
 * ([joints]) hold it up sideways instead.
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
    /** A wall brace's crush strain, if it differs from [crushStrain]: a buckled brace's end
     * connections fracture long before it has folded as short as a crushed column. */
    private val braceCrushStrain: Double? = crushStrain,
    val lateral: Lateral = Lateral.BRACED,
    /** Each storey's joints' stiffness and strength as a fraction of the usual (a moment frame's). */
    jointScale: (storey: Int) -> Double = { 1.0 },
) {
    /** What holds the frame up sideways: X-braced outside walls, or rigid beam-to-column joints
     * ([MomentJoints]) with no wall braces at all. */
    enum class Lateral { BRACED, MOMENT }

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
            crushStrain = if (part == Part.WALL_BRACE) braceCrushStrain else crushStrain,
        )
        partList += part
        storeyList += storey
    }

    init {
        for (level in 1..STOREYS) {
            val braceArea = wallBraceArea(level)
            // Columns up to this level.
            val columnArea = if (lateral == Lateral.MOMENT) MOMENT_COLUMN_AREA else COLUMN_AREA
            for (ix in 0..BAYS_X) for (iz in 0..BAYS_Z) member(node[ix][iz][level - 1], node[ix][iz][level], columnArea, Part.COLUMN, level)
            // This level's floor: beams both ways and a diagonal across each bay.
            for (ix in 0 until BAYS_X) for (iz in 0..BAYS_Z) member(node[ix][iz][level], node[ix + 1][iz][level], BEAM_AREA, Part.BEAM, level)
            for (ix in 0..BAYS_X) for (iz in 0 until BAYS_Z) member(node[ix][iz][level], node[ix][iz + 1][level], BEAM_AREA, Part.BEAM, level)
            for (ix in 0 until BAYS_X) for (iz in 0 until BAYS_Z) {
                if ((ix + iz) % 2 == 0) member(node[ix][iz][level], node[ix + 1][iz + 1][level], FLOOR_BRACE_AREA, Part.FLOOR_BRACE, level)
                else member(node[ix + 1][iz][level], node[ix][iz + 1][level], FLOOR_BRACE_AREA, Part.FLOOR_BRACE, level)
            }
            // X-braces in every bay of the four outside walls, over this storey (a braced frame).
            if (lateral == Lateral.MOMENT) continue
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

    /** A moment frame's joints: at every node, each column end held square to each beam there,
     * and each column base held square to the ground (to the lines toward its neighbouring bases)
     * - fixed bases. Null for a braced frame. */
    val joints: MomentJoints?
    /** Each joint's storey: the storey of its column. */
    val jointStoreys: List<Int>

    init {
        if (lateral == Lateral.MOMENT) {
            val list = ArrayList<MomentJoints.Joint>()
            val storeyOf = ArrayList<Int>()
            fun neighbours(ix: Int, iz: Int, level: Int) = listOfNotNull(
                if (ix > 0) node[ix - 1][iz][level] else null, if (ix < BAYS_X) node[ix + 1][iz][level] else null,
                if (iz > 0) node[ix][iz - 1][level] else null, if (iz < BAYS_Z) node[ix][iz + 1][level] else null,
            )
            for (ix in 0..BAYS_X) for (iz in 0..BAYS_Z) for (level in 0..STOREYS) {
                val n = node[ix][iz][level]
                // The columns ending here: (the column's far end, its storey).
                val columns = listOfNotNull(
                    if (level > 0) node[ix][iz][level - 1] to level else null,
                    if (level < STOREYS) node[ix][iz][level + 1] to level + 1 else null,
                )
                for ((far, storey) in columns) for (beamEnd in neighbours(ix, iz, level)) {
                    val scale = jointScale(storey)
                    val base = level == 0
                    list += MomentJoints.Joint(
                        far, n, beamEnd,
                        stiffness = (if (base) BASE_JOINT_STIFFNESS else JOINT_STIFFNESS) * scale,
                        plasticMoment = (if (base) COLUMN_PLASTIC_MOMENT else BEAM_PLASTIC_MOMENT) * scale,
                        fractureRotation = FRACTURE_ROTATION,
                    )
                    storeyOf += storey
                }
            }
            joints = MomentJoints(store, list, stiffnessDamping = stiffnessDamping, name = "moment joints")
            jointStoreys = storeyOf
        } else {
            joints = null
            jointStoreys = emptyList()
        }
    }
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

        /** A moment frame's beams: a W610 section (I 8×10⁻⁴ m⁴, plastic modulus 4.5×10⁻³ m³). A
         * beam-to-column joint's stiffness is the beam's `6 E I / L` (bent double, as in sway);
         * it yields at the beam's plastic moment. */
        const val BEAM_SECOND_MOMENT = 8e-4
        const val BEAM_PLASTIC_MODULUS = 4.5e-3
        const val JOINT_STIFFNESS = 6 * STEEL_YOUNGS_MODULUS * BEAM_SECOND_MOMENT / BAY
        const val BEAM_PLASTIC_MOMENT = YIELD_STRESS * BEAM_PLASTIC_MODULUS
        /** A column base: the column's `4 E I / h` (I 6×10⁻⁴ m⁴), yielding at its plastic moment
         * (plastic modulus 3.6×10⁻³ m³). */
        const val COLUMN_SECOND_MOMENT = 6e-4
        const val COLUMN_PLASTIC_MODULUS = 3.6e-3
        const val BASE_JOINT_STIFFNESS = 4 * STEEL_YOUNGS_MODULUS * COLUMN_SECOND_MOMENT / STOREY
        const val COLUMN_PLASTIC_MOMENT = YIELD_STRESS * COLUMN_PLASTIC_MODULUS
        /** m²: a moment frame's columns are heavier - with no wall braces sharing the load, and
         * sized so the beams yield before the columns do (strong column, weak beam). */
        const val MOMENT_COLUMN_AREA = 0.03
        /** Radians of plastic rotation a welded connection takes before it fractures. */
        const val FRACTURE_ROTATION = 0.03

        const val BUILDING_GROUP = "building"
        const val FRAME_GROUP = "frame"
        const val BASE_GROUP = "column bases"
    }
}
