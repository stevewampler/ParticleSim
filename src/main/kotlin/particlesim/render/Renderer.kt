package particlesim.render

import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.physics.Breakable
import particlesim.physics.Force
import particlesim.physics.PairwiseForce
import particlesim.physics.UniformFieldForce
import particlesim.surface.Surface
import particlesim.surface.Triangle

/**
 * §10.2's renderer declarations: standalone, optional, and outside the physics definition —
 * adding/removing/changing one has zero effect on how the simulation runs, only on what's
 * visible. **Nothing renders unless a renderer targets it**; Phase 3's `--render-all` debug
 * mode stays available as a permanent, separate fallback that ignores these entirely (§10.2's
 * own wording), not replaced by this system. A scene can still always build one of these
 * explicitly (e.g. FlagScene's hand-tuned `windArrows`, a textured `SurfaceRenderer`) — that
 * always wins — but a named field force or surface a scene *doesn't* bother to declare one for
 * is no longer invisible to the UI either: [particlesim.debug.DebugRenderer.broadcast] fills in
 * a plain default ([ArrowSampling.defaultGroupsFor], [defaultSurfaceRenderers]) for anything the
 * registry carries that's left uncovered, so §10.3's per-object toggles are driven by the
 * object's *type* (is it a [UniformFieldForce]? a named [Surface]?), not by which scene it's in.
 *
 * Kotlin-DSL-first, same status as every other post-Phase-7 feature: renderers reference
 * groups/forces/surfaces directly (a group by name since [particlesim.core.Groups] already is
 * the universal selector; forces/surfaces as the actual Kotlin objects — [SceneRegistry] gives
 * *named* ones a place to be looked up by §10.3's outliner, but a renderer here still holds the
 * object itself, not a string) rather than through YAML string lookups. YAML `renderers:`
 * support is a deferred second pass.
 */
sealed interface ParticleStyle {
    data object Dot : ParticleStyle

    /** Uses the group's particles' own `radius` by default; [radiusOverride] draws every
     * particle in the group at a fixed size instead. */
    data class Sphere(val radiusOverride: Double? = null) : ParticleStyle
}

data class ParticleRenderer(val group: String, val style: ParticleStyle = ParticleStyle.Dot)

/**
 * Holds the [Surface] itself, not just its `triangles`, so the outliner (§10.3) can answer
 * "is this named surface currently rendered?" by identity — a correlation that's only possible
 * if the renderer and the registry (§10.3's engine-side prerequisite) point at the same object,
 * not two independently-built triangle lists that happen to match.
 *
 * [textureName] is `null` by default (flat shaded color, unchanged behavior) — set to one of
 * [TextureAssets]'s known names to map an image onto the mesh instead (§10.2, `[stretch]`).
 * References an asset by *name*, not raw bytes: the image is served once as a static file by
 * `particlesim.debug.ViewerHttpServer`'s `/textures/` route and cached client-side, not pushed
 * through the per-frame binary protocol the surface's own vertex positions are (an image doesn't
 * change every step the way positions do). Meaningful only alongside [Surface.uvs] — a textured
 * surface with no UV data renders with a degenerate (all-zero) mapping.
 *
 * [material] is `null` by default — see [effectiveMaterial] for what that resolves to and why.
 */
