package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import java.util.SplittableRandom
import kotlin.math.sqrt

/**
 * Holds [group] at a [temperature] (§5.2): a heat bath. Each particle feels a drag `−γ m v` and a
 * random kick whose strength the fluctuation-dissipation theorem sets, `√(2 γ m k T / dt)` in each
 * direction, Gaussian - so on average the kicks put in what the drag takes out exactly when the
 * kinetic energy is `3/2 k T` a particle (equipartition). [damping] `γ` (1/s) is how tightly it
 * holds: about the time `1/γ` to bring the particles to a new temperature, and the more it
 * disturbs their own motion. Langevin dynamics; [boltzmann] is `k` in the store's units (1 in
 * reduced units).
 *
 * The kicks are drawn from a stream seeded by [seed], the step (from `t` and [dt]) and the
 * particle's id - so they don't depend on the order particles are visited, nor on the thread
 * count (§11). At [damping] 0 it does nothing: the particles keep their own energy.
 */
class LangevinThermostat(
    private val group: String,
    var temperature: Double,
    var damping: Double,
    private val dt: Double,
    private val seed: Long = 1,
    private val boltzmann: Double = 1.0,
    override val name: String? = null,
) : Force, EditableFields {
    override fun editableFields(): Map<String, FieldValue> = mapOf(
        "temperature" to FieldValue.Scalar(temperature),
        "damping" to FieldValue.Scalar(damping),
    )

    override fun setField(field: String, value: FieldValue): Boolean {
        if (value !is FieldValue.Scalar || value.value.isNaN() || value.value < 0) return false
        when (field) {
            "temperature" -> temperature = value.value
            "damping" -> damping = value.value
            else -> return false
        }
        return true
    }

    override fun accumulate(
        store: ParticleStore, groups: Groups, t: Double,
        chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int,
    ) {
        if (damping <= 0.0 || !groups.isEnabled(group)) return
        val step = Math.round(t / dt)
        var k = 0
        for (id in groups.membersOf(group)) {
            if (k++ % chunkCount != chunkIndex) continue
            val s = store.slotOf(id)
            if (store.isAsleepAt(s)) continue
            val m = store.massAt(s)
            val random = SplittableRandom(mix(seed, step, id))
            val kick = sqrt(2 * damping * m * boltzmann * temperature / dt)
            chunk.add(s, Vector3(
                -damping * m * store.vxAt(s) + kick * random.nextGaussian(),
                -damping * m * store.vyAt(s) + kick * random.nextGaussian(),
                -damping * m * store.vzAt(s) + kick * random.nextGaussian(),
            ))
        }
    }

    private companion object {
        /** A seed from the three, well mixed (SplitMix64's finaliser on each). */
        fun mix(seed: Long, step: Long, id: Int): Long {
            var h = seed
            for (v in longArrayOf(step, id.toLong())) {
                h = (h xor v) * -0x61c8864680b583ebL
                h = (h xor (h ushr 30)) * -0x40a7b892e31b1a47L
                h = (h xor (h ushr 27)) * -0x6b2fb644ecceee15L
                h = h xor (h ushr 31)
            }
            return h
        }
    }
}
