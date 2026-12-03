package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import kotlin.math.sqrt

/**
 * Gravity from a few heavy [sources] on many light [targets] that pull back on nothing (§5.2) -
 * stars as test particles around galaxies' cores. Each target feels
 * `g m_s m_t d / (|d|² + softening²)^(3/2)` toward every source (a Plummer-softened point mass,
 * so a star passing through a core isn't flung off by a near-infinite pull); the sources feel
 * nothing from the targets. Pair it with [NBodyGravity] on the sources for their pull on each
 * other.
 *
 * It costs `sources × targets` a step, where [NBodyGravity] over all of them would cost the
 * square of their total - a few thousand stars around two cores is a few thousand pairs, not a
 * few million. The price is that the stars' own mass (the disc's self-gravity) is left out.
 *
 * Membership is read every step, so it follows group changes. Skipped while either group is
 * disabled. Deterministic under chunking (§9.3): target `i` belongs to chunk `i mod chunkCount`.
 */
class SourceGravity(
    private val sources: String,
    private val targets: String,
    private var g: Double,
    private var softening: Double,
    override val name: String? = null,
) : Force, EditableFields {
    init {
        require(softening >= 0.0) { "softening can't be negative, was $softening" }
    }

    override fun editableFields(): Map<String, FieldValue> = mapOf(
        "g" to FieldValue.Scalar(g),
        "softening" to FieldValue.Scalar(softening),
    )

    override fun setField(field: String, value: FieldValue): Boolean {
        if (value !is FieldValue.Scalar) return false
        when (field) {
            "g" -> g = value.value
            "softening" -> { if (value.value < 0.0) return false; softening = value.value }
            else -> return false
        }
        return true
    }

    override fun accumulate(store: ParticleStore, groups: Groups, t: Double, chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int) {
        if (!groups.isEnabled(sources) || !groups.isEnabled(targets)) return
        val src = groups.membersOf(sources).toList()
        val tgt = groups.membersOf(targets).toList()
        val n = src.size
        val sx = DoubleArray(n); val sy = DoubleArray(n); val sz = DoubleArray(n); val gm = DoubleArray(n)
        for (k in 0 until n) {
            val s = store.slotOf(src[k])
            sx[k] = store.xAt(s); sy[k] = store.yAt(s); sz[k] = store.zAt(s)
            gm[k] = g * store.mass(src[k])
        }
        val e2 = softening * softening
        var i = chunkIndex
        while (i < tgt.size) {
            val id = tgt[i]
            val s = store.slotOf(id)
            val x = store.xAt(s); val y = store.yAt(s); val z = store.zAt(s)
            var fx = 0.0; var fy = 0.0; var fz = 0.0
            for (k in 0 until n) {
                if (src[k] == id) continue
                val dx = sx[k] - x; val dy = sy[k] - y; val dz = sz[k] - z
                val d2 = dx * dx + dy * dy + dz * dz + e2
                val inv = gm[k] / (d2 * sqrt(d2))
                fx += dx * inv; fy += dy * inv; fz += dz * inv
            }
            val m = store.mass(id)
            chunk.add(s, fx * m, fy * m, fz * m)
            i += chunkCount
        }
    }
}
