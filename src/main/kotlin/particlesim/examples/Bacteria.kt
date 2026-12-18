package particlesim.examples

import particlesim.collision.ParticleCollisionRule
import particlesim.collision.ParticleCollisionSystem
import particlesim.collision.SpatialGrid
import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.lifecycle.Emitter
import particlesim.physics.ChunkAccumulator
import particlesim.physics.Drag
import particlesim.physics.Force
import particlesim.physics.Integrator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Bacteria in a culture chamber (§5.6, §14): cells that feed, grow, divide, starve and die - and
 * a second kind that eats the first, and each other.
 *
 * A square chamber [HALF] µm from the middle to each wall, on agar holding a nutrient
 * ([nutrient], a [PheromoneField] that never decays: it only spreads, slowly, as in agar). Time is
 * in minutes, masses in newborn cells (about a picogram for a small bacterium).
 *
 * - **Lag.** Grazers from an old culture (the first, and immigrants) take about an hour to
 *   grow at their best: Baranyi's readiness `q` grows at the best rate and the cell grows at
 *   `q / (1 + q)` of it ([INOCULUM_READY]); daughters inherit it.
 * - **Colonies.** A grazer's daughter stays bonded to it (a spring, [BOND_STIFFNESS], tearing
 *   [BOND_BREAK] µm past touching), and bonded cells don't glide, so a clone grows as a colony.
 * - **Cysts.** A starving hunter (under [DORMANT_AT]) with nothing in reach encysts with chance
 *   [ENCYST_CHANCE]: still, respiring [DORMANT_UPKEEP], until prey comes within [SENSE].
 * - **Grazers** (green) take up nutrient where they sit at the Monod rate,
 *   `dm/dt = μ m N / (K + N)` ([GRAZER_GROWTH] a minute at plenty: a 20-minute doubling), using
 *   `1 / Y` of nutrient for each unit of growth ([YIELD]); the rest is respired. They glide,
 *   tumbling less often while the nutrient ahead is richer than where they are (chemotaxis).
 * - **Hunters** (red) can't take up nutrient: they swim faster, steer toward the nearest cell
 *   they can eat within [SENSE] µm, and engulf one they touch - any grazer up to [PREY_SIZE] of
 *   their size, or a hunter less than [CANNIBAL_RATIO] of their size - gaining [PREY_EFFICIENCY]
 *   of its mass (the rest spills into the agar as nutrient) and digesting for [DIGEST] min.
 * - Every cell respires a little of its mass each minute ([GRAZER_UPKEEP], [HUNTER_UPKEEP] -
 *   hunters burn faster), so a cell that can't feed shrinks; under [STARVED] it dies and bursts,
 *   its mass going back into the agar. At [DIVIDE] newborn masses it divides into two halves, side
 *   by side along a random axis, unless the chamber holds [MAX_CELLS] already.
 * - A cell's radius follows its mass (a disc of fixed thickness: `r ∝ √m`, [NEWBORN_RADIUS] at
 *   birth). Cells push each other apart (hard contacts, no bounce) in a viscous film ([VISCOSITY]),
 *   so a growing colony spreads by pushing; walls hold them in.
 * - With [feeding] on, a drop of nutrient ([DROP]) lands somewhere at random every [DROP_EVERY]
 *   min, and a kind the culture began with that is down to fewer than [FEW] has a cell drift in at
 *   the edge every [IMMIGRATE_EVERY] min ([immigrate]). Off, the chamber is closed, and cells,
 *   nutrient and what's been respired add up to the same total for ever ([totalMass]).
 *
 * Motility is far slower than a swimming bacterium's (tens of µm a second): these glide on the
 * agar, so a colony can be watched growing. Everything that decides - feeding, eating, dying,
 * dividing, tumbling, drops - is done serially between steps, in id order, from one seeded
 * stream; the forces only read what that decided. So the same seed grows the same culture on any
 * number of threads.
 */
