package particlesim.core

/**
 * Owns every particle's state as struct-of-arrays storage (§9.3): parallel primitive
 * arrays indexed by an internal "slot", with a stable `id` → slot map on top so callers
 * never see or depend on slot numbers. Ids are assigned once and never reused; slots are
 * reclaimed via a free-list when a particle is destroyed, so the backing arrays stay dense
 * without unbounded growth as particles are created/destroyed over a run (§14).
 *
 * Expression-capable fields (mass, radius, lifetime — §3) always have their *current*
 * evaluated value in the array (the hot-path read); a field whose [ScalarExpr] is a
 * function of time is additionally retained in a sparse id-keyed map so it can be
 * re-evaluated later. Constant-valued fields are evaluated once at creation and the
 * [ScalarExpr] itself isn't retained — except for mass/radius's own *source-text* map
 * ([massSource]/[radiusSource], §10.4, new requirement), which keeps the originating
 * expression string (if any) around for both constant and time-varying values alike, since
 * that's a separate, much smaller thing to remember than the whole expression.
 *
 * Mass carries the runtime safety net required by §13.2: a constant mass that evaluates
 * non-positive is rejected immediately (the Kotlin-DSL equivalent of "reject at validation
 * time when statically checkable" — there's no later moment a constant could still be
 * checked at), while a dynamic (time-varying) mass that evaluates non-positive is clamped
 * to [MASS_EPSILON] and reported via [onWarning] instead of failing the run; either kind
 * evaluating to NaN/Infinity always throws, since that's a genuine blow-up rather than an
 * authoring mistake with a sane fallback.
 */
class ParticleStore(private val onWarning: (String) -> Unit = { System.err.println(it) }) {
    private var nextId = 0
    private val idToSlot = HashMap<Int, Int>()
    private val slotToId = ArrayList<Int>() // -1 = free/unused slot

    private val freeSlots = ArrayDeque<Int>()

    private val posX = GrowableDoubleArray()
    private val posY = GrowableDoubleArray()
    private val posZ = GrowableDoubleArray()
    private val velX = GrowableDoubleArray()
    private val velY = GrowableDoubleArray()
    private val velZ = GrowableDoubleArray()

    // Scratch buffer: recomputed from net force / mass each physics step (§3). Not part of
    // checkpoint state (§9.5 doesn't list it) — stored here only so forces have somewhere
    // to accumulate into once Phase 2 wires up the integrator.
    private val accX = GrowableDoubleArray()
    private val accY = GrowableDoubleArray()
    private val accZ = GrowableDoubleArray()

    // Spin (§12.5's rolling contacts): angular velocity, rad/s, and orientation, a unit
    // quaternion (w, x, y, z) - both zero/identity for a particle nothing has turned, which is
    // every particle in a scene without rolling contacts.
    private val angX = GrowableDoubleArray()
    private val angY = GrowableDoubleArray()
    private val angZ = GrowableDoubleArray()
    private val rotW = GrowableDoubleArray()
    private val rotX = GrowableDoubleArray()
    private val rotY = GrowableDoubleArray()
    private val rotZ = GrowableDoubleArray()

    private val massArr = GrowableDoubleArray()
    private val radiusArr = GrowableDoubleArray() // NaN = unset
    private val spawnTimeArr = GrowableDoubleArray()
    private val lifetimeArr = GrowableDoubleArray() // NaN = unset
    // §12.7 sleeping: which slots are asleep, and how long each awake particle has been at rest.
    private val asleepSlots = java.util.BitSet()
    private val restTimeArr = GrowableDoubleArray()

    private val massExprs = HashMap<Int, ScalarExpr.OfTime>()
    private val radiusExprs = HashMap<Int, ScalarExpr.OfTime>()
    private val lifetimeExprs = HashMap<Int, ScalarExpr.OfTime>()

    // §10.4's new "show the current expression source" requirement: unlike massExprs/radiusExprs
    // above (which only retain a *time-varying* expression, since a constant one is evaluated
    // once and baked into the primitive array), a constant expression's source text would
    // otherwise be lost entirely the instant create()/setMass()/setRadius() evaluates it - so
    // this pair is kept separately, populated for *either* kind whenever the expression actually
    // carries a source (i.e. it came from ExpressionParser, not a Kotlin literal/native lambda).
    private val massSourceById = HashMap<Int, String>()
    private val radiusSourceById = HashMap<Int, String>()

    /** Number of live particles. */
    val size: Int get() = idToSlot.size

    /** Number of backing-array rows currently allocated (live + reclaimable-but-unshrunk). */
    internal val capacity: Int get() = slotToId.size

