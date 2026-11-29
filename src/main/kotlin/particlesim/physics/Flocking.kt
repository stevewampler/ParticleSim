package particlesim.physics

import particlesim.collision.SpatialGrid
import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import kotlin.math.cos
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Self-propelled flocking (§5.6) - the steering a bird in a starling murmuration applies to
 * itself, after Reynolds' boids (1987) as refined for starlings by field measurement and
 * modelling:
 *
 * - **Topological neighbours.** Each bird responds to its [neighbours] nearest flockmates, however
 *   far apart they are, not to everything within a fixed radius: Ballerini et al., "Interaction
 *   ruling animal collective behavior depends on topological rather than metric distance"
 *   (PNAS 105(4), 2008), reconstructed real starling flocks in 3D and found each bird interacts
 *   with about 6-7 nearest neighbours. That's what keeps a flock cohering as it stretches and
 *   thins - a metric rule would let it fall apart wherever it spreads out. [perceptionRadius]
 *   only caps how far a bird can see at all.
 * - **Separation, alignment, cohesion** over those neighbours: move away from any closer than
 *   [separationDistance], match their mean velocity, steer toward their centroid.
 * - **Cruise speed.** Birds fly near a preferred speed ([cruiseSpeed]) and relax back to it with
 *   time constant [speedRelaxation] - without this, boids either run away in speed or stall.
 * - **Roost attraction.** Pre-roost murmurations stay over their roosting site: a bird farther
 *   than [roostRadius] horizontally from [roostCenter] is pulled back ([roostStrength] per metre
 *   beyond it), and every bird toward the display altitude, `roostCenter.y`
 *   ([altitudeStrength] per metre off it). This follows Hildenbrandt, Carere & Hemelrijk,
 *   "Self-organized aerial displays of thousands of starlings: a model" (Behavioral Ecology
 *   21(6), 2010), whose flocks likewise stay above a sleeping site at a certain height.
 * - **Predator evasion.** Birds within [fleeRadius] of any particle in [predatorGroup] (a falcon)
 *   flee straight away from it, harder the closer it is ([fleeStrength] at contact). Hemelrijk's
 *   group showed the dark "agitation waves" and splits of real murmurations come from birds
 *   evading a predator and their neighbours copying them.
 *
 * Weights are accelerations (m/s² per unit of the term), so a heavier bird steers the same as a
 * light one: the force applied is mass times the summed steering, capped at [maxAcceleration]
 * in magnitude so a near-collision can't kick a bird hard enough to destabilize the integrator.
 * Gravity is deliberately not part of this - a flying bird's lift balances it - and a scene
 * shouldn't add [UniformGravity] to its birds.
 *
 * - **Limited field of view.** A bird can't see a cone [blindAngle] wide straight behind it, and
 *   its [neighbours] are the nearest birds it *can* see. Hemelrijk & Hildenbrandt (PLOS ONE 6(8),
 *   2011, table 1, after the 2010 model) give starlings a rear blind angle of 2 × 45° for alignment
 *   and cohesion; separation still works all round, from every bird within
 *   [separationDistance]. (Blind separation would leave only the bird behind braking, and the
 *   whole flock would fly slower than [cruiseSpeed].)
 * - **Banked turns.** A bird turns by rolling and tilting its lift into the turn, as in
 *   Hildenbrandt et al.'s model, so how hard it can turn sideways depends on how much lift it is
 *   making: the sideways steering is capped at `(g cos(pitch) + upward steering) × tan(`
 *   [maxBankAngle]`)`. A bird pulling up can turn harder; a bird diving (asking for less lift
 *   than gravity) can't turn at all. Forward and up-and-down steering are untouched. 90° (the
 *   default) turns the limit off.
 *
 * - **Rolling takes time** ([rollInTime], [rollOutTime]). Each bird carries its own bank angle
 *   ([bankAngle]), which eases toward the bank its steering asks for - `atan(sideways / lift)`,
 *   capped at [maxBankAngle] - with time constant [rollInTime] while rolling deeper into a turn and
 *   [rollOutTime] while rolling back toward level; its sideways steering is then whatever that
 *   bank gives, not what it asked for. Hemelrijk & Hildenbrandt (2011, table 1, after the 2010
 *   model) weight rolling in 10 and rolling out 1, tuned to starling videos; their equations,
 *   and so the units, aren't in the text, so the starling scene keeps only the 10:1 ratio
 *   (0.03 s in, 0.3 s out). 0 (the default) rolls at once, as before.
 * - **Lift goes with speed squared** ([liftScalesWithSpeed]). A bird sets its lift for the climb
 *   it wants as if at [cruiseSpeed], but gets `(v / cruiseSpeed)²` of it, and banking tilts it:
 *   sideways it gets `lift sin(bank)`, and up only `lift cos(bank)` - so, as in Hildenbrandt et
 *   al.'s model, a banked bird sinks ("a centripetal force at the cost of lift"), as does a slow
 *   one, and a fast one rises. Gravity then acts along the path too: a climbing bird slows, a
 *   diving one speeds up, and its cruise-speed steering (its thrust) brings it back. Off (the
 *   default), the lift is whatever holds the asked-for climb, so sideways is `lift tan(bank)`,
 *   nothing sinks, and climbing costs no speed.
 *
 * Bank angles are per-bird state that moves once a step, so a checkpoint carries them
 * ([captureState]). Each bird's angle is read and written only by the chunk that computes it, so
 * the result is the same for any chunk count. A step is measured from the time each bird was
 * last seen, so evaluating twice at the same time moves nothing.
 *
 * Not modelled: wing-flap aerodynamics, and the pressure of real roost entry at dusk.
 *
 * Each bird reads only the state at the start of the step, so - unlike [SphFluid] - the work
 * strides across chunks: every chunk rebuilds its own [SpatialGrid] (cheap, and nothing shared
 * between threads) and computes the birds at its stride, each bird's force landing in exactly
 * one chunk.
 */
