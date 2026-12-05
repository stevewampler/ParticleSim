package particlesim.examples

import particlesim.collision.SpatialGrid
import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.physics.ChunkAccumulator
import particlesim.physics.Force
import particlesim.physics.Integrator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Bubbles blown through a straw into a glass of soapy water, rising, and gathering on top as a
 * foam that then ages (§5.1's soft contacts, §14's creation and destruction):
 *
 * - **Rising.** A bubble's inertia is the water it pushes aside - the added mass of a sphere,
 *   half its volume of water - and it is driven up by its buoyancy against quadratic drag
 *   ([DRAG_COEFFICIENT], a soapy bubble behaving like a rigid sphere), so millimetre bubbles rise
 *   at about 20 cm/s. Buoyancy goes with how much of it is under the water surface (a spherical
 *   cap); above the surface it carries only its share of the liquid in the foam's films
 *   ([LIQUID_FRACTION]), so the foam floats with each bubble mostly under water and the layers
 *   above resting on it.
 * - **Soft contacts** (Durian's bubble model, "Foam mechanics at the bubble scale", Phys. Rev.
 *   Lett. 75, 1995): touching bubbles are squashed, not hard balls - overlapping by `δ` they push
 *   apart with `2π γ δ`, the Laplace pressure `2γ/R` over the flattened contact (area about
 *   `π R δ`), γ the soapy water's surface tension. In the foam each also moves through films that
 *   resist it ([FOAM_DAMPING_TIME]). The glass holds them the same way.
 * - **Coarsening.** Gas diffuses through the film between two touching bubbles from the smaller
 *   (higher pressure, `4γ/R` for a soap film's two faces) to the larger, at a rate proportional to
 *   the contact's area and the pressure difference ([PERMEABILITY]); a bubble in contact with the
 *   open air above loses gas to it. Small bubbles shrink away and large ones grow - the foam
 *   coarsens. One that shrinks below [MIN_RADIUS] is gone.
 * - **Merging.** A film between two bubbles in the foam ruptures at random ([RUPTURE_RATE] a
 *   film a second), and the two become one with their volumes and momenta added.
 * - **Popping.** A bubble on top of the foam, exposed to the air, drains and pops after a random
 *   time (mean [POP_TIME] s).
 *
 * Rates of coarsening, rupture and popping are much faster than a real soap foam's (minutes to
 * hours), so the demo ages in a minute. All the bookkeeping - blowing, the contact list, gas
 * transfer, rupture, popping - runs between steps in id order with one seeded random stream, and
 * the contact forces stride the contact list across chunks, so a run is the same for any thread
 * count.
 */