class Bacteria(
    grazers: Int = 30,
    hunters: Int = 6,
    val feeding: Boolean = true,
    seed: Long = 7,
    private val integrator: Integrator = Integrator(),
) {
    enum class Kind { GRAZER, HUNTER }

    val store = ParticleStore()
    val groups = Groups()
    val nutrient = PheromoneField(HALF, FIELD_CELL, Double.POSITIVE_INFINITY, DIFFUSION)
    private val random = Random(Emitter.mixSeed(seed, "bacteria"))
    /** The kinds this culture began with: only those drift back in ([immigrate]). */
    private val native = buildSet { if (grazers > 0) add(Kind.GRAZER); if (hunters > 0) add(Kind.HUNTER) }

    private val kind = HashMap<Int, Kind>()
    private val mass = HashMap<Int, Double>()
    private val heading = HashMap<Int, Double>()
    private val digesting = HashMap<Int, Double>()
    private val born = HashMap<Int, Double>()
    /** Each grazer's physiological state, Baranyi's `q`: it grows at `q / (1 + q)` of its best. */
    private val ready = HashMap<Int, Double>()
    /** Dormant hunters - cysts. */
    private val dormant = HashSet<Int>()
    /** Hunters that have come to [DORMANT_AT] hungry and chosen once whether to encyst. */
    private val decided = HashSet<Int>()
    /** Adhesive bonds between cells (each pair once, lower id first): a mother and daughter stay stuck. */
    private val bonds = LinkedHashSet<Pair<Int, Int>>()

    /** Newborn masses taken from the agar as growth's waste and upkeep - gone as CO₂. */
    var respired = 0.0
        private set
    var divisions = 0
        private set
    var starved = 0
        private set
    var eaten = 0
        private set
    var drops = 0
        private set
    var immigrants = 0
        private set
    var time = 0.0
        private set

    init {
        // An even film of nutrient over the agar.
        val n = nutrient.n
        for (j in 0 until n) for (i in 0 until n) nutrient.deposit(-HALF + i * FIELD_CELL, -HALF + j * FIELD_CELL, INITIAL_NUTRIENT)
        // Cells from an old culture: they lag before growing at their best.
        repeat(grazers) { addCell(Kind.GRAZER, randomSpot(), 1.0 + random.nextDouble(), INOCULUM_READY) }
        repeat(hunters) { addCell(Kind.HUNTER, randomSpot(), 1.0 + random.nextDouble()) }
    }

    private fun randomSpot() = Vector3(random.nextDouble(-0.8, 0.8) * HALF, 0.0, random.nextDouble(-0.8, 0.8) * HALF)

    /** Puts a cell of [k] and mass [m] at [at] - a grazer [q] ready to grow (Baranyi's `q`;
     * the default, growing at its best already); returns its id. */
    fun addCell(k: Kind, at: Vector3, m: Double, q: Double = PRIMED): Int {
        val id = store.create(position = at, mass = ScalarExpr.of(m), radius = ScalarExpr.of(radiusOf(m)), spawnTime = time)
        groups.add(CELL_GROUP, id)
        groups.add(if (k == Kind.GRAZER) GRAZER_GROUP else HUNTER_GROUP, id)
        kind[id] = k; mass[id] = m; heading[id] = random.nextDouble(0.0, 2 * PI); born[id] = time
        if (k == Kind.GRAZER) ready[id] = q
        return id
    }

    private fun setMass(id: Int, m: Double) {
        mass[id] = m
        store.setMass(id, ScalarExpr.of(m), time)
        store.setRadius(id, ScalarExpr.of(radiusOf(m)), time)
    }

    private fun remove(id: Int) {
        groups.removeParticle(id)
        store.destroy(id)
        kind.remove(id); mass.remove(id); heading.remove(id); digesting.remove(id); born.remove(id)
        ready.remove(id); dormant.remove(id); decided.remove(id)
        bonds.removeAll { it.first == id || it.second == id }
    }

    fun cells(): List<Int> = groups.membersOf(CELL_GROUP).sorted()
    fun grazers(): List<Int> = groups.membersOf(GRAZER_GROUP).sorted()
    fun hunters(): List<Int> = groups.membersOf(HUNTER_GROUP).sorted()
    fun kindOf(id: Int): Kind = kind.getValue(id)
    fun massOf(id: Int): Double = mass.getValue(id)
    fun isDigesting(id: Int): Boolean = (digesting[id] ?: 0.0) > 0.0
    fun isDormant(id: Int): Boolean = id in dormant
    /** How much of its best a grazer grows at now, through its lag: `q / (1 + q)`. */
    fun readiness(id: Int): Double = ready[id]?.let { if (it >= PRIMED) 1.0 else it / (1 + it) } ?: 0.0
    /** The adhesive bonds between cells now. */
    fun bonds(): List<Pair<Int, Int>> = bonds.toList()

    /** Cells, nutrient in the agar, and what's been respired: unchanging in a closed chamber. */
    fun totalMass(): Double = mass.values.sum() + nutrient.total() + respired

    /** Swimming, and the walls: the force each cell's motor and the chamber put on it. */
    private val motility = object : Force {
        override val name = "swimming"
        override fun accumulate(store: ParticleStore, groups: Groups, t: Double, chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int) {
            val ids = groups.membersOf(CELL_GROUP).toList()
            var k = chunkIndex
            while (k < ids.size) {
                val id = ids[k]
                val a = heading[id] ?: 0.0
                val speed = when {
                    id in dormant || id in stuck -> 0.0
                    kind[id] == Kind.HUNTER -> HUNTER_SPEED
                    else -> GRAZER_SPEED
                }
                var fx = VISCOSITY * speed * cos(a); var fz = VISCOSITY * speed * sin(a)
                val p = store.position(id)
                val r = store.radius(id) ?: 0.0
                val wall = HALF - r
                if (p.x > wall) fx -= WALL_STIFFNESS * (p.x - wall); if (p.x < -wall) fx -= WALL_STIFFNESS * (p.x + wall)
                if (p.z > wall) fz -= WALL_STIFFNESS * (p.z - wall); if (p.z < -wall) fz -= WALL_STIFFNESS * (p.z + wall)
                chunk.add(store.slotOf(id), fx, 0.0, fz)
                k += chunkCount
            }
        }
    }
    val film = Drag(CELL_GROUP, VISCOSITY, name = "viscous film")
    /** The bonds: each a spring at the two cells' touching distance, pulling them back together. */
    private var bondArray = emptyList<Pair<Int, Int>>()
    /** Cells with a bond: stuck in a colony, they don't glide. */
    private var stuck: Set<Int> = emptySet()
    private val adhesion = object : Force {
        override val name = "adhesion"
        override fun accumulate(store: ParticleStore, groups: Groups, t: Double, chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int) {
            val list = bondArray
            var k = chunkIndex
            while (k < list.size) {
                val (a, b) = list[k]
                val d = store.position(b) - store.position(a)
                val len = d.length()
                val rest = (store.radius(a) ?: 0.0) + (store.radius(b) ?: 0.0)
                if (len > rest && len > 1e-9) {
                    val f = d * (BOND_STIFFNESS * (len - rest) / len)
                    chunk.add(store.slotOf(a), f)
                    chunk.add(store.slotOf(b), f * -1.0)
                }
                k += chunkCount
            }
        }
    }
    val forces: List<Force> = listOf(motility, film, adhesion)
    private val contacts = ParticleCollisionSystem(listOf(ParticleCollisionRule(groupA = CELL_GROUP, restitution = 0.0, correctionFactor = 0.5)))

    fun step() {
        bondArray = bonds.toList()
        stuck = bondArray.flatMapTo(HashSet()) { listOf(it.first, it.second) }
        integrator.step(store, groups, forces, emptyList(), time, DT)
        contacts.resolve(store, groups, emptyList())
        // Held to the agar.
        for (id in cells()) {
            val p = store.position(id)
            if (p.y != 0.0) store.setPosition(id, Vector3(p.x, 0.0, p.z))
            val v = store.velocity(id)
            if (v.y != 0.0) store.setVelocity(id, Vector3(v.x, 0.0, v.z))
        }
        time += DT
        breakBonds()
        feed()
        hunt()
        dieAndDivide()
        steer()
        if (feeding) { drip(); immigrate() }
        nutrient.advance(DT)
    }

    /** Grazers take up nutrient; every cell respires its upkeep; digestion goes on. */
    private fun feed() {
        val area = FIELD_CELL * FIELD_CELL
        for (id in cells()) {
            val m = mass.getValue(id)
            val p = store.position(id)
            var grown = 0.0
            if (kind[id] == Kind.GRAZER) {
                val n = nutrient.at(p.x, p.z).coerceAtLeast(0.0)
                // Baranyi's lag: q, the cell's readiness, grows at the best rate whatever it eats.
                val q = ready.getValue(id)
                if (q < PRIMED) ready[id] = q * kotlin.math.exp(GRAZER_GROWTH * DT)
                val want = GRAZER_GROWTH * readiness(id) * m * n / (MONOD_K + n) * DT
                // Never more than the agar under it holds.
                val available = nutrient.nearest(clampX(p.x), clampX(p.z)) * area * YIELD
                grown = minOf(want, available.coerceAtLeast(0.0))
                if (grown > 0.0) {
                    nutrient.deposit(clampX(p.x), clampX(p.z), -grown / YIELD / area)
                    respired += grown / YIELD - grown
                }
            }
            val rate = when {
                id in dormant -> DORMANT_UPKEEP
                kind[id] == Kind.HUNTER -> HUNTER_UPKEEP
                else -> GRAZER_UPKEEP
            }
            val upkeep = m * rate * DT
            respired += upkeep
            setMass(id, m + grown - upkeep)
            digesting[id]?.let { digesting[id] = it - DT }
        }
    }

    /** Hunters that aren't digesting engulf what they touch and can eat. */
    private fun hunt() {
        val all = cells()
        if (all.isEmpty()) return
        // Cells wide enough for the two biggest cells now to touch across one.
        var biggest = 0.0
        for (id in all) biggest = maxOf(biggest, mass.getValue(id))
        val grid = SpatialGrid(2 * radiusOf(biggest) + TOUCH)
        for (id in all) grid.insert(id, store.position(id))
        val area = FIELD_CELL * FIELD_CELL
        for (h in hunters()) {
            if (!store.contains(h) || isDigesting(h) || h in dormant) continue
            val ph = store.position(h); val rh = store.radius(h) ?: 0.0
            var prey = -1
            for (q in grid.neighbors(ph).sorted()) {
                if (q == h || !store.contains(q) || !canEat(h, q)) continue
                val rq = store.radius(q) ?: 0.0
                if ((store.position(q) - ph).length() < rh + rq + TOUCH) { prey = q; break }
            }
            if (prey < 0) continue
            val gained = mass.getValue(prey) * PREY_EFFICIENCY
            val spilled = mass.getValue(prey) - gained
            val pq = store.position(prey)
            nutrient.deposit(clampX(pq.x), clampX(pq.z), spilled / area)
            remove(prey)
            setMass(h, mass.getValue(h) + gained)
            digesting[h] = DIGEST
            decided -= h
            eaten++
        }
    }

    /** Whether hunter [h] can eat cell [q]: a grazer no more than [PREY_SIZE] its size, or a hunter well smaller. */
    fun canEat(h: Int, q: Int): Boolean {
        val mh = mass[h] ?: return false
        val mq = mass[q] ?: return false
        return when (kind[q]) {
            Kind.GRAZER -> mq <= PREY_SIZE * mh
            Kind.HUNTER -> mq < CANNIBAL_RATIO * mh
            null -> false
        }
    }

    /** The starved die and burst; the grown divide. */
    private fun dieAndDivide() {
        val area = FIELD_CELL * FIELD_CELL
        for (id in cells()) {
            val m = mass.getValue(id)
            if (m < STARVED) {
                val p = store.position(id)
                nutrient.deposit(clampX(p.x), clampX(p.z), m / area)
                remove(id)
                starved++
            }
        }
        for (id in cells()) {
            val m = mass.getValue(id)
            if (m < DIVIDE || groups.membersOf(CELL_GROUP).size >= MAX_CELLS) continue
            val p = store.position(id); val v = store.velocity(id)
            val a = random.nextDouble(0.0, 2 * PI)
            val half = m / 2
            val offset = Vector3(cos(a), 0.0, sin(a)) * radiusOf(half)
            setMass(id, half)
            store.setPosition(id, p - offset)
            val child = addCell(kind.getValue(id), p + offset, half, ready[id] ?: PRIMED)
            store.setVelocity(child, v)
            // Grazers stay stuck to their mother: a colony of one clone.
            if (kind[id] == Kind.GRAZER) bonds += minOf(id, child) to maxOf(id, child)
            divisions++
        }
    }

    /** Run and tumble: grazers tumble less heading up the nutrient; hunters steer for prey. */
    private fun steer() {
        val all = cells()
        val grid = SpatialGrid(SENSE)
        for (id in all) grid.insert(id, store.position(id))
        for (id in all) {
            val p = store.position(id)
            var a = heading.getValue(id)
            if (kind[id] == Kind.HUNTER) {
                var best = -1; var bestD = Double.POSITIVE_INFINITY
                for (q in grid.neighbors(p).sorted()) {
                    if (q == id || !canEat(id, q)) continue
                    val d = (store.position(q) - p).length()
                    if (d < SENSE && d < bestD) { best = q; bestD = d }
                }
                // A hungry hunter with nothing in reach goes dormant; prey in reach wakes it.
                if (id in dormant) {
                    if (best >= 0) dormant -= id else { heading[id] = a; continue }
                } else if (best < 0 && !isDigesting(id) && mass.getValue(id) < DORMANT_AT && id !in decided) {
                    // Some encyst; the rest go on hunting, and starve if nothing comes.
                    decided += id
                    if (random.nextDouble() < ENCYST_CHANCE) { dormant += id; continue }
                }
                if (best >= 0 && !isDigesting(id)) {
                    val to = store.position(best) - p
                    a = turnToward(a, kotlin.math.atan2(to.z, to.x), HUNTER_TURN * DT)
                } else if (random.nextDouble() < DT / RUN_TIME) a = random.nextDouble(0.0, 2 * PI)
            } else {
                val ahead = nutrient.at(p.x + SNIFF * cos(a), p.z + SNIFF * sin(a))
                val here = nutrient.at(p.x, p.z)
                val run = if (ahead > here) RUN_TIME * CHEMOTAXIS else RUN_TIME
                if (random.nextDouble() < DT / run) a = random.nextDouble(0.0, 2 * PI)
            }
            // A cell that has swum into a wall turns back off it.
            val r = store.radius(id) ?: 0.0
            if (abs(p.x) > HALF - r - WALL_TURN && cos(a) * p.x > 0) a = PI - a
            if (abs(p.z) > HALF - r - WALL_TURN && sin(a) * p.z > 0) a = -a
            heading[id] = a
        }
    }

    /** Bonds stretched past [BOND_BREAK] µm beyond touching tear: a colony pushed apart, or pulled by a swimmer. */
    private fun breakBonds() {
        bonds.removeAll { (a, b) ->
            val gap = (store.position(b) - store.position(a)).length() - (store.radius(a) ?: 0.0) - (store.radius(b) ?: 0.0)
            gap > BOND_BREAK
        }
    }

    /** Onto the agar's grid: a cell squeezed against a wall still feeds from (and returns to) the agar. */
    private fun clampX(v: Double) = v.coerceIn(-HALF, HALF)

    private fun turnToward(from: Double, to: Double, max: Double): Double {
        var d = to - from
        while (d > PI) d -= 2 * PI
        while (d < -PI) d += 2 * PI
        return from + d.coerceIn(-max, max)
    }

    private var nextDrop = DROP_EVERY

    /** A drop of nutrient now and then, somewhere at random, spread over a few field cells. */
    private fun drip() {
        if (time < nextDrop) return
        nextDrop += DROP_EVERY
        val c = randomSpot()
        val spots = ArrayList<Pair<Double, Double>>()
        var x = -DROP_RADIUS
        while (x <= DROP_RADIUS) {
            var z = -DROP_RADIUS
            while (z <= DROP_RADIUS) { if (x * x + z * z <= DROP_RADIUS * DROP_RADIUS) spots += x to z; z += FIELD_CELL }
            x += FIELD_CELL
        }
        val each = DROP / spots.size / (FIELD_CELL * FIELD_CELL)
        for ((dx, dz) in spots) nutrient.deposit(clampX(c.x + dx), clampX(c.z + dz), each)
        lastDrop = c
        drops++
    }

    private var nextImmigrant = IMMIGRATE_EVERY

    /**
     * Now and then a cell of a kind that has all but died out drifts in at the edge, as from a
     * neighbouring culture, so a crash isn't the end. Only while fed: the closed chamber stays closed.
     */
    private fun immigrate() {
        if (time < nextImmigrant) return
        nextImmigrant += IMMIGRATE_EVERY
        for (k in Kind.entries) {
            if (k !in native) continue
            val have = if (k == Kind.GRAZER) groups.membersOf(GRAZER_GROUP).size else groups.membersOf(HUNTER_GROUP).size
            if (have >= FEW || groups.membersOf(CELL_GROUP).size >= MAX_CELLS) continue
            val along = random.nextDouble(-0.9, 0.9) * HALF
            val edge = (HALF - 2 * NEWBORN_RADIUS) * (if (random.nextBoolean()) 1 else -1)
            val at = if (random.nextBoolean()) Vector3(along, 0.0, edge) else Vector3(edge, 0.0, along)
            addCell(k, at, 1.0, INOCULUM_READY)
            // Its mass comes from outside, so the books carry it as respired in reverse.
            respired -= 1.0
            immigrants++
        }
    }

    /** Where the last drop landed, if any has. */
    var lastDrop: Vector3? = null
        private set

    companion object {
        /** min. */
        const val DT = 0.05
        /** µm from the middle to each wall. */
        const val HALF = 100.0
        const val FIELD_CELL = 4.0
        /** µm²/min: slow, as in stiff agar, so a feeding colony leaves a hungry ring round it. */
        const val DIFFUSION = 30.0
        /** Newborn masses a µm² at the start. */
        const val INITIAL_NUTRIENT = 0.04
        /** Newborn masses a µm² at which grazers grow at half their best. */
        const val MONOD_K = 0.01
        /** Per minute, at plenty: ln 2 / 20. */
        val GRAZER_GROWTH = ln(2.0) / 20.0
        /** Growth for each unit of nutrient taken up. */
        const val YIELD = 0.5
        /** Per minute, respired. */
        const val GRAZER_UPKEEP = 0.002
        const val HUNTER_UPKEEP = 0.008
        /** Newborn masses: dies under, divides at. */
        const val STARVED = 0.5
        const val DIVIDE = 2.0
        /** µm. */
        const val NEWBORN_RADIUS = 1.5
        /** µm/min. */
        const val GRAZER_SPEED = 2.0
        const val HUNTER_SPEED = 5.0
        /** rad/min. */
        const val HUNTER_TURN = 6.0
        /** min between tumbles; grazers heading up the nutrient run this many times longer. */
        const val RUN_TIME = 1.5
        const val CHEMOTAXIS = 4.0
        /** µm ahead a grazer compares the nutrient at. */
        const val SNIFF = 3.0
        /** µm a hunter senses prey within. */
        const val SENSE = 15.0
        /** µm of slack in a hunter's touch. */
        const val TOUCH = 0.3
        const val PREY_EFFICIENCY = 0.5
        /** The biggest grazer a hunter can engulf, as a share of its own mass. */
        const val PREY_SIZE = 1.25
        const val CANNIBAL_RATIO = 0.6
        /** min a hunter digests a meal before it can eat again. */
        const val DIGEST = 10.0
        /** Newborn masses a minute per µm/min of slip: a viscous film. */
        const val VISCOSITY = 10.0
        const val WALL_STIFFNESS = 50.0
        /** µm from a wall at which a cell swimming into it turns back. */
        const val WALL_TURN = 0.5
        const val MAX_CELLS = 1500
        /** Newborn masses of nutrient in a drop, landing every [DROP_EVERY] min over [DROP_RADIUS] µm. */
        const val DROP = 150.0
        const val DROP_EVERY = 15.0
        const val DROP_RADIUS = 10.0
        /** min between chances for a cell of a kind with fewer than [FEW] left to drift in. */
        const val IMMIGRATE_EVERY = 20.0
        const val FEW = 3

        /** Baranyi's `q` for a grazer from an old culture: `ln(1 + 1/q) / μ` - an hour - before it grows at its best. */
        val INOCULUM_READY = 1 / (kotlin.math.exp(GRAZER_GROWTH * 60.0) - 1)
        /** A grazer already growing at its best. */
        const val PRIMED = 1e12
        /** A hunter under this mass with no prey in reach goes dormant, a cyst. */
        const val DORMANT_AT = 0.9
        /** The chance a starving hunter encysts, rather than going on to starve. */
        const val ENCYST_CHANCE = 0.2
        /** Per minute, respired by a cyst: a tenth of an active hunter's (so it lasts about 12 h). */
        const val DORMANT_UPKEEP = HUNTER_UPKEEP / 10
        /** Newborn masses a minute per µm stretched, and µm past touching at which a bond tears. */
        const val BOND_STIFFNESS = 20.0
        const val BOND_BREAK = 2.0

        const val CELL_GROUP = "cells"
        const val GRAZER_GROUP = "grazers"
        const val HUNTER_GROUP = "hunters"

        fun radiusOf(m: Double): Double = NEWBORN_RADIUS * sqrt(m)
    }
}
