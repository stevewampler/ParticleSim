package particlesim.examples

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.physics.Force
import particlesim.physics.Integrator
import particlesim.physics.LangevinThermostat
import particlesim.physics.LennardJones
import particlesim.physics.PeriodicBox
import java.util.concurrent.ExecutorService
import kotlin.math.sqrt

/**
 * Molecular dynamics (§5.1): a cluster of argon atoms - a ball cut from a face-centred cubic
 * crystal, [clusterRadius] σ across its radius - in a periodic box [boxEdge] σ on a side, most of
 * it empty, so there's room for vapour. The atoms pull and push on each other by the
 * Lennard-Jones potential ([LennardJones]) and sit in a heat bath at [temperature] ([LangevinThermostat]).
 * Cold, the cluster is a crystal, its atoms rattling in place; warmed past about 70 K it melts
 * into a droplet (a small cluster melts below bulk argon's 84 K: its surface atoms are held less
 * tightly); hotter still it boils away, atoms leaving its surface until it's all vapour.
 *
 * Reduced units throughout: lengths in σ (0.34 nm for argon), energies in ε (ε/k = [EPSILON_K]
 * K), masses in the atom's, so temperatures in ε/k and times in `τ = σ √(m/ε)` ([TAU_PS] ps). Each
 * [step] is [DT] τ, by the integrator's semi-implicit Euler - symplectic, so with the heat bath off
 * ([thermostat] false) the total energy only wobbles.
 *
 * [phases] tells the three apart, atom by atom: vapour has at most [VAPOUR_NEIGHBOURS] others
 * within [NEIGHBOUR_RADIUS]; of the rest, an atom that has wandered more than [LIQUID_TRAVEL] in
 * the last [PHASE_WINDOW] τ is liquid - a crystal's atoms only rattle about their sites.
 */
