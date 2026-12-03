package particlesim.examples

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.physics.Force
import particlesim.physics.NBodyGravity
import particlesim.physics.SourceGravity
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Two disc galaxies passing each other (§5.2): each is a heavy core with a disc of stars around
 * it, the cores on a parabolic orbit about each other - the boundary between bound and unbound, so
 * they swing past once and separate. The stars are test particles - pulled by both cores ([SourceGravity]), pulling on
 * nothing - and the cores pull on each other ([NBodyGravity]). That leaves out the discs' own
 * gravity and any dark-matter halo, which is what makes a few thousand stars cheap: two pulls a
 * star a step. As the cores swing past, the far side of each disc is pulled less than its core
 * and the near side more, and stars are drawn out into a bridge toward the other galaxy and a
 * tail flung away from it.
 *
 * This is Toomre & Toomre's (1972, "Galactic Bridges and Tails", ApJ 178, 623) deliberately
 * simple model, as their abstract puts it: two galaxies on a roughly parabolic encounter, each
 * "just a disk of noninteracting test particles which initially orbit a central mass point";
 * after a relatively direct (prograde) passage with an equal partner, "a long and curving 'tail'
 * of escaping debris from the far side of the victim disk". The softening, disc radii and
 * pericentre here are this scene's own choices.
 *
 * [Spin] picks whether the first galaxy's disc turns the same way as the cores orbit (prograde)
 * or against it (retrograde). Prograde, its stars move along with the passing core for a while
 * and are torn out into long tails; retrograde, they sweep past it too quickly to be pulled far
 * (in this scene's test, about a sixth of the disc torn out prograde and none retrograde).
 * The second galaxy's disc is tilted [COMPANION_TILT] out of the orbit's plane and turns
 * prograde.
 *
 * Units are the scene's own (G = 1, length in kiloparsec-like units, time in seconds), chosen so
 * the passage plays out over about a minute: closest approach [PERICENTRE] apart about
 * [timeToPericentre] seconds in, the discs' outer stars taking about 13 s to go round.
 *
 * Star positions come from a [Random] seeded by [seed], so a run repeats exactly. [reset] puts
 * everything back at the start, with either spin, in the same particles.
 */
class GalaxyCollision(
    val starsPerGalaxy: Int = 1500,
    private val seed: Int = 7,
    spin: Spin = Spin.PROGRADE,
) {
    enum class Spin { PROGRADE, RETROGRADE }

    val store = ParticleStore()
    val groups = Groups()

    val coreA: Int = store.create(mass = ScalarExpr.of(CORE_MASS))
    val coreB: Int = store.create(mass = ScalarExpr.of(CORE_MASS))
    val starsA: List<Int> = List(starsPerGalaxy) { store.create(mass = ScalarExpr.of(STAR_MASS)) }
    val starsB: List<Int> = List(starsPerGalaxy) { store.create(mass = ScalarExpr.of(STAR_MASS)) }

    init {
        groups.add(CORES_GROUP, coreA); groups.add(CORES_GROUP, coreB)
        starsA.forEach { groups.add(STARS_A_GROUP, it); groups.add(STARS_GROUP, it) }
        starsB.forEach { groups.add(STARS_B_GROUP, it); groups.add(STARS_GROUP, it) }
    }

    val coreGravity = NBodyGravity(CORES_GROUP, g = G, softening = SOFTENING, name = "core gravity")
    val starGravity = SourceGravity(CORES_GROUP, STARS_GROUP, g = G, softening = SOFTENING, name = "gravity on stars")
    val forces: List<Force> = listOf(coreGravity, starGravity)

    var spin: Spin = spin
        private set

    init { reset(spin) }

    /** Everything back where it starts, the first galaxy's disc turning [spin]. */
    fun reset(spin: Spin = this.spin) {
        this.spin = spin
        // The cores' relative orbit: a parabola with closest approach PERICENTRE, starting
        // START_SEPARATION apart in the x-z plane, the centre of mass still at the origin.
        val total = 2 * CORE_MASS
        val speed = sqrt(2 * G * total / START_SEPARATION)
        val tangential = sqrt(2 * G * total * PERICENTRE) / START_SEPARATION
        val radial = -sqrt(speed * speed - tangential * tangential)
        val relPos = Vector3(START_SEPARATION, 0.0, 0.0)
        val relVel = Vector3(radial, 0.0, -tangential)
        // B relative to A; equal masses, so each is half of it either side of the centre.
        val posA = relPos * -0.5; val velA = relVel * -0.5
        val posB = relPos * 0.5; val velB = relVel * 0.5
        store.setPosition(coreA, posA); store.setVelocity(coreA, velA)
        store.setPosition(coreB, posB); store.setVelocity(coreB, velB)

        // The orbit's angular momentum (along +y here): a prograde disc turns about it too.
        val orbitAxis = relPos.cross(relVel).normalized()
        val axisA = if (spin == Spin.PROGRADE) orbitAxis else orbitAxis * -1.0
        val tilt = COMPANION_TILT * PI / 180
        val axisB = (orbitAxis * cos(tilt) + Vector3(1.0, 0.0, 0.0) * sin(tilt)).normalized()

        val random = Random(seed)
        placeDisc(starsA, posA, velA, axisA, random)
        placeDisc(starsB, posB, velB, axisB, random)
    }

    private fun placeDisc(stars: List<Int>, centre: Vector3, velocity: Vector3, axis: Vector3, random: Random) {
        // Two directions in the disc's plane.
        val helper = if (kotlin.math.abs(axis.y) < 0.9) Vector3(0.0, 1.0, 0.0) else Vector3(1.0, 0.0, 0.0)
        val u = helper.cross(axis).normalized()
        val w = axis.cross(u)
        for (id in stars) {
            // Even in area between the inner and outer radii.
            val r = sqrt(DISC_INNER * DISC_INNER + random.nextDouble() * (DISC_OUTER * DISC_OUTER - DISC_INNER * DISC_INNER))
            val angle = random.nextDouble() * 2 * PI
            val radial = u * cos(angle) + w * sin(angle)
            val along = axis.cross(radial)
            store.setPosition(id, centre + radial * r)
            store.setVelocity(id, velocity + along * circularSpeed(r))
        }
    }

    /** How far apart the cores are. */
    fun coreSeparation(): Double = (store.position(coreB) - store.position(coreA)).length()

    companion object {
        const val G = 1.0
        const val CORE_MASS = 250.0
        /** Stars are test particles; their mass only scales the force they feel. */
        const val STAR_MASS = 1.0
        /** Plummer softening of each core. */
        const val SOFTENING = 1.0
        const val DISC_INNER = 2.5
        const val DISC_OUTER = 10.0
        /** Closest approach of the two cores: 1.5 disc radii. */
        const val PERICENTRE = 15.0
        const val START_SEPARATION = 60.0
        /** Degrees the second disc is tilted out of the orbit's plane. */
        const val COMPANION_TILT = 60.0
        const val DT = 2e-3

        const val CORES_GROUP = "cores"
        const val STARS_GROUP = "stars"
        const val STARS_A_GROUP = "first galaxy"
        const val STARS_B_GROUP = "second galaxy"

        /** A circular orbit's speed at [r] from one softened core. */
        fun circularSpeed(r: Double): Double = sqrt(G * CORE_MASS * r * r / (r * r + SOFTENING * SOFTENING).pow(1.5))

        /** Seconds from the start to closest approach, by Barker's equation for the parabola. */
        fun timeToPericentre(): Double {
            val d = sqrt(START_SEPARATION / PERICENTRE - 1)
            return sqrt(2 * PERICENTRE.pow(3) / (G * 2 * CORE_MASS)) * (d + d * d * d / 3)
        }
    }
}
