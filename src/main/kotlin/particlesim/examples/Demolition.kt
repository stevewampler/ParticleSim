package particlesim.examples

import particlesim.collision.CollisionSystem
import particlesim.collision.ParticleColliderRule
import particlesim.collision.ParticleCollisionRule
import particlesim.collision.ParticleCollisionSystem
import particlesim.collision.PlaneCollider
import particlesim.collision.SegmentCollisionRule
import particlesim.collision.SegmentCollisionSystem
import particlesim.collision.SurfaceCollisionRule
import particlesim.collision.SurfaceCollisionSystem
import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.core.VectorExpr
import particlesim.lifecycle.CountingRandom
import particlesim.lifecycle.CustomEmitter
import particlesim.lifecycle.DestructionSystem
import particlesim.lifecycle.Emitter
import particlesim.physics.Constraint
import particlesim.physics.CurlNoiseTurbulence
import particlesim.physics.Drag
import particlesim.physics.FieldValue
import particlesim.physics.FixedPosition
import particlesim.physics.Force
import particlesim.physics.Integrator
import particlesim.physics.Truss
import particlesim.physics.UniformGravity
import particlesim.surface.Surface
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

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
 * and with the floors: each intact bay of slab ([BracedFrame.bays]) is a collision surface for
 * the nodes not holding it up, so a node can't fall through the middle of a bay below. A buckled
 * member keeps a third of its strength ([Truss.BUCKLED_RESIDUAL]) and tears once it has folded
 * [CRUSH_STRAIN] shorter, so the crushed storeys come apart and the pile breaks into pieces. Its
 * beams and columns bend between their ends ([BracedFrame.bentBeams], [BracedFrame.bentColumns]):
 * half of each slab rides on its beams' middles, and a member whose hinge has turned
 * [BracedFrame.BEAM_FRACTURE_ROTATION] breaks there - floors hit from above, columns landing on
 * their side. A bay whose beams or diagonal have torn breaks: it stops colliding, stops being drawn, and drops
 * concrete debris.
 *
 * Dust and debris come from [rubble], with its own random sub-stream (§11, §14.4): a cloud of
 * dust from each charge, a puff where each member tears, more where a bay of slab breaks or a
 * node hits the ground hard; chunks of concrete where a slab breaks, falling onto the floors
 * below and the ground. The dust drifts in still air, rising slowly, torn about by eddies
 * ([dustEddies]), and settles out over [DUST_MIN_LIFE]-[DUST_MAX_LIFE] s.
 */
