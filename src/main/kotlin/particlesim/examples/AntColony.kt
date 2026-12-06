package particlesim.examples

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.physics.ChunkAccumulator
import particlesim.physics.Force
import particlesim.physics.Integrator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A chemical field on the ground (§5.6's agents' shared environment): a square grid of
 * concentrations that ants lay down, smell, and that fades - evaporating with half-life
 * [halfLife] seconds and spreading by diffusion ([diffusion], m²/s) - so a trail no ant renews
 * dies away. Laid at the nearest cell; smelled by bilinear interpolation. Outside the grid it is
 * zero.
 */
class PheromoneField(val halfSize: Double, val cell: Double, val halfLife: Double, val diffusion: Double) {
    val n = (2 * halfSize / cell).toInt() + 1
    private var c = DoubleArray(n * n)
    private var scratch = DoubleArray(n * n)

    private fun index(x: Double, z: Double): Int {
        val i = Math.round((x + halfSize) / cell).toInt()
        val j = Math.round((z + halfSize) / cell).toInt()
        return if (i in 0 until n && j in 0 until n) j * n + i else -1
    }

    /** Lays [amount] at (x, z). */
    fun deposit(x: Double, z: Double, amount: Double) {
        val k = index(x, z)
        if (k >= 0) c[k] += amount
    }

    /** The concentration at (x, z). */
    fun at(x: Double, z: Double): Double {
        val u = (x + halfSize) / cell; val v = (z + halfSize) / cell
        val i = floor(u).toInt(); val j = floor(v).toInt()
        if (i < 0 || j < 0 || i >= n - 1 || j >= n - 1) return 0.0
        val fu = u - i; val fv = v - j
        val k = j * n + i
        return (c[k] * (1 - fu) + c[k + 1] * fu) * (1 - fv) + (c[k + n] * (1 - fu) + c[k + n + 1] * fu) * fv
    }

    /** The concentration at the grid point nearest (x, z) - where [deposit] lays (0 off the grid). */
    fun nearest(x: Double, z: Double): Double {
        val k = index(x, z)
        return if (k >= 0) c[k] else 0.0
    }

    /** The concentration in cell (i, j). */
    fun cell(i: Int, j: Int): Double = c[j * n + i]

    /** Everything laid, in all: concentration × cell area summed. */
    fun total(): Double = c.sum() * cell * cell

    /** Evaporates and spreads it over [dt]. Explicit diffusion, so [dt] must keep
     * `diffusion dt / cell²` under 1/4. */
    fun advance(dt: Double) {
        val r = diffusion * dt / (cell * cell)
        require(r < 0.25) { "diffusion step unstable: $r" }
        val keep = exp(-ln(2.0) * dt / halfLife)
        for (j in 0 until n) for (i in 0 until n) {
            val k = j * n + i
            val here = c[k]
            // Zero-flux edges: a missing neighbour counts as this cell.
            val west = if (i > 0) c[k - 1] else here
            val east = if (i < n - 1) c[k + 1] else here
            val south = if (j > 0) c[k - n] else here
            val north = if (j < n - 1) c[k + n] else here
            scratch[k] = keep * (here + r * (west + east + south + north - 4 * here))
        }
        val t = c; c = scratch; scratch = t
    }
}

/**
 * Ants foraging (§5.6): [ants] workers leave a nest in the middle of a square of bare ground,
 * search, find food at a few piles, and carry it home, laying two trail pheromones as they go -
 * one toward home while they search, one toward food while they carry. Searching ants follow the
 * food trail; carrying ants follow the home trail. Trails nobody renews fade ([PheromoneField]),
 * so a pile's trail goes once it's eaten up, and the colony moves on to the next. With no plan
 * and nothing but these rules, trails form, the nearest pile tends to be worked first, and a
 * rock in the way is walked around.
 *
 * Each ant walks at [WALK] and smells with two antennae and the middle between, [SENSE_DIST] ahead
 * at ±[SENSE_ANGLE]: it turns toward the stronger side (up to [TURN_RATE]), and wanders randomly
 * besides ([WANDER], an angular diffusion). How much it lays fades with the time since it left
 * the nest or the food ([MEMORY]), so the trails grade toward their ends. It smells the nest
 * within [NEST_SMELL] and sees food within [FOOD_SIGHT], and goes straight there. It turns back
 * from the arena's edge and steers off the rock.
 *
 * The ants are particles on the ground, moved by a steering force - relaxing their velocity
 * toward where they head at [WALK] - so they integrate like everything else. Headings, smelling,
 * laying and picking up run between steps in id order with one seeded random stream, so a run is
 * the same for any thread count. Modelling values in the range reported for small ants (body
 * 5 mm, a few cm/s), not one species; trails fade much faster than real ones so a demo shows it.
 *
 * A pile eaten up leaves a food trail to nothing, which would take minutes to fade. An ant that
 * follows it to the empty spot turns for home empty-handed along the home trail, marking the way
 * with a third, repellent pheromone ([noEntry]) - the "no entry" signal Pharaoh's ants lay on an
 * unrewarding branch (Robinson et al., Nature 2005). Searching ants follow the food trail less
 * where it's marked so, and go back to searching elsewhere. With [newFood] on, new piles turn up
 * at random places from time to time ([NEW_PILE_INTERVAL] apart on average, up to [MAX_PILES] at
 * once), each of a random size - drawn from their own random stream, so the ants' don't change.
 */