    fun create(
        position: Vector3 = Vector3.ZERO,
        velocity: Vector3 = Vector3.ZERO,
        mass: ScalarExpr = ScalarExpr.of(1.0),
        radius: ScalarExpr? = null,
        spawnTime: Double = 0.0,
        lifetime: ScalarExpr? = null,
    ): Int {
        val id = nextId++
        val slot = if (freeSlots.isNotEmpty()) freeSlots.removeLast() else allocateSlot()

        idToSlot[id] = slot
        slotToId[slot] = id

        posX[slot] = position.x; posY[slot] = position.y; posZ[slot] = position.z
        velX[slot] = velocity.x; velY[slot] = velocity.y; velZ[slot] = velocity.z
        accX[slot] = 0.0; accY[slot] = 0.0; accZ[slot] = 0.0
        clearSpin(slot)

        massArr[slot] = evaluateMassGuarded(mass, spawnTime, id)
        setOrClearExpr(massExprs, id, mass)
        setOrClearSource(massSourceById, id, mass)

        radiusArr[slot] = radius?.evaluate(spawnTime) ?: Double.NaN
        setOrClearExpr(radiusExprs, id, radius)
        setOrClearSource(radiusSourceById, id, radius)

        spawnTimeArr[slot] = spawnTime

        lifetimeArr[slot] = lifetime?.evaluate(spawnTime) ?: Double.NaN
        setOrClearExpr(lifetimeExprs, id, lifetime)
        asleepSlots.clear(slot)
        restTimeArr[slot] = 0.0

        return id
    }

    fun destroy(id: Int) {
        val slot = idToSlot.remove(id) ?: throw IllegalArgumentException("no such particle: $id")
        slotToId[slot] = -1
        asleepSlots.clear(slot)
        freeSlots.addLast(slot)
        massExprs.remove(id)
        radiusExprs.remove(id)
        lifetimeExprs.remove(id)
        massSourceById.remove(id)
        radiusSourceById.remove(id)
    }

    fun contains(id: Int): Boolean = idToSlot.containsKey(id)

    /** Live particle ids, in backing-slot order — deterministic given the same create/destroy
     * history, independent of hash-map iteration order (§11). */
    fun liveIds(): List<Int> {
        val result = ArrayList<Int>(size)
        for (slot in 0 until capacity) {
            val id = slotToId[slot]
            if (id != -1) result.add(id)
        }
        return result
    }

    /** Re-evaluates every particle's time-varying mass at [t] (§13.2's runtime safety net
     * applies here too); constant masses are already fixed at creation and untouched. */
    fun refreshDynamicMass(t: Double) {
        for ((id, expr) in massExprs) {
            massArr[slotOf(id)] = evaluateMassGuarded(expr, t, id)
        }
    }

    fun position(id: Int): Vector3 = slotOf(id).let { Vector3(posX[it], posY[it], posZ[it]) }
    fun setPosition(id: Int, value: Vector3) {
        val s = slotOf(id); posX[s] = value.x; posY[s] = value.y; posZ[s] = value.z
    }

    /** Position and velocity components by storage slot, for a force's inner loop over
     * thousands of connections (e.g. [particlesim.physics.ElasticLattice]) - skipping the id
     * lookup and the [Vector3] for each. A slot is only valid while its particle is alive. */
    internal fun xAt(slot: Int): Double = posX[slot]
    internal fun yAt(slot: Int): Double = posY[slot]
    internal fun zAt(slot: Int): Double = posZ[slot]
    internal fun vxAt(slot: Int): Double = velX[slot]
    internal fun vyAt(slot: Int): Double = velY[slot]
    internal fun vzAt(slot: Int): Double = velZ[slot]
    internal fun setPositionAt(slot: Int, x: Double, y: Double, z: Double) { posX[slot] = x; posY[slot] = y; posZ[slot] = z }
    internal fun setVelocityAt(slot: Int, x: Double, y: Double, z: Double) { velX[slot] = x; velY[slot] = y; velZ[slot] = z }
    internal fun massAt(slot: Int): Double = massArr[slot]
    /** NaN when the particle has no radius. */
    internal fun radiusAt(slot: Int): Double = radiusArr[slot]

    fun velocity(id: Int): Vector3 = slotOf(id).let { Vector3(velX[it], velY[it], velZ[it]) }
    fun setVelocity(id: Int, value: Vector3) {
        val s = slotOf(id); velX[s] = value.x; velY[s] = value.y; velZ[s] = value.z
    }

    // --- Spin (§12.5) ---------------------------------------------------------------------

