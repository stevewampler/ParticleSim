package particlesim.debug

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.examples.BridgeLoad
import particlesim.examples.SUSPENSION_BRIDGE_DT
import particlesim.examples.SuspensionBridgeScenario
import particlesim.examples.buildSuspensionBridge
import particlesim.physics.Integrator
import particlesim.render.CameraFunction
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.Light
import particlesim.render.Material
import particlesim.render.SceneOption
import particlesim.render.SceneReadout
import particlesim.render.SceneQueryImpl
import particlesim.render.SceneRegistry
import particlesim.render.SurfaceRenderer

/**
 * §9.6 scene-library demo for [buildSuspensionBridge] - an old rope bridge (plank walkway on
 * sagging foot ropes, handrails, vertical ropes, wooden posts), after the "old ropebridge low
 * poly" Sketchfab model; see that function's doc comment for the credit.
 *
 * The load is held at its start for [settleSeconds] while the ropes take up their own small
 * stretch under gravity (the bridge is built already in its hanging shape, so this is short),
 * then sent across: a ball is launched and re-launched every [cycleSeconds]; a walker sets off
 * from standing and, once across (or fallen off a bridge still whole), starts again from the
 * near end; fallen off a broken one, it stays down.
 *
 * Options, both restarting: `load` (a walker - the default -, a heavy walker, or the rolled
 * ball) and `ropes` (strong, or breakable: a rope segment stretched past [BREAK_STRAIN] snaps,
 * §5.4, and the heavy walker is more than they can take). Readouts: the most stretched rope's
 * share of the breaking strain, and how many rope segments have snapped.
 */
class SuspensionBridgeScene : DemoScene {
    private var loadName = "walker"
    private var ropesName = "strong"
    internal var scenario = build()
        private set
    private var integrator = Integrator()
    private val settleSeconds = 2.0
    private val cycleSeconds = 10.0
    private var cycleStart: Double? = null
    private var restartAt = 0.0
    /** Where the walker came to rest after falling off a broken bridge. */
    private var fallenAt: Vector3? = null
    private var scene = SceneQueryImpl(scenario.store, scenario.groups)

    private fun build(): SuspensionBridgeScenario {
        val (load, mass) = LOADS.getValue(loadName)
        return buildSuspensionBridge(load = load, loadMass = mass, ropeBreakStrain = ROPES.getValue(ropesName))
    }

    private val lights = listOf(
        Light.Ambient(color = Color(0.6, 0.65, 0.75), intensity = 0.4, name = "ambient-fill"),
        Light.Directional(
            position = Vector3(5.0, 9.0, -3.0), color = Color(1.0, 0.97, 0.9), intensity = 0.75,
            name = "sun",
        ),
    )

    /** Everything drawn that's derived from [scenario], rebuilt with it. */
    private inner class Look(val sc: SuspensionBridgeScenario) {
        val walkwayMesh = SurfaceRenderer(
            sc.walkwaySurface, wireframe = false,
            material = Material(color = Color(0.45, 0.33, 0.22), roughness = 0.95),
        )
        val registry = SceneRegistry.build(
            forces = sc.forces,
            constraints = sc.constraints,
            surfaces = listOf(sc.walkwaySurface),
            groups = sc.groups,
            lights = lights,
        )

        // Lit solid shapes (§10.2 connection styles): thick wooden posts, hemp foot ropes and
        // handrails (with joints, so their sag reads as one continuous rope), thinner vertical ropes.
        val postConnections = sc.posts.flatMap { it.zipWithNext() }
        val mainRopeConnections = sc.footRopes.flatMap { it.zipWithNext() } + sc.handrails.flatMap { it.zipWithNext() }
        val structureConnections = postConnections + mainRopeConnections + sc.verticalConnections
        val connectionStyles =
            (postConnections styledAs ConnectionStyles.wood("posts", radius = 0.06)) +
                (mainRopeConnections styledAs ConnectionStyles.rope("main-ropes", radius = 0.022)) +
                (sc.verticalConnections styledAs ConnectionStyles.rope("vertical-ropes", radius = 0.012, joints = false))

        val nonWalkwayIds = sc.posts.flatten() + sc.handrails.flatten().distinct() + sc.loadId
        val allIds = (sc.walkway.flatten() + nonWalkwayIds).distinct()
        val sphereRadii = mapOf(sc.loadId to 0.14)
        // Walkway particles are mesh-only (the planks already show them).
        val visibleIds = nonWalkwayIds.toSet()
        // Bridge structure particles start hidden (the "show particles" toggle on each group's
        // panel brings them back); only the load stays visible by default.
        val hiddenByDefaultGroups = groupsHiddenByDefaultExcept(sc.groups, listOf(sc.loadId))
    }
    private var look = Look(scenario)

    // A fixed overview of the whole structure as built - deliberately not following the load
    // (orbit/pan/zoom with the mouse to look around).
    private val overview = overviewCameraPose(scenario.store, look.allIds)
    private val camera = CameraFunction { _, _ -> overview }

