package particlesim.examples

import particlesim.collision.BoxCollider
import particlesim.collision.CollisionSystem
import particlesim.collision.ParticleColliderRule
import particlesim.collision.PlaneCollider
import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.core.VectorExpr
import particlesim.lifecycle.CollisionDestroyRule
import particlesim.lifecycle.CountingRandom
import particlesim.lifecycle.CustomEmitter
import particlesim.lifecycle.DestructionSystem
import particlesim.lifecycle.Emitter
import particlesim.lifecycle.EmitterCapPolicy
import particlesim.lifecycle.ScalarDistribution
import particlesim.lifecycle.VectorDistribution
import particlesim.physics.CurlNoiseTurbulence
import particlesim.physics.Drag
import particlesim.physics.FieldValue
import particlesim.physics.Force
import particlesim.physics.Integrator
import particlesim.physics.UniformGravity
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * A waterfall (§14's emitters with §5.2's forces): a river [WIDTH] wide pours off a cliff
 * [HEIGHT] high into a plunge pool, and where it lands it throws up spray and a drifting cloud
 * of mist.
 *
 * - **The falls.** An [Emitter] at the cliff's lip releases parcels of water ([PARCEL_VOLUME]
 *   each) at [flow] parcels a second, moving off the edge at the river's speed ([RIVER_SPEED])
 *   with a little scatter. They fall under gravity with a little air drag - a sheet of falling
 *   water drags far less than the same water as separate drops - and leave the simulation
 *   when they reach the pool ([CollisionDestroyRule]). They land at about `sqrt(2 g h)`,
 *   17 m/s.
 * - **Spray.** Each parcel that lands has a chance ([SPRAY_PER_PARCEL]) of throwing up a
 *   spray drop - bounced up at up to a third of the speed it landed at and scattered outward -
 *   which drags hard (small drops do: quadratic drag, terminal speed about 6 m/s) and falls back
 *   into the pool.
 * - **Mist.** Each landing parcel also has a chance ([MIST_PER_PARCEL]) of puffing mist, drawn
 *   as a soft, swelling puff ([particlesim.render.Puff]). Falling water drags air down with it,
 *   which spreads out across the pool as the "waterfall wind" - so the mist is carried outward,
 *   away from the cliff, and slowly upward, on that wind ([mistWind], a [Drag] toward moving
 *   air), torn and spread by its eddies ([mistTurbulence], curl noise) until it evaporates.
 *
 * The spray and mist come from [Splash], which has its own random sub-stream (§11, §14.4) and
 * spawns only from landings, in the order the parcels landed - so a run repeats exactly.
 *
 * The real numbers: a cliff 15 m high and a river 6 m wide; at the default [DEFAULT_FLOW] a
 * parcel of 1.5 litres is 3 m³/s, a modest river's flow. The waterfall wind's speed and the
 * amounts of spray and mist are this scene's choices.
 */
