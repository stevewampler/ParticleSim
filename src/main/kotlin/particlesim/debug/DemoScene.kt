package particlesim.debug

import particlesim.collision.Collider
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.lifecycle.Emitter
import particlesim.lifecycle.EmitterCapPolicy
import particlesim.physics.Constraint
import particlesim.physics.EditableFields
import particlesim.physics.FieldValue
import particlesim.physics.Force
import particlesim.physics.Wind
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.Light
import particlesim.render.NamedArrowSamples
import particlesim.render.SceneRegistry
import particlesim.render.SurfaceRenderer

/**
 * Everything one [DemoScene.frame] call needs to hand [DebugRenderer.broadcast] besides `t`,
 * `step`, `store`, and `ids` (which the runner already has) - one data class per frame, not one
 * `broadcast` call per scene, so every scene's argument marshalling goes through the same single
 * call site in the generic runner instead of each scene independently coupling to
 * [DebugRenderer.broadcast]'s signature (exactly the per-scene-duplication requirements.md §9.6
 * calls out). Every field defaults the same way [DebugRenderer.broadcast]'s own optional
 * parameters do, so a scene with nothing to say about (e.g.) meshes just doesn't set it.
 */
data class SceneFrame(
    val connections: List<Pair<Int, Int>> = emptyList(),
    val camera: CameraPose? = null,
    val lineColors: Map<Pair<Int, Int>, Color> = emptyMap(),
    val connectionNames: Map<Pair<Int, Int>, String> = emptyMap(),
    val sphereRadii: Map<Int, Double> = emptyMap(),
    /** A per-particle render-color override (§10.2), e.g. [FireScene]'s yellow-to-red-by-age -
     * see [particlesim.debug.BinaryFrame]'s own doc comment for the wire format. A particle
     * with no entry here keeps the viewer's default dot color. */
    val particleColors: Map<Int, Color> = emptyMap(),
    val meshes: List<SurfaceRenderer> = emptyList(),
    val arrowGroups: List<NamedArrowSamples> = emptyList(),
    /** §10.2's `[stretch]` "Lighting & materials" — empty (the default) means the viewer keeps
     * using its own hardcoded lighting, unchanged from before this field existed; see
     * [particlesim.render.Light]'s own doc comment. */
    val lights: List<Light> = emptyList(),
    val visibleIds: Set<Int>? = null,
    /** Groups whose particles the viewer starts with "show particles" unchecked when this scene
     * loads - unlike [visibleIds], only a default: a person can still check the box in the
     * group's panel to show them. See [BinaryFrame]'s layout doc. */
    val hiddenByDefaultGroups: Set<String> = emptySet(),
    /** How each connection is drawn (§10.2's [particlesim.render.ConnectionStyle]) - a connection
     * with no entry draws as a plain line, exactly as before styles existed. */
    val connectionStyles: Map<Pair<Int, Int>, particlesim.render.ConnectionStyle> = emptyMap(),
    /** Forces whose arrows (in [arrowGroups]) start shown when this scene loads, instead of
     * waiting for their "show arrows" box to be checked - a default only, like
     * [hiddenByDefaultGroups]. */
    val shownByDefaultArrows: Set<String> = emptySet(),
    /** The sky the viewer draws behind everything (§10.2) - null keeps the viewer's own dark
     * default. E.g. [MurmurationScene]'s dusk. */
    val skyColor: Color? = null,
    /** With [skyColor], makes the sky a gradient (§10.2): [skyColor] overhead, fading to this
     * at the horizon - e.g. [MurmurationScene]'s dusk, glowing low and darkening overhead. */
    val skyHorizonColor: Color? = null,
    /** Draw [particleColors] as plain opaque dots instead of the additive glow fire and sparks
     * use - for something solid seen against a bright sky, like [MurmurationScene]'s starlings. */
    val solidParticleColors: Boolean = false,
    /** How many seconds of fading trail the viewer draws behind each visible particle (§10.2) -
     * 0 for none. Drawn viewer-side from the positions it has already been sent, like a long
     * exposure, so it costs nothing on the wire. E.g. [FireworksScene]'s streaking stars. */
    val trailSeconds: Double = 0.0,
    /** Particles' unloaded positions, so the viewer can exaggerate how far each has moved
     * from it - deflections too small to see (a steel beam sagging a few millimetres) drawn
     * [deformationScale] times larger, wherever the particle shows up (mesh, line or dot).
     * Display only. Empty: everything drawn where it is. */
    val restPositions: Map<Int, Vector3> = emptyMap(),
    /** The exaggeration the viewer uses for [restPositions]; it starts there when the scene
     * loads, and moves there again whenever the scene changes it (e.g. down to 1 once a beam has
     * failed and its real deflection is large); the viewer's slider changes it in between. */
    val deformationScale: Double = 1.0,
    /** Scene-level choices the viewer shows as menus or checkboxes (e.g. [IBeamScene]'s "failure"). */
    val options: List<particlesim.render.SceneOption> = emptyList(),
    /** What [lineColors] mean, drawn as a colour bar beside the view - null for none (the
     * status bar's own break-proximity legend still covers that case). */
    val lineLegend: particlesim.render.ColorLegend? = null,
    /** §9.6's scene controls: numbers the viewer offers as sliders under "controls" (e.g.
     * [TowerCraneScene]'s slew, radius, hook height and load). */
    val controls: List<particlesim.render.SceneControl> = emptyList(),
    /** §9.6's readouts: numbers the viewer shows under "readouts" that the person can't set
     * (e.g. a crane's load chart: rated load and how much of it is on the hook). */
    val readouts: List<particlesim.render.SceneReadout> = emptyList(),
    /** Particles drawn as a small bird (a few triangles) pointing along its velocity instead of
     * a dot, each rolled the given angle (radians, positive to its right - a bank into a right
     * turn); sized by [sphereRadii] as half its wingspan. E.g. [MurmurationScene]'s starlings. */
    val birdGlyphs: Map<Int, Double> = emptyMap(),
    /** Particles drawn as a small fish pointing along its velocity instead of a dot, each turned
     * the given angle (radians, positive to its right) - its tail beat; sized by [sphereRadii] as
     * half its length. E.g. [FishSchoolScene]'s fish. */
    val fishGlyphs: Map<Int, Double> = emptyMap(),
    /** A liquid drawn as a surface through its particles, not as dots - e.g. [DamBreakScene]'s
     * water. Its particles are left out of the dots whatever [visibleIds] says. */
    val liquid: particlesim.render.LiquidSurface? = null,
    /** Particles drawn as a lit ball with a dark band, turned to the particle's orientation
     * (§12.5's rolling contacts) instead of a plain dot, so you can see it roll; sized like a
     * dot and colored by [particleColors]. E.g. [RollingGrainsScene]'s grains. */
    val ballGlyphs: Set<Int> = emptySet(),
    /** Particles drawn as a car or lorry body ([particlesim.render.CarGlyph]) instead of a dot,
     * colored by [particleColors]. E.g. [TrafficScene]'s traffic. */
    val carGlyphs: Map<Int, particlesim.render.CarGlyph> = emptyMap(),
    /** Particles drawn as lit, translucent smoke puffs ([particlesim.render.Puff]) rather than
     * dots - leave them out of [visibleIds] so they don't also get a dot. */
    val puffs: Map<Int, particlesim.render.Puff> = emptyMap(),
    val registry: SceneRegistry = SceneRegistry.build(),
    val colliders: List<Collider> = emptyList(),
    val events: List<SimEvent> = emptyList(),
)

