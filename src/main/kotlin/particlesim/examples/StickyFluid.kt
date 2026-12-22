package particlesim.examples

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.physics.ViscoelasticFluid
import particlesim.physics.ViscoelasticFluid.Material
import particlesim.physics.ViscoelasticFluid.Wall

/**
 * Sticky liquids (§5.5): water, honey and slime, by the viscoelastic particle fluid
 * ([ViscoelasticFluid]), [SPACING] m between particles.
 *
 * - [Setup.DRIP]: a layer of the liquid stuck to the underside of a shelf, over a floor. Water
 *   gathers into drops that fall, round, and splash; honey sags slowly into thick drips that
 *   pour in a rope; slime hangs, stretches into strands, and snaps.
 * - [Setup.DROP]: a block of it dropped onto a floor, in a box: water splashes and spreads,
 *   honey slumps into a heap that flows out slowly, slime lands, wobbles and keeps its shape.
 * - [Setup.STREAM]: poured from a nozzle [NOZZLE_Y] up, [nozzleRings] rings of particles round
 *   the middle one, at [nozzleSpeed], into a drain at [DRAIN_Y] that takes it away. Gravity
 *   stretches the stream thinner as it falls, and surface tension pinches water's into drops.
 */
class StickyFluid(
    val material: Material = WATER,
    val setup: Setup = Setup.DRIP,
    seed: Long = 3,
    /** [Setup.STREAM]'s nozzle: rings of particles round the middle one, and their speed out of it, m/s. */
    val nozzleRings: Int = NOZZLE_RINGS,
    val nozzleSpeed: Double = NOZZLE_SPEED,
) {
    enum class Setup { DRIP, DROP, STREAM }

    val store = ParticleStore()
    val groups = Groups()
    private val random = java.util.Random(seed)

    val walls: List<Wall> = buildList {
        add(Wall(Vector3(0.0, 0.0, 0.0), Vector3(0.0, 1.0, 0.0), friction = 0.4, sticky = true))
        when (setup) {
            Setup.DRIP -> add(Wall(Vector3(0.0, SHELF_Y, 0.0), Vector3(0.0, -1.0, 0.0), friction = 0.6, sticky = true))
            Setup.DROP -> for (s in listOf(-1.0, 1.0)) {
                add(Wall(Vector3(s * BOX_HALF, 0.0, 0.0), Vector3(-s, 0.0, 0.0), friction = 0.2))
                add(Wall(Vector3(0.0, 0.0, s * BOX_HALF), Vector3(0.0, 0.0, -s), friction = 0.2))
            }
            Setup.STREAM -> {}
        }
    }

    val fluid = ViscoelasticFluid(LIQUID, SPACING, material, walls = walls)

    init {
        when (setup) {
            Setup.DRIP -> block(Vector3(0.0, SHELF_Y - SPACING * (DRIP_LAYERS - 0.5), 0.0), DRIP_ACROSS, DRIP_LAYERS, DRIP_ACROSS)
            Setup.DROP -> block(Vector3(0.0, DROP_HEIGHT, 0.0), DROP_SIDE, DROP_SIDE, DROP_SIDE)
            Setup.STREAM -> {}
        }
    }

    /** The particles there are now, in the order made. */
    val ids: List<Int> get() = groups.membersOf(LIQUID).toList()

    /** The nozzle's openings: a hexagonal disc, [nozzleRings] rings round the middle, [SPACING] apart. */
    private val openings: List<Vector3> = buildList {
        for (a in -nozzleRings..nozzleRings) for (b in -nozzleRings..nozzleRings) {
            if (kotlin.math.abs(a + b) > nozzleRings) continue
            add(Vector3((a + b / 2.0) * SPACING, NOZZLE_Y, b * kotlin.math.sqrt(3.0) / 2 * SPACING))
        }
    }
    private var poured = 0.0

    /** A block [nx] by [ny] by [nz] particles, its bottom face's centre at [base], jittered a little. */
    private fun block(base: Vector3, nx: Int, ny: Int, nz: Int): List<Int> {
        val list = ArrayList<Int>()
        for (j in 0 until ny) for (i in 0 until nx) for (k in 0 until nz) {
            val jitter = Vector3(random.nextGaussian(), random.nextGaussian(), random.nextGaussian()) * (JITTER * SPACING)
            val p = base + Vector3((i - (nx - 1) / 2.0) * SPACING, j * SPACING, (k - (nz - 1) / 2.0) * SPACING) + jitter
            list += store.create(position = p).also { groups.add(LIQUID, it) }
        }
        return list
    }

    var time = 0.0
        private set

    fun step() {
        if (setup == Setup.STREAM) pour()
        fluid.step(store, groups, DT, SUBSTEPS)
        time += DT
        if (setup == Setup.STREAM) for (id in ids) if (store.position(id).y < DRAIN_Y) { groups.removeParticle(id); store.destroy(id) }
    }

    /** A layer of liquid out of the nozzle every time the last has moved a spacing on, each a
     * little jittered and moving at [nozzleSpeed] - set back by how far it would have come since. */
    private fun pour() {
        poured += nozzleSpeed * DT
        while (poured >= SPACING) {
            poured -= SPACING
            for (o in openings) {
                val jitter = Vector3(random.nextGaussian(), random.nextGaussian(), random.nextGaussian()) * (JITTER * SPACING)
                store.create(position = o + Vector3(0.0, -poured, 0.0) + jitter, velocity = Vector3(0.0, -nozzleSpeed, 0.0))
                    .also { groups.add(LIQUID, it) }
            }
        }
    }

    /** The stream's particles joined to the nozzle through neighbours within `h`, and the rest:
     * drops that have pinched off, as their sizes (3 particles or more; fewer is spray). */
    fun streamAndDrops(): Pair<Int, List<Int>> {
        val h = fluid.interactionRadius
        val all = ids
        val grid = particlesim.collision.SpatialGrid(h)
        for (id in all) grid.insert(id, store.position(id))
        val seen = HashSet<Int>()
        fun flood(start: List<Int>): Int {
            val queue = ArrayDeque(start); seen += start; var size = 0
            while (queue.isNotEmpty()) {
                val id = queue.removeFirst(); size++
                val p = store.position(id)
                grid.forEachNeighbor(p) { o -> if (o !in seen && (store.position(o) - p).length() < h) { seen += o; queue += o } }
            }
            return size
        }
        val stream = flood(all.filter { store.position(it).y > NOZZLE_Y - 2 * SPACING })
        val drops = ArrayList<Int>()
        for (id in all) if (id !in seen) flood(listOf(id)).let { if (it >= 3) drops += it }
        return stream to drops.sortedDescending()
    }

    /** How far below the nozzle the stream still hangs together. */
    fun streamLength(): Double {
        val h = fluid.interactionRadius
        val all = ids
        val grid = particlesim.collision.SpatialGrid(h)
        for (id in all) grid.insert(id, store.position(id))
        val seen = HashSet<Int>(); val queue = ArrayDeque<Int>()
        for (id in all) if (store.position(id).y > NOZZLE_Y - 2 * SPACING) { seen += id; queue += id }
        var lowest = NOZZLE_Y
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            val p = store.position(id)
            lowest = minOf(lowest, p.y)
            grid.forEachNeighbor(p) { o -> if (o !in seen && (store.position(o) - p).length() < h) { seen += o; queue += o } }
        }
        return NOZZLE_Y - lowest
    }

    /** How many particles have fallen clear of the shelf (are below [SHELF_Y] by more than [FALLEN]). */
    fun fallen(): Int = ids.count { store.position(it).y < SHELF_Y - FALLEN }

    /** The lowest particle still joined to the shelf through neighbours within `h` - how far the drip hangs. */
    fun hangingDepth(): Double {
        val h = fluid.interactionRadius
        val seen = HashSet<Int>()
        val queue = ArrayDeque<Int>()
        for (id in ids) if (store.position(id).y > SHELF_Y - SPACING) { seen += id; queue += id }
        val grid = particlesim.collision.SpatialGrid(h)
        for (id in ids) grid.insert(id, store.position(id))
        var lowest = SHELF_Y
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            val p = store.position(id)
            lowest = minOf(lowest, p.y)
            grid.forEachNeighbor(p) { o -> if (o !in seen && (store.position(o) - p).length() < h) { seen += o; queue += o } }
        }
        return SHELF_Y - lowest
    }

    companion object {
        const val LIQUID = "liquid"
        /** m between particles. */
        const val SPACING = 0.02
        /** s a [step]: the viewer's frame. */
        const val DT = 1.0 / 60
        const val SUBSTEPS = 8
        const val JITTER = 0.05

        const val SHELF_Y = 1.0
        const val DRIP_ACROSS = 14
        const val DRIP_LAYERS = 4
        const val FALLEN = 0.15
        const val DROP_SIDE = 9
        const val DROP_HEIGHT = 0.5
        const val BOX_HALF = 0.4
        const val NOZZLE_Y = 1.0
        const val NOZZLE_RINGS = 1
        const val NOZZLE_SPEED = 1.0
        /** Liquid below this, m, has gone down the drain. */
        const val DRAIN_Y = 0.05

        val WATER = Material("water", stiffness = 300.0, nearStiffness = 750.0, linearViscosity = 0.5, quadraticViscosity = 1.0, stickiness = 10000.0)
        val HONEY = Material("honey", stiffness = 300.0, nearStiffness = 750.0, linearViscosity = 200.0, quadraticViscosity = 20.0, stickiness = 20000.0)
        /**
         * Slime is stiff over a fraction of a second and flows over seconds: stiff springs that give
         * way at once, but slowly ([ViscoelasticFluid.Material.plasticity] 25/s against a stiffness
         * of 50000, no yield) - a Maxwell fluid. Hanging, it creeps into a strand and drips after
         * about 6 s; dropped, it lands in a mound half its height that hardly spreads. It holds the
         * shelf hard enough (stickiness 60000) to drip rather than peel off in one sheet.
         */
        val SLIME = Material(
            "slime", stiffness = 300.0, nearStiffness = 750.0, linearViscosity = 3.0, quadraticViscosity = 2.0,
            springStiffness = 50000.0, yieldRatio = 0.0, plasticity = 25.0, stickiness = 60000.0,
        )
        val MATERIALS = listOf(WATER, HONEY, SLIME)
    }
}
