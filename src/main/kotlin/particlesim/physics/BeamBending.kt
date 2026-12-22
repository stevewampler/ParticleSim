package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import kotlin.math.sqrt

/**
 * Bending stiffness along a member split into straight pieces (§5.1): a column with a node at
 * mid-height bends between floors, where a single straight chord can't. Each [Bend] is three
 * particles in a line, [Bend.a] - [Bend.mid] - [Bend.b]; the middle one's offset from the
 * midpoint of the chord a-b, square to that chord, is how much the member is bent there:
 * `q = d - (d·e) e`, `d = mid - (a + b)/2`, `e` along a→b. The energy is `½ k |q - q₀|²`, `q₀`
 * the set a hinge has taken (zero until then: straight is unstressed).
 *
 * Discretised Euler-Bernoulli: with pieces `h` long, the curvature at the middle node is `2|q|/h²`,
 * and a beam's `½ EI κ²` over its share `h` is `½ (4 EI / h³) |q|²` - so `k = 4 EI / h³`
 * ([stiffness]), and the bending moment there is `M = k |q| h / 2`. A pin-ended member of `n`
 * such pieces buckles at `4 EI sin²(π / 2n) / h²`: 8 EI / L² for two (Euler's π² EI / L² is
 * 9.87), within 1.3% of Euler for eight. Buckling between the ends is not put in - it comes out
 * of the geometry, the axial load pushing on the bend.
 *
 * The forces are the exact gradient of the energy, so they add to nothing and turn nothing:
 * on mid `-k q'`, on a `k q' (½ - (q'·e)/L)`, on b `k q' (½ + (q'·e)/L)`, `q' = q - q₀`, `L` the
 * chord's length. A hinge's set `q₀` is held fixed in space: exact while the member hasn't
 * turned far since it hinged; a hinged member turned through a large angle feels a small turning
 * force from it.
 *
 * **Failure**, while [failure] is on: past [Bend.plasticMoment] the bend turns at that moment, its
 * set following - a plastic hinge in the member, which stays bent once it's unloaded. That is the
 * member buckling or yielding between its ends; buckling of a flange or web (local buckling of
 * the section) is not modelled. A hinge turned past [Bend.fractureRotation] fractures: the bend
 * carries nothing more ([isFractured]), and it's for its owner to tear the member's pieces (§5.4).
 *
 * Deterministic under chunking (§9.3): bend `i` belongs to chunk `i mod chunkCount`; a hinge's set
 * is moved only in the chunk that owns it.
 */