class AntColony(
    val ants: Int = DEFAULT_ANTS,
    val seed: Long = 7,
    /** Whether the rock lies across the way to the nearest pile. */
    val rock: Boolean = true,
    /** Whether new piles of food turn up from time to time. */
    val newFood: Boolean = true,
    private val integrator: Integrator = Integrator(executor = Integrator.sharedPool),
) {
    val store = ParticleStore()
    val groups = Groups()
    private val random = java.util.Random(seed)

    private val foodRandom = java.util.Random(seed * 31 + 17)

    /** A food pile: where, how much it started with and how much is left (crumbs). */
    class Pile(val position: Vector3, val size: Int, val appeared: Double) {
        var food = size
        /** When it was eaten up - its spot is remembered for a while as empty. */
        var emptiedAt = Double.NaN
    }
    /** The piles with food, and those eaten up in the last [EMPTY_MEMORY] seconds. */
    val piles = ArrayList<Pile>(PILES.map { Pile(it, PILE_FOOD, 0.0) })
    private var nextPile = if (newFood) nextPileDelay() else Double.POSITIVE_INFINITY

    val toHome = PheromoneField(ARENA, CELL, HALF_LIFE, DIFFUSION)
    val toFood = PheromoneField(ARENA, CELL, HALF_LIFE, DIFFUSION)
    /** The repellent "no entry" mark, laid by ants coming back empty-handed. */
    val noEntry = PheromoneField(ARENA, CELL, NO_ENTRY_HALF_LIFE, DIFFUSION)

    val ids: List<Int> = List(ants) {
        val angle = 2 * PI * random.nextDouble()
        val r = NEST_RADIUS * sqrt(random.nextDouble())
        store.create(position = Vector3(r * cos(angle), ANT_RADIUS, r * sin(angle)), mass = ScalarExpr.of(ANT_MASS), radius = ScalarExpr.of(ANT_RADIUS))
            .also { groups.add(ANT_GROUP, it) }
    }
    private val heading = DoubleArray(ants) { 2 * PI * random.nextDouble() }
    private val carrying = BooleanArray(ants)
    /** Coming home empty-handed from a pile found eaten up. */
    private val returningEmpty = BooleanArray(ants)
    /** Seconds since it left the nest (searching) or the food (carrying). */
    private val since = DoubleArray(ants)
    private val desired = Array(ants) { Vector3.ZERO }
    private val indexOf = HashMap<Int, Int>().also { m -> ids.forEachIndexed { i, id -> m[id] = i } }

    /** Crumbs carried home so far. */
    var delivered = 0
        private set

    /** Piles that have turned up since the start, and piles eaten up. */
    var pilesAppeared = 0
        private set
    var pilesEaten = 0
        private set
    private var clock = 0.0

    /** Steers each ant toward its heading at [WALK]: `m (v_want - v) / τ`, horizontal only. */
    private val steering = object : Force {
        override val name = "walking"
        override fun accumulate(store: ParticleStore, groups: Groups, t: Double, chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int) {
            var i = chunkIndex
            while (i < ids.size) {
                val slot = store.slotOf(ids[i])
                val m = store.massAt(slot)
                val want = desired[i]
                chunk.add(slot, m * (want.x - store.vxAt(slot)) / STEER_TIME, 0.0, m * (want.z - store.vzAt(slot)) / STEER_TIME)
                i += chunkCount
            }
        }
    }
    val forces: List<Force> = listOf(steering)

    fun isCarrying(id: Int): Boolean = carrying[indexOf.getValue(id)]

    fun isReturningEmpty(id: Int): Boolean = returningEmpty[indexOf.getValue(id)]

    fun step(t: Double) {
        steer()
        integrator.step(store, groups, forces, emptyList(), t, DT)
        handle()
        toHome.advance(DT)
        toFood.advance(DT)
        noEntry.advance(DT)
        clock += DT
        updatePiles()
    }

    /** Piles with food left. */
    fun livePiles(): List<Pile> = piles.filter { it.food > 0 }

    /** Forgets old empty spots and lets new piles turn up. */
    private fun updatePiles() {
        piles.removeAll { it.food == 0 && clock - it.emptiedAt > EMPTY_MEMORY }
        if (clock < nextPile) return
        nextPile = clock + nextPileDelay()
        if (livePiles().size >= MAX_PILES) return
        // A random spot clear of the nest, the rock, the edge and the other piles; give up after a few tries.
        repeat(20) {
            val angle = 2 * PI * foodRandom.nextDouble()
            val r = NEW_PILE_MIN_DISTANCE + (ARENA - EDGE - 0.08 - NEW_PILE_MIN_DISTANCE) * foodRandom.nextDouble()
            val p = Vector3(r * cos(angle), 0.0, r * sin(angle))
            val clear = (!rock || hypot(p.x - ROCK.x, p.z - ROCK.z) > ROCK_RADIUS + 0.05) &&
                piles.none { hypot(p.x - it.position.x, p.z - it.position.z) < NEW_PILE_SPACING }
            if (clear) {
                val size = NEW_PILE_MIN + foodRandom.nextInt(NEW_PILE_MAX - NEW_PILE_MIN + 1)
                piles += Pile(p, size, clock)
                pilesAppeared++
                return
            }
        }
    }

    private fun nextPileDelay(): Double = -NEW_PILE_INTERVAL * ln(1 - foodRandom.nextDouble())

    private fun steer() {
        val noise = WANDER * sqrt(DT)
        for (i in ids.indices) {
            val p = store.position(ids[i])
            var h = heading[i]
            val homeward = carrying[i] || returningEmpty[i]
            val goal = if (homeward) nestIfSmelled(p) else foodIfSeen(p)
            if (goal != null) {
                h = turnToward(h, kotlin.math.atan2(goal.z - p.z, goal.x - p.x))
            } else {
                val left = trail(homeward, p, h + SENSE_ANGLE)
                val ahead = trail(homeward, p, h)
                val right = trail(homeward, p, h - SENSE_ANGLE)
                // Too faint to smell, or no clear difference: no trail to follow.
                val strongest = maxOf(left, ahead, right)
                if (strongest > DETECT && (left > ahead || right > ahead) && kotlin.math.abs(left - right) > CONTRAST * strongest) {
                    h += if (left > right) TURN_RATE * DT else -TURN_RATE * DT
                }
            }
            h += noise * random.nextGaussian()
            // The arena's edge and the rock: turn away.
            val ahead = Vector3(p.x + LOOK * cos(h), 0.0, p.z + LOOK * sin(h))
            if (kotlin.math.abs(ahead.x) > ARENA - EDGE || kotlin.math.abs(ahead.z) > ARENA - EDGE) {
                h = kotlin.math.atan2(-p.z, -p.x) + (random.nextDouble() - 0.5) * PI / 2
            } else if (rock && hypot(ahead.x - ROCK.x, ahead.z - ROCK.z) < ROCK_RADIUS) {
                val away = kotlin.math.atan2(p.z - ROCK.z, p.x - ROCK.x)
                // Slide round it: turn to the side of the rock the ant is already heading for.
                val side = if (sin(h - away) > 0) 1 else -1
                h = away + side * PI / 2
            }
            heading[i] = h
            desired[i] = Vector3(WALK * cos(h), 0.0, WALK * sin(h))
        }
    }

    private fun turnToward(h: Double, target: Double): Double {
        var d = target - h
        while (d > PI) d -= 2 * PI
        while (d < -PI) d += 2 * PI
        return h + d.coerceIn(-TURN_RATE * DT * 2, TURN_RATE * DT * 2)
    }

    /** The trail an ant follows, smelled at [angle]: the home trail going home; searching, the
     * food trail, less where it's marked "no entry". */
    private fun trail(homeward: Boolean, p: Vector3, angle: Double): Double {
        val x = p.x + SENSE_DIST * cos(angle); val z = p.z + SENSE_DIST * sin(angle)
        return if (homeward) toHome.at(x, z) else (toFood.at(x, z) - NO_ENTRY_WEIGHT * noEntry.at(x, z)).coerceAtLeast(0.0)
    }

    private fun nestIfSmelled(p: Vector3): Vector3? = if (hypot(p.x, p.z) < NEST_SMELL) Vector3.ZERO else null

    private fun foodIfSeen(p: Vector3): Vector3? =
        piles.firstOrNull { it.food > 0 && hypot(p.x - it.position.x, p.z - it.position.z) < FOOD_SIGHT }?.position

    /** Picking up, putting down, laying trail - after the step. */
    private fun handle() {
        for (i in ids.indices) {
            val id = ids[i]
            val p = store.position(id)
            if (rock) {
                // Pushed back out of the rock if it walked in.
                val dx = p.x - ROCK.x; val dz = p.z - ROCK.z; val d = hypot(dx, dz)
                if (d < ROCK_RADIUS && d > 0) store.setPosition(id, Vector3(ROCK.x + dx / d * ROCK_RADIUS, p.y, ROCK.z + dz / d * ROCK_RADIUS))
            }
            since[i] += DT
            if (carrying[i]) {
                if (hypot(p.x, p.z) < NEST_RADIUS) {
                    carrying[i] = false; delivered++; since[i] = 0.0
                    heading[i] += PI
                } else {
                    toFood.deposit(p.x, p.z, DEPOSIT * DT * exp(-since[i] / MEMORY))
                }
            } else if (returningEmpty[i]) {
                if (hypot(p.x, p.z) < NEST_RADIUS) {
                    returningEmpty[i] = false; since[i] = 0.0
                    heading[i] += PI
                } else {
                    noEntry.deposit(p.x, p.z, NO_ENTRY_DEPOSIT * DT * exp(-since[i] / MEMORY))
                }
            } else {
                val pile = piles.firstOrNull { it.food > 0 && hypot(p.x - it.position.x, p.z - it.position.z) < PILE_RADIUS }
                if (pile != null) {
                    pile.food--; carrying[i] = true; since[i] = 0.0
                    heading[i] += PI
                    if (pile.food == 0) { pile.emptiedAt = clock; pilesEaten++ }
                } else if (piles.any { it.food == 0 && hypot(p.x - it.position.x, p.z - it.position.z) < PILE_RADIUS }) {
                    // Nothing left where the trail led: home empty-handed, marking the way.
                    returningEmpty[i] = true; since[i] = 0.0
                    heading[i] += PI
                } else {
                    toHome.deposit(p.x, p.z, DEPOSIT * DT * exp(-since[i] / MEMORY))
                }
            }
        }
    }

    /** How many ants are carrying food now. */
    fun carriers(): Int = carrying.count { it }

    companion object {
        const val DT = 1.0 / 30
        const val DEFAULT_ANTS = 300
        const val ANT_GROUP = "ants"
        /** m: half the arena's side. */
        const val ARENA = 0.8
        const val CELL = 0.01
        const val ANT_RADIUS = 0.0025
        const val ANT_MASS = 2e-6
        const val WALK = 0.05
        const val STEER_TIME = 0.1
        const val SENSE_DIST = 0.02
        const val SENSE_ANGLE = 0.7
        const val TURN_RATE = 3.0
        const val WANDER = 1.0
        const val LOOK = 0.01
        const val EDGE = 0.02
        const val NEST_RADIUS = 0.03
        const val NEST_SMELL = 0.08
        const val FOOD_SIGHT = 0.05
        const val PILE_RADIUS = 0.02
        const val PILE_FOOD = 1500
        /** The faintest trail an ant smells. */
        const val DETECT = 0.02
        /** How much stronger one antenna's smell must be, as a fraction of the strongest, to turn to it. */
        const val CONTRAST = 0.05
        const val DEPOSIT = 1.0
        const val MEMORY = 30.0
        const val HALF_LIFE = 60.0
        const val DIFFUSION = 2e-6
        /** The repellent mark: how much an ant coming back empty-handed lays, how long it lasts,
         * and how much of the food trail a unit of it cancels. */
        const val NO_ENTRY_DEPOSIT = 1.0
        const val NO_ENTRY_HALF_LIFE = 120.0
        const val NO_ENTRY_WEIGHT = 3.0
        /** s: an empty pile's spot is remembered this long. */
        const val EMPTY_MEMORY = 600.0
        /** New piles: mean seconds apart, at most this many with food at once, their size range,
         * how far out from the nest and apart from each other. */
        const val NEW_PILE_INTERVAL = 90.0
        const val MAX_PILES = 4
        const val NEW_PILE_MIN = 400
        const val NEW_PILE_MAX = 1500
        const val NEW_PILE_MIN_DISTANCE = 0.25
        const val NEW_PILE_SPACING = 0.2
        val PILES = listOf(Vector3(0.42, 0.0, 0.1), Vector3(-0.3, 0.0, 0.5), Vector3(-0.2, 0.0, -0.62))
        /** The rock, across the way to the nearest pile. */
        val ROCK = Vector3(0.22, 0.0, 0.05)
        const val ROCK_RADIUS = 0.07
    }
}