data class SurfaceRenderer(
    val surface: Surface,
    val wireframe: Boolean = false,
    val textureName: String? = null,
    val material: Material? = null,
    /** False makes the viewer ignore this mesh when picking with the mouse - clicks, drags,
     * double-click delete and right-click all go straight through it, as if it weren't there
     * (e.g. [particlesim.debug.MurmurationScene]'s ground, scenery nobody should grab). It
     * still draws, and stays reachable from the outliner. */
    val pickable: Boolean = true,
    /** Shade each triangle flat rather than smoothing normals across shared vertices - for a
     * boxy solid like [particlesim.debug.IBeamScene]'s, whose square edges would otherwise
     * shade as if rounded. */
    val flatShading: Boolean = false,
    /** A colour per vertex (particle id → display sRGB colour), painted over [material]'s
     * colour - e.g. stress mapped through [ColorRamp.stress] (§10.2's per-surface `colorBy`).
     * Vertices with no entry use the material colour. */
    val vertexColors: Map<Int, Color>? = null,
    /** What [vertexColors] mean, drawn as a colour bar beside the view. */
    val legend: ColorLegend? = null,
    /** Values per vertex the viewer can colour the surface by, one field at a time - picked from
     * the colour legend's menu, each with its own range and ramp (§10.2's per-surface
     * `colorBy`, chosen viewer-side). Takes over from [vertexColors] where both are given. */
    val scalarFields: List<ScalarField> = emptyList(),
) {
    /** §10.2's `[stretch]` "Lighting & materials": [material] verbatim when this renderer
     * declared one, otherwise the exact hardcoded appearance this class rendered with before
     * material customization existed — opaque blue-grey for a flat-shaded mesh, or untinted
     * white so a [textureName]'d mesh's own colors show through rather than getting multiplied
     * by a default that was only ever meant for the untextured case. Always resolved to a
     * concrete [Material] here (not left for the wire format or the client to guess at), the
     * same "server computes, client just draws" split every other renderer-declaration field in
     * this codebase already follows. */
    val effectiveMaterial: Material
        get() = material ?: Material(color = if (textureName != null) Material.UNTINTED else Material.DEFAULT_COLOR)
}

/** One set of per-vertex values a mesh can be coloured by ([SurfaceRenderer.scalarFields]):
 * [values] (particle id → value, in [unit]s) mapped across [stops] from [min] to [max]. A range
 * symmetric about zero (`min == -max`) is read as signed - e.g. tension red, compression blue - and
 * the viewer keeps it symmetric when auto-scaling. */
data class ScalarField(
    val name: String,
    val unit: String,
    val min: Double,
    val max: Double,
    val stops: List<Color>,
    val values: Map<Int, Double>,
)

/** A scene-level choice the viewer offers as a menu (§9.6), e.g. "springs: hidden / stretch /
 * force" - the scene applies whatever's picked ([particlesim.debug.SceneControlMessage.SetSceneOption]).
 * A [toggle] is offered as a checkbox instead; its choices are always "off" and "on" ([toggle]'s
 * factory). */
data class SceneOption(val name: String, val choices: List<String>, val selected: String, val toggle: Boolean = false) {
    init {
        require(selected in choices) { "'$selected' isn't one of $choices" }
        require(!toggle || choices == ON_OFF) { "a toggle's choices are $ON_OFF" }
    }

    companion object {
        val ON_OFF = listOf("off", "on")

        /** A checkbox, sent as "on" or "off". */
        fun toggle(name: String, on: Boolean) = SceneOption(name, ON_OFF, if (on) "on" else "off", toggle = true)
    }
}

/**
 * How one particle draws as a puff of smoke (§10.2), not a dot: a soft, translucent ball of
 * [radius] metres at [opacity] (0-1) at its middle, its colour [color] (the smoke's own,
 * before lighting) lit by the frame's lights - so a burst's flash lights the smoke around it
 * and moonlight barely shows it. E.g. [particlesim.debug.FireworksScene]'s burst smoke.
 */
data class Puff(val radius: Double, val opacity: Double, val color: Color)

/**
 * A body of liquid drawn as one smooth surface through its particles rather than as dots (§10.2):
 * each particle a soft blob of [radius], blobs close together merging (marching cubes over their
 * summed field, viewer-side). [ids] are the liquid's particles - leave them out of a frame's dots.
 * The surface takes each particle's own colour where the frame gives one (blended between
 * neighbours), else [color].
 */
data class LiquidSurface(val ids: Collection<Int>, val color: Color, val radius: Double, val opacity: Double = 1.0)

/**
 * A vehicle drawn as a car or lorry body rather than a dot (§10.2): its particle is the middle of
 * its front bumper, the body runs [length] m back from it, pointing [heading] radians (from +x
 * toward +z, about the vertical) - given, not taken from the velocity, so a car stopped at a light
 * still points along its lane. Over [LORRY_LENGTH] m it's a lorry (a cab and a box), otherwise a car
 * (a body, a cabin and wheels); colored by the particle's color.
 */
data class CarGlyph(val heading: Double, val length: Double) {
    companion object {
        const val LORRY_LENGTH = 8.0
    }
}