class MolecularDynamics(
    temperature: Double = 0.3,
    val clusterRadius: Double = 4.5,
    val boxEdge: Double = 24.0,
    thermostat: Boolean = true,
    val seed: Long = 1,
    executor: ExecutorService? = Integrator.sharedPool,
) {
    val store = ParticleStore()
    val groups = Groups()
    val box = PeriodicBox(Vector3(-boxEdge / 2, -boxEdge / 2, -boxEdge / 2), Vector3(boxEdge, boxEdge, boxEdge))
    val lennardJones = LennardJones(ATOMS, box = box, name = "Lennard-Jones")
    val heatBath = LangevinThermostat(ATOMS, temperature, if (thermostat) DAMPING else 0.0, DT, seed, name = "heat bath")
    val forces: List<Force> = listOf(lennardJones, heatBath)
    private val integrator = Integrator(executor = executor)

    /** The atoms, in the crystal's order. */
    val ids: List<Int>

    init {
        val random = java.util.Random(seed)
        val sites = ArrayList<Vector3>()
        val cells = (clusterRadius / LATTICE).toInt() + 1
        val basis = listOf(Vector3(0.0, 0.0, 0.0), Vector3(0.5, 0.5, 0.0), Vector3(0.5, 0.0, 0.5), Vector3(0.0, 0.5, 0.5))
        for (i in -cells..cells) for (j in -cells..cells) for (k in -cells..cells) for (b in basis) {
            val p = Vector3(i + b.x, j + b.y, k + b.z) * LATTICE
            if (p.length() <= clusterRadius) sites += p
        }
        // Maxwell's velocities at the temperature, with no drift, scaled to it exactly.
        val v = sites.map { Vector3(random.nextGaussian(), random.nextGaussian(), random.nextGaussian()) }
        val drift = v.fold(Vector3.ZERO) { s, u -> s + u } * (1.0 / v.size)
        val still = v.map { it - drift }
        val t0 = still.sumOf { it.dot(it) } / (3 * sites.size - 3)
        val scale = if (t0 > 0) sqrt(temperature / t0) else 0.0
        ids = sites.mapIndexed { k, p ->
            store.create(position = p, velocity = still[k] * scale).also { groups.add(ATOMS, it) }
        }
    }

    /** Each atom's displacement since the start, unwrapped (not brought back into the box). */
    private val travelX = DoubleArray(ids.size); private val travelY = DoubleArray(ids.size); private val travelZ = DoubleArray(ids.size)
    /** [travelX]... every τ over the last [PHASE_WINDOW], oldest first. */
    private val history = ArrayDeque<DoubleArray>()
    private var steps = 0L

    /** Time, τ. */
    val time: Double get() = steps * DT

    fun step() {
        integrator.step(store, groups, forces, emptyList(), time, DT)
        for ((k, id) in ids.withIndex()) {
            val v = store.velocity(id)
            travelX[k] += v.x * DT; travelY[k] += v.y * DT; travelZ[k] += v.z * DT
        }
        box.wrapAll(store, groups, ATOMS)
        steps++
        if (steps % STEPS_PER_TAU == 0L) {
            history.addLast(travelX + travelY + travelZ)
            if (history.size > PHASE_WINDOW) history.removeFirst()
        }
        if (steps % PRESSURE_EVERY == 0L) {
            pressures.addLast(pressure())
            if (pressures.size > PRESSURE_SAMPLES) pressures.removeFirst()
        }
    }

    /** [pressure] every [PRESSURE_EVERY] steps, the last [PRESSURE_WINDOW] τ's worth. */
    private val pressures = ArrayDeque<Double>()

    /**
     * The pressure in the box now, ε/σ³ - the virial's: `P = (Σ m v² + W) / 3V`, `W` the
     * Lennard-Jones virial ([LennardJones.virial]). With a droplet in its vapour it's the vapour's
     * pressure, the droplet's own pushing and pulling cancelling across it.
     */
    fun pressure(): Double {
        val twiceKinetic = ids.sumOf { val v = store.velocity(it); store.mass(it) * v.dot(v) }
        return (twiceKinetic + lennardJones.virial(store, groups)) / (3 * box.size.x * box.size.y * box.size.z)
    }

    /** [pressure] averaged over the last [PRESSURE_WINDOW] τ (or since the start), ε/σ³: one
     * moment's swings by its own size for so few atoms. */
    fun averagePressure(): Double = if (pressures.isEmpty()) pressure() else pressures.average()

    /** The atoms' kinetic energy, ε. */
    fun kineticEnergy(): Double = ids.sumOf { val v = store.velocity(it); 0.5 * store.mass(it) * v.dot(v) }

    fun potentialEnergy(): Double = lennardJones.potentialEnergy(store, groups)

    fun totalEnergy(): Double = kineticEnergy() + potentialEnergy()

    /** The atoms' temperature, ε/k: their kinetic energy shared over `3N − 3` degrees of freedom. */
    fun temperature(): Double = 2 * kineticEnergy() / (3 * ids.size - 3)

    enum class Phase { SOLID, LIQUID, VAPOUR }

    /** Each atom's phase, in [ids]' order - see this class's doc. */
    fun phases(): List<Phase> {
        val counts = lennardJones.neighbourCounts(store, groups, NEIGHBOUR_RADIUS)
        val then = history.firstOrNull()
        val n = ids.size
        return List(n) { k ->
            when {
                counts[k] <= VAPOUR_NEIGHBOURS -> Phase.VAPOUR
                then == null -> Phase.SOLID
                else -> {
                    val dx = travelX[k] - then[k]; val dy = travelY[k] - then[k + n]; val dz = travelZ[k] - then[k + 2 * n]
                    if (dx * dx + dy * dy + dz * dz > LIQUID_TRAVEL * LIQUID_TRAVEL) Phase.LIQUID else Phase.SOLID
                }
            }
        }
    }

    companion object {
        const val ATOMS = "atoms"
        /** τ a step. */
        const val DT = 0.005
        const val STEPS_PER_TAU = 200L
        /** The crystal's lattice constant, σ: face-centred cubic at its density near 0 K. */
        const val LATTICE = 1.55
        /** The heat bath's grip, 1/τ. */
        const val DAMPING = 1.0
        /** Argon's ε/k, K. */
        const val EPSILON_K = 119.8
        /** Argon's τ, ps. */
        const val TAU_PS = 2.15
        const val NEIGHBOUR_RADIUS = 1.5
        const val VAPOUR_NEIGHBOURS = 2
        /** τ over which an atom's travel tells liquid from solid. */
        const val PHASE_WINDOW = 10
        /** σ an atom must travel in [PHASE_WINDOW] to count as liquid. */
        const val LIQUID_TRAVEL = 0.7
        /** Steps between [pressure]'s samples for [averagePressure]: ten a τ. */
        const val PRESSURE_EVERY = 20L
        /** τ [averagePressure] averages over. */
        const val PRESSURE_WINDOW = 10
        private const val PRESSURE_SAMPLES = (PRESSURE_WINDOW * STEPS_PER_TAU / PRESSURE_EVERY).toInt()
        /** ε/σ³ for argon in bar: 119.8 K · k over (0.3405 nm)³. */
        const val PRESSURE_BAR = 1.380649e-23 * EPSILON_K / (3.405e-10 * 3.405e-10 * 3.405e-10) / 1e5
    }
}