class Flocking(
    private val group: String,
    private var neighbours: Int = 7,
    private var perceptionRadius: Double = 25.0,
    private var separationDistance: Double = 2.0,
    private var separationStrength: Double = 30.0,
    private var alignmentStrength: Double = 2.0,
    private var cohesionStrength: Double = 0.6,
    private var cruiseSpeed: Double = 10.0,
    private var speedRelaxation: Double = 1.0,
    private var roostCenter: Vector3 = Vector3.ZERO,
    private var roostRadius: Double = 60.0,
    private var roostStrength: Double = 0.05,
    private var altitudeStrength: Double = 0.15,
    private val predatorGroup: String? = null,
    private var fleeRadius: Double = 25.0,
    private var fleeStrength: Double = 40.0,
    private var maxAcceleration: Double = 40.0,
    /** Width of the blind cone straight behind a bird, degrees; 0 = sees all round. */
    private var blindAngle: Double = 0.0,
    /** The steepest a bird banks into a turn, degrees from level; 90 = no limit. */
    private var maxBankAngle: Double = 90.0,
    /** Time constant for rolling deeper into a turn, s; 0 = at once. */
    private var rollInTime: Double = 0.0,
    /** Time constant for rolling back toward level, s; 0 = at once. */
    private var rollOutTime: Double = 0.0,
    /** Whether lift goes with speed squared and banking costs height (see the class doc). */
    private val liftScalesWithSpeed: Boolean = false,
    override val name: String? = null,
    /** Grid cell size for the neighbour search - only speed depends on it; about the birds'
     * typical spacing is best. */
    private val cellSize: Double = 2.0,
) : Force, EditableFields, StatefulForce {
    init {
        require(rollInTime >= 0.0 && rollOutTime >= 0.0) { "roll times must not be negative, were $rollInTime and $rollOutTime" }
        require(speedRelaxation > 0.0) { "speedRelaxation must be positive, was $speedRelaxation" }
        require(blindAngle in 0.0..360.0) { "blindAngle must be 0-360 degrees, was $blindAngle" }
        require(maxBankAngle in 0.0..90.0) { "maxBankAngle must be 0-90 degrees, was $maxBankAngle" }
    }

    override fun editableFields(): Map<String, FieldValue> = mapOf(
        "neighbours" to FieldValue.Scalar(neighbours.toDouble()),
        "perceptionRadius" to FieldValue.Scalar(perceptionRadius),
        "separationDistance" to FieldValue.Scalar(separationDistance),
        "separationStrength" to FieldValue.Scalar(separationStrength),
        "alignmentStrength" to FieldValue.Scalar(alignmentStrength),
        "cohesionStrength" to FieldValue.Scalar(cohesionStrength),
        "cruiseSpeed" to FieldValue.Scalar(cruiseSpeed),
        "speedRelaxation" to FieldValue.Scalar(speedRelaxation),
        "roostCenter" to FieldValue.Vector(roostCenter),
        "roostRadius" to FieldValue.Scalar(roostRadius),
        "roostStrength" to FieldValue.Scalar(roostStrength),
        "altitudeStrength" to FieldValue.Scalar(altitudeStrength),
        "fleeRadius" to FieldValue.Scalar(fleeRadius),
        "fleeStrength" to FieldValue.Scalar(fleeStrength),
        "maxAcceleration" to FieldValue.Scalar(maxAcceleration),
        "blindAngle" to FieldValue.Scalar(blindAngle),
        "maxBankAngle" to FieldValue.Scalar(maxBankAngle),
        "rollInTime" to FieldValue.Scalar(rollInTime),
        "rollOutTime" to FieldValue.Scalar(rollOutTime),
    )

    override fun setField(field: String, value: FieldValue): Boolean {
        if (field == "roostCenter") {
            if (value !is FieldValue.Vector) return false
            roostCenter = value.value
            return true
        }
        if (value !is FieldValue.Scalar) return false
        val v = value.value
        when (field) {
            "neighbours" -> neighbours = v.toInt().coerceAtLeast(0)
            "perceptionRadius" -> perceptionRadius = v.coerceAtLeast(0.0)
            "separationDistance" -> separationDistance = v.coerceAtLeast(0.0)
            "separationStrength" -> separationStrength = v
            "alignmentStrength" -> alignmentStrength = v
            "cohesionStrength" -> cohesionStrength = v
            "cruiseSpeed" -> cruiseSpeed = v.coerceAtLeast(0.0)
            "speedRelaxation" -> if (v > 0.0) speedRelaxation = v else return false
            "roostRadius" -> roostRadius = v.coerceAtLeast(0.0)
            "roostStrength" -> roostStrength = v
            "altitudeStrength" -> altitudeStrength = v
            "fleeRadius" -> fleeRadius = v.coerceAtLeast(0.0)
            "fleeStrength" -> fleeStrength = v
            "maxAcceleration" -> maxAcceleration = v.coerceAtLeast(0.0)
            "blindAngle" -> if (v in 0.0..360.0) blindAngle = v else return false
            "maxBankAngle" -> if (v in 0.0..90.0) maxBankAngle = v else return false
            "rollInTime" -> if (v >= 0.0) rollInTime = v else return false
            "rollOutTime" -> if (v >= 0.0) rollOutTime = v else return false
            else -> return false
        }
        return true
    }

    override fun accumulate(
        store: ParticleStore, groups: Groups, t: Double,
        chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int,
    ) {
        if (!groups.isEnabled(group)) return
        val members = groups.membersOf(group).toList()
        if (members.isEmpty()) return
        if (tracksBank) ensureBankCapacity(members.max() + 1)
        val grid = SpatialGrid(cellSize)
        for (id in members) grid.insert(id, store.position(id))
        val predators = if (predatorGroup != null && groups.isEnabled(predatorGroup)) {
            groups.membersOf(predatorGroup).map { store.position(it) }
        } else emptyList()

        var i = chunkIndex
        while (i < members.size) {
            val id = members[i]
            chunk.add(store.slotOf(id), steering(store, grid, id, predators, t) * store.mass(id))
            i += chunkCount
        }
    }

    /** Bird [id]'s steering acceleration, capped at [maxAcceleration]. */
    private fun steering(store: ParticleStore, grid: SpatialGrid, id: Int, predators: List<Vector3>, t: Double): Vector3 {
        val pos = store.position(id)
        val vel = store.velocity(id)
        var accel = Vector3.ZERO

        // The blind cone behind: a bird at offset d is hidden when the angle between d and -vel
        // is under half of blindAngle, i.e. -(d . vel) > |d| |vel| cos(blindAngle / 2).
        val speed = vel.length()
        val cosHalf = cos(Math.toRadians(blindAngle / 2.0))
        val visible: ((Int, Vector3) -> Boolean)? = if (blindAngle > 0.0 && speed > 1e-9) { _: Int, pj: Vector3 ->
            val d = pj - pos
            -d.dot(vel) <= d.length() * speed * cosHalf
        } else null
        val near = grid.nearest(pos, neighbours, perceptionRadius, exclude = id, accept = visible, positionOf = store::position)
        // Separation is all round: with a blind angle, from every bird within separationDistance,
        // found by its own search.
        val close = if (visible == null) near else grid.within(pos, separationDistance)
        var separation = Vector3.ZERO
        for (j in close) {
            if (j == id) continue
            val away = pos - store.position(j)
            val d = away.length()
            if (d < separationDistance && d > 1e-9) separation += away * ((1.0 - d / separationDistance) / d)
        }
        accel += separation * separationStrength
        if (near.isNotEmpty()) {
            var meanVel = Vector3.ZERO
            var centroid = Vector3.ZERO
            for (j in near) {
                meanVel += store.velocity(j)
                centroid += store.position(j)
            }
            val n = 1.0 / near.size
            accel += (meanVel * n - vel) * alignmentStrength
            accel += (centroid * n - pos) * cohesionStrength
        }

        if (speed > 1e-9) accel += vel * ((cruiseSpeed - speed) / (speedRelaxation * speed))

        val offX = pos.x - roostCenter.x
        val offZ = pos.z - roostCenter.z
        val horizontal = sqrt(offX * offX + offZ * offZ)
        if (horizontal > roostRadius) {
            val pull = roostStrength * (horizontal - roostRadius) / horizontal
            accel += Vector3(-offX * pull, 0.0, -offZ * pull)
        }
        accel += Vector3(0.0, (roostCenter.y - pos.y) * altitudeStrength, 0.0)

        for (p in predators) {
            val away = pos - p
            val d = away.length()
            if (d < fleeRadius && d > 1e-9) accel += away * (fleeStrength * (1.0 - d / fleeRadius) / d)
        }

        if (tracksBank) {
            if (speed > 1e-9) accel = bankedWithRoll(accel, vel * (1.0 / speed), speed, id, t)
        } else if (maxBankAngle < 90.0 && speed > 1e-9) accel = banked(accel, vel * (1.0 / speed))

        val magnitude = accel.length()
        return if (magnitude > maxAcceleration) accel * (maxAcceleration / magnitude) else accel
    }

    /**
     * [accel] with its sideways part limited by [maxBankAngle] (see the class doc), for a bird
     * heading along the unit vector [forward]. Sideways is horizontal and square to [forward];
     * "up" is square to both, tilted back by the bird's pitch.
     */
    private fun banked(accel: Vector3, forward: Vector3): Vector3 {
        val upRaw = Vector3(0.0, 1.0, 0.0) - forward * forward.y
        val upLength = upRaw.length()
        if (upLength < 1e-6) return accel // flying straight up or down: no "sideways" to speak of
        val up = upRaw * (1.0 / upLength)
        val side = forward.cross(up)
        val sideways = accel.dot(side)
        // The lift the bird must make, along `up`: its share of holding off gravity (g times the
        // cosine of its pitch, which is upLength) plus whatever climb it is asking for.
        val lift = (GRAVITY * upLength + accel.dot(up)).coerceAtLeast(0.0)
        val limit = lift * tan(Math.toRadians(maxBankAngle))
        if (kotlin.math.abs(sideways) <= limit) return accel
        return accel + side * (kotlin.math.sign(sideways) * limit - sideways)
    }

    // --- Per-bird bank (rollInTime / rollOutTime / liftScalesWithSpeed) --------------------------

    /** Whether each bird's bank is state that takes time to change, or lift depends on speed -
     * either way the bank-tracking path, not the instant cap of [banked]. */
    private val tracksBank: Boolean get() = rollInTime > 0.0 || rollOutTime > 0.0 || liftScalesWithSpeed

    /** Bank angle by bird id, radians, positive rolled to the right (toward `forward × up`). */
    private var bank = DoubleArray(0)
    /** When each bird's [bank] last moved; NaN = never seen. */
    private var bankTime = DoubleArray(0)

    // Every chunk asks for the same size, so the first in grows it and the rest find it big
    // enough; each then reads and writes only its own birds' entries.
    @Synchronized
    private fun ensureBankCapacity(size: Int) {
        if (bank.size >= size) return
        val old = bank.size
        bank = bank.copyOf(size)
        bankTime = bankTime.copyOf(size).also { it.fill(Double.NaN, old, size) }
    }

    @Synchronized private fun bankArrays(): Pair<DoubleArray, DoubleArray> = bank to bankTime

    /** Bird [id]'s bank angle right now, radians, positive rolled to its right (0 if it has never
     * been stepped, or banks at once with no state). */
    fun bankAngle(id: Int): Double = if (id < bank.size && !bankTime[id].isNaN()) bank[id] else 0.0

    /**
     * [accel] with its sideways part replaced by what bird [id]'s bank gives, after easing that
     * bank toward the one asked for over the time since it was last moved (see the class doc).
     */
    private fun bankedWithRoll(accel: Vector3, forward: Vector3, speed: Double, id: Int, t: Double): Vector3 {
        val upRaw = Vector3(0.0, 1.0, 0.0) - forward * forward.y
        val upLength = upRaw.length()
        if (upLength < 1e-6) return accel
        val up = upRaw * (1.0 / upLength)
        val side = forward.cross(up)
        val sideways = accel.dot(side)
        val asked = (GRAVITY * upLength + accel.dot(up)).coerceAtLeast(0.0)
        val maxBank = Math.toRadians(maxBankAngle)
        val wanted = kotlin.math.atan2(sideways, asked).coerceIn(-maxBank, maxBank)

        val (banks, times) = bankArrays()
        val last = times[id]
        var phi = if (last.isNaN()) 0.0 else banks[id]
        val dt = if (last.isNaN()) 0.0 else t - last
        if (dt > 0.0 || last.isNaN()) {
            val deeper = kotlin.math.abs(wanted) > kotlin.math.abs(phi) && wanted * phi >= 0.0
            val tau = if (deeper) rollInTime else rollOutTime
            phi = if (tau <= 0.0) wanted else phi + (wanted - phi) * (1.0 - kotlin.math.exp(-dt / tau))
            phi = phi.coerceIn(-maxBank, maxBank)
            banks[id] = phi
            times[id] = t
        }

        val got: Double
        var upChange = 0.0
        if (liftScalesWithSpeed) {
            val ratio = if (cruiseSpeed > 0.0) speed / cruiseSpeed else 1.0
            val lift = asked * ratio * ratio
            got = lift * kotlin.math.sin(phi)
            upChange = lift * kotlin.math.cos(phi) - asked
        } else {
            got = if (asked == 0.0) 0.0 else asked * kotlin.math.tan(phi)
        }
        // With lift following speed, gravity acts in full: across the path it's in `asked`, and
        // along it a climbing bird slows and a diving one speeds up (cruise-speed steering, its
        // thrust, brings it back) - without this a slow bird, short of lift, would nose down
        // and stall rather than dive and recover.
        val alongPath = if (liftScalesWithSpeed) -GRAVITY * forward.y else 0.0
        return accel + side * (got - sideways) + up * upChange + forward * alongPath
    }

    override fun captureState(): Map<String, Any?> {
        val (banks, times) = bankArrays()
        val ids = banks.indices.filter { !times[it].isNaN() }
        return linkedMapOf(
            "ids" to ids,
            "bank" to ids.map { banks[it] },
            "time" to ids.map { times[it] },
        )
    }

    override fun restoreState(state: Map<String, Any?>) {
        @Suppress("UNCHECKED_CAST")
        val ids = (state["ids"] as List<Number>).map { it.toInt() }
        @Suppress("UNCHECKED_CAST")
        val banks = (state["bank"] as List<Number>).map { it.toDouble() }
        @Suppress("UNCHECKED_CAST")
        val times = (state["time"] as List<Number>).map { it.toDouble() }
        bank = DoubleArray(0); bankTime = DoubleArray(0)
        if (ids.isNotEmpty()) ensureBankCapacity(ids.max() + 1)
        ids.forEachIndexed { i, id -> bank[id] = banks[i]; bankTime[id] = times[i] }
    }

    private companion object {
        /** Standard gravity, m/s². Lift balances it in level flight, so it isn't applied, but it
         * sets how hard a banked bird can turn. */
        const val GRAVITY = 9.80665
    }
}