class Foam(
    /** Bubbles a second the straw blows, for the first [blowTime] seconds. */
    val rate: Double = BLOW_RATE,
    val blowTime: Double = BLOW_TIME,
    /** Strong soap: films rupture and drain more slowly. */
    val strongSoap: Boolean = true,
    val seed: Long = 1995,
    private val integrator: Integrator = Integrator(executor = Integrator.sharedPool),
) {
    val store = ParticleStore()
    val groups = Groups()
    private val random = java.util.Random(seed)
    private val ruptureRate = if (strongSoap) RUPTURE_RATE else WEAK_SOAP_FACTOR * RUPTURE_RATE
    private val popTime = if (strongSoap) POP_TIME else POP_TIME / WEAK_SOAP_FACTOR

    /** Whether the straw is blowing (a scene can stop and start it). */
    var blowing = true
    private var owed = 0.0

    var merged = 0; private set
    var popped = 0; private set
    var dissolved = 0; private set
    var blown = 0; private set

    /** The bubbles' radii by id - kept here, as their volumes change between steps. */
    private val radii = HashMap<Int, Double>()
    /** When each bubble first came to the top of the foam, open to the air, and how long it lasts there. */
    private val exposedSince = HashMap<Int, Double>()
    private val popAfter = HashMap<Int, Double>()

    // The contacts this step: pairs of slots, with their stiffness already folded in.
    private var contactA = IntArray(0)
    private var contactB = IntArray(0)
    private var contacts = 0

    fun bubbles(): List<Int> = groups.membersOf(BUBBLE_GROUP).toList()
    fun radius(id: Int): Double = radii.getValue(id)
    fun volume(id: Int): Double = 4.0 / 3 * PI * radius(id).let { it * it * it }
    fun totalVolume(): Double = bubbles().sumOf { volume(it) }

    /** Of [id]'s volume, how much is under the water surface. */
    fun submerged(id: Int): Double {
        val r = radius(id)
        val h = (LEVEL - (store.position(id).y - r)).coerceIn(0.0, 2 * r)
        return h * h * (3 * r - h) / (4 * r * r * r)
    }

    /** Buoyancy, drag, foam damping and the glass, per bubble; soft contacts, per contact. */
    private val forces0 = object : Force {
        override val name = "bubbles"
        override fun accumulate(store: ParticleStore, groups: Groups, t: Double, chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int) {
            val ids = bubbleArray
            var i = chunkIndex
            while (i < ids.size) {
                val id = ids[i]; val slot = store.slotOf(id)
                val r = radii.getValue(id)
                val v3 = 4.0 / 3 * PI * r * r * r
                val p = store.position(id); val v = store.velocity(id)
                val f = submerged(id)
                var fx = 0.0; var fz = 0.0
                var fy = WATER_DENSITY * STANDARD_GRAVITY * v3 * (f - LIQUID_FRACTION * (1 - f))
                // Drag: quadratic in the water, a film's viscous resistance in the foam.
                val speed = v.length()
                val water = 0.5 * WATER_DENSITY * DRAG_COEFFICIENT * PI * r * r * speed * f
                val foam = store.massAt(slot) / FOAM_DAMPING_TIME * (1 - f)
                fx -= (water + foam) * v.x; fy -= (water + foam) * v.y; fz -= (water + foam) * v.z
                // The glass: its wall and bottom push back like another bubble.
                val k = 2 * PI * SURFACE_TENSION * WALL_STIFFNESS
                val out = hypot(p.x, p.z) + r - GLASS_RADIUS
                if (out > 0) { val d = hypot(p.x, p.z); fx -= k * out * p.x / d; fz -= k * out * p.z / d }
                val under = r - p.y
                if (under > 0) fy += k * under
                chunk.add(slot, fx, fy, fz)
                i += chunkCount
            }
            var c = chunkIndex
            while (c < contacts) {
                val sa = contactA[c]; val sb = contactB[c]
                val dx = store.xAt(sb) - store.xAt(sa); val dy = store.yAt(sb) - store.yAt(sa); val dz = store.zAt(sb) - store.zAt(sa)
                val d = sqrt(dx * dx + dy * dy + dz * dz)
                val overlap = contactReach[c] - d
                if (overlap > 0 && d > 1e-12) {
                    val push = 2 * PI * SURFACE_TENSION * overlap / d
                    chunk.add(sb, push * dx, push * dy, push * dz)
                    chunk.add(sa, -push * dx, -push * dy, -push * dz)
                }
                c += chunkCount
            }
        }
    }
    val forces: List<Force> = listOf(forces0)
    private var bubbleArray = IntArray(0)
    private var contactReach = DoubleArray(0)
    private var contactIds = ArrayList<Pair<Int, Int>>()

    fun step(t: Double) {
        blow(t)
        findContacts()
        integrator.step(store, groups, forces, emptyList(), t, DT)
        age(t + DT)
    }

    private fun blow(t: Double) {
        if (!blowing || t >= blowTime) return
        owed += rate * DT
        while (owed >= 1.0) {
            owed -= 1.0
            val r = MIN_BLOWN + (MAX_BLOWN - MIN_BLOWN) * random.nextDouble()
            val jitter = Vector3((random.nextDouble() - 0.5) * 0.004, 0.0, (random.nextDouble() - 0.5) * 0.004)
            add(STRAW + jitter, Vector3(0.0, 0.05, 0.0), r)
            blown++
        }
    }

    /** Puts a bubble of radius [r] at [p] moving at [v] - as the straw does. */
    fun addBubble(p: Vector3, v: Vector3, r: Double): Int = add(p, v, r)

    private fun add(p: Vector3, v: Vector3, r: Double): Int {
        val id = store.create(position = p, velocity = v, mass = ScalarExpr.of(addedMass(r)), radius = ScalarExpr.of(r))
        groups.add(BUBBLE_GROUP, id)
        radii[id] = r
        return id
    }

    private fun addedMass(r: Double) = 0.5 * WATER_DENSITY * 4.0 / 3 * PI * r * r * r

    private fun setRadius(id: Int, r: Double, t: Double) {
        radii[id] = r
        store.setRadius(id, ScalarExpr.of(r), t)
        store.setMass(id, ScalarExpr.of(addedMass(r)), t)
    }

    /** Every pair of bubbles touching now, in id order. */
    private fun findContacts() {
        val ids = bubbles().sorted()
        bubbleArray = ids.toIntArray()
        val n = ids.size
        val xs = DoubleArray(n); val ys = DoubleArray(n); val zs = DoubleArray(n); val rs = DoubleArray(n)
        val index = HashMap<Int, Int>(2 * n)
        var biggest = 0.0
        for ((i, id) in ids.withIndex()) {
            val slot = store.slotOf(id)
            xs[i] = store.xAt(slot); ys[i] = store.yAt(slot); zs[i] = store.zAt(slot)
            rs[i] = radii.getValue(id); biggest = maxOf(biggest, rs[i])
            index[id] = i
        }
        // Cells about a blown bubble across; each bubble searches out to its own reach.
        val grid = SpatialGrid(2 * MAX_BLOWN)
        for (i in 0 until n) grid.insert(ids[i], Vector3(xs[i], ys[i], zs[i]))
        // A pair of blown-size bubbles is within one cell; a bigger bubble searches its own reach,
        // so a pair with one in it is found from its side. Each pair is kept once, in index order.
        val keys = HashSet<Long>()
        val cell = 2 * MAX_BLOWN
        fun check(a: Int, id: Int) {
            val b = index.getValue(id)
            if (b == a) return
            val dx = xs[b] - xs[a]; val dy = ys[b] - ys[a]; val dz = zs[b] - zs[a]
            val sum = rs[a] + rs[b]
            if (dx * dx + dy * dy + dz * dz < sum * sum) keys += minOf(a, b).toLong() * n + maxOf(a, b)
        }
        for (a in 0 until n) {
            val p = Vector3(xs[a], ys[a], zs[a])
            if (rs[a] <= MAX_BLOWN) grid.forEachNeighbor(p) { check(a, it) }
            else for (id in grid.within(p, rs[a] + biggest)) check(a, id)
        }
        val sorted = keys.toLongArray().also { it.sort() }
        val found = ArrayList<Pair<Int, Int>>(sorted.size)
        val reach = ArrayList<Double>(sorted.size)
        for (k in sorted) {
            val a = (k / n).toInt(); val b = (k % n).toInt()
            found += ids[a] to ids[b]; reach += rs[a] + rs[b]
        }
        contactIds = found
        contacts = found.size
        contactA = IntArray(contacts) { store.slotOf(found[it].first) }
        contactB = IntArray(contacts) { store.slotOf(found[it].second) }
        contactReach = reach.toDoubleArray()
    }

    /** Gas moving between bubbles and out to the air, films rupturing, bubbles popping. */
    private fun age(t: Double) {
        val ids = bubbleArray.filter { store.contains(it) }
        val volume = HashMap<Int, Double>()
        for (id in ids) volume[id] = volume(id)
        val covered = HashSet<Int>()
        val ruptures = ArrayList<Pair<Int, Int>>()
        for ((a, b) in contactIds) {
            val pa = store.position(a); val pb = store.position(b)
            val ra = radii.getValue(a); val rb = radii.getValue(b)
            val d = (pb - pa).length()
            if (d >= ra + rb) continue
            // The bubble below is covered by the one above it.
            if (pb.y > pa.y) covered += a else covered += b
            val area = contactArea(ra, rb, d)
            val flow = PERMEABILITY * area * (4 * SURFACE_TENSION) * (1 / ra - 1 / rb) * DT
            volume[a] = volume.getValue(a) - flow
            volume[b] = volume.getValue(b) + flow
            val inFoam = submerged(a) < 0.5 && submerged(b) < 0.5
            if (inFoam && random.nextDouble() < ruptureRate * DT) ruptures += a to b
        }
        // Open to the air on top: losing gas to it, and draining toward popping.
        val popping = ArrayList<Int>()
        for (id in ids) {
            val exposed = id !in covered && submerged(id) < 0.5
            if (!exposed) { exposedSince.remove(id); continue }
            val r = radii.getValue(id)
            volume[id] = volume.getValue(id) - PERMEABILITY * PI * r * r * (4 * SURFACE_TENSION / r) * DT
            val since = exposedSince.getOrPut(id) { t }
            val life = popAfter.getOrPut(id) { -popTime * kotlin.math.ln(1 - random.nextDouble()) }
            if (t - since >= life) popping += id
        }
        val gone = HashSet<Int>()
        for ((a, b) in ruptures) {
            if (a in gone || b in gone) continue
            val (keep, lose) = if (volume.getValue(a) >= volume.getValue(b)) a to b else b to a
            val vk = volume.getValue(keep); val vl = volume.getValue(lose)
            val v = vk + vl
            store.setPosition(keep, (store.position(keep) * vk + store.position(lose) * vl) * (1 / v))
            store.setVelocity(keep, (store.velocity(keep) * vk + store.velocity(lose) * vl) * (1 / v))
            volume[keep] = v
            gone += lose; merged++
        }
        for (id in popping) if (id !in gone) { gone += id; popped++ }
        for (id in ids) {
            if (id in gone) continue
            val r = cbrt(volume.getValue(id) * 3 / (4 * PI))
            if (r < MIN_RADIUS) { gone += id; dissolved++ }
            else if (abs(r - radii.getValue(id)) > 1e-12) setRadius(id, r, t)
        }
        for (id in gone.sorted()) {
            store.destroy(id); groups.removeParticle(id)
            radii.remove(id); exposedSince.remove(id); popAfter.remove(id)
        }
    }

    /** The highest bubble top above the water, m (0 with no foam). */
    fun foamHeight(): Double = bubbles().filter { submerged(it) < 1.0 }.maxOfOrNull { store.position(it).y + radius(it) - LEVEL }?.coerceAtLeast(0.0) ?: 0.0

    companion object {
        const val DT = 1e-3
        const val WATER_DENSITY = 1000.0
        /** N/m: soapy water. */
        const val SURFACE_TENSION = 0.03
        const val DRAG_COEFFICIENT = 1.0
        const val LIQUID_FRACTION = 0.05
        const val FOAM_DAMPING_TIME = 0.02
        const val WALL_STIFFNESS = 2.0
        /** m³ of gas a second, per m² of film and Pa of pressure difference - much faster than a real film. */
        const val PERMEABILITY = 2e-6
        const val RUPTURE_RATE = 0.004
        const val POP_TIME = 12.0
        const val WEAK_SOAP_FACTOR = 4.0
        const val MIN_RADIUS = 6e-4
        const val MIN_BLOWN = 2e-3
        const val MAX_BLOWN = 4.5e-3
        const val BLOW_RATE = 25.0
        const val BLOW_TIME = 20.0
        const val GLASS_RADIUS = 0.04
        const val GLASS_HEIGHT = 0.16
        /** The water surface's height, m. */
        const val LEVEL = 0.06
        val STRAW = Vector3(0.012, 0.006, 0.0)
        const val BUBBLE_GROUP = "bubbles"

        /** The area of the flat film between spheres of radius [ra] and [rb] [d] apart (overlapping). */
        fun contactArea(ra: Double, rb: Double, d: Double): Double {
            val x = (d * d + ra * ra - rb * rb) / (2 * d)
            return (PI * (ra * ra - x * x)).coerceAtLeast(0.0)
        }
    }
}