    /** [id]'s angular velocity, rad/s - zero unless a rolling contact (§12.5) has turned it. */
    fun angularVelocity(id: Int): Vector3 = slotOf(id).let { Vector3(angX[it], angY[it], angZ[it]) }
    fun setAngularVelocity(id: Int, value: Vector3) {
        val s = slotOf(id); angX[s] = value.x; angY[s] = value.y; angZ[s] = value.z
    }
    internal fun wxAt(slot: Int): Double = angX[slot]
    internal fun wyAt(slot: Int): Double = angY[slot]
    internal fun wzAt(slot: Int): Double = angZ[slot]
    internal fun setAngularVelocityAt(slot: Int, x: Double, y: Double, z: Double) { angX[slot] = x; angY[slot] = y; angZ[slot] = z }

    /** [id]'s orientation as a unit quaternion `[w, x, y, z]` - `[1, 0, 0, 0]` until it turns. */
    fun orientation(id: Int): DoubleArray = slotOf(id).let { doubleArrayOf(rotW[it], rotX[it], rotY[it], rotZ[it]) }
    fun setOrientation(id: Int, q: DoubleArray) {
        val s = slotOf(id); rotW[s] = q[0]; rotX[s] = q[1]; rotY[s] = q[2]; rotZ[s] = q[3]
    }

    /** Turns the particle in [slot] through its angular velocity for [dt] - exactly, by the
     * rotation `|ω| dt` about `ω`, then renormalised. Nothing to do (and nothing done) while it
     * isn't spinning. */
    internal fun advanceOrientationAt(slot: Int, dt: Double) {
        val wx = angX[slot]; val wy = angY[slot]; val wz = angZ[slot]
        if (wx == 0.0 && wy == 0.0 && wz == 0.0) return
        val speed = kotlin.math.sqrt(wx * wx + wy * wy + wz * wz)
        val half = speed * dt / 2
        val c = kotlin.math.cos(half); val k = kotlin.math.sin(half) / speed
        val dw = c; val dx = wx * k; val dy = wy * k; val dz = wz * k
        val qw = rotW[slot]; val qx = rotX[slot]; val qy = rotY[slot]; val qz = rotZ[slot]
        // dq q
        var nw = dw * qw - dx * qx - dy * qy - dz * qz
        var nx = dw * qx + dx * qw + dy * qz - dz * qy
        var ny = dw * qy - dx * qz + dy * qw + dz * qx
        var nz = dw * qz + dx * qy - dy * qx + dz * qw
        val inv = 1 / kotlin.math.sqrt(nw * nw + nx * nx + ny * ny + nz * nz)
        nw *= inv; nx *= inv; ny *= inv; nz *= inv
        rotW[slot] = nw; rotX[slot] = nx; rotY[slot] = ny; rotZ[slot] = nz
    }

    private fun clearSpin(slot: Int) {
        angX[slot] = 0.0; angY[slot] = 0.0; angZ[slot] = 0.0
        rotW[slot] = 1.0; rotX[slot] = 0.0; rotY[slot] = 0.0; rotZ[slot] = 0.0
    }

    fun acceleration(id: Int): Vector3 = slotOf(id).let { Vector3(accX[it], accY[it], accZ[it]) }
    fun setAcceleration(id: Int, value: Vector3) {
        val s = slotOf(id); accX[s] = value.x; accY[s] = value.y; accZ[s] = value.z
    }

    fun mass(id: Int): Double = massArr[slotOf(id)]
    fun hasDynamicMass(id: Int): Boolean = massExprs.containsKey(id)

    /** §10.4's new "show the current expression source" requirement - `null` when this
     * particle's mass was never set from a parsed expression string (the common case: most
     * particles are created with a Kotlin-literal [ScalarExpr], which has no source text). */
    fun massSource(id: Int): String? = massSourceById[id]

    /** §10.4's live-editing write path for mass: replaces the particle's stored [ScalarExpr]
     * outright (same [setOrClearExpr] promotion/demotion [create] itself uses), evaluated once
     * at [t]. Rejects — returns `false`, leaves mass unchanged — on NaN/Infinite/non-positive,
     * rather than [evaluateMassGuarded]'s throw-for-constant/clamp-for-dynamic split: those are
     * right for authoring (§13.2) and per-step re-evaluation respectively, but a live edit is
     * user input arriving over the wire and must never throw, and (unlike the per-step dynamic
     * case) has no reason to accept a bad value now on the promise it might recover later. */
    fun setMass(id: Int, expr: ScalarExpr, t: Double): Boolean {
        val slot = slotOf(id)
        val raw = expr.evaluate(t)
        if (raw.isNaN() || raw.isInfinite() || raw <= 0.0) return false
        massArr[slot] = raw
        setOrClearExpr(massExprs, id, expr)
        setOrClearSource(massSourceById, id, expr)
        return true
    }