/**
 * §9.6's scene library entry point: one runnable simulation, built fresh by the library's
 * factory function each time it's loaded (see the generic runner) so [LoadScene]/[Restart] are
 * both just "discard this instance, construct a new one" - no scene implements its own reset
 * logic. [dt] and [store] are read once per scene instance (a scene's own fixed timestep and
 * particle store never change identity across its lifetime, unlike `ids()`, which some scenes -
 * e.g. an emitter-driven one - need to recompute every frame as particles spawn/die).
 *
 * Deliberately has no drag hook: every scene supports interactive drag (§9.4) without knowing
 * about it - [SceneLibrary.advanceOneStep] drains the drag queue at physics-step cadence (which
 * [DragMessage.Move]'s dt-sensitive release-velocity estimate needs) and applies the drag
 * constraint right after [step], where an integrator would. See [SceneLibrary]'s doc comment.
 *
 * [handleControl] defaults to doing nothing: a scene ignoring a message type it has no use for
 * (most scenes have no colliders to remove) is the correct outcome, the same as the `{}` no-op
 * branches every hand-rolled demo `when` already had - returning a "was this handled" flag would
 * invite a caller-side branch with nothing useful to do in either case, so there isn't one.
 */
interface DemoScene {
    val dt: Double
    val store: ParticleStore

    fun ids(): List<Int>

    /** Advance physics by exactly [dt] - the runner calls this in a loop and increments `t`
     * by [dt] itself, so a scene never advances time on its own. */
    fun step(t: Double)

    fun handleControl(message: SceneControlMessage, t: Double) {}

    fun frame(t: Double): SceneFrame
}

/**
 * §10.4's generic §10.4-editing dispatch, shared by every [DemoScene] instead of each one
 * hand-rolling its own copy - that duplication is exactly what let `FlagDebugDemo` silently
 * drop every field edit for its entire lifetime, and what let `TrampolineScene` drop
 * [SceneControlMessage.SetParticleScalarField] specifically even after the force/constraint
 * half of this was first extracted (caught live: mass edits reverted every frame on the
 * trampoline scene, same symptom, different message type this time). Covers both the
 * name-addressed [EditableFields] path (`SetScalarField`/`SetVectorField`, resolved by `(kind,
 * name)` against whichever force/constraint actually implements it - and, since every named
 * [particlesim.render.Light] is [EditableFields] too, `lights` joins `forces`/`constraints` as a
 * third `target()` branch, defaulted to `emptyList()` so the handful of scenes with no lights
 * don't need to pass one) and the id-addressed particle mass/radius path
 * (`SetParticleScalarField`) - the two other things every scene needs as soon as it has anything
 * selectable, so a scene calls this once from its own [DemoScene.handleControl] and only falls
 * through to its own handling for whatever this returns `false` for (message types this function
 * doesn't recognize at all, e.g. `SetGroupEnabled` or collider messages, which need scene-specific
 * state this function has no business touching).
 */
