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
 */
class StickyFluid(
    val material: Material = WATER,
    val setup: Setup = Setup.DRIP,
    seed: Long = 3,
) {
    enum class Setup { DRIP, DROP }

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
        }
    }

    val fluid = ViscoelasticFluid(LIQUID, SPACING, material, walls = walls)

    /** The particles, in the order made. */
    val ids: List<Int> = when (setup) {
        Setup.DRIP -> block(Vector3(0.0, SHELF_Y - SPACING * (DRIP_LAYERS - 0.5), 0.0), DRIP_ACROSS, DRIP_LAYERS, DRIP_ACROSS)
        Setup.DROP -> block(Vector3(0.0, DROP_HEIGHT, 0.0), DROP_SIDE, DROP_SIDE, DROP_SIDE)
    }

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
        fluid.step(store, groups, DT, SUBSTEPS)
        time += DT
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

        val WATER = Material("water", stiffness = 300.0, nearStiffness = 750.0, linearViscosity = 0.5, quadraticViscosity = 1.0, stickiness = 10000.0)
        val HONEY = Material("honey", stiffness = 300.0, nearStiffness = 750.0, linearViscosity = 200.0, quadraticViscosity = 20.0, stickiness = 20000.0)
        val SLIME = Material(
            "slime", stiffness = 300.0, nearStiffness = 750.0, linearViscosity = 3.0, quadraticViscosity = 2.0,
            springStiffness = 1500.0, yieldRatio = 0.1, plasticity = 3.0, stickiness = 20000.0,
        )
        val MATERIALS = listOf(WATER, HONEY, SLIME)
    }
}