class Demolition(
    val pattern: Pattern = Pattern.IMPLODE,
    val chargedStoreys: List<Int> = CHARGED_STOREYS,
    private val nodeRadius: Double = NODE_RADIUS,
    val wallDelay: Double = DELAY,
    private val integrator: Integrator = Integrator(),
    /** Whether the floor beams bend, hinge and break at mid-span ([BracedFrame.bentBeams]). */
    bentBeams: Boolean = true,
    beamFractureRotation: Double = BracedFrame.BEAM_FRACTURE_ROTATION,
    /** Whether the columns bend, hinge and break between floors ([BracedFrame.bentColumns]). */
    bentColumns: Boolean = bentBeams,
    columnFractureRotation: Double = beamFractureRotation,
    /** Whether a beam also snaps when its end is jolted past [BEAM_BREAK_SPEED]. */
    val joltBreaks: Boolean = !bentBeams,
) {
    enum class Pattern { IMPLODE, TOPPLE }

    val store = ParticleStore()
    val groups = Groups()
    val frame = BracedFrame(store, groups, nodeRadius, crushStrain = CRUSH_STRAIN, braceCrushStrain = BRACE_CRUSH_STRAIN, bentBeams = bentBeams, beamFractureRotation = beamFractureRotation,
        bentColumns = bentColumns, columnFractureRotation = columnFractureRotation)
    val truss: Truss get() = frame.truss
    val members: List<Truss.Member> get() = frame.members
    val parts: List<BracedFrame.Part> get() = frame.parts
    val storeys: List<Int> get() = frame.storeys
    val baseNodes: List<Int> get() = frame.baseNodes
    val frameNodes: List<Int> get() = frame.frameNodes
    fun node(ix: Int, iz: Int, level: Int): Int = frame.node(ix, iz, level)

    val gravity = RampedGravity(listOf(FRAME_GROUP, BEAM_NODE_GROUP), groups, GRAVITY_RAMP)
    val debrisGravity = UniformGravity(DEBRIS_GROUP, Vector3(0.0, -STANDARD_GRAVITY, 0.0), name = "debris gravity")
    val dustAir = Drag(DUST_GROUP, coefficient = DUST_DRAG, name = "still air", air = Vector3(0.0, DUST_RISE_SPEED, 0.0))
    val dustEddies = CurlNoiseTurbulence(DUST_GROUP, DUST_TURBULENCE, DUST_EDDY_SIZE, DUST_EDDY_TIME, DUST_DRAG, name = "dust eddies")
    val forces: List<Force> = listOfNotNull(frame.truss, frame.bending, gravity, debrisGravity, dustAir, dustEddies)
    val constraints: List<Constraint> = listOf(FixedPosition.atCurrentPositions(BASE_GROUP, store, groups, name = "column bases"))

    val ground = PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(0.0, 1.0, 0.0), name = "ground")
    private val groundCollisions = CollisionSystem(listOf(
        ParticleColliderRule(FRAME_GROUP, ground, restitution = 0.0, staticFriction = 0.6, kineticFriction = 0.5),
        ParticleColliderRule(BEAM_NODE_GROUP, ground, restitution = 0.0, staticFriction = 0.6, kineticFriction = 0.5),
        ParticleColliderRule(DEBRIS_GROUP, ground, restitution = 0.2, staticFriction = 0.6, kineticFriction = 0.5),
        ParticleColliderRule(DUST_GROUP, ground, restitution = 0.0),
    ))
    private val destruction = DestructionSystem()

    /** The floors' collision surface, rebuilt whenever a bay breaks. */
    private var floorCollisions = floors()
    private var intactBays = frame.bays.size

    private fun floors(): SurfaceCollisionSystem {
        val surface = Surface(frame.bays.filter { frame.isIntact(it) }.flatMap { it.triangles }, name = "floors")
        return SurfaceCollisionSystem(listOf(
            SurfaceCollisionRule(FRAME_GROUP, surface, restitution = 0.0, staticFriction = 0.5, kineticFriction = 0.4, skipOwnTriangles = true),
            SurfaceCollisionRule(FREED_BEAM_GROUP, surface, restitution = 0.0, staticFriction = 0.5, kineticFriction = 0.4),
            SurfaceCollisionRule(DEBRIS_GROUP, surface, restitution = 0.2, staticFriction = 0.6, kineticFriction = 0.5),
            SurfaceCollisionRule(DUST_GROUP, surface, restitution = 0.0),
        ))
    }

    /** Debris against the frame's standing members (its nodes are spheres in [nodeHits]). */
    val memberHits = SegmentCollisionSystem(
        frame.members.map { it.a to it.b }, MEMBER_RADIUS,
        listOf(SegmentCollisionRule(DEBRIS_GROUP, restitution = 0.2, friction = 0.5)),
        active = { !truss.isTorn(it) },
    )

    val rubble = Rubble(SEED)
    private val wasTorn = BooleanArray(frame.members.size)
    private val bayBroken = BooleanArray(frame.bays.size)
    private val nodeCollisions = ParticleCollisionSystem(listOf(
        ParticleCollisionRule(groupA = BUILDING_GROUP, restitution = 0.0, staticFriction = 0.5, kineticFriction = 0.4),
    ))
    /** Debris against the frame's nodes. */
    private val nodeHits = ParticleCollisionSystem(listOf(
        ParticleCollisionRule(groupA = DEBRIS_GROUP, groupB = BUILDING_GROUP, restitution = 0.2, staticFriction = 0.6, kineticFriction = 0.5),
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
        val charged = ArrayList<Int>()
        while (nextCharge < charges.size && t >= charges[nextCharge].first) {
            charges[nextCharge].second.forEach { truss.cut(it); charged += it }
            truss.failure = true
            frame.bending?.failure = true
            nextCharge++
        }
        integrator.step(store, groups, forces, constraints, t, dt)
        if (!fired) return
        val now = t + dt
        // The nodes about to hit the ground hard, before the ground stops them.
        val impacts = frameNodes.filter { store.position(it).y < nodeRadius && store.velocity(it).y < -IMPACT_SPEED }
        groundCollisions.resolve(store, groups, now, dt)
        nodeCollisions.resolve(store, groups, constraints)
        nodeHits.resolve(store, groups, constraints)
        floorCollisions.resolve(store, groups, now, dt)
        memberHits.resolve(store, groups)
        destruction.resolve(store, groups, forces, now, dt)
        // A beam whose end was stopped short over the last [JOLT_WINDOW] s (by a collision or the
        // column under it - anything but gravity): the slab it carries keeps going, and if that
        // slab's kinetic energy relative to the end is more than the beam can absorb bending, it
        // breaks (in member order).
        val slot = joltStep % JOLT_STEPS
        val warm = joltStep >= JOLT_STEPS
        for ((k, id) in frameNodes.withIndex()) {
            val v = store.velocity(id)
            val i = k * JOLT_STEPS + slot
            if (warm) {
                val dx = v.x - pastVx[i]; val dy = v.y - pastVy[i] + STANDARD_GRAVITY * JOLT_STEPS * dt; val dz = v.z - pastVz[i]
                jolt[k] = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
            }
            pastVx[i] = v.x; pastVy[i] = v.y; pastVz[i] = v.z
        }
        joltStep++
        // A beam whose mid-span hinge has turned past its fracture rotation breaks there; a bend one
        // of whose pieces has torn carries nothing more (in bend order).
        frame.bending?.let { bending ->
            for ((i, pieces) in frame.bendPieces.withIndex()) {
                if (bending.isFractured(i) && !bendHandled[i]) {
                    bendHandled[i] = true
                    truss.cut(pieces.first); truss.cut(pieces.second)
                    if (parts[pieces.first] == BracedFrame.Part.BEAM) snapped++ else columnsBroken++
                } else if (!bending.isReleased(i) && (truss.isTorn(pieces.first) || truss.isTorn(pieces.second))) bending.release(i)
                // A broken beam's middle - with the slab it carried, whose bays have broken - lands on
                // the floors below like any other node.
                val mid = bending.bends[i].mid
                if (bending.isReleased(i) && parts[pieces.first] == BracedFrame.Part.BEAM && !midFreed[i]) { midFreed[i] = true; groups.add(FREED_BEAM_GROUP, mid) }
            }
        }
        if (joltBreaks) for (m in beams) if (!truss.isTorn(m)) {
            val a = slotOfNode[members[m].a]; val b = slotOfNode[members[m].b]
            val worst = maxOf(if (a != null) jolt[a] else 0.0, if (b != null) jolt[b] else 0.0)
            if (worst > BEAM_BREAK_SPEED) { truss.cut(m); snapped++ }
        }
        // What tore and broke this step, in member and bay order (the truss tears members on its
        // chunk threads; reading the flags after the step keeps the spawning in one fixed order).
        val torn = ArrayList<Int>()
        for (m in wasTorn.indices) if (!wasTorn[m] && truss.isTorn(m)) { wasTorn[m] = true; torn += m }
        val broken = ArrayList<BracedFrame.Bay>()
        for ((i, bay) in frame.bays.withIndex()) if (!bayBroken[i] && !frame.isIntact(bay)) { bayBroken[i] = true; broken += bay }
        if (broken.isNotEmpty()) {
            intactBays -= broken.size
            floorCollisions = floors()
        }
        rubble.spawn(torn, charged.toSet(), broken, impacts, now)
    }

    // Each frame node's velocity over the last JOLT_STEPS steps, a ring buffer.
    private val pastVx = DoubleArray(frameNodes.size * JOLT_STEPS)
    private val pastVy = DoubleArray(frameNodes.size * JOLT_STEPS)
    private val pastVz = DoubleArray(frameNodes.size * JOLT_STEPS)
    private var joltStep = 0
    private val slotOfNode: Map<Int, Int> = frameNodes.withIndex().associate { (k, id) -> id to k }
    /** Each frame node's change of velocity over the last [JOLT_WINDOW] s, gravity's taken out, m/s. */
    private val jolt = DoubleArray(frameNodes.size)
    private val beams = members.indices.filter { parts[it] == BracedFrame.Part.BEAM }
    private val bendHandled = BooleanArray(frame.bendPieces.size)
    private val midFreed = BooleanArray(frame.bendPieces.size)

    /** How many beams have snapped under the slab they carry: broken at their hinge, or (with
     * [joltBreaks]) jolted. */
    var snapped = 0
        private set

    /** How many columns have broken at a hinge between floors. */
    var columnsBroken = 0
        private set

    /** How many bays of slab are still whole. */
    val baysIntact: Int get() = intactBays

    fun dust(): List<Int> = groups.membersOf(DUST_GROUP).toList()
    fun debris(): List<Int> = groups.membersOf(DEBRIS_GROUP).toList()

    /** Groups of nodes still joined to each other by members that haven't torn - one for a
     * frame in one piece. */
    fun pieces(): Int {
        val parent = HashMap<Int, Int>()
        fun find(x: Int): Int { var r = x; while (parent[r] != r) r = parent.getValue(r); return r }
        for (id in frameNodes + baseNodes + frame.beamNodes + frame.columnNodes) parent[id] = id
        for ((m, member) in members.withIndex()) if (!truss.isTorn(m)) {
            val ra = find(member.a); val rb = find(member.b)
            if (ra != rb) parent[ra] = rb
        }
        // Pieces holding at least one frame node (the bases alone are no piece of the building).
        return frameNodes.map { find(it) }.toSet().size
    }

    /**
     * The dust and debris (§14.1's custom emitter): spawns only from what it's told tore, broke
     * and hit the ground, with its own random sub-stream, so the same collapse gives the same
     * dust. Editable: `dust` and `debris`, scaling how much of each.
     */
    inner class Rubble(seed: Long) : CustomEmitter {
        override val name = "rubble"
        private val streamSeed = Emitter.mixSeed(seed, name)
        private var random = CountingRandom(Random(streamSeed))
        var dustScale = 1.0
            private set
        var debrisScale = 1.0
            private set

        /** [count] scaled, the fraction rounded up or down at random. */
        private fun scaled(count: Int, scale: Double): Int {
            val x = count * scale
            val whole = x.toInt()
            return whole + if (random.nextDouble() < x - whole) 1 else 0
        }

        private fun puff(at: Vector3, velocity: Vector3, now: Double): Int? {
            if (groups.membersOf(DUST_GROUP).size >= MAX_DUST) return null
            val id = store.create(
                position = Vector3(at.x, maxOf(at.y, 0.5), at.z), velocity = velocity,
                mass = ScalarExpr.of(DUST_MASS), radius = ScalarExpr.of(0.5),
                spawnTime = now, lifetime = ScalarExpr.of(random.nextDouble(DUST_MIN_LIFE, DUST_MAX_LIFE)),
            )
            groups.add(DUST_GROUP, id)
            return id
        }

        private fun scatter(speed: Double): Vector3 {
            val a = random.nextDouble(0.0, 2 * PI)
            val s = random.nextDouble(0.0, speed)
            return Vector3(s * cos(a), random.nextDouble(-0.3, 1.0) * speed, s * sin(a))
        }

        fun spawn(torn: List<Int>, charged: Set<Int>, broken: List<BracedFrame.Bay>, impacts: List<Int>, now: Double): List<Int> {
            val ids = ArrayList<Int>()
            val centre = Vector3(BracedFrame.BAYS_X * BracedFrame.BAY / 2, 0.0, BracedFrame.BAYS_Z * BracedFrame.BAY / 2)
            for (m in torn) {
                val pa = store.position(members[m].a); val pb = store.position(members[m].b)
                val va = store.velocity(members[m].a); val vb = store.velocity(members[m].b)
                val blast = m in charged
                repeat(scaled(if (blast) BLAST_DUST else DUST_PER_TEAR, dustScale)) {
                    val f = random.nextDouble()
                    val at = pa + (pb - pa) * f
                    val out = if (blast) {
                        val away = Vector3(at.x - centre.x, 0.0, at.z - centre.z)
                        val len = away.length()
                        (if (len > 1e-9) away * (1.0 / len) else Vector3(1.0, 0.0, 0.0)) * random.nextDouble(BLAST_SPEED / 2, BLAST_SPEED)
                    } else Vector3.ZERO
                    puff(at, (va + (vb - va) * f) * 0.5 + out + scatter(1.5), now)?.let { ids += it }
                }
            }
            for (bay in broken) {
                val p = bay.corners.map { store.position(it) }
                val v = bay.corners.map { store.velocity(it) }
                fun bilinear(list: List<Vector3>, u: Double, w: Double) =
                    list[0] * ((1 - u) * (1 - w)) + list[1] * (u * (1 - w)) + list[2] * (u * w) + list[3] * ((1 - u) * w)
                repeat(scaled(DEBRIS_PER_BAY, debrisScale)) {
                    if (groups.membersOf(DEBRIS_GROUP).size >= MAX_DEBRIS) return@repeat
                    val u = random.nextDouble(); val w = random.nextDouble()
                    val r = random.nextDouble(DEBRIS_MIN_RADIUS, DEBRIS_MAX_RADIUS)
                    val id = store.create(
                        position = bilinear(p, u, w) + Vector3(0.0, r, 0.0), velocity = bilinear(v, u, w) + scatter(1.5),
                        mass = ScalarExpr.of(CONCRETE_DENSITY * 4.0 / 3.0 * PI * r * r * r), radius = ScalarExpr.of(r),
                        spawnTime = now,
                    )
                    groups.add(DEBRIS_GROUP, id)
                    ids += id
                }
                repeat(scaled(DUST_PER_BAY, dustScale)) {
                    val u = random.nextDouble(); val w = random.nextDouble()
                    puff(bilinear(p, u, w), bilinear(v, u, w) * 0.5 + scatter(2.0), now)?.let { ids += it }
                }
            }
            for (node in impacts) {
                val p = store.position(node)
                repeat(scaled(DUST_PER_IMPACT, dustScale)) {
                    val a = random.nextDouble(0.0, 2 * PI)
                    val s = random.nextDouble(ROLL_SPEED / 2, ROLL_SPEED)
                    puff(p, Vector3(s * cos(a), random.nextDouble(0.0, 1.0), s * sin(a)), now)?.let { ids += it }
                }
            }
            return ids
        }

        override fun editableFields(): Map<String, FieldValue> = linkedMapOf(
            "dust" to FieldValue.Scalar(dustScale),
            "debris" to FieldValue.Scalar(debrisScale),
        )

        override fun setField(field: String, value: FieldValue): Boolean {
            if (value !is FieldValue.Scalar) return false
            val v = value.value.coerceIn(0.0, 10.0)
            when (field) {
                "dust" -> dustScale = v
                "debris" -> debrisScale = v
                else -> return false
            }
            return true
        }

        override fun captureState(): Map<String, Any?> = mapOf("draws" to random.drawCount, "dust" to dustScale, "debris" to debrisScale)

        override fun restoreState(state: Map<String, Any?>) {
            random = CountingRandom.restore(streamSeed, (state["draws"] as Number).toLong())
            dustScale = (state["dust"] as Number).toDouble()
            debrisScale = (state["debris"] as Number).toDouble()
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

        /** A buckled member folded this much shorter tears - its end connections shear off. */
        const val CRUSH_STRAIN = 0.2
        /**
         * A buckled wall brace tears once it has folded this much shorter: a brace's end connections
         * fracture after a few percent of buckled shortening (storey drifts of 2-4% in brace tests).
         * At the columns' 20% a crushed storey's braces, only about 13% shorter, held the pile together.
         */
        const val BRACE_CRUSH_STRAIN = 0.05
        /**
         * kg: the slab a beam carries - half of each of the two bays it spans between, at the floor
         * load.
         */
        const val BEAM_SLAB_MASS = FLOOR_LOAD * BracedFrame.BAY * BracedFrame.BAY / 2
        /**
         * J: what a beam absorbs bending before it breaks - a fixed-ended beam's three plastic
         * hinges (rotations θ, 2θ, θ) at its plastic moment, through θ = 0.05 rad.
         */
        const val BEAM_BREAK_ENERGY = BracedFrame.BEAM_PLASTIC_MOMENT * 4 * 0.05
        /**
         * m/s: a beam's end stopped (or flung) by this much within [JOLT_WINDOW] breaks it -
         * its slab's kinetic energy relative to the end, `½ m Δv²`, is then more than
         * [BEAM_BREAK_ENERGY]. About 7.7 m/s: a floor dropped one storey (8.4 m/s) and stopped
         * dead breaks its beams; dropped half a storey, it doesn't.
         */
        val BEAM_BREAK_SPEED = kotlin.math.sqrt(2 * BEAM_BREAK_ENERGY / BEAM_SLAB_MASS)
        /** s: how quickly a beam's end must be stopped for its slab to break it - an impact, not
         * a floor let down slowly. */
        const val JOLT_WINDOW = 0.02
        const val JOLT_STEPS = 40 // JOLT_WINDOW / DT
        /** m: a member's half-width, for what hits it - about a W-section's. */
        const val MEMBER_RADIUS = 0.2
        const val SEED = 1L

        const val DUST_GROUP = "dust"
        const val DEBRIS_GROUP = "debris"
        /** Dust: a puff relaxing to still air over a second ([DUST_DRAG] / [DUST_MASS]), rising
         * slowly, settling out after its life. */
        const val DUST_MASS = 0.01
        const val DUST_DRAG = 0.01
        const val DUST_RISE_SPEED = 0.4
        const val DUST_TURBULENCE = 1.0
        const val DUST_EDDY_SIZE = 6.0
        const val DUST_EDDY_TIME = 3.0
        const val DUST_MIN_LIFE = 10.0
        const val DUST_MAX_LIFE = 18.0
        const val MAX_DUST = 600
        /** Puffs from each member a charge cuts, thrown outward at up to [BLAST_SPEED] m/s. */
        const val BLAST_DUST = 3
        const val BLAST_SPEED = 10.0
        const val DUST_PER_TEAR = 1
        const val DUST_PER_BAY = 3
        /** A node hitting the ground faster than [IMPACT_SPEED] m/s throws dust rolling outward. */
        const val DUST_PER_IMPACT = 2
        const val IMPACT_SPEED = 4.0
        const val ROLL_SPEED = 6.0
        /** Concrete chunks where a bay of slab breaks. */
        const val DEBRIS_PER_BAY = 6
        const val DEBRIS_MIN_RADIUS = 0.15
        const val DEBRIS_MAX_RADIUS = 0.4
        const val CONCRETE_DENSITY = 2400.0
        const val MAX_DEBRIS = 400

        const val BUILDING_GROUP = BracedFrame.BUILDING_GROUP
        const val FRAME_GROUP = BracedFrame.FRAME_GROUP
        const val BASE_GROUP = BracedFrame.BASE_GROUP
        const val BEAM_NODE_GROUP = BracedFrame.BEAM_NODE_GROUP
        /** Broken beams' middles: meeting the floors now their own bays have gone. */
        const val FREED_BEAM_GROUP = "broken beam middles"
    }
}
