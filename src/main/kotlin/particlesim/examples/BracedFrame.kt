package particlesim.examples

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.physics.BeamBending
import particlesim.physics.ColumnShear
import particlesim.physics.MomentJoints
import particlesim.physics.Truss
import particlesim.surface.Triangle

/**
 * A steel-framed office block as a pin-jointed [Truss] (axial members only), built into [store]
 * and [groups] - the building of [Demolition] and [Earthquake]. Braced (below) by default; as a
 * moment frame ([Lateral.MOMENT], or in reinforced concrete [Lateral.CONCRETE]) it has no wall
 * braces, and rigid beam-to-column joints ([joints]) hold it up sideways instead. A moment
 * frame's columns are each two pieces with a node at mid-height ([columnNodes]) that bend there
 * ([bending]), so a column bends - and can buckle - between floors, not only at its ends.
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
    /**
     * Whether each floor beam bends: two pieces through a node at mid-span ([beamNodes]) that carries
     * [BEAM_SLAB_SHARE] of the slab (taken from the corners, so the total doesn't change), bending
     * there ([bending]) as a simply supported span, hinging at the beam's plastic moment and
     * fracturing past [beamFractureRotation]. Steel only.
     */
    val bentBeams: Boolean = false,
    beamFractureRotation: Double = BEAM_FRACTURE_ROTATION,
    /**
     * Whether a braced frame's columns bend between floors as a moment frame's do ([columnNodes]),
     * hinging at the column's plastic moment and fracturing past [columnFractureRotation].
     */
    val bentColumns: Boolean = false,
    private val columnFractureRotation: Double = BEAM_FRACTURE_ROTATION,
) {
    /** What holds the frame up sideways: X-braced outside walls, or rigid beam-to-column joints
     * ([MomentJoints]) with no wall braces at all - in steel, or in reinforced concrete. */
    enum class Lateral { BRACED, MOMENT, CONCRETE, OLD_CONCRETE }

    /** Whether joints, not braces, hold it up sideways. */
    val isMomentFrame: Boolean get() = lateral != Lateral.BRACED
    private val concrete = lateral == Lateral.CONCRETE || lateral == Lateral.OLD_CONCRETE
    private val floorLoad = if (concrete) CONCRETE_FLOOR_LOAD else FLOOR_LOAD
    /** What each column's mid-height node weighs: a steel frame's is the floors' mass shifted onto
     * it (so the total doesn't change), a concrete frame's the column's own concrete. */
    private val columnPieceMass = when (lateral) { Lateral.BRACED -> if (bentColumns) BRACED_COLUMN_NODE_MASS else 0.0; Lateral.MOMENT -> STEEL_COLUMN_NODE_MASS; Lateral.CONCRETE, Lateral.OLD_CONCRETE -> CONCRETE_COLUMN_MASS }
    /** Whether the steel columns' mid-height nodes take their mass from the floors. */
    private val steelColumnNodes = lateral == Lateral.MOMENT || (lateral == Lateral.BRACED && bentColumns)

    /** What each member is, for drawing. */
    enum class Part { COLUMN, BEAM, FLOOR_BRACE, WALL_BRACE }

    /** Node `[ix][iz][level]`, level 0 at the ground. */
    private val node = Array(BAYS_X + 1) { ix ->
        Array(BAYS_Z + 1) { iz ->
            IntArray(STOREYS + 1) { level ->
                val tributaryX = if (ix == 0 || ix == BAYS_X) BAY / 2 else BAY
                val tributaryZ = if (iz == 0 || iz == BAYS_Z) BAY / 2 else BAY
                // A steel moment frame's column nodes take their mass from the floors: half of each
                // column's from either end, the ground storey's all from level 1 (not the base).
                val shifted = if (!steelColumnNodes) 0.0 else when (level) {
                    0 -> 0.0
                    1 -> columnPieceMass * 1.5
                    STOREYS -> columnPieceMass * 0.5
                    else -> columnPieceMass
                }
                val share = if (bentBeams) 1 - BEAM_SLAB_SHARE else 1.0
                val mass = if (level == 0) BASE_NODE_MASS else floorLoad * tributaryX * tributaryZ * share - shifted
                store.create(
                    position = Vector3(ix * BAY, level * STOREY, iz * BAY),
                    mass = ScalarExpr.of(mass),
                    radius = ScalarExpr.of(nodeRadius),
                )
            }
        }
    }

    fun node(ix: Int, iz: Int, level: Int): Int = node[ix][iz][level]

    /** A moment frame's (or [bentColumns]') column nodes, `[ix][iz][storey - 1]`, at mid-height. */
    private val mid: Array<Array<IntArray>>? = if (!isMomentFrame && !bentColumns) null else Array(BAYS_X + 1) { ix ->
        Array(BAYS_Z + 1) { iz ->
            IntArray(STOREYS) { s ->
                store.create(
                    position = Vector3(ix * BAY, (s + 0.5) * STOREY, iz * BAY),
                    mass = ScalarExpr.of(columnPieceMass),
                    radius = ScalarExpr.of(nodeRadius),
                )
            }
        }
    }

    /** A moment frame's column nodes, at each column's mid-height (none for a braced frame). */
    val columnNodes: List<Int> = mid?.let { m -> (0..BAYS_X).flatMap { ix -> (0..BAYS_Z).flatMap { iz -> m[ix][iz].toList() } } } ?: emptyList()

    /** The column node half-way up [storey] at (ix, iz), or null for a braced frame. */
    fun columnNode(ix: Int, iz: Int, storey: Int): Int? = mid?.get(ix)?.get(iz)?.get(storey - 1)

    /** Each floor beam's mid-span node by its two ends (either order), if [bentBeams]. */
    private val beamMid = HashMap<Pair<Int, Int>, Int>()

    /** The beams' mid-span nodes (none unless [bentBeams]), in the [BEAM_NODE_GROUP]. */
    val beamNodes: List<Int> = if (!bentBeams) emptyList() else {
        require(!concrete) { "bent beams are steel" }
        val list = ArrayList<Int>()
        fun make(a: Int, b: Int, bays: Int) {
            val id = store.create(
                position = (store.position(a) + store.position(b)) * 0.5,
                mass = ScalarExpr.of(floorLoad * BAY * BAY * BEAM_SLAB_SHARE / 4 * bays),
                radius = ScalarExpr.of(nodeRadius),
            )
            beamMid[a to b] = id; beamMid[b to a] = id
            list += id
        }
        for (level in 1..STOREYS) {
            for (ix in 0 until BAYS_X) for (iz in 0..BAYS_Z) make(node[ix][iz][level], node[ix + 1][iz][level], if (iz == 0 || iz == BAYS_Z) 1 else 2)
            for (ix in 0..BAYS_X) for (iz in 0 until BAYS_Z) make(node[ix][iz][level], node[ix][iz + 1][level], if (ix == 0 || ix == BAYS_X) 1 else 2)
        }
        list
    }

    val baseNodes: List<Int> = (0..BAYS_X).flatMap { ix -> (0..BAYS_Z).map { iz -> node[ix][iz][0] } }
    val frameNodes: List<Int> = (0..BAYS_X).flatMap { ix -> (0..BAYS_Z).flatMap { iz -> (1..STOREYS).map { node[ix][iz][it] } } }
    val roofNodes: List<Int> = (0..BAYS_X).flatMap { ix -> (0..BAYS_Z).map { iz -> node[ix][iz][STOREYS] } }

    init {
        baseNodes.forEach { groups.add(BASE_GROUP, it); groups.add(BUILDING_GROUP, it) }
        frameNodes.forEach { groups.add(FRAME_GROUP, it); groups.add(BUILDING_GROUP, it) }
        columnNodes.forEach { groups.add(FRAME_GROUP, it); groups.add(BUILDING_GROUP, it) }
        // Not in the frame group: a beam's middle lies on the edge of the slabs it carries, so it
        // mustn't meet them.
        beamNodes.forEach { groups.add(BEAM_NODE_GROUP, it); groups.add(BUILDING_GROUP, it) }
    }

    private val memberList = ArrayList<Truss.Member>()
    private val partList = ArrayList<Part>()
    /** Each member's storey (1 = the ground storey; floor members belong to the storey below them). */
    private val storeyList = ArrayList<Int>()
    /** Each member's index by its two ends (either order). */
    private val memberIndex = HashMap<Pair<Int, Int>, Int>()

    private fun member(a: Int, b: Int, area: Double, part: Part, storey: Int, bucklingLength: Double? = null) {
        memberIndex[a to b] = memberList.size; memberIndex[b to a] = memberList.size
        val length = bucklingLength ?: (store.position(b) - store.position(a)).length()
        memberList += if (concrete && (part == Part.COLUMN || part == Part.BEAM)) Truss.Member(
            // Reinforced concrete: the bars carry tension, the concrete (and bars) compression,
            // crushing past it; stresses here are over the gross section.
            a, b, area, CONCRETE_YOUNGS_MODULUS,
            yieldStress = REBAR_RATIO * REBAR_YIELD_STRESS,
            bucklingStress = 0.85 * CONCRETE_STRENGTH * (1 - REBAR_RATIO) + REBAR_RATIO * REBAR_YIELD_STRESS,
            ruptureStrain = REBAR_RUPTURE_STRAIN,
            crushStrain = CONCRETE_CRUSH_STRAIN,
        ) else Truss.Member(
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
            // Columns up to this level (a moment frame's in two pieces, through its column node).
            val columnArea = when (lateral) { Lateral.BRACED -> COLUMN_AREA; Lateral.MOMENT -> MOMENT_COLUMN_AREA; Lateral.CONCRETE, Lateral.OLD_CONCRETE -> CONCRETE_COLUMN_AREA }
            for (ix in 0..BAYS_X) for (iz in 0..BAYS_Z) {
                val m = columnNode(ix, iz, level)
                if (m == null) member(node[ix][iz][level - 1], node[ix][iz][level], columnArea, Part.COLUMN, level)
                else {
                    // A braced frame's bent columns buckle (Rankine) as the whole column would.
                    val buckling = if (isMomentFrame) null else STOREY
                    member(node[ix][iz][level - 1], m, columnArea, Part.COLUMN, level, buckling)
                    member(m, node[ix][iz][level], columnArea, Part.COLUMN, level, buckling)
                }
            }
            // This level's floor: beams both ways and a diagonal across each bay.
            val beamArea = if (concrete) CONCRETE_BEAM_AREA else BEAM_AREA
            // A bent beam is two pieces through its middle, buckling as the whole beam would.
            fun beam(a: Int, b: Int) {
                val m = beamMid[a to b]
                if (m == null) member(a, b, beamArea, Part.BEAM, level)
                else { member(a, m, beamArea, Part.BEAM, level, bucklingLength = BAY); member(m, b, beamArea, Part.BEAM, level, bucklingLength = BAY) }
            }
            for (ix in 0 until BAYS_X) for (iz in 0..BAYS_Z) beam(node[ix][iz][level], node[ix + 1][iz][level])
            for (ix in 0..BAYS_X) for (iz in 0 until BAYS_Z) beam(node[ix][iz][level], node[ix][iz + 1][level])
            for (ix in 0 until BAYS_X) for (iz in 0 until BAYS_Z) {
                if ((ix + iz) % 2 == 0) member(node[ix][iz][level], node[ix + 1][iz + 1][level], FLOOR_BRACE_AREA, Part.FLOOR_BRACE, level)
                else member(node[ix + 1][iz][level], node[ix][iz + 1][level], FLOOR_BRACE_AREA, Part.FLOOR_BRACE, level)
            }
            // X-braces in every bay of the four outside walls, over this storey (a braced frame).
            if (isMomentFrame) continue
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

    val truss = Truss(store, memberList, stiffnessDamping = stiffnessDamping, name = if (concrete) "frame" else "steel")
    val members: List<Truss.Member> = memberList

    /** A moment frame's joints: at every node, each column end held square to each beam there,
     * and each column base held square to the ground (to the lines toward its neighbouring bases)
     * - fixed bases. Null for a braced frame. */
    val joints: MomentJoints?
    /** Each joint's storey: the storey of its column. */
    val jointStoreys: List<Int>

    init {
        if (isMomentFrame) {
            val list = ArrayList<MomentJoints.Joint>()
            val storeyOf = ArrayList<Int>()
            fun neighbours(ix: Int, iz: Int, level: Int) = listOfNotNull(
                if (ix > 0) node[ix - 1][iz][level] else null, if (ix < BAYS_X) node[ix + 1][iz][level] else null,
                if (iz > 0) node[ix][iz - 1][level] else null, if (iz < BAYS_Z) node[ix][iz + 1][level] else null,
            )
            for (ix in 0..BAYS_X) for (iz in 0..BAYS_Z) for (level in 0..STOREYS) {
                val n = node[ix][iz][level]
                // The column pieces ending here: (the piece's far end - the column node - and its storey).
                val columns = listOfNotNull(
                    if (level > 0) columnNode(ix, iz, level)!! to level else null,
                    if (level < STOREYS) columnNode(ix, iz, level + 1)!! to level + 1 else null,
                )
                for ((far, storey) in columns) for (beamEnd in neighbours(ix, iz, level)) {
                    val scale = jointScale(storey)
                    val base = level == 0
                    list += MomentJoints.Joint(
                        far, n, beamEnd,
                        stiffness = (if (base) (if (concrete) CONCRETE_BASE_JOINT_STIFFNESS else BASE_JOINT_STIFFNESS)
                        else (if (concrete) CONCRETE_JOINT_STIFFNESS else JOINT_STIFFNESS)) * scale,
                        plasticMoment = (if (base) (if (concrete) CONCRETE_COLUMN_PLASTIC_MOMENT else COLUMN_PLASTIC_MOMENT)
                        else (if (concrete) CONCRETE_BEAM_PLASTIC_MOMENT else BEAM_PLASTIC_MOMENT)) * scale,
                        fractureRotation = if (concrete) CONCRETE_FRACTURE_ROTATION else FRACTURE_ROTATION,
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

    /** Each bend's storey. */
    val bendStoreys: List<Int>
    /** Each bend's two pieces (member indices). */
    val bendPieces: List<Pair<Int, Int>>

    /** A moment frame's columns bending at their mid-height nodes, scaled storey by storey as the
     * joints are, then (if [bentBeams]) the floor beams at mid-span; null if nothing bends. */
    val bending: BeamBending?

    init {
        val list = ArrayList<BeamBending.Bend>()
        val storeyOf = ArrayList<Int>()
        val pieces = ArrayList<Pair<Int, Int>>()
        mid?.let { m ->
            val ei = if (concrete) CONCRETE_YOUNGS_MODULUS * CONCRETE_COLUMN_SECOND_MOMENT
            else STEEL_YOUNGS_MODULUS * if (isMomentFrame) MOMENT_COLUMN_SECOND_MOMENT else COLUMN_SECOND_MOMENT
            val mp = if (concrete) CONCRETE_COLUMN_PLASTIC_MOMENT else if (isMomentFrame) MOMENT_COLUMN_PLASTIC_MOMENT else COLUMN_PLASTIC_MOMENT
            val fracture = if (isMomentFrame) null else columnFractureRotation
            for (ix in 0..BAYS_X) for (iz in 0..BAYS_Z) for (storey in 1..STOREYS) {
                val scale = jointScale(storey)
                val a = node[ix][iz][storey - 1]; val c = m[ix][iz][storey - 1]; val b = node[ix][iz][storey]
                list += BeamBending.Bend.of(a, c, b, ei * scale, STOREY / 2, mp * scale, fracture)
                storeyOf += storey
                pieces += memberIndex.getValue(a to c) to memberIndex.getValue(c to b)
            }
        }
        if (bentBeams) for (level in 1..STOREYS) {
            fun beam(a: Int, b: Int) {
                val c = beamMid.getValue(a to b)
                list += BeamBending.Bend.simplySupportedMiddle(a, c, b, STEEL_YOUNGS_MODULUS * BEAM_SECOND_MOMENT, BAY / 2, BEAM_PLASTIC_MOMENT, beamFractureRotation)
                storeyOf += level
                pieces += memberIndex.getValue(a to c) to memberIndex.getValue(c to b)
            }
            for (ix in 0 until BAYS_X) for (iz in 0..BAYS_Z) beam(node[ix][iz][level], node[ix + 1][iz][level])
            for (ix in 0..BAYS_X) for (iz in 0 until BAYS_Z) beam(node[ix][iz][level], node[ix][iz + 1][level])
        }
        bending = if (list.isEmpty()) null else BeamBending(store, list, stiffnessDamping = stiffnessDamping, name = if (bentBeams || bentColumns) "bending" else "column bending")
        bendStoreys = storeyOf
        bendPieces = pieces
    }
    /**
     * A concrete frame's columns failing in shear, then losing their load ([ColumnShear]): each
     * column of each storey, its joints at both ends and its bend. ACI 318's strength with the
     * frame's ties - a modern frame's close hoops ([MODERN_TIES]: stronger in shear than in bending,
     * so it never fails this way) or a 1960s frame's ties ([OLD_TIES]: weaker, so it does); after
     * shear failure, Elwood and Moehle's drift for its axial load. Null for steel.
     */
    val columnShear: ColumnShear? = if (!concrete) null else {
        val ties = if (lateral == Lateral.OLD_CONCRETE) OLD_TIES else MODERN_TIES
        val strength = ColumnShear.aciShearStrength(CONCRETE_STRENGTH, CONCRETE_COLUMN_WIDTH, CONCRETE_COLUMN_WIDTH, CONCRETE_COLUMN_EFFECTIVE_DEPTH, ties.area, ties.yieldStress, ties.spacing)
        val drift = ColumnShear.elwoodMoehleDrift(ties.area, ties.yieldStress, CONCRETE_COLUMN_CORE, ties.spacing)
        val m = mid!!
        val j = joints!!.joints
        val list = ArrayList<ColumnShear.Column>()
        var bend = 0
        for (ix in 0..BAYS_X) for (iz in 0..BAYS_Z) for (storey in 1..STOREYS) {
            val bottom = node[ix][iz][storey - 1]; val c = m[ix][iz][storey - 1]; val top = node[ix][iz][storey]
            list += ColumnShear.Column(
                bottom, c, top,
                bottomJoints = j.indices.filter { j[it].a == c && j[it].node == bottom },
                topJoints = j.indices.filter { j[it].a == c && j[it].node == top },
                bend = bend++,
                lower = memberIndex.getValue(bottom to c), upper = memberIndex.getValue(c to top),
                shearStrength = strength, axialFailureDrift = drift, plasticMoment = CONCRETE_COLUMN_PLASTIC_MOMENT,
            )
        }
        ColumnShear(truss, joints, bending!!, list)
    }
    /** Each [columnShear] column's storey. */
    val shearStoreys: List<Int> = if (columnShear == null) emptyList() else (0..BAYS_X).flatMap { (0..BAYS_Z).flatMap { (1..STOREYS).toList() } }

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
                // Its beams: whole, or each beam's two pieces.
                val edges = listOf(a to b, b to c, c to d, d to a).flatMap { (p, q) ->
                    val m = beamMid[p to q]
                    if (m == null) listOf(memberIndex.getValue(p to q)) else listOf(memberIndex.getValue(p to m), memberIndex.getValue(m to q))
                }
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
        for (id in frameNodes + columnNodes + beamNodes) { val mi = store.mass(id); m += mi; c += store.position(id) * mi }
        return c * (1.0 / m)
    }

    /** Everything the frame weighs once gravity is fully on, newtons. */
    fun weight(): Double = (frameNodes + columnNodes + beamNodes).sumOf { store.mass(it) } * STANDARD_GRAVITY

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
        /** A moment frame's columns, bending between floors: twice the braced frame's section, as
         * their area is (I 1.2×10⁻³ m⁴, plastic modulus 7.2×10⁻³ m³). */
        const val MOMENT_COLUMN_SECOND_MOMENT = 2 * COLUMN_SECOND_MOMENT
        const val MOMENT_COLUMN_PLASTIC_MOMENT = YIELD_STRESS * 2 * COLUMN_PLASTIC_MODULUS
        /**
         * kg at each steel column's mid-height node, taken from the floors so the total doesn't
         * change. The column's own steel is about 850 kg a storey; this is more so the node's
         * axial vibration on its two stiff pieces stays well inside the 0.5 ms step's stability.
         */
        const val STEEL_COLUMN_NODE_MASS = 2000.0
        /** kg at a braced frame's bent column's mid-height node ([bentColumns]): its own steel
         * (850 kg) and a little - the least that keeps it stable at the 0.5 ms step, since with the
         * slab half on the beams' middles a corner's floor node has only 2.7 t to give. */
        const val BRACED_COLUMN_NODE_MASS = 1000.0

        /**
         * Reinforced concrete (the `CONCRETE` frame), typical design values:
         * - concrete f'c 30 MPa; E = 4700 √f'c MPa (ACI 318-19 §19.2.2.1) = 25.7 GPa;
         * - sized as a ten-storey special moment frame in a high-seismic zone would be: columns
         *   700 × 700 mm with 2% Grade 60 bars (fy 420 MPa), beams 500 × 800 mm with 1.5% top and
         *   bottom (with 400 × 700 mm beams, 1%, it was four times weaker for its mass than the
         *   steel frame and came down at 0.6 g);
         * - cracked stiffness (ACI 318-19 Table 6.6.3.1.1): columns 0.70 Ig, beams 0.35 Ig;
         * - in compression the section carries 0.85 f'c on the concrete plus the bars (ACI's
         *   squash load), falling away once crushed; in tension the bars alone, rupturing at 5%;
         * - plastic moments from the bars, about As fy × 0.9 d: beams 1.55 MN·m, columns 2.5 MN·m
         *   (raised a little by their axial load) - strong column, weak beam;
         * - plastic hinges lose their strength at 0.05 rad (ASCE 41-17 Table 10-7, conforming
         *   beams, "b");
         * - a heavier floor: a 200 mm slab, finishes, partitions and the beams, 800 kg/m²; each
         *   column's own concrete (0.49 m² × 3.6 m × 2400 kg/m³) at its mid-height node.
         * Floor diagonals stay steel: the slab's in-plane stiffness, as in the other frames.
         */
        const val CONCRETE_STRENGTH = 30e6
        val CONCRETE_YOUNGS_MODULUS = 4700e6 * kotlin.math.sqrt(CONCRETE_STRENGTH / 1e6)
        const val REBAR_YIELD_STRESS = 420e6
        const val REBAR_RATIO = 0.02
        const val REBAR_RUPTURE_STRAIN = 0.05
        /** A concrete member shortened this much has crushed through its core and tears. */
        const val CONCRETE_CRUSH_STRAIN = 0.02
        const val CONCRETE_COLUMN_AREA = 0.49
        const val CONCRETE_BEAM_AREA = 0.40
        const val CONCRETE_COLUMN_SECOND_MOMENT = 0.70 * 0.7 * 0.7 * 0.7 * 0.7 / 12
        const val CONCRETE_BEAM_SECOND_MOMENT = 0.35 * 0.5 * 0.8 * 0.8 * 0.8 / 12
        val CONCRETE_JOINT_STIFFNESS = 6 * CONCRETE_YOUNGS_MODULUS * CONCRETE_BEAM_SECOND_MOMENT / BAY
        val CONCRETE_BASE_JOINT_STIFFNESS = 4 * CONCRETE_YOUNGS_MODULUS * CONCRETE_COLUMN_SECOND_MOMENT / STOREY
        /** N·m: 0.015 × 500 × 740 mm of bars at 420 MPa, lever arm 0.9 × 740 mm. */
        const val CONCRETE_BEAM_PLASTIC_MOMENT = 0.015 * 0.5 * 0.74 * REBAR_YIELD_STRESS * 0.9 * 0.74
        const val CONCRETE_COLUMN_PLASTIC_MOMENT = 2.5e6
        const val CONCRETE_FRACTURE_ROTATION = 0.05
        const val CONCRETE_FLOOR_LOAD = 800.0
        /** m: the concrete columns' side, their depth to the far bars, and their core (to the ties' centres). */
        const val CONCRETE_COLUMN_WIDTH = 0.7
        const val CONCRETE_COLUMN_EFFECTIVE_DEPTH = 0.64
        const val CONCRETE_COLUMN_CORE = 0.6

        /** A column's ties: each set's legs' area across a crack (m²), their yield stress, and their spacing (m). */
        data class Ties(val area: Double, val yieldStress: Double, val spacing: Double)
        /**
         * A special moment frame's hoops (ACI 318-19 §18.7.5): four legs of 13 mm bar, Grade 60,
         * every 100 mm - Vs 1.39 MN; with Vc, about 2 MN at the ground storey, against the 1.4 MN
         * its bending can drive (2 Mₚ / h).
         */
        val MODERN_TIES = Ties(4 * 129e-6, 420e6, 0.1)
        /**
         * A 1960s frame's ties, sized for gravity alone: two legs of 10 mm bar, Grade 40 (280 MPa),
         * every 300 mm (ACI 318-63's limit, the column's 16 bar diameters) - Vs 85 kN; with Vc,
         * about 0.7 MN, half what bending drives, so it fails in shear before it hinges. The
         * sections and bars are otherwise the modern frame's.
         */
        val OLD_TIES = Ties(2 * 71e-6, 280e6, 0.3)
        const val CONCRETE_COLUMN_MASS = CONCRETE_COLUMN_AREA * STOREY * 2400.0

        /** The share of each bay's slab a bent beam's mid-span node carries ([bentBeams]) - a
         * quarter of it to each of the bay's four beams. */
        const val BEAM_SLAB_SHARE = 0.5
        /** Radians a bent member's hinge ([bentBeams], [bentColumns]) turns before it breaks there -
         * the rotation the demolition's earlier beam-break energy assumed. At 0.1 or 0.2 rad
         * floors hardly broke (an imploded pile in 6-9 pieces, its roof near 11 m). */
        const val BEAM_FRACTURE_ROTATION = 0.05

        const val BUILDING_GROUP = "building"
        const val BEAM_NODE_GROUP = "beam middles"
        const val FRAME_GROUP = "frame"
        const val BASE_GROUP = "column bases"
    }
}
