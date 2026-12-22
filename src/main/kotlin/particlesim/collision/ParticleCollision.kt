package particlesim.collision

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.physics.Constraint
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * One group-vs-group particle-particle collision rule (§12.3, §12.4's "sphere-sphere
 * (particle-particle)" narrow phase, §12.5). [groupB] defaults to [groupA] — the common "this
 * group collides with itself" case from §12.3's own example ("debris... with each other") —
 * rather than requiring a second, identical group name at every call site.
 *
 * A rule with [groupA] different from [groupB] assumes the two groups are otherwise disjoint:
 * a particle that happens to be a member of both would be checked against itself twice (once
 * from each side), which the same-group case explicitly avoids via its own triangular pairing.
 * Every group in this codebase's shape library so far is exactly one of "the whole shape" or
 * "one part of it," never both at once for two groups sharing a rule, so this hasn't come up in
 * practice — worth revisiting only once a scenario actually needs overlapping collision groups.
 */
data class ParticleCollisionRule(
    val groupA: String,
    val groupB: String = groupA,
    val restitution: Double,
    val compressionDamping: Double = 0.0,
    val extensionDamping: Double = 0.0,
    /** Fraction of penetration corrected per step (§13.4), split between the two particles by
     * inverse mass — the lighter one (or the only finite-mass one, if the other is pinned)
     * moves more. */
    val correctionFactor: Double = 0.2,
    /** Coulomb friction (§12.5) — see [ParticleColliderRule]'s own doc comment for the
     * static-vs-kinetic split and why static friction is a per-step *fractional* arrest rather
     * than a hard stop. Both default to `0.0` (frictionless). */
    val staticFriction: Double = 0.0,
    val kineticFriction: Double = 0.0,
    /** Coulomb's limit on [staticFriction] - see [ParticleColliderRule.staticLimit]. Against the
     * contact's whole normal impulse over the step's passes so far. */
    val staticLimit: Double = Double.POSITIVE_INFINITY,
    /** Rolling contacts (§12.5) - see [ParticleColliderRule.rolling]: friction at the contact
     * point, spinning both particles. Off by default. */
    val rolling: Boolean = false,
    /** Rolling resistance (§12.5), with [rolling] - see [ParticleColliderRule.rollingResistance];
     * against the two particles' relative roll, with their contact's reduced radius. */
    val rollingResistance: Double = 0.0,
)

/**
 * Resolves particle-vs-particle contacts, mirroring [CollisionSystem]/[SurfaceCollisionSystem]'s
 * own "caller runs this after [particlesim.physics.Integrator.step]" contract and
 * [restVelocity]/[restPenetration] resting-contact clamp (§12.7).
 *
 * Unlike either of those, both sides of a contact here are ordinary dynamic particles — a
 * genuine two-body impulse, not one dynamic side and one infinite-mass/static side — *unless*
 * one side is under an active [Constraint] that pins it (§12.5: "constrained particles behave
 * as infinite mass in collision response, ... never themselves moved by a collision"). This is
 * why [resolve] takes the step's live `constraints` list, not just `store`/`groups` like its
 * siblings: it's the only way to know, for *this* step, which particle ids a
 * [particlesim.physics.FixedPosition]/[particlesim.physics.FixedVelocity]/
 * [particlesim.physics.DragConstraint] currently pins, via [Constraint.pinnedIds].
 *
 * **Broad phase**: candidate pairs are generated via [SpatialGrid] (§9.3, §12.4) rather than a
 * brute-force double loop — [ParticleCollisionDebugDemo] scaled to a few thousand particles is
 * this structure's first real consumer, exactly the "revisit once a scenario's particle count
 * makes O(n²) the actual bottleneck" trigger this was deliberately deferred behind. This is
 * collision-only: [particlesim.physics.NBodyGravity] is not wired to this or any other spatial
 * index, deliberately — see [SpatialGrid]'s own doc comment on why the same technique isn't
 * valid for gravity's unbounded interaction range.
 */
class ParticleCollisionSystem(
    private val rules: List<ParticleCollisionRule>,
    private val restVelocity: Double = 0.01,
    private val restPenetration: Double = 0.005,
    /** Passes over the contacts each step (§12.5): one is a single sweep, as before. A pile
     * many grains deep needs several - each pass passes the support down one more layer, so
     * with one the pile stays soft, spreads and can't hold a slope. The candidate pairs are
     * found once a step and every pass re-reads the live positions; pass one is exactly the
     * single sweep. */
    private val iterations: Int = 1,
    /** §12.7: a sleeping particle is woken by a neighbour moving faster than this that touches
     * it (or comes within [SleepSystem.WAKE_GAP] of touching); otherwise it holds still as if
     * pinned, so a particle resting on a sleeping heap rests on it as on solid ground. */
    private val wakeSpeed: Double = SleepSystem.WAKE_SPEED,
    /** Searches for candidate pairs side by side on this pool, if given - the same pairs, in the
     * same order (§9.3, §11). The passes themselves run in order, one contact after another. */
    private val executor: java.util.concurrent.ExecutorService? = null,
) {
    init {
        require(iterations >= 1) { "iterations must be at least 1, was $iterations" }
    }

    /** [afterEachPass], if given, runs after every pass - e.g. a wall's contacts
     * ([CollisionSystem.resolve]), so a chain of contacts ending at the wall is solved as a whole,
     * not the wall once after the passes. */
    fun resolve(store: ParticleStore, groups: Groups, constraints: List<Constraint>, afterEachPass: (() -> Unit)? = null) {
        val pinnedIds = HashSet<Int>()
        for (constraint in constraints) pinnedIds += constraint.pinnedIds(groups)

        // Each rule's pairs are found just before its first pass, after the rules before it have
        // responded - exactly as a single sweep always did - and kept for the later passes.
        val pairsByRule = arrayOfNulls<PairList>(rules.size)
        repeat(iterations) {
            for ((r, rule) in rules.withIndex()) {
                val pairs = pairsByRule[r] ?: candidatePairs(store, groups, rule).also { pairsByRule[r] = it }
                resolvePairs(store, pairs, rule, pinnedIds)
            }
            afterEachPass?.invoke()
        }
        lastPairs = pairsByRule
        lastPinned = pinnedIds
    }

    private var lastPairs: Array<PairList?> = emptyArray()
    private var lastPinned: Set<Int> = emptySet()

    /**
     * Shock propagation (Guendelman, Bridson & Fedkiw 2003), for deep piles: one more sweep over
     * the last [resolve]'s contacts, from the bottom up ([up] the way out of the pile, against
     * gravity), each pair's lower particle treated as immovable - the upper one's approach on it is
     * stopped and nothing else changes. Call it after the colliders the pile stands on have
     * stopped its bottom layer.
     *
     * Why: each pass of [resolve] carries support down only one layer, so in a pile many particles
     * deep a few passes never cancel what gravity adds each step - every particle carries a
     * standing downward velocity (a few steps' worth of gravity) that the overlap correction
     * keeps undoing. The pile looks still but isn't: it never sleeps (§12.7), and it presses on
     * any opening like a liquid's head, so grain drains from a hopper like water instead of at
     * the steady rate real grain does. Bottom up, one sweep carries the support all the way.
     *
     * It gives up momentum conservation for that (the lower particle isn't pushed back), which is
     * the method's known trade; a falling particle landing on a pile is stopped no harder than the
     * passes already stop it, and particles moving apart are untouched. It also stops the push
     * of what's above from reaching what's below, which in a dense *flowing* mass (grain in a
     * hopper, pressing toward the outlet) throttles the flow - so [supports] picks which lower
     * particles carry support (e.g. only a heap's, not a draining hopper's).
     */
    fun propagateSupport(store: ParticleStore, up: Vector3, supports: (lowerId: Int) -> Boolean = { true }) {
        for (pairs in lastPairs) {
            if (pairs == null || pairs.size == 0) continue
            // Only pairs that touch can change: the sweep moves no particle, so which touch is
            // settled before it starts, and leaving the rest out of the sort changes nothing.
            var touching = IntArray(pairs.size); var m = 0
            for (k in 0 until pairs.size) {
                // The very test the loop below makes (upper minus lower, or the other way: the same
                // distance), so exactly the pairs it would have gone on with.
                val sa = pairs.sa[k]; val sb = pairs.sb[k]
                val rA = store.radiusAt(sa); val rB = store.radiusAt(sb)
                if (rA.isNaN() || rB.isNaN()) continue
                val dx = store.xAt(sa) - store.xAt(sb); val dy = store.yAt(sa) - store.yAt(sb); val dz = store.zAt(sa) - store.zAt(sb)
                val dist = sqrt(dx * dx + dy * dy + dz * dz)
                if (dist > 1e-12 && dist < rA + rB) touching[m++] = k
            }
            if (m == 0) continue
            touching = touching.copyOf(m)
            // Each pair at the height of its lower end, lowest first; ties in pair order (§11).
            val height = DoubleArray(m) { i ->
                val k = touching[i]
                val ha = store.xAt(pairs.sa[k]) * up.x + store.yAt(pairs.sa[k]) * up.y + store.zAt(pairs.sa[k]) * up.z
                val hb = store.xAt(pairs.sb[k]) * up.x + store.yAt(pairs.sb[k]) * up.y + store.zAt(pairs.sb[k]) * up.z
                min(ha, hb)
            }
            val order = ascending(height)
            for (i in order) {
                val k = touching[i]
                var upper = pairs.sa[k]; var lower = pairs.sb[k]
                var upperId = pairs.a[k]
                var lowerId = pairs.b[k]
                val hUpper = store.xAt(upper) * up.x + store.yAt(upper) * up.y + store.zAt(upper) * up.z
                val hLower = store.xAt(lower) * up.x + store.yAt(lower) * up.y + store.zAt(lower) * up.z
                if (hUpper < hLower) { val s = upper; upper = lower; lower = s; upperId = pairs.b[k]; lowerId = pairs.a[k] }
                if (store.isAsleepAt(upper) || upperId in lastPinned) continue
                val rU = store.radiusAt(upper); val rL = store.radiusAt(lower)
                if (rU.isNaN() || rL.isNaN()) continue
                val dx = store.xAt(upper) - store.xAt(lower)
                val dy = store.yAt(upper) - store.yAt(lower)
                val dz = store.zAt(upper) - store.zAt(lower)
                val dist = sqrt(dx * dx + dy * dy + dz * dz)
                if (dist <= 1e-12 || dist >= rU + rL) continue
                val nx = dx / dist; val ny = dy / dist; val nz = dz / dist
                val rel = (store.vxAt(upper) - store.vxAt(lower)) * nx + (store.vyAt(upper) - store.vyAt(lower)) * ny +
                    (store.vzAt(upper) - store.vzAt(lower)) * nz
                // Asked last, only of pairs that would change: it may cost more than all the above.
                if (rel >= 0.0 || !supports(lowerId)) continue
                store.setVelocityAt(upper, store.vxAt(upper) - rel * nx, store.vyAt(upper) - rel * ny, store.vzAt(upper) - rel * nz)
            }
        }
    }

    /** The indices of [key], lowest key first, ties in index order (keys ordered as
     * [Double.compareTo] orders them): a stable radix sort, eight bits a pass, on each key's bits
     * mapped so that unsigned order is the doubles' order. */
    private fun ascending(key: DoubleArray): IntArray {
        val n = key.size
        val bits = LongArray(n) { k ->
            val b = java.lang.Double.doubleToLongBits(key[k])
            if (b < 0) b.inv() else b xor Long.MIN_VALUE
        }
        var src = IntArray(n) { it }
        var dst = IntArray(n)
        val count = IntArray(257)
        for (pass in 0 until 8) {
            val shift = 8 * pass
            java.util.Arrays.fill(count, 0)
            for (k in 0 until n) count[((bits[k] ushr shift) and 0xFF).toInt() + 1]++
            if (count[((bits[0] ushr shift) and 0xFF).toInt() + 1] == n) continue // all alike: nothing moves
            for (d in 0 until 256) count[d + 1] += count[d]
            for (k in 0 until n) { val i = src[k]; dst[count[((bits[i] ushr shift) and 0xFF).toInt()]++] = i }
            val swap = src; src = dst; dst = swap
        }
        return src
    }

    private fun resolvePairs(store: ParticleStore, pairs: PairList, rule: ParticleCollisionRule, pinnedIds: Set<Int>) {
        // Storage slots, not ids, in the loop: no particle is made or destroyed during a
        // resolve, so each pair's slots hold for the whole step.
        for (k in 0 until pairs.size) {
            val a = pairs.a[k]
            val b = pairs.b[k]
            val sa = pairs.sa[k]
            val sb = pairs.sb[k]
            val radiusA = store.radiusAt(sa)
            val radiusB = store.radiusAt(sb)
            if (radiusA.isNaN() || radiusB.isNaN()) continue
            val dx = store.xAt(sa) - store.xAt(sb)
            val dy = store.yAt(sa) - store.yAt(sb)
            val dz = store.zAt(sa) - store.zAt(sb)
            val dist = sqrt(dx * dx + dy * dy + dz * dz)
            val penetration = (radiusA + radiusB) - dist
            if (penetration > -SleepSystem.WAKE_GAP * (radiusA + radiusB) && store.isAsleepAt(sa) != store.isAsleepAt(sb)) wakeIfDisturbed(store, a, b)
            if (penetration <= 0.0) continue
            // Degenerate only when the two centers coincide exactly; an arbitrary normal
            // here is no worse than SphereCollider's own coincident-centers fallback.
            if (dist > 1e-12) {
                val inv = 1.0 / dist
                respond(store, pairs, k, dx * inv, dy * inv, dz * inv, penetration, rule, pinnedIds)
            } else {
                respond(store, pairs, k, 0.0, 1.0, 0.0, penetration, rule, pinnedIds)
            }
        }
    }

    /** §12.7: if one of [a] and [b] is asleep and the other is moving faster than [wakeSpeed]
     * (closing on it, or pulling away from under it), the sleeper wakes. */
    private fun wakeIfDisturbed(store: ParticleStore, a: Int, b: Int) {
        val aAsleep = store.isAsleep(a)
        if (aAsleep == store.isAsleep(b)) return
        val (sleeper, mover) = if (aAsleep) a to b else b to a
        if (store.velocity(mover).length() > wakeSpeed) store.wake(sleeper)
    }

    /**
     * Grid-accelerated replacement for what used to be a brute-force `i<j` (same-group) /
     * full-cross-product (cross-group) double loop. [SpatialGrid] only narrows *which* pairs are
     * considered — completeness for the positions at the moment the grid is built is guaranteed
     * by its cell-size contract (see its own doc comment) — but [respond] mutates the store as
     * [resolve] iterates the pairs this returns, so a pair that only comes into contact *after*
     * an earlier pair's penetration correction (never a candidate here, since the grid was built
     * before that correction happened) is silently missed, where the old brute-force loop's
     * live position re-read would occasionally have caught it. Accepted, not fixed - see
     * [SpatialGrid]'s own doc comment. Independently of that gap, pair order still has to match
     * the old brute-force order exactly for results to be identical whenever several contacts
     * that *are* candidates involve the same particle in one step (see [SpatialGridRegressionTest]).
     * That's why each particle's neighbor query result is sorted back into ascending list-index
     * order before being emitted, rather than left in the grid's arbitrary bucket order: same-group
     * emits `(i, j)` with `i < j` exactly like the old `for i; for j in i+1..size` did, and
     * cross-group emits `(a, b)` with `b`'s membersB-index ascending for each `a` in turn, exactly
     * like the old `for a; for b` did.
     */
    private fun candidatePairs(store: ParticleStore, groups: Groups, rule: ParticleCollisionRule): PairList {
        // §10.4 group disable: either side disabled means nothing to collide on that side, so
        // the whole rule contributes no pairs this step.
        if (!groups.isEnabled(rule.groupA) || !groups.isEnabled(rule.groupB)) return PairList()
        val membersA = groups.membersOf(rule.groupA).toList()
        if (rule.groupA == rule.groupB) return sameGroupCandidates(store, membersA)
        val membersB = groups.membersOf(rule.groupB).toList()
        return crossGroupCandidates(store, membersA, membersB)
    }

    private fun maxRadius(store: ParticleStore, ids: List<Int>): Double =
        ids.maxOfOrNull { store.radius(it) ?: 0.0 } ?: 0.0

    private fun sameGroupCandidates(store: ParticleStore, members: List<Int>): PairList {
        // Twice the largest radius in play: two spheres can only overlap if their centers are
        // within radiusA + radiusB of each other, and that sum is never more than 2 * the max.
        val maxR = maxRadius(store, members)
        val cellSize = 2.0 * maxR
        if (cellSize <= 0.0) return PairList() // no member has a radius - nothing can ever overlap

        // The grid holds each member's index in [members], not its id, so a neighbour query
        // gives indices straight back - no id-to-index lookups.
        val grid = SpatialGrid(cellSize)
        val positions = arrayOfNulls<Vector3>(members.size)
        val radii = DoubleArray(members.size)
        val asleep = BooleanArray(members.size)
        val slots = IntArray(members.size)
        for ((i, id) in members.withIndex()) {
            slots[i] = store.slotOf(id)
            asleep[i] = store.isAsleepAt(slots[i])
            val r = store.radius(id) ?: 0.0
            if (r > 0.0) {
                val p = store.position(id)
                positions[i] = p
                radii[i] = r
                grid.insert(i, p)
            }
        }

        val margin = PAIR_MARGIN * maxR
        // Each particle's search is independent: with an executor, contiguous runs of particles
        // are searched side by side, a fixed number of runs whatever the thread count, and their
        // pairs joined in order - the same list as one search (§11).
        val exec = executor
        if (exec == null || members.size < 2 * SEARCH_CHUNKS) {
            return searchPairs(members, positions, radii, asleep, slots, grid, margin, 0, members.size)
        }
        val runs = (0 until SEARCH_CHUNKS).map { c ->
            val from = members.size * c / SEARCH_CHUNKS; val to = members.size * (c + 1) / SEARCH_CHUNKS
            exec.submit<PairList> { searchPairs(members, positions, radii, asleep, slots, grid, margin, from, to) }
        }
        val pairs = PairList()
        for (run in runs) {
            val part = try { run.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
            for (k in 0 until part.size) pairs.add(part.a[k], part.b[k], part.sa[k], part.sb[k])
        }
        return pairs
    }

    /** The candidate pairs of members [from] until [to] with those after them (and sleepers before). */
    private fun searchPairs(
        members: List<Int>, positions: Array<Vector3?>, radii: DoubleArray, asleep: BooleanArray, slots: IntArray,
        grid: SpatialGrid, margin: Double, from: Int, to: Int,
    ): PairList {
        val pairs = PairList()
        var js = IntArray(64)
        for (i in from until to) {
            val p = positions[i] ?: continue
            // Two sleepers can't disturb each other (§12.7), so a sleeper looks for nothing; its
            // pairs with awake neighbours come from their side - every awake pair once (j > i)
            // and every awake-asleep pair once. With nothing asleep this is the plain j > i.
            if (asleep[i]) continue
            var n = 0
            grid.forEachNeighbor(p) { j ->
                if (j > i || (j < i && asleep[j])) {
                    // Too far apart to touch (or come near enough to wake) this step.
                    val q = positions[j]!!
                    val reach = (radii[i] + radii[j]) * (1 + SleepSystem.WAKE_GAP) + margin
                    val dx = p.x - q.x; val dy = p.y - q.y; val dz = p.z - q.z
                    if (dx * dx + dy * dy + dz * dz <= reach * reach) {
                        if (n == js.size) js = js.copyOf(2 * n)
                        js[n++] = j
                    }
                }
            }
            java.util.Arrays.sort(js, 0, n)
            val a = members[i]
            for (k in 0 until n) pairs.add(a, members[js[k]], slots[i], slots[js[k]])
        }
        return pairs
    }

    private fun crossGroupCandidates(store: ParticleStore, membersA: List<Int>, membersB: List<Int>): PairList {
        val cellSize = 2.0 * maxOf(maxRadius(store, membersA), maxRadius(store, membersB))
        if (cellSize <= 0.0) return PairList()

        val grid = SpatialGrid(cellSize)
        val indexOfB = HashMap<Int, Int>(membersB.size)
        for ((i, id) in membersB.withIndex()) {
            indexOfB[id] = i
            if ((store.radius(id) ?: 0.0) > 0.0) grid.insert(id, store.position(id))
        }

        val pairs = PairList()
        for (a in membersA) {
            if ((store.radius(a) ?: 0.0) <= 0.0) continue
            val aAsleep = store.isAsleep(a)
            val js = grid.neighbors(store.position(a)).mapNotNull { indexOfB[it] }
                .filter { membersB[it] != a && !(aAsleep && store.isAsleep(membersB[it])) }.sorted()
            for (j in js) pairs.add(a, membersB[j], store.slotOf(a), store.slotOf(membersB[j]))
        }
        return pairs
    }

    private fun respond(
        store: ParticleStore,
        pairs: PairList,
        k0: Int,
        nx: Double,
        ny: Double,
        nz: Double,
        penetration: Double,
        rule: ParticleCollisionRule,
        pinnedIds: Set<Int>,
    ) {
        val a = pairs.a[k0]; val b = pairs.b[k0]
        val sa = pairs.sa[k0]; val sb = pairs.sb[k0]
        // A sleeper still asleep here wasn't disturbed: it holds like a pinned particle.
        val invMassA = if ((pinnedIds.isNotEmpty() && a in pinnedIds) || store.isAsleepAt(sa)) 0.0 else 1.0 / store.massAt(sa)
        val invMassB = if ((pinnedIds.isNotEmpty() && b in pinnedIds) || store.isAsleepAt(sb)) 0.0 else 1.0 / store.massAt(sb)
        val invMassSum = invMassA + invMassB
        if (invMassSum <= 0.0) return // both sides pinned - an immovable object meeting one

        val vax = store.vxAt(sa); val vay = store.vyAt(sa); val vaz = store.vzAt(sa)
        val vbx = store.vxAt(sb); val vby = store.vyAt(sb); val vbz = store.vzAt(sb)
        // The normal points from b toward a, matching Contact's "away from the collider, toward
        // the particle" convention with b standing in for the collider side: relVel < 0 means
        // a is closing on b, exactly the sign convention ParticleColliderRule/
        // SurfaceCollisionSystem already use.
        val rx = vax - vbx; val ry = vay - vby; val rz = vaz - vbz
        val relVel = rx * nx + ry * ny + rz * nz
        val isResting = abs(relVel) < restVelocity && penetration < restPenetration

        val newRelVel = when {
            isResting -> 0.0
            relVel < 0.0 -> -rule.restitution * relVel / sqrt(1.0 + rule.compressionDamping)
            else -> relVel / sqrt(1.0 + rule.extensionDamping)
        }
        val deltaRelVel = newRelVel - relVel
        val impulse = deltaRelVel / invMassSum
        pairs.normalImpulse[k0] += abs(impulse)

        if (rule.rolling) {
            rollingFriction(store, pairs, k0, nx, ny, nz, relVel, rx, ry, rz, isResting, impulse, invMassA, invMassB, rule,
                vax, vay, vaz, vbx, vby, vbz)
            correct(store, sa, sb, nx, ny, nz, penetration, rule, invMassA, invMassB, invMassSum)
            return
        }

        // Without rolling, the same invMassSum scalar applies to any direction (no rotational
        // inertia), so friction reuses it exactly like the normal impulse above.
        val tx = rx - nx * relVel; val ty = ry - ny * relVel; val tz = rz - nz * relVel
        val tangentialSpeed = sqrt(tx * tx + ty * ty + tz * tz)
        var fx = 0.0; var fy = 0.0; var fz = 0.0
        if (tangentialSpeed > 1e-9) {
            if (isResting) {
                if (rule.staticFriction > 0.0) {
                    var k = -rule.staticFriction.coerceIn(0.0, 1.0) / invMassSum
                    if (rule.staticLimit != Double.POSITIVE_INFINITY) {
                        val budget = (rule.staticLimit * pairs.normalImpulse[k0] - pairs.frictionImpulse[k0]).coerceAtLeast(0.0)
                        if (-k * tangentialSpeed > budget) k = -budget / tangentialSpeed
                        pairs.frictionImpulse[k0] += -k * tangentialSpeed
                    }
                    fx = tx * k; fy = ty * k; fz = tz * k
                }
            } else if (rule.kineticFriction > 0.0) {
                val inv = 1.0 / tangentialSpeed
                val maxStopImpulse = tangentialSpeed / invMassSum
                // Coulomb's limit is on the contact's whole normal impulse this step, over all
                // the passes - not just this pass's, which after the first is nearly nothing
                // (the first pass has already stopped the approach), leaving a deep pile next
                // to no friction in its later passes. With one pass it's the same thing.
                val budget = (rule.kineticFriction * pairs.normalImpulse[k0] - pairs.frictionImpulse[k0]).coerceAtLeast(0.0)
                val frictionMag = min(budget, maxStopImpulse)
                pairs.frictionImpulse[k0] += frictionMag
                fx = (tx * inv) * -frictionMag; fy = (ty * inv) * -frictionMag; fz = (tz * inv) * -frictionMag
            }
        }
        val jx = nx * impulse + fx; val jy = ny * impulse + fy; val jz = nz * impulse + fz
        store.setVelocityAt(sa, vax + jx * invMassA, vay + jy * invMassA, vaz + jz * invMassA)
        store.setVelocityAt(sb, vbx - jx * invMassB, vby - jy * invMassB, vbz - jz * invMassB)

        correct(store, sa, sb, nx, ny, nz, penetration, rule, invMassA, invMassB, invMassSum)
    }

    private fun correct(
        store: ParticleStore, sa: Int, sb: Int, nx: Double, ny: Double, nz: Double, penetration: Double,
        rule: ParticleCollisionRule, invMassA: Double, invMassB: Double, invMassSum: Double,
    ) {
        val correction = penetration * rule.correctionFactor
        val ca = correction * (invMassA / invMassSum)
        val cb = correction * (invMassB / invMassSum)
        store.setPositionAt(sa, store.xAt(sa) + nx * ca, store.yAt(sa) + ny * ca, store.zAt(sa) + nz * ca)
        store.setPositionAt(sb, store.xAt(sb) - nx * cb, store.yAt(sb) - ny * cb, store.zAt(sb) - nz * cb)
    }

    /**
     * Friction for a [ParticleCollisionRule.rolling] contact, applied to both particles' velocity
     * and spin: against the slip at the contact point, `(v_a - v_b) - (r_a ω_a + r_b ω_b)×n`.
     * A tangential impulse `j` there changes the slip by `j (1/m_a + 1/m_b + r_a²/I_a + r_b²/I_b)`
     * = `3.5 j (1/m_a + 1/m_b)` for solid spheres, and spins each by `Δω = ∓r/I n×j`. Then
     * rolling resistance: an angular impulse against their relative roll, at most
     * `rollingResistance · r_a r_b/(r_a + r_b) · N`. Coulomb's limits use this pass's normal
     * impulse [pressed] together with the step's earlier ones, as [respond] does.
     */
    private fun rollingFriction(
        store: ParticleStore, pairs: PairList, k0: Int, nx: Double, ny: Double, nz: Double,
        relVel: Double, rx: Double, ry: Double, rz: Double, isResting: Boolean, impulse: Double,
        invMassA: Double, invMassB: Double, rule: ParticleCollisionRule,
        vax: Double, vay: Double, vaz: Double, vbx: Double, vby: Double, vbz: Double,
    ) {
        val pressed = abs(impulse)
        val sa = pairs.sa[k0]; val sb = pairs.sb[k0]
        val ra = store.radiusAt(sa); val rb = store.radiusAt(sb)
        val wax = store.wxAt(sa); val way = store.wyAt(sa); val waz = store.wzAt(sa)
        val wbx = store.wxAt(sb); val wby = store.wyAt(sb); val wbz = store.wzAt(sb)
        // (r_a ω_a + r_b ω_b) × n
        val sx = ra * wax + rb * wbx; val sy = ra * way + rb * wby; val sz = ra * waz + rb * wbz
        val slipX = rx - nx * relVel - (sy * nz - sz * ny)
        val slipY = ry - ny * relVel - (sz * nx - sx * nz)
        val slipZ = rz - nz * relVel - (sx * ny - sy * nx)
        val slipSpeed = sqrt(slipX * slipX + slipY * slipY + slipZ * slipZ)
        val invEff = ROLLING_SLIP * (invMassA + invMassB)
        var j = 0.0 // the friction impulse's size, against the slip
        if (slipSpeed > 1e-9) {
            val stopImpulse = slipSpeed / invEff
            if (isResting) {
                if (rule.staticFriction > 0.0) {
                    j = rule.staticFriction.coerceIn(0.0, 1.0) * stopImpulse
                    if (rule.staticLimit != Double.POSITIVE_INFINITY) {
                        j = min(j, (rule.staticLimit * pairs.normalImpulse[k0] - pairs.frictionImpulse[k0]).coerceAtLeast(0.0))
                        pairs.frictionImpulse[k0] += j
                    }
                }
            } else if (rule.kineticFriction > 0.0) {
                j = min((rule.kineticFriction * pairs.normalImpulse[k0] - pairs.frictionImpulse[k0]).coerceAtLeast(0.0), stopImpulse)
                pairs.frictionImpulse[k0] += j
            }
        }
        // The impulse on a, F = -j slip/|slip|; b takes -F. With the normal impulse, one write.
        val k = if (j > 0.0) -j / slipSpeed else 0.0
        val fx = slipX * k; val fy = slipY * k; val fz = slipZ * k
        val jx = nx * impulse + fx; val jy = ny * impulse + fy; val jz = nz * impulse + fz
        store.setVelocityAt(sa, vax + jx * invMassA, vay + jy * invMassA, vaz + jz * invMassA)
        store.setVelocityAt(sb, vbx - jx * invMassB, vby - jy * invMassB, vbz - jz * invMassB)
        // n × F: each particle's contact point lies at ∓r n, so both spin by -(2.5/(m r)) n×F.
        val cx = ny * fz - nz * fy; val cy = nz * fx - nx * fz; val cz = nx * fy - ny * fx
        val ka = if (ra > 0.0) SPHERE_SPIN * invMassA / ra else 0.0
        val kb = if (rb > 0.0) SPHERE_SPIN * invMassB / rb else 0.0
        var ax = wax - cx * ka; var ay = way - cy * ka; var az = waz - cz * ka
        var bx = wbx - cx * kb; var by = wby - cy * kb; var bz = wbz - cz * kb

        // Rolling resistance against the relative roll, perpendicular to n.
        val invIa = if (ra > 0.0) SPHERE_SPIN * invMassA / (ra * ra) else 0.0
        val invIb = if (rb > 0.0) SPHERE_SPIN * invMassB / (rb * rb) else 0.0
        if (rule.rollingResistance > 0.0 && invIa + invIb > 0.0 && ra + rb > 0.0) {
            var ox = ax - bx; var oy = ay - by; var oz = az - bz
            val on = ox * nx + oy * ny + oz * nz
            ox -= nx * on; oy -= ny * on; oz -= nz * on
            val roll = sqrt(ox * ox + oy * oy + oz * oz)
            if (roll > 1e-12) {
                val angular = min(rule.rollingResistance * (ra * rb / (ra + rb)) * pressed, roll / (invIa + invIb))
                val u = angular / roll
                ax -= ox * u * invIa; ay -= oy * u * invIa; az -= oz * u * invIa
                bx += ox * u * invIb; by += oy * u * invIb; bz += oz * u * invIb
            }
        }
        store.setAngularVelocityAt(sa, ax, ay, az)
        store.setAngularVelocityAt(sb, bx, by, bz)
    }
}

/** Candidate contact pairs, in order, as parallel arrays of their ids and storage slots - no
 * boxing, and no id lookups in the passes. */
private class PairList {
    var a = IntArray(64)
    var b = IntArray(64)
    var sa = IntArray(64)
    var sb = IntArray(64)
    /** Each contact's normal impulse, and the friction impulse it has used, over the step's
     * passes so far (by mass-free magnitude, as [respond] computes them). */
    var normalImpulse = DoubleArray(64)
    var frictionImpulse = DoubleArray(64)
    var size = 0

    fun add(x: Int, y: Int, slotX: Int, slotY: Int) {
        if (size == a.size) { a = a.copyOf(2 * size); b = b.copyOf(2 * size); sa = sa.copyOf(2 * size); sb = sb.copyOf(2 * size); normalImpulse = normalImpulse.copyOf(2 * size); frictionImpulse = frictionImpulse.copyOf(2 * size) }
        a[size] = x; b[size] = y; sa[size] = slotX; sb[size] = slotY; size++
    }
}

/** Slack, as a fraction of the largest radius, beyond touching (and [SleepSystem.WAKE_GAP])
 * within which a same-group pair stays a candidate for the step's passes: the passes only nudge
 * positions by fractions of an overlap, never this far. */
private const val PAIR_MARGIN = 0.5
/** Runs of particles searched for pairs side by side, with an executor. */
private const val SEARCH_CHUNKS = 8