fun applyEditableFieldMessage(
    message: SceneControlMessage,
    forces: List<Force>,
    constraints: List<Constraint>,
    store: ParticleStore,
    t: Double,
    lights: List<Light> = emptyList(),
    customEmitters: List<particlesim.lifecycle.CustomEmitter> = emptyList(),
): Boolean {
    fun target(kind: String, name: String): EditableFields? = when (kind) {
        "force" -> forces.find { it.name == name } as? EditableFields
        "constraint" -> constraints.find { it.name == name } as? EditableFields
        "light" -> lights.find { it.name == name }
        "emitter" -> customEmitters.find { it.name == name }
        else -> null
    }
    return when (message) {
        is SceneControlMessage.SetScalarField -> {
            target(message.kind, message.name)?.setField(message.field, FieldValue.Scalar(message.value))
            true
        }
        is SceneControlMessage.SetVectorField -> {
            target(message.kind, message.name)?.setField(message.field, FieldValue.Vector(message.value))
            true
        }
        is SceneControlMessage.SetParticleScalarField -> {
            if (store.contains(message.particleId)) {
                when (message.field) {
                    "mass" -> store.setMass(message.particleId, message.expr, t)
                    "radius" -> store.setRadius(message.particleId, message.expr, t)
                }
            }
            true
        }
        // Wind.velocity is expression-capable, unlike every other EditableFields field, so it
        // can't go through the target()/FieldValue path above (see SetWindVelocity's own doc
        // comment) - handled here instead, alongside the id-addressed particle expression edit
        // above, since forces is already a parameter every caller of this function passes.
        is SceneControlMessage.SetWindVelocity -> {
            (forces.find { it.name == message.name } as? Wind)?.setVelocity(message.expr)
            true
        }
        else -> false
    }
}

/** §10.4's emitter live-editing dispatch - the same one-function-per-scene shape as
 * [applyEditableFieldMessage], kept separate rather than folded into it because emitters aren't
 * [EditableFields]: `rate` is expression-capable (parsed server-side, like a particle's mass/
 * radius) and `capPolicy` is a two-valued enum, neither of which fits the Scalar/Vector
 * [FieldValue] shape that mechanism assumes. A scene with any named [Emitter] calls this once
 * from its own [DemoScene.handleControl], same "call once, fall through on `false`" convention. */
fun applyEmitterMessage(message: SceneControlMessage, emitters: List<Emitter>): Boolean {
    fun target(name: String): Emitter? = emitters.find { it.name == name }
    return when (message) {
        is SceneControlMessage.SetEmitterRate -> {
            target(message.name)?.setRate(message.expr)
            true
        }
        is SceneControlMessage.SetEmitterMaxAlive -> {
            target(message.name)?.setMaxAlive(message.maxAlive)
            true
        }
        is SceneControlMessage.SetEmitterCapPolicy -> {
            target(message.name)?.setCapPolicy(if (message.evictOldest) EmitterCapPolicy.EVICT_OLDEST else EmitterCapPolicy.STOP)
            true
        }
        else -> false
    }
}

/**
 * Every group in [groups] that contains none of [keepVisible] - for a scene that wants all of
 * its structure's particles hidden by default ([SceneFrame.hiddenByDefaultGroups]) except, say,
 * the load crossing it. The viewer hides a particle if it belongs to *any* hidden group, so a
 * group holding even one kept particle has to stay shown.
 */
fun groupsHiddenByDefaultExcept(groups: particlesim.core.Groups, keepVisible: Collection<Int>): Set<String> {
    val keep = keepVisible.toSet()
    return groups.names().filter { name -> groups.membersOf(name).none { it in keep } }.toSet()
}

/**
 * A fixed camera pose that frames every particle in [ids] where it sits right now - meant to be
 * computed once at scene construction, so it frames the whole structure as built (a bridge and
 * its load at the start) rather than following anything as it moves. Looks at the centre of the
 * particles' bounding box from [direction] (an elevated three-quarter view by default), far
 * enough back that the box's bounding sphere fits the viewer's 60° vertical field of view.
 */
fun overviewCameraPose(
    store: ParticleStore,
    ids: Collection<Int>,
    direction: Vector3 = Vector3(1.0, 0.6, -0.8),
): CameraPose {
    require(ids.isNotEmpty()) { "nothing to frame" }
    val positions = ids.map { store.position(it) }
    val min = Vector3(positions.minOf { it.x }, positions.minOf { it.y }, positions.minOf { it.z })
    val max = Vector3(positions.maxOf { it.x }, positions.maxOf { it.y }, positions.maxOf { it.z })
    val center = (min + max) * 0.5
    val radius = maxOf((max - min).length() * 0.5, 0.5)
    // sin(30°) = 0.5: a sphere of this radius just fits a 60° field of view at 2r.
    val distance = radius / 0.5
    return CameraPose(position = center + direction.normalized() * distance, lookAt = center)
}
