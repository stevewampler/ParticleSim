package particlesim.examples

/**
 * A trolley or luffing crane's load chart: [maxLoadTonnes] out to [maxLoadRadius], then falling to
 * [tipLoadTonnes] at [tipRadius] along a curve of constant moment `(load + w) × radius` - as if a
 * fixed `w` tonnes rode on the hook with every load (the hook and the reach's own weight, which
 * is why real charts fall more slowly than a pure `1/r`). `w` is whatever puts the curve through
 * both end points. The shape is a modelling choice, not from a data sheet; real charts are tables
 * from the maker, of about this shape.
 */
data class LoadChart(
    val maxLoadTonnes: Double,
    val maxLoadRadius: Double,
    val tipLoadTonnes: Double,
    val tipRadius: Double,
) {
    init {
        require(maxLoadTonnes > tipLoadTonnes && tipLoadTonnes > 0.0) { "the load must fall from the maximum to a positive tip load" }
        require(tipRadius > maxLoadRadius && maxLoadRadius > 0.0) { "the tip must be beyond the maximum load's radius" }
    }

    /** The tonnes that ride with every load, so the curve meets both end points. */
    val equivalentTonnes: Double get() = (maxLoadTonnes * maxLoadRadius - tipLoadTonnes * tipRadius) / (tipRadius - maxLoadRadius)

    /** What it's rated to lift at [radius], tonnes: flat inside [maxLoadRadius], the tip load
     * beyond [tipRadius]. */
    fun ratedTonnes(radius: Double): Double = when {
        radius <= maxLoadRadius -> maxLoadTonnes
        radius >= tipRadius -> tipLoadTonnes
        else -> (maxLoadTonnes + equivalentTonnes) * maxLoadRadius / radius - equivalentTonnes
    }

    /** The furthest out [tonnes] may go, m: [tipRadius] for the tip load or less, and nowhere
     * (zero) above [maxLoadTonnes]. */
    fun maxRadiusFor(tonnes: Double): Double = when {
        tonnes <= tipLoadTonnes -> tipRadius
        tonnes > maxLoadTonnes -> 0.0
        else -> (maxLoadTonnes + equivalentTonnes) * maxLoadRadius / (tonnes + equivalentTonnes)
    }
}