/**
 * A number the scene lets the person set (§9.6), shown in the viewer's "controls" section as a
 * slider from [min] to [max] beside a box for typing it - e.g. where a crane should slew to.
 * [value] is what it's set to; [current], if given, is where the thing it drives has actually got
 * to, shown alongside. Setting it sends [particlesim.debug.SceneControlMessage.SetSceneControl].
 */
data class SceneControl(
    val name: String,
    val unit: String,
    val min: Double,
    val max: Double,
    val value: Double,
    val current: Double? = null,
) {
    init { require(min < max) { "min must be below max" } }
}

/**
 * A number the scene reports but the person can't set (§9.6), shown in the viewer's "readouts"
 * section - e.g. a crane's rated load at its radius and how much of it the hook carries. [value]
 * in [unit]s; [fraction], if given, also draws a bar filled that far (0-1, clipped), green below
 * [WARN_FRACTION], amber from there and red from 1, where the row also turns red - a load moment
 * indicator's warning and overload. [note] is a line of text under it (e.g. what a limiter has
 * stopped), empty for none.
 */
data class SceneReadout(
    val name: String,
    val unit: String,
    val value: Double,
    val fraction: Double? = null,
    val note: String = "",
) {
    companion object {
        /** Where the bar turns amber: 90%, as crane load moment indicators warn. */
        const val WARN_FRACTION = 0.9
    }
}

/** The colour bar explaining a mesh's [SurfaceRenderer.vertexColors]: [stops] spread evenly
 * from [min] to [max] (in [unit]s), titled [label]. Values past [max] show the last stop. */
data class ColorLegend(val label: String, val unit: String, val min: Double, val max: Double, val stops: List<Color>)

/** Every named [Surface] in [surfaces] that isn't already covered by [explicitNames] (a scene's
 * own hand-declared [SurfaceRenderer]s, keyed by the surface name they target — e.g. FlagScene's
 * textured `clothMesh`) gets a plain flat-shaded [SurfaceRenderer] instead. Without this, the
 * outliner's "show mesh" toggle (§10.3) is offered unconditionally for every named surface
 * (same as groups' "show particles") but silently does nothing for one a scene named without
 * ever wiring a mesh renderer for it (`MultiShapeScene`'s flag surface, say) — the same
 * scene-specific gap [ArrowSampling.defaultGroupsFor] closes for field forces, applied here to
 * surfaces. An explicit renderer (a texture, wireframe, custom material) always wins. */
fun defaultSurfaceRenderers(surfaces: Map<String, Surface>, explicitNames: Set<String>): List<SurfaceRenderer> =
    surfaces.filterKeys { it !in explicitNames }.values.map { SurfaceRenderer(it) }

/** What a [LineRenderer]'s color maps from (§10.2). Only [BREAK_PROXIMITY] is implemented —
 * `stretch`/`force` magnitude coloring from the spec's own list is a deferred follow-up: unlike
 * `breakProximity`, neither has a single definition that means the same thing across every
 * [PairwiseForce] type (a `Damper` has no rest length for "stretch" to mean anything against),
 * so it needs its own design pass rather than being guessed at here. */
enum class ColorBy { NONE, BREAK_PROXIMITY }

/** A line between a [PairwiseForce]'s two connected particles (§10.2), optionally colored by
 * [colorBy]. Validates eagerly rather than silently doing nothing: declaring
 * `colorBy = BREAK_PROXIMITY` on a force that isn't [Breakable] is almost certainly an
 * authoring mistake ("why isn't my spring changing color?"), so it fails at construction
 * instead of quietly rendering an uncolored line forever. */
data class LineRenderer(val force: PairwiseForce, val colorBy: ColorBy = ColorBy.NONE) {
    init {
        if (colorBy == ColorBy.BREAK_PROXIMITY) {
            require(force is Breakable) { "colorBy=BREAK_PROXIMITY requires a Breakable force, but $force isn't one" }
        }
    }
}

/** Resolves a [LineRenderer]'s current color, or `null` if it isn't colored (§10.2). */
object LineRendering {
    fun colorFor(renderer: LineRenderer, store: ParticleStore): Color? = when (renderer.colorBy) {
        ColorBy.NONE -> null
        ColorBy.BREAK_PROXIMITY -> ColorRamp.greenYellowRed((renderer.force as Breakable).breakProximity(store))
    }
}