    override val dt = SUSPENSION_BRIDGE_DT
    override val store: ParticleStore get() = scenario.store

    override fun ids(): List<Int> = look.allIds

    override fun step(t: Double) {
        val sc = scenario
        if (t < restartAt + settleSeconds) {
            sc.store.setPosition(sc.loadId, sc.loadStart)
            sc.store.setVelocity(sc.loadId, Vector3.ZERO)
        } else if (sc.walker == null) {
            if (cycleStart == null || t - cycleStart!! >= cycleSeconds) {
                sc.store.setPosition(sc.loadId, sc.loadStart)
                sc.store.setVelocity(sc.loadId, sc.loadStartVelocity)
                cycleStart = t
            }
        } else {
            // A walker starts again once it's across, or has fallen off a bridge still whole.
            // Off a broken one, it stays down where it fell (it would only fall again).
            val p = sc.store.position(sc.loadId)
            val fallen = fallenAt
            if (fallen != null) {
                sc.store.setPosition(sc.loadId, fallen)
                sc.store.setVelocity(sc.loadId, Vector3.ZERO)
            } else if (p.y < FALLEN_Y && sc.snappedRopes() > 0) {
                fallenAt = p
                sc.store.setVelocity(sc.loadId, Vector3.ZERO)
            } else if (p.z > sc.farEndZ + 0.3 || p.y < FALLEN_Y) {
                sc.store.setPosition(sc.loadId, sc.loadStart)
                sc.store.setVelocity(sc.loadId, Vector3.ZERO)
            }
        }
        integrator.step(sc.store, sc.groups, sc.forces, sc.constraints, t, dt)
        sc.collisions.resolve(sc.store, sc.groups, t, dt)
    }

    override fun handleControl(message: SceneControlMessage, t: Double) {
        if (applyEditableFieldMessage(message, scenario.forces, scenario.constraints, scenario.store, t, lights)) return
        if (message is SceneControlMessage.SetGroupEnabled) scenario.groups.setEnabled(message.name, message.enabled)
        if (message is SceneControlMessage.SetSceneOption) {
            when (message.name) {
                LOAD_OPTION -> if (message.choice in LOADS) loadName = message.choice else return
                ROPES_OPTION -> if (message.choice in ROPES) ropesName = message.choice else return
                else -> return
            }
            // A different load or different ropes: a fresh bridge, from its hanging shape.
            scenario = build()
            look = Look(scenario)
            scene = SceneQueryImpl(scenario.store, scenario.groups)
            integrator = Integrator()
            cycleStart = null
            fallenAt = null
            restartAt = t
        }
    }

    override fun frame(t: Double): SceneFrame {
        val sc = scenario
        val breakStrain = ROPES.getValue(ropesName)
        return SceneFrame(
            camera = camera.evaluate(t, scene),
            // Snapped rope segments (§5.4) are gone.
            connections = look.structureConnections.filter { (a, b) -> sc.isIntact(a, b) },
            connectionStyles = look.connectionStyles,
            sphereRadii = look.sphereRadii,
            meshes = listOf(look.walkwayMesh),
            visibleIds = look.visibleIds,
            hiddenByDefaultGroups = look.hiddenByDefaultGroups,
            registry = look.registry,
            lights = lights,
            options = listOf(
                SceneOption(LOAD_OPTION, LOADS.keys.toList(), loadName),
                SceneOption(ROPES_OPTION, ROPES.keys.toList(), ropesName),
            ),
            readouts = listOf(
                SceneReadout(
                    STRAIN_READOUT, "%", 100 * sc.maxRopeStrain() / BREAK_STRAIN,
                    // A bar, amber near breaking and red at it, when the ropes can break.
                    fraction = if (breakStrain.isInfinite()) null else sc.maxRopeStrain() / BREAK_STRAIN,
                    note = if (breakStrain.isInfinite()) "of the breaking strain (these ropes don't break)" else "of the breaking strain",
                ),
                SceneReadout(SNAPPED_READOUT, "", sc.snappedRopes().toDouble()),
            ),
        )
    }

    companion object {
        const val LOAD_OPTION = "load"
        const val ROPES_OPTION = "ropes"
        const val STRAIN_READOUT = "most stretched rope"
        const val SNAPPED_READOUT = "rope segments snapped"
        /** The strain a breakable rope segment snaps at. */
        const val BREAK_STRAIN = 0.055
        const val WALKER_MASS = 3.0
        const val HEAVY_WALKER_MASS = 15.0
        val LOADS = linkedMapOf(
            "walker" to (BridgeLoad.WALKER to WALKER_MASS),
            "heavy walker" to (BridgeLoad.WALKER to HEAVY_WALKER_MASS),
            "ball" to (BridgeLoad.BALL to 1.5),
        )
        val ROPES = linkedMapOf("strong" to Double.POSITIVE_INFINITY, "breakable" to BREAK_STRAIN)
        /** A walker this far below the posts' foot-rope ties has fallen off, m. */
        const val FALLEN_Y = -6.0
    }
}