    fun radius(id: Int): Double? = slotOf(id).let { radiusArr[it] }.let { if (it.isNaN()) null else it }

    /** §10.4's new "show the current expression source" requirement, radius's counterpart to
     * [massSource]. */
    fun radiusSource(id: Int): String? = radiusSourceById[id]

    /** §10.4's live-editing write path for radius — the same outright-replace as [setMass], but
     * with no positivity guard: [create] never validates radius sign either, so an edit doesn't
     * invent a new range check the rest of this class doesn't already enforce. Also the write
     * side of "a particle with no radius can have one added via edit" — there's no unset state
     * to preserve here, just NaN like any other radius value. */
    fun setRadius(id: Int, expr: ScalarExpr, t: Double): Boolean {
        val slot = slotOf(id)
        val raw = expr.evaluate(t)
        if (raw.isNaN() || raw.isInfinite()) return false
        radiusArr[slot] = raw
        setOrClearExpr(radiusExprs, id, expr)
        setOrClearSource(radiusSourceById, id, expr)
        return true
    }
    // --- §12.7 sleeping -------------------------------------------------------------------

    /** Whether [id] is asleep (§12.7): frozen where it is, skipped by integration and by the
     * per-particle field forces, until something wakes it. Not a constraint (§6) - the engine
     * puts it to sleep and wakes it, see [particlesim.collision.SleepSystem]. */
    fun isAsleep(id: Int): Boolean = asleepSlots.get(slotOf(id))

    internal fun isAsleepAt(slot: Int): Boolean = asleepSlots.get(slot)

    /** Puts [id] to sleep, stopping it dead. */
    fun sleep(id: Int) {
        val slot = slotOf(id)
        asleepSlots.set(slot)
        velX[slot] = 0.0; velY[slot] = 0.0; velZ[slot] = 0.0
        angX[slot] = 0.0; angY[slot] = 0.0; angZ[slot] = 0.0
    }

    /** Wakes [id] (if asleep), and starts its time at rest again from zero, so it has to be
     * at rest a full rest duration before it sleeps again. */
    fun wake(id: Int) {
        val slot = slotOf(id)
        asleepSlots.clear(slot)
        restTimeArr[slot] = 0.0
    }

    /** How many particles are asleep. */
    val asleepCount: Int get() = asleepSlots.cardinality()

    /** How long [id] has been continuously at rest while awake, s. */
    fun restTime(id: Int): Double = restTimeArr[slotOf(id)]

    fun setRestTime(id: Int, seconds: Double) {
        restTimeArr[slotOf(id)] = seconds
    }

    fun lifetime(id: Int): Double? = slotOf(id).let { lifetimeArr[it] }.let { if (it.isNaN()) null else it }
    fun spawnTime(id: Int): Double = spawnTimeArr[slotOf(id)]

    /** Visible to `particlesim.physics` (module-scoped): force accumulators are indexed the
     * same way as these backing arrays (§9.3), so the integrator needs id→slot too. */
    internal fun slotOf(id: Int): Int =
        idToSlot[id] ?: throw IllegalArgumentException("no such particle: $id")

    /** Current id-assignment counter — needed by checkpoint capture (§9.5), since it isn't
     * recoverable from the live/alive id set alone (see [advanceNextIdTo]). */
    internal val nextIdValue: Int get() = nextId