/** A directional field force sampled on a grid over a region (§10.2) — a field isn't localized
 * to specific particles, so its renderer needs a sampling region+resolution instead of a group
 * target. */
data class ArrowRenderer(
    val force: UniformFieldForce,
    val regionMin: Vector3,
    val regionMax: Vector3,
    val resolution: Double,
) {
    init {
        require(resolution > 0.0) { "resolution must be positive, was $resolution" }
        require(regionMin.x <= regionMax.x && regionMin.y <= regionMax.y && regionMin.z <= regionMax.z) {
            "regionMin must be componentwise <= regionMax"
        }
    }
}

/** One arrow. [color] overrides the viewer's default arrow color for just this arrow - e.g. a
 * force drawn red where it's feeding energy in and blue where it's taking it out; null keeps the
 * default. */
data class ArrowSample(val origin: Vector3, val vector: Vector3, val color: Color? = null)

/** One named force's arrow samples for a frame — [ArrowSample] itself carries no source tag, so
 * without this a per-force visibility toggle (§10.3) couldn't tell which force's arrows a given
 * sample belongs to, the same association a mesh already gets for free via
 * [particlesim.debug.DecodedMesh.name]. [name] is `""` for an unnamed force, the same
 * "not individually reachable in the outliner" convention every other wire-format name uses —
 * an unnamed force's arrows still draw, they just can't be hidden by name. */
data class NamedArrowSamples(val name: String, val samples: List<ArrowSample>)

/** Visual length scale applied to a field force's raw sampled vector (an acceleration in m/s²,
 * a velocity in m/s, whatever the force's own units are) before it reaches the wire, so an
 * arrow reads at a reasonable length against the demo library's typical ~1-10 unit scenes
 * rather than a literal 1:1 mapping (gravity's `9.8` would draw a shaft ten times the flag's own
 * width). The same factor FlagScene's wind/gravity arrows were hand-tuned to before this became
 * a shared default (§10.2) — kept as one constant so every field force, in every scene, scales
 * consistently rather than each scene picking its own number. */
const val DEFAULT_ARROW_VISUAL_SCALE = 0.15

object ArrowSampling {
    /** Every grid point across [renderer]'s region at its resolution, paired with the force's
     * value there (§10.2). Every [UniformFieldForce] implementation today is spatially uniform
     * (see that interface's own doc comment), so every sample currently shares one vector
     * value — the grid-of-points structure is still built generically so a future spatially-
     * varying force (gusty wind, §5.2) works here with no change to this function. */
    fun sample(renderer: ArrowRenderer, t: Double): List<ArrowSample> {
        val samples = ArrayList<ArrowSample>()
        var x = renderer.regionMin.x
        while (x <= renderer.regionMax.x) {
            var y = renderer.regionMin.y
            while (y <= renderer.regionMax.y) {
                var z = renderer.regionMin.z
                while (z <= renderer.regionMax.z) {
                    val origin = Vector3(x, y, z)
                    samples += ArrowSample(origin, renderer.force.sampleAt(origin, t))
                    z += renderer.resolution
                }
                y += renderer.resolution
            }
            x += renderer.resolution
        }
        return samples
    }

    /** Per-force cache of [defaultGroupsFor]'s computed region, keyed by the [Force] instance's
     * own identity rather than its name — see that function's own doc comment for why this
     * exists at all. [java.util.WeakHashMap] rather than a plain map so a replaced scene's
     * forces (a scene switch, §9.6, builds an entirely fresh `Force` set — [SceneLibrary]'s
     * factories never reuse an old scene's objects) don't pin memory forever just for having
     * been seen once; they fall out of the cache the same moment they're no longer reachable
     * from anywhere else. */
    private val defaultRegionCache = java.util.WeakHashMap<Force, Pair<Vector3, Vector3>>()