class Waterfall(
    flow: Double = DEFAULT_FLOW,
    seed: Long = 1L,
    private val integrator: Integrator = Integrator(),
) {
    val store = ParticleStore()
    val groups = Groups()

    /** Where the river leaves the cliff: the middle of the lip. */
    val lip = Vector3(0.0, HEIGHT, 0.0)

    val emitter = Emitter(
        name = "river",
        group = WATER_GROUP,
        rate = ScalarExpr.of(flow),
        // Across the river's width and through its depth, just behind the lip.
        position = VectorDistribution.UniformBox(Vector3(-0.15, HEIGHT + RIVER_DEPTH / 2, 0.0), Vector3(0.15, RIVER_DEPTH / 2, WIDTH / 2)),
        velocity = VectorDistribution.PointWithSpread(Vector3(1.0, 0.0, 0.0), Math.toRadians(4.0), RIVER_SPEED * 0.85, RIVER_SPEED * 1.15),
        mass = ScalarDistribution.Constant(PARCEL_MASS),
        radius = ScalarDistribution.Constant(PARCEL_RADIUS),
        maxAlive = MAX_PARCELS,
        capPolicy = EmitterCapPolicy.STOP,
        masterSeed = seed,
    )

    var flow: Double = flow
        private set

    /** Sets the river's flow, parcels a second, from the next step. */
    fun setFlow(parcelsPerSecond: Double) {
        flow = parcelsPerSecond.coerceAtLeast(0.0)
        emitter.setRate(ScalarExpr.of(flow))
    }

    val pool = PlaneCollider(VectorExpr.of(Vector3.ZERO), Vector3(0.0, 1.0, 0.0), name = "pool")
    /** The cliff: rock behind the lip, so water still on top of it rides along the river bed. */
    val cliff = BoxCollider(VectorExpr.of(Vector3(-CLIFF_DEPTH / 2, HEIGHT / 2, 0.0)), Vector3(CLIFF_DEPTH / 2, HEIGHT / 2, CLIFF_WIDTH / 2), name = "cliff")

    val gravity = UniformGravity(WATER_GROUP, Vector3(0.0, -STANDARD_GRAVITY, 0.0), name = "gravity")
    val sprayGravity = UniformGravity(SPRAY_GROUP, Vector3(0.0, -STANDARD_GRAVITY, 0.0), name = "spray gravity")
    val airDrag = Drag(WATER_GROUP, coefficient = PARCEL_DRAG, quadratic = true, name = "air drag")
    val sprayDrag = Drag(SPRAY_GROUP, coefficient = SPRAY_DRAG, quadratic = true, name = "spray drag")
    val mistWind = Drag(MIST_GROUP, coefficient = MIST_DRAG, name = "waterfall wind", air = Vector3(MIST_WIND_SPEED, MIST_RISE_SPEED, 0.0))
    val mistTurbulence = CurlNoiseTurbulence(MIST_GROUP, MIST_TURBULENCE, MIST_EDDY_SIZE, MIST_EDDY_TIME, MIST_DRAG, name = "mist eddies")
    val forces: List<Force> = listOf(gravity, sprayGravity, airDrag, sprayDrag, mistWind, mistTurbulence)

    private val collisions = CollisionSystem(listOf(ParticleColliderRule(WATER_GROUP, cliff, restitution = 0.0)))
    private val destruction = DestructionSystem(
        collisionDestroyRules = listOf(CollisionDestroyRule(WATER_GROUP, pool), CollisionDestroyRule(SPRAY_GROUP, pool)),
    )
    val splash = Splash(seed)

    /** How many parcels have landed in the pool so far. */
    var landed = 0L
        private set

    /** The mean downward speed of the parcels that landed in the last step that had any, m/s. */
    var landingSpeed = 0.0
        private set

    /** One step from [t]; returns the ids spawned (water, spray and mist) and destroyed. */
    fun step(t: Double): StepIds {
        integrator.step(store, groups, forces, emptyList(), t, DT)
        val now = t + DT
        collisions.resolve(store, groups, now, DT)
        // The parcels reaching the pool this step, where and how fast, before they go.
        val landings = groups.membersOf(WATER_GROUP).filter { id ->
            val r = store.radius(id) ?: 0.0
            pool.contact(store.position(id), r) != null
        }.map { store.position(it) to store.velocity(it) }
        val destroyed = destruction.resolve(store, groups, forces, now, DT).destroyedIds
        landed += landings.size
        if (landings.isNotEmpty()) landingSpeed = landings.sumOf { -it.second.y } / landings.size
        val spawned = splash.spawn(landings, now) + emitter.update(store, groups, now, DT).spawnedIds
        return StepIds(spawned, destroyed)
    }

    data class StepIds(val spawned: List<Int>, val destroyed: List<Int>)

    fun parcelsInFlight(): Int = groups.membersOf(WATER_GROUP).size
    fun mistPuffs(): List<Int> = groups.membersOf(MIST_GROUP).toList()
    fun sprayDrops(): List<Int> = groups.membersOf(SPRAY_GROUP).toList()

    /**
     * The spray and mist thrown up where the falls land (§14.1's custom emitter): spawns only
     * from the landings it's given, with its own random sub-stream, so the same landings in the
     * same order give the same spray. Editable: `spray per parcel` and `mist per parcel`.
     */
    inner class Splash(seed: Long) : CustomEmitter {
        override val name = "splash"
        private val streamSeed = Emitter.mixSeed(seed, name)
        private var random = CountingRandom(Random(streamSeed))
        var sprayPerParcel = SPRAY_PER_PARCEL
            private set
        var mistPerParcel = MIST_PER_PARCEL
            private set

        fun spawn(landings: List<Pair<Vector3, Vector3>>, now: Double): List<Int> {
            val ids = ArrayList<Int>()
            for ((p, v) in landings) {
                val impact = -v.y
                if (random.nextDouble() < sprayPerParcel) {
                    val a = random.nextDouble(0.0, 2 * PI)
                    val out = random.nextDouble(0.0, SPRAY_SCATTER)
                    val up = random.nextDouble(0.1, 1.0) * impact / 3
                    val id = store.create(
                        position = Vector3(p.x, SPRAY_RADIUS * 2, p.z),
                        velocity = Vector3(v.x * 0.3 + out * cos(a), up, v.z * 0.3 + out * sin(a)),
                        mass = ScalarExpr.of(SPRAY_MASS), radius = ScalarExpr.of(SPRAY_RADIUS),
                        spawnTime = now, lifetime = ScalarExpr.of(SPRAY_LIFETIME),
                    )
                    groups.add(SPRAY_GROUP, id)
                    ids += id
                }
                if (random.nextDouble() < mistPerParcel) {
                    val a = random.nextDouble(0.0, 2 * PI)
                    val out = random.nextDouble(0.5, 3.0)
                    val id = store.create(
                        position = Vector3(p.x, 0.4, p.z),
                        velocity = Vector3(out * cos(a), random.nextDouble(0.5, 2.0), out * sin(a)),
                        mass = ScalarExpr.of(MIST_MASS),
                        spawnTime = now, lifetime = ScalarExpr.of(random.nextDouble(MIST_MIN_LIFE, MIST_MAX_LIFE)),
                    )
                    groups.add(MIST_GROUP, id)
                    ids += id
                }
            }
            return ids
        }

        override fun editableFields(): Map<String, FieldValue> = linkedMapOf(
            "spray per parcel" to FieldValue.Scalar(sprayPerParcel),
            "mist per parcel" to FieldValue.Scalar(mistPerParcel),
        )

        override fun setField(field: String, value: FieldValue): Boolean {
            if (value !is FieldValue.Scalar) return false
            val v = value.value.coerceIn(0.0, 1.0)
            when (field) {
                "spray per parcel" -> sprayPerParcel = v
                "mist per parcel" -> mistPerParcel = v
                else -> return false
            }
            return true
        }

        override fun captureState(): Map<String, Any?> =
            mapOf("draws" to random.drawCount, "spray per parcel" to sprayPerParcel, "mist per parcel" to mistPerParcel)

        override fun restoreState(state: Map<String, Any?>) {
            random = CountingRandom.restore(streamSeed, (state["draws"] as Number).toLong())
            sprayPerParcel = (state["spray per parcel"] as Number).toDouble()
            mistPerParcel = (state["mist per parcel"] as Number).toDouble()
        }
    }

    companion object {
        /** Nothing stiff: the falling water only needs a smooth arc. */
        const val DT = 1.0 / 120.0
        const val WATER_GROUP = "water"
        const val SPRAY_GROUP = "spray"
        const val MIST_GROUP = "mist"

        /** The cliff's height and the river's width, depth and speed at the lip. */
        const val HEIGHT = 15.0
        const val WIDTH = 6.0
        const val RIVER_DEPTH = 0.4
        const val RIVER_SPEED = 2.0
        /** How far the rock reaches back from the lip and across, m. */
        const val CLIFF_DEPTH = 30.0
        const val CLIFF_WIDTH = 40.0

        /** One parcel of water: 1.5 litres, drawn and collided as a 5 cm ball. */
        const val PARCEL_VOLUME = 0.0015
        const val PARCEL_MASS = 1000.0 * PARCEL_VOLUME
        const val PARCEL_RADIUS = 0.05
        /** Parcels a second: 2000 is 3 m³/s. */
        const val DEFAULT_FLOW = 2000.0
        const val MAX_PARCELS = 20000
        /** Quadratic drag on a parcel, N/(m/s)²: terminal speed `sqrt(m g / c)` = 38 m/s, so it
         * takes only a little off the 17 m/s landing. */
        const val PARCEL_DRAG = 1e-2

        /** Spray: a 5 mm drop, terminal speed about 6 m/s. */
        const val SPRAY_PER_PARCEL = 0.12
        const val SPRAY_RADIUS = 0.025
        const val SPRAY_MASS = 6.5e-5
        const val SPRAY_DRAG = SPRAY_MASS * STANDARD_GRAVITY / 36.0
        const val SPRAY_SCATTER = 3.0
        const val SPRAY_LIFETIME = 4.0

        /** Mist: a puff carried by the waterfall wind, outward at 2.5 m/s and rising slowly,
         * relaxing to it over a second ([MIST_DRAG] / [MIST_MASS]). */
        const val MIST_PER_PARCEL = 0.06
        const val MIST_MASS = 0.01
        const val MIST_DRAG = 0.01
        const val MIST_WIND_SPEED = 2.5
        const val MIST_RISE_SPEED = 0.5
        const val MIST_TURBULENCE = 0.6
        const val MIST_EDDY_SIZE = 3.0
        const val MIST_EDDY_TIME = 2.0
        const val MIST_MIN_LIFE = 4.0
        const val MIST_MAX_LIFE = 8.0

        /** How fast water reaches the pool from the lip, ignoring drag, m/s. */
        val LANDING_SPEED = sqrt(2 * STANDARD_GRAVITY * HEIGHT)
    }
}