    /**
     * Rebuilds one particle's live state directly from checkpoint data (§9.5), bypassing the
     * normal [create] id-assignment path — every id here is already fixed by the checkpoint,
     * not newly minted. [mass] is taken as a plain already-evaluated `Double` rather than a
     * [ScalarExpr]: a deliberate deviation from §9.5's own list of what a checkpoint captures
     * (which says mass is *not* captured, "recomputed from expression"). That's correct for a
     * mass that's a genuinely re-evaluable function shared across particles, but an
     * emitter-spawned particle's mass (§14.1) is sampled *once* from a [particlesim.lifecycle.ScalarDistribution]
     * at spawn time and baked in as a particle-specific constant — there is no shared
     * expression left to re-evaluate for a particle that already existed before the
     * checkpoint, so the sampled value itself has to be captured. A particle whose mass is a
     * genuine time-varying expression (`ScalarExpr.OfTime`) doesn't survive a checkpoint
     * round-trip with that time-variance intact — it comes back as a constant fixed at the
     * checkpoint's value. Undocumented gap in general, but harmless for now: no worked example
     * built so far gives emitter-spawned particles a dynamic mass.
     */
    internal fun restoreParticle(
        id: Int,
        position: Vector3,
        velocity: Vector3,
        mass: Double,
        radius: Double?,
        spawnTime: Double,
        lifetime: Double?,
        angularVelocity: Vector3 = Vector3.ZERO,
        orientation: DoubleArray = doubleArrayOf(1.0, 0.0, 0.0, 0.0),
    ) {
        require(!idToSlot.containsKey(id)) { "particle $id already exists" }
        val slot = if (freeSlots.isNotEmpty()) freeSlots.removeLast() else allocateSlot()

        idToSlot[id] = slot
        slotToId[slot] = id

        posX[slot] = position.x; posY[slot] = position.y; posZ[slot] = position.z
        velX[slot] = velocity.x; velY[slot] = velocity.y; velZ[slot] = velocity.z
        accX[slot] = 0.0; accY[slot] = 0.0; accZ[slot] = 0.0
        angX[slot] = angularVelocity.x; angY[slot] = angularVelocity.y; angZ[slot] = angularVelocity.z
        rotW[slot] = orientation[0]; rotX[slot] = orientation[1]; rotY[slot] = orientation[2]; rotZ[slot] = orientation[3]

        massArr[slot] = mass
        radiusArr[slot] = radius ?: Double.NaN
        spawnTimeArr[slot] = spawnTime
        lifetimeArr[slot] = lifetime ?: Double.NaN
        asleepSlots.clear(slot)
        restTimeArr[slot] = 0.0
        // No expr map entries: a restored particle's mass/radius/lifetime are always treated
        // as constants (see this method's own doc comment above).
    }

    /** Moves the id-assignment counter forward to at least [id] (§9.5's checkpoint-resume
     * needs this restored explicitly — it can't be inferred from the live particle set alone,
     * since ids are never reused (§14.3): if the highest-numbered particles happened to
     * already be destroyed before the checkpoint was taken, `max(aliveIds) + 1` would
     * under-count and a future emitter spawn could collide with a still-referenced dead id). */
    internal fun advanceNextIdTo(id: Int) {
        require(id >= nextId) { "cannot move nextId backward: current=$nextId, requested=$id" }
        nextId = id
    }

    private fun setOrClearExpr(map: MutableMap<Int, ScalarExpr.OfTime>, id: Int, expr: ScalarExpr?) {
        if (expr is ScalarExpr.OfTime) map[id] = expr else map.remove(id)
    }

    private fun setOrClearSource(map: MutableMap<Int, String>, id: Int, expr: ScalarExpr?) {
        val source = expr?.source
        if (source != null) map[id] = source else map.remove(id)
    }

    /** Every live particle id with a known mass expression source, for
     * [particlesim.debug.BinaryFrame]'s §10.4 read path - a read-only view, not a snapshot copy,
     * since it's consumed fresh every frame and never retained by the caller. */
    fun massSources(): Map<Int, String> = massSourceById

    /** [massSources]' radius counterpart. */
    fun radiusSources(): Map<Int, String> = radiusSourceById

    private fun evaluateMassGuarded(expr: ScalarExpr, t: Double, id: Int): Double {
        val raw = expr.evaluate(t)
        if (raw.isNaN() || raw.isInfinite()) {
            throw IllegalStateException("particle $id: mass expression evaluated to $raw at t=$t")
        }
        if (raw <= 0.0) {
            if (expr is ScalarExpr.Constant) {
                throw IllegalArgumentException("particle $id: constant mass must be positive, was $raw")
            }
            onWarning("particle $id: mass evaluated to $raw at t=$t, clamped to $MASS_EPSILON")
            return MASS_EPSILON
        }
        return raw
    }

    companion object {
        const val MASS_EPSILON = 1e-9
    }

    private fun allocateSlot(): Int {
        val slot = slotToId.size
        slotToId.add(-1)
        posX.add(0.0); posY.add(0.0); posZ.add(0.0)
        velX.add(0.0); velY.add(0.0); velZ.add(0.0)
        accX.add(0.0); accY.add(0.0); accZ.add(0.0)
        angX.add(0.0); angY.add(0.0); angZ.add(0.0)
        rotW.add(1.0); rotX.add(0.0); rotY.add(0.0); rotZ.add(0.0)
        massArr.add(0.0)
        radiusArr.add(Double.NaN)
        spawnTimeArr.add(0.0)
        lifetimeArr.add(Double.NaN)
        restTimeArr.add(0.0)
        return slot
    }
}
