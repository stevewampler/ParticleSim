package particlesim.examples

import particlesim.collision.CollisionSystem
import particlesim.collision.ParticleColliderRule
import particlesim.collision.ParticleCollisionRule
import particlesim.collision.ParticleCollisionSystem
import particlesim.collision.PlaneCollider
import particlesim.core.Groups
import particlesim.core.ParticleStore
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
 * The building is a [BracedFrame]: ten braced steel storeys with concrete floors, its column
 * bases pinned to the ground. It's elastic until the charges fire, and the truss's failure is
 * on from then, so it yields, buckles and tears as steel does.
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

    val store = ParticleStore()
    val groups = Groups()
    val frame = BracedFrame(store, groups, nodeRadius)
    val truss: Truss get() = frame.truss
    val members: List<Truss.Member> get() = frame.members
    val parts: List<BracedFrame.Part> get() = frame.parts
    val storeys: List<Int> get() = frame.storeys
    val baseNodes: List<Int> get() = frame.baseNodes
    val frameNodes: List<Int> get() = frame.frameNodes
    fun node(ix: Int, iz: Int, level: Int): Int = frame.node(ix, iz, level)

    val gravity = RampedGravity(listOf(FRAME_GROUP), groups, GRAVITY_RAMP)
    val forces: List<Force> = listOf(frame.truss, gravity)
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
        val vertical = { m: Int -> frame.parts[m] == BracedFrame.Part.COLUMN || frame.parts[m] == BracedFrame.Part.WALL_BRACE }
        fun onOutsideWall(m: Int): Boolean {
            val pa = store.position(frame.members[m].a); val pb = store.position(frame.members[m].b)
            fun outside(p: Vector3) = p.x < 0.1 || p.x > BracedFrame.BAYS_X * BracedFrame.BAY - 0.1 || p.z < 0.1 || p.z > BracedFrame.BAYS_Z * BracedFrame.BAY - 0.1
            return outside(pa) && outside(pb)
        }
        when (pattern) {
            // Bottom storey first; each storey's interior, then its outside walls.
            Pattern.IMPLODE -> chargedStoreys.sorted().flatMapIndexed { i, storey ->
                val members = frame.members.indices.filter { frame.storeys[it] == storey && vertical(it) }
                listOf(
                    FIRE_TIME + i * STOREY_DELAY to members.filterNot { onOutsideWall(it) },
                    FIRE_TIME + i * STOREY_DELAY + wallDelay to members.filter { onOutsideWall(it) },
                )
            }.sortedBy { it.first }
            Pattern.TOPPLE -> {
                // Everything in the ground storey touching the +x half, past the middle column line.
                val half = BracedFrame.BAYS_X * BracedFrame.BAY / 2
                listOf(FIRE_TIME to frame.members.indices.filter { m ->
                    frame.storeys[m] == 1 && vertical(m) &&
                        maxOf(store.position(frame.members[m].a).x, store.position(frame.members[m].b).x) > half + 0.1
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

    fun roofHeight(): Double = frame.roofHeight()
    fun centreOfMass(): Vector3 = frame.centreOfMass()
    fun weight(): Double = frame.weight()

    companion object {
        const val DT = 5e-4
        const val STOREYS = BracedFrame.STOREYS
        const val STOREY = BracedFrame.STOREY
        const val FLOOR_LOAD = BracedFrame.FLOOR_LOAD

        const val GRAVITY_RAMP = 2.0
        const val FIRE_TIME = 4.0
        /** Seconds between the interior and outside-wall charges when it implodes. */
        const val DELAY = 0.3
        /** Seconds between one charged storey and the next one up. */
        const val STOREY_DELAY = 0.15
        val CHARGED_STOREYS = listOf(1, 3, 5, 7)
        const val NODE_RADIUS = BracedFrame.NODE_RADIUS

        const val BUILDING_GROUP = BracedFrame.BUILDING_GROUP
        const val FRAME_GROUP = BracedFrame.FRAME_GROUP
        const val BASE_GROUP = BracedFrame.BASE_GROUP
    }
}