class BeamBending(
    store: ParticleStore,
    val bends: List<Bend>,
    /** s: stiffness-proportional damping on the bend's rate (`c = this × k`). */
    private val stiffnessDamping: Double = 0.0,
    override val name: String? = null,
) : Force, ParticleReferences {
    data class Bend(
        val a: Int,
        val mid: Int,
        val b: Int,
        /** N/m: `4 EI / h³`. */
        val stiffness: Double,
        /** m: each piece's length, `h`, for turning the bend into a moment. */
        val pieceLength: Double,
        val plasticMoment: Double? = null,
        /** Radians of plastic rotation the hinge takes before the member fractures there. */
        val fractureRotation: Double? = null,
    ) {
        init {
            require(a != mid && b != mid && a != b) { "a bend needs three different particles" }
            require(stiffness > 0.0 && pieceLength > 0.0) { "a bend's stiffness and piece length must be positive" }
        }

        companion object {
            /** A bend in a member of flexural rigidity [ei] split into pieces [pieceLength] long. */
            fun of(a: Int, mid: Int, b: Int, ei: Double, pieceLength: Double, plasticMoment: Double? = null, fractureRotation: Double? = null) =
                Bend(a, mid, b, 4 * ei / (pieceLength * pieceLength * pieceLength), pieceLength, plasticMoment, fractureRotation)

            /**
             * The middle of a simply supported span of flexural rigidity [ei], split in two pieces
             * [pieceLength] long: stiffer than [of]'s `4 EI / h³` - `6 EI / h³`, so a load `P` at the
             * middle sags it `P L³ / 48 EI` as the continuous beam does (with `4 EI / h³` two pieces
             * sag 1.5 times that: the curvature under a point load isn't uniform). Its moment there is
             * still `P L / 4`, so it hinges at `4 Mₚ / L`.
             */
            fun simplySupportedMiddle(a: Int, mid: Int, b: Int, ei: Double, pieceLength: Double, plasticMoment: Double? = null, fractureRotation: Double? = null) =
                Bend(a, mid, b, 6 * ei / (pieceLength * pieceLength * pieceLength), pieceLength, plasticMoment, fractureRotation)
        }
    }

    var failure: Boolean = false

    private val slotA = IntArray(bends.size) { store.slotOf(bends[it].a) }
    private val slotM = IntArray(bends.size) { store.slotOf(bends[it].mid) }
    private val slotB = IntArray(bends.size) { store.slotOf(bends[it].b) }
    private val k = DoubleArray(bends.size) { bends[it].stiffness }
    private val maxQ = DoubleArray(bends.size) { i -> bends[i].plasticMoment?.let { 2 * it / (k[i] * bends[i].pieceLength) } ?: Double.POSITIVE_INFINITY }
    /** Each bend's set, `q₀`, in world coordinates: zero until it hinges. */
    private val setX = DoubleArray(bends.size)
    private val setY = DoubleArray(bends.size)
    private val setZ = DoubleArray(bends.size)
    private val gone = BooleanArray(bends.size)
    private val fractured = BooleanArray(bends.size)
    private val fractureQ = DoubleArray(bends.size) { i -> bends[i].fractureRotation?.let { it * bends[i].pieceLength / 2 } ?: Double.POSITIVE_INFINITY }

    /** Whether [bend]'s hinge has turned past its fracture rotation - it carries nothing more. */
    fun isFractured(bend: Int): Boolean = fractured[bend]

    /** A bend with one of its particles among [ids] carries nothing more (§14.3). */
    override fun forgetParticles(ids: Set<Int>) {
        for (i in bends.indices) if (bends[i].a in ids || bends[i].mid in ids || bends[i].b in ids) gone[i] = true
    }

    /** Stops [bend] for good - one of its pieces has torn. */
    fun release(bend: Int) { gone[bend] = true }

    fun isReleased(bend: Int): Boolean = gone[bend]

    /** How far [bend]'s set has moved, m: 0 until it has hinged. */
    fun set(bend: Int): Double = sqrt(setX[bend] * setX[bend] + setY[bend] * setY[bend] + setZ[bend] * setZ[bend])

    /** [bend]'s elastic energy now, J. */
    fun energy(store: ParticleStore, bend: Int): Double {
        if (gone[bend]) return 0.0
        val q = elasticOffset(store, bend)
        return 0.5 * k[bend] * (q[0] * q[0] + q[1] * q[1] + q[2] * q[2])
    }

    /** [bend]'s plastic rotation, radians: the hinge's turn, twice its set over a piece's length. */
    fun plasticRotation(bend: Int): Double = 2 * set(bend) / bends[bend].pieceLength

    /** Whether [bend] has hinged. */
    fun hasHinged(bend: Int): Boolean = set(bend) > 0.0

    /** [bend]'s bending moment now, N·m. */
    fun moment(store: ParticleStore, bend: Int): Double {
        if (gone[bend]) return 0.0
        val q = elasticOffset(store, bend)
        return k[bend] * sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2]) * bends[bend].pieceLength / 2
    }

    /** The elastic bend `q - q₀` of [bend] and `q·e`, and the chord's unit vector and length: [qx, qy, qz, q·e, ex, ey, ez, L]. */
    private fun elasticOffset(store: ParticleStore, i: Int): DoubleArray {
        val a = slotA[i]; val m = slotM[i]; val b = slotB[i]
        val ux = store.xAt(b) - store.xAt(a); val uy = store.yAt(b) - store.yAt(a); val uz = store.zAt(b) - store.zAt(a)
        val len = sqrt(ux * ux + uy * uy + uz * uz).coerceAtLeast(1e-9)
        val ex = ux / len; val ey = uy / len; val ez = uz / len
        val dx = store.xAt(m) - 0.5 * (store.xAt(a) + store.xAt(b)) - setX[i]
        val dy = store.yAt(m) - 0.5 * (store.yAt(a) + store.yAt(b)) - setY[i]
        val dz = store.zAt(m) - 0.5 * (store.zAt(a) + store.zAt(b)) - setZ[i]
        val de = dx * ex + dy * ey + dz * ez
        return doubleArrayOf(dx - de * ex, dy - de * ey, dz - de * ez, de, ex, ey, ez, len)
    }

    override fun accumulate(store: ParticleStore, groups: Groups, t: Double, chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int) {
        var i = chunkIndex
        while (i < bends.size) {
            if (gone[i]) { i += chunkCount; continue }
            var o = elasticOffset(store, i)
            var qLen = sqrt(o[0] * o[0] + o[1] * o[1] + o[2] * o[2])
            if (failure && qLen > maxQ[i]) {
                // A hinge: the set moves along the bend just far enough to bring it back to the plastic moment.
                val excess = (qLen - maxQ[i]) / qLen
                setX[i] += o[0] * excess; setY[i] += o[1] * excess; setZ[i] += o[2] * excess
                if (setX[i] * setX[i] + setY[i] * setY[i] + setZ[i] * setZ[i] > fractureQ[i] * fractureQ[i]) {
                    fractured[i] = true; gone[i] = true
                    i += chunkCount
                    continue
                }
                o = elasticOffset(store, i)
                qLen = sqrt(o[0] * o[0] + o[1] * o[1] + o[2] * o[2])
            }
            val qx = o[0]; val qy = o[1]; val qz = o[2]; val de = o[3]; val len = o[7]
            var fx = k[i] * qx; var fy = k[i] * qy; var fz = k[i] * qz
            if (stiffnessDamping > 0.0) {
                // The rate of the bend: the middle's velocity relative to the chord's, square to the chord.
                val a = slotA[i]; val m = slotM[i]; val b = slotB[i]
                val ex = o[4]; val ey = o[5]; val ez = o[6]
                val rx = store.vxAt(m) - 0.5 * (store.vxAt(a) + store.vxAt(b))
                val ry = store.vyAt(m) - 0.5 * (store.vyAt(a) + store.vyAt(b))
                val rz = store.vzAt(m) - 0.5 * (store.vzAt(a) + store.vzAt(b))
                val re = rx * ex + ry * ey + rz * ez
                val c = stiffnessDamping * k[i]
                fx += c * (rx - re * ex); fy += c * (ry - re * ey); fz += c * (rz - re * ez)
            }
            val wa = 0.5 - de / len
            val wb = 0.5 + de / len
            chunk.add(slotM[i], -fx, -fy, -fz)
            chunk.add(slotA[i], fx * wa, fy * wa, fz * wa)
            chunk.add(slotB[i], fx * wb, fy * wb, fz * wb)
            i += chunkCount
        }
    }
}
