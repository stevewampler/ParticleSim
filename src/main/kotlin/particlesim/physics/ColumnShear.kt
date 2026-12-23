package particlesim.physics

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Shear failure of reinforced concrete columns (§5.1, §5.4), and the loss of their axial load
 * after it. A [Column] is two pieces through a mid-height node, held square to the beams at each
 * end by [MomentJoints] (each joint's `a` the column's middle) and bent at its middle by
 * [BeamBending]. Its shear is what its end moments drive through it: each end's joints push the
 * middle sideways by `M / (h/2)`, and the column carries half the difference of the two ends'
 * pushes, `V = (F_bottom - F_top) / 2` - `(M_bottom + M_top) / h` in double curvature, nothing in
 * single curvature at a constant moment. Each end's push is capped at what the column's own
 * [Column.plasticMoment] can drive: joints, one per beam, can between them ask more of a column end
 * than it holds. The shear is checked along each of [axes] (by default x and z: a square column's
 * two faces) separately, as a design check does.
 *
 * While [failure] is on, a column whose shear passes its [Column.shearStrength] at its present
 * axial load fails in shear: a brittle break across it, its joints and its bend carrying nothing
 * more - but it still stands on its bars and cracked concrete. Its axial load goes once the storey
 * has drifted past [Column.axialFailureDrift] (sideways offset of its top from its bottom over its
 * height, from where it was when it failed): then both pieces tear and the floors above come down
 * on whatever is below.
 *
 * [resolve] runs between steps, serially in column order, so the outcome doesn't depend on the
 * thread count (§11).
 */
class ColumnShear(
    private val truss: Truss,
    private val joints: MomentJoints,
    private val bending: BeamBending,
    val columns: List<Column>,
    private val axes: List<Vector3> = listOf(Vector3(1.0, 0.0, 0.0), Vector3(0.0, 0.0, 1.0)),
) {
    data class Column(
        val bottom: Int,
        val mid: Int,
        val top: Int,
        /** The joints at its bottom and its top whose `a` is [mid]. */
        val bottomJoints: List<Int>,
        val topJoints: List<Int>,
        /** Its bend in [bending]. */
        val bend: Int,
        /** Its two pieces in [truss]: bottom to middle, middle to top. */
        val lower: Int,
        val upper: Int,
        /** N, at a compressive axial load (N). */
        val shearStrength: (axialLoad: Double) -> Double,
        /** Storey drift (a fraction) at which, failed in shear, it loses its axial load; null: never. */
        val axialFailureDrift: ((axialLoad: Double) -> Double)? = null,
        /** N·m: the most either end can carry; null, no cap. */
        val plasticMoment: Double? = null,
    )

    var failure = false

    private val shearFailed = BooleanArray(columns.size)
    private val axialFailed = BooleanArray(columns.size)
    private val failedOffsetX = DoubleArray(columns.size)
    private val failedOffsetZ = DoubleArray(columns.size)
    private val failedLoad = DoubleArray(columns.size)

    fun hasFailedInShear(column: Int): Boolean = shearFailed[column]
    fun hasFailedAxially(column: Int): Boolean = axialFailed[column]

    /** [column]'s compressive axial load now, N (its lower piece's). */
    fun axialLoad(store: ParticleStore, column: Int): Double = maxOf(0.0, -truss.axialForce(store, columns[column].lower))

    /** [column]'s shear now along each of the [axes], N (signed). */
    fun shears(store: ParticleStore, column: Int): DoubleArray {
        val c = columns[column]
        val bottom = endPush(store, c, c.bottomJoints, c.bottom)
        val top = endPush(store, c, c.topJoints, c.top)
        return DoubleArray(axes.size) { (bottom.dot(axes[it]) - top.dot(axes[it])) / 2 }
    }

    /** [column]'s largest shear along any of the [axes], N. */
    fun shear(store: ParticleStore, column: Int): Double = shears(store, column).maxOf { kotlin.math.abs(it) }

    /** What [ends]' joints push the column's middle with, capped along each axis at its plastic moment over half its height. */
    private fun endPush(store: ParticleStore, c: Column, ends: List<Int>, end: Int): Vector3 {
        var p = Vector3.ZERO
        for (j in ends) p += joints.forceOnA(store, j)
        val mp = c.plasticMoment ?: return p
        val cap = mp / (store.position(c.mid) - store.position(end)).length()
        var capped = p
        for (a in axes) {
            val along = p.dot(a)
            if (kotlin.math.abs(along) > cap) capped -= a * (along - kotlin.math.sign(along) * cap)
        }
        return capped
    }

    /** Fails what has failed since the last call, in column order; returns the columns that failed in
     * shear and those that lost their axial load. */
    fun resolve(store: ParticleStore): Pair<List<Int>, List<Int>> {
        if (!failure) return emptyList<Int>() to emptyList()
        val sheared = ArrayList<Int>(); val dropped = ArrayList<Int>()
        for ((i, c) in columns.withIndex()) {
            if (axialFailed[i] || truss.isTorn(c.lower) || truss.isTorn(c.upper)) continue
            if (!shearFailed[i]) {
                val load = axialLoad(store, i)
                if (shear(store, i) > c.shearStrength(load)) {
                    shearFailed[i] = true
                    for (j in c.bottomJoints + c.topJoints) joints.fracture(j)
                    bending.release(c.bend)
                    val b = store.position(c.bottom); val t = store.position(c.top)
                    failedOffsetX[i] = t.x - b.x; failedOffsetZ[i] = t.z - b.z
                    failedLoad[i] = load
                    sheared += i
                }
                continue
            }
            val limit = c.axialFailureDrift ?: continue
            val b = store.position(c.bottom); val t = store.position(c.top)
            val height = (t - b).length()
            val drift = hypot(t.x - b.x - failedOffsetX[i], t.z - b.z - failedOffsetZ[i]) / height
            if (drift > limit(failedLoad[i])) {
                axialFailed[i] = true
                truss.cut(c.lower); truss.cut(c.upper)
                dropped += i
            }
        }
        return sheared to dropped
    }

    companion object {
        /**
         * A rectangular column's nominal shear strength, N - ACI 318's `Vn = Vc + Vs`, in SI units:
         * `Vc = 0.17 (1 + Nu / 14 Ag) √f'c b d` (f'c and Nu/Ag in MPa), `Vs = Av fyt d / s`.
         */
        fun aciShearStrength(fc: Double, width: Double, depth: Double, effectiveDepth: Double, tieArea: Double, tieYield: Double, tieSpacing: Double): (Double) -> Double = { axialLoad ->
            val ag = width * depth
            val vc = 0.17e6 * (1 + axialLoad / ag / 14e6) * sqrt(fc / 1e6) * width * effectiveDepth
            val vs = tieArea * tieYield * effectiveDepth / tieSpacing
            vc + vs
        }

        /**
         * Elwood and Moehle's (2005) drift at which a column that has failed in shear loses its
         * axial load: shear-friction along a crack at 65°, the ties across it holding it -
         * `(4/100) (1 + tan²θ) / (tanθ + P s / (Ast fyt dc tanθ))`, `Ast` the ties' area across
         * the crack in each set, `dc` the core's depth.
         */
        fun elwoodMoehleDrift(tieArea: Double, tieYield: Double, coreDepth: Double, tieSpacing: Double): (Double) -> Double = { axialLoad ->
            val t = tan(65 * PI / 180)
            0.04 * (1 + t * t) / (t + axialLoad * tieSpacing / (tieArea * tieYield * coreDepth * t))
        }
    }
}