/**
 * A predator's chase (§5.6): each particle in [group] steers toward the nearest particle of
 * [targetGroup], wanting to fly at [chaseSpeed] straight at it and closing the gap between that
 * and its current velocity over [responseTime] - so it overshoots and has to turn back, as a
 * real falcon's stoop through a flock does. The acceleration is capped at [maxAcceleration].
 * Pairs with [Flocking]'s `predatorGroup`, whose birds flee it.
 *
 * It hunts in bouts, as a real falcon makes repeated passes rather than one endless chase: it
 * rests for [restSeconds], then chases for [huntSeconds], over and over (starting with the rest,
 * so a flock gets to form first). While resting it climbs back toward [restPoint] (flying at half
 * [chaseSpeed] and circling it, as it overshoots) - a peregrine waits above a murmuration and
 * stoops on it from there - which gives the flock time to re-form. With no [restPoint] it just
 * carries on at whatever velocity it had. [restSeconds] = 0 chases without a break.
 *
 * Nearest by a plain scan of [targetGroup] (there are only ever a handful of predators), ties
 * going to the lower id (§11). Contributes on chunk 0 only, like [Spring]: too little work to
 * split.
 */
class Pursuit(
    private val group: String,
    private val targetGroup: String,
    private var chaseSpeed: Double = 20.0,
    private var responseTime: Double = 1.5,
    private var maxAcceleration: Double = 30.0,
    private var huntSeconds: Double = 15.0,
    private var restSeconds: Double = 0.0,
    private var restPoint: Vector3? = null,
    override val name: String? = null,
) : Force, EditableFields {
    init {
        require(huntSeconds > 0.0) { "huntSeconds must be positive, was $huntSeconds" }
        require(responseTime > 0.0) { "responseTime must be positive, was $responseTime" }
    }

    override fun editableFields(): Map<String, FieldValue> = mapOf(
        "chaseSpeed" to FieldValue.Scalar(chaseSpeed),
        "responseTime" to FieldValue.Scalar(responseTime),
        "maxAcceleration" to FieldValue.Scalar(maxAcceleration),
        "huntSeconds" to FieldValue.Scalar(huntSeconds),
        "restSeconds" to FieldValue.Scalar(restSeconds),
    )

    /** Whether it's chasing at time [t] (see the class doc). */
    fun isHunting(t: Double): Boolean = restSeconds <= 0.0 || t.mod(huntSeconds + restSeconds) >= restSeconds

    override fun setField(field: String, value: FieldValue): Boolean {
        if (value !is FieldValue.Scalar) return false
        when (field) {
            "huntSeconds" -> if (value.value > 0.0) huntSeconds = value.value else return false
            "restSeconds" -> restSeconds = value.value.coerceAtLeast(0.0)
            "chaseSpeed" -> chaseSpeed = value.value.coerceAtLeast(0.0)
            "responseTime" -> if (value.value > 0.0) responseTime = value.value else return false
            "maxAcceleration" -> maxAcceleration = value.value.coerceAtLeast(0.0)
            else -> return false
        }
        return true
    }

    override fun accumulate(
        store: ParticleStore, groups: Groups, t: Double,
        chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int,
    ) {
        if (chunkIndex != 0 || !groups.isEnabled(group) || !groups.isEnabled(targetGroup)) return
        val hunting = isHunting(t)
        val perch = restPoint
        if (!hunting && perch == null) return
        val targets = groups.membersOf(targetGroup)
        if (targets.isEmpty()) return
        for (id in groups.membersOf(group)) {
            val pos = store.position(id)
            if (!hunting) {
                val toPerch = perch!! - pos
                val d = toPerch.length()
                if (d > 1e-9) chunk.add(store.slotOf(id), steer(toPerch * (0.5 * chaseSpeed / d), store.velocity(id)) * store.mass(id))
                continue
            }
            var best = -1
            var bestSq = Double.POSITIVE_INFINITY
            for (j in targets) {
                val d = (store.position(j) - pos).lengthSquared()
                if (d < bestSq || (d == bestSq && j < best)) { bestSq = d; best = j }
            }
            if (bestSq < 1e-18) continue
            val desired = (store.position(best) - pos) * (chaseSpeed / sqrt(bestSq))
            chunk.add(store.slotOf(id), steer(desired, store.velocity(id)) * store.mass(id))
        }
    }

    /** The acceleration closing [velocity] on [desired] over [responseTime], capped. */
    private fun steer(desired: Vector3, velocity: Vector3): Vector3 {
        val accel = (desired - velocity) * (1.0 / responseTime)
        val magnitude = accel.length()
        return if (magnitude > maxAcceleration) accel * (maxAcceleration / magnitude) else accel
    }
}