    /** Every named [UniformFieldForce] in [forces] that isn't already covered by [explicitNames]
     * (a scene's own hand-declared [ArrowRenderer]s, keyed by force name — e.g. FlagScene's
     * hand-tuned `windArrows`) gets a default sampling region/resolution, scaled by
     * [DEFAULT_ARROW_VISUAL_SCALE] unless the force sets its own [UniformFieldForce.arrowScale]. This is what makes the "show arrows" toggle (§10.3) real for
     * *every* field force in *every* scene regardless of whether that scene's author remembered
     * to build an [ArrowRenderer] for it — the UI is driven by force type ([UniformFieldForce]),
     * not by what any one scene happens to declare. An explicit renderer always wins; this only
     * fills the gap for anything left uncovered.
     *
     * The region is computed from [store]'s current [ids] bounding box (or the force's own
     * [UniformFieldForce.arrowRegionIds], if it names any) **only the first time
     * each force is seen**, then cached and reused on every later call regardless of how [ids]'
     * positions change afterward (see [defaultRegionCache]). A field force's arrows represent a
     * value that's the same everywhere in space (§10.2's own framing — "a field isn't localized
     * to specific particles") — recomputing the bounding box fresh every frame would make the
     * sampled grid visibly follow whatever object it was derived from as that object moves or
     * deforms (a waving flag dragging gravity's own arrows around with it), which is exactly
     * backwards: the one thing a field force's rendering must *not* depend on is any particular
     * object's current position. Caching is what keeps it fixed in world space instead — the
     * same role FlagScene's hand-picked `windArrows` region plays by simply being a constant. */
    fun defaultGroupsFor(
        forces: Map<String, Force>,
        explicitNames: Set<String>,
        store: ParticleStore,
        ids: List<Int>,
        t: Double,
    ): List<NamedArrowSamples> {
        if (ids.isEmpty()) return emptyList()
        return forces.mapNotNull { (name, force) ->
            if (name in explicitNames || force !is UniformFieldForce) return@mapNotNull null
            val (regionMin, regionMax) = defaultRegionCache.getOrPut(force) { defaultRegion(store, force.arrowRegionIds?.toList()?.ifEmpty { null } ?: ids) }
            val resolution = defaultResolution(regionMin, regionMax)
            val renderer = ArrowRenderer(force, regionMin, regionMax, resolution)
            val scale = force.arrowScale ?: DEFAULT_ARROW_VISUAL_SCALE
            val samples = sample(renderer, t).map { it.copy(vector = it.vector * scale) }
            NamedArrowSamples(name, samples)
        }
    }

    /** [ids]'s bounding box at the moment this is called (§10.2's default arrow region) —
     * [defaultGroupsFor] only ever calls this once per force, on whichever frame first needs a
     * region for it, then holds the result fixed from then on (see that function's own doc
     * comment on why). Expanded by a margin so the sampled grid doesn't sit exactly on the
     * scene's own particles — at least 25% of each dimension's own span, floored at 0.3 so a
     * scene with a near-degenerate extent (a single particle, or one flattened onto a plane)
     * still gets a usable, non-zero-size region. */
    private fun defaultRegion(store: ParticleStore, ids: List<Int>): Pair<Vector3, Vector3> {
        var min = store.position(ids[0])
        var max = min
        for (id in ids) {
            val p = store.position(id)
            min = Vector3(minOf(min.x, p.x), minOf(min.y, p.y), minOf(min.z, p.z))
            max = Vector3(maxOf(max.x, p.x), maxOf(max.y, p.y), maxOf(max.z, p.z))
        }
        val margin = Vector3(
            maxOf((max.x - min.x) * 0.25, 0.3),
            maxOf((max.y - min.y) * 0.25, 0.3),
            maxOf((max.z - min.z) * 0.25, 0.3),
        )
        return (min - margin) to (max + margin)
    }

    /** A resolution giving roughly 3 samples across the region's longest axis — dense enough to
     * read as a field rather than one lonely arrow, sparse enough not to flood a large scene with
     * thousands of them. Floored at 0.3 for the same near-degenerate-extent reason [defaultRegion]
     * floors its margin. */
    private fun defaultResolution(regionMin: Vector3, regionMax: Vector3): Double {
        val span = maxOf(regionMax.x - regionMin.x, regionMax.y - regionMin.y, regionMax.z - regionMin.z)
        return maxOf(span / 3.0, 0.3)
    }
}
