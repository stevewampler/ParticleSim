package particlesim.debug

import particlesim.collision.BoxCollider
import particlesim.collision.RevolvedWallCollider
import particlesim.collision.Collider
import particlesim.collision.PlaneCollider
import particlesim.collision.SphereCollider
import particlesim.core.ParticleStore
import particlesim.core.Vector3
import particlesim.lifecycle.EmitterCapPolicy
import particlesim.render.ArrowSample
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.ColorLegend
import particlesim.render.ScalarField
import particlesim.render.SceneControl
import particlesim.render.SceneReadout
import particlesim.render.SceneOption
import particlesim.render.ConnectionStyle
import particlesim.render.ConnectionShape
import particlesim.render.Light
import particlesim.render.Material
import particlesim.render.NamedArrowSamples
import particlesim.render.Puff
import particlesim.physics.EditableFields
import particlesim.physics.FieldValue
import particlesim.physics.Wind
import particlesim.render.SceneRegistry
import particlesim.render.SurfaceRenderer
import particlesim.surface.Triangle
import particlesim.surface.UV
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.math.roundToInt

/**
 * Binary per-frame encoding (§9.1: "a WebSocket using a compact binary framing... since
 * particle state is high-frequency and the bandwidth/parse cost would otherwise bite at large
 * N and in drag-interaction latency"). Carries everything the viewer needs to draw a frame,
 * including the §10.2 renderer-declaration data (sphere radii, surface meshes, arrow samples,
 * per-line color) computed server-side — the client never evaluates a renderer declaration
 * itself, only draws whatever numbers it's sent.
 *
 * Layout (little-endian throughout):
 * ```
 * f64  t
 * i64  step
 * i32  particleCount
 * particleCount * { i32 id, f64 x, f64 y, f64 z, f64 vx, f64 vy, f64 vz, f64 mass, f64 radius }
 *                   (radius is NaN when the particle has none — matches ParticleStore.radius's
 *                   own NaN-means-unset sentinel, no new encoding invented)
 * i32  connectionCount
 * connectionCount * { i32 a, i32 b, f64 r, f64 g, f64 b, i32 nameLen, nameLen UTF-8 bytes,
 *                     i32 styleIndex }
 *                     (nameLen 0 = this connection isn't tagged back to a named
 *                     Spring/Damper/MeshSprings — same "empty name never matches anything"
 *                     convention an unnamed mesh's own nameLen already uses. r/g/b is only a
 *                     colorBy result, [Color.DEFAULT_LINE] otherwise; styleIndex points into the
 *                     connection-style table at the end of the frame, -1 = unstyled)
 * u8   hasCamera (0 or 1); if set: 9x f64 (position.xyz, lookAt.xyz, up.xyz)
 * i32  sphereCount
 * sphereCount * { i32 id, f64 radius }
 * i32  particleColorCount
 * particleColorCount * { i32 id, u8 r, u8 g, u8 b }
 *                        (a per-particle render-color override, §10.2 - sparse in principle
 *                        like [sphereRadii] above it, but in practice one entry per live
 *                        particle for a scene like the campfire that colors every particle by
 *                        age, so channels are quantized to u8 rather than this file's usual f64
 *                        - a quarter the bytes, and finer precision than an 8-bit display
 *                        channel could show anyway. A particle with no entry here keeps the
 *                        viewer's default dot color.)
 * i32  meshCount
 * meshCount * { u8 wireframe, u8 pickable, i32 nameLen, nameLen UTF-8 bytes, i32 triangleCount,
 *               triangleCount * { i32 a, i32 b, i32 c },
 *               i32 textureUrlLen, textureUrlLen UTF-8 bytes, i32 uvCount,
 *               uvCount * { i32 particleId, f64 u, f64 v },
 *               f64 matR, matG, matB, f64 matRoughness, f64 matOpacity }
 *               (§10.2's texture-mapped surfaces: textureUrlLen 0 = flat shaded color, the same
 *               "0 = absent" convention every other optional string here uses; uvCount is 0
 *               whenever the mesh's own SurfaceRenderer.textureName is unset, even if
 *               Surface.uvs happens to be populated - UV data is exactly as static as the
 *               texture image itself, so it isn't worth putting on the wire for a mesh nothing
 *               will ever map it onto. The trailing material fields are §10.2's `[stretch]`
 *               "Lighting & materials" - always sent, resolved server-side from
 *               SurfaceRenderer.effectiveMaterial, so every mesh (customized or not) carries a
 *               concrete color/roughness/opacity rather than a "was one declared" flag)
 *             then, per mesh: u8 flatShading,
 *               i32 vertexColorCount, vertexColorCount * { i32 particleId, u8 r, g, b },
 *               i32 legendLabelLen, legendLabelLen UTF-8 bytes, i32 legendUnitLen, legendUnitLen
 *               UTF-8 bytes, f64 legendMin, f64 legendMax, i32 legendStopCount,
 *               legendStopCount * { u8 r, g, b },
 *               i32 scalarFieldCount; if > 0: i32 fieldVertexCount, fieldVertexCount * i32 particleId,
 *               then per field { i32 nameLen, name, i32 unitLen, unit, f64 min, f64 max,
 *               i32 stopCount, stopCount * { u8 r, g, b }, fieldVertexCount * f32 value }
 *               (§10.2's per-surface colorBy: vertex colors are display sRGB, drawn as given and
 *               painted over the material color; a vertex with no entry keeps the material
 *               color. legendLabelLen 0 = no legend (its other fields are still sent, zero). Scalar
 *               fields are values the viewer colours by itself, one at a time, chosen from the
 *               legend - all fields share one vertex list; a vertex a field has no value for is
 *               sent as NaN.)
 * i32  arrowGroupCount
 * arrowGroupCount * { i32 nameLen, nameLen UTF-8 bytes, i32 sampleCount,
 *                      sampleCount * { f64 ox, oy, oz, f64 vx, vy, vz } }
 * u8   hasVisibleIdsFilter (0 or 1); if set: i32 visibleCount, visibleCount * i32 id
 * i32  registryForceCount;      registryForceCount      * { i32 nameLen, nameLen UTF-8 bytes }
 * i32  registryConstraintCount; registryConstraintCount * { i32 nameLen, nameLen UTF-8 bytes }
 * i32  registrySurfaceCount;    registrySurfaceCount    * { i32 nameLen, nameLen UTF-8 bytes }
 * i32  registryGroupCount;      registryGroupCount      * { i32 nameLen, nameLen UTF-8 bytes,
 *                                                            i32 memberCount, memberCount * i32 id }
 * i32  registryColliderCount;   registryColliderCount   * { i32 nameLen, nameLen UTF-8 bytes, u8 active }
 * i32  registryGroupEnabledCount; registryGroupEnabledCount * { i32 nameLen, nameLen UTF-8 bytes, u8 enabled }
 * i32  registryFieldCount;      registryFieldCount      * { u8 kind (0=force, 1=constraint, 2=light,
 *                                                                     3=custom emitter),
 *                                                            i32 nameLen, nameLen UTF-8 bytes,
 *                                                            i32 fieldNameLen, fieldNameLen UTF-8 bytes,
 *                                                            u8 valueKind (0=scalar, 1=vector),
 *                                                            valueKind==0: f64 value
 *                                                            valueKind==1: f64 x, y, z }
 * i32  registryEmitterCount; registryEmitterCount * { i32 nameLen, nameLen UTF-8 bytes, f64 rate,
 *                                                       i32 rateSourceLen, rateSourceLen UTF-8 bytes,
 *                                                       i32 maxAlive, u8 evictOldest }
 * i32  registryWindCount; registryWindCount * { i32 nameLen, nameLen UTF-8 bytes,
 *                                                 f64 vx, vy, vz,
 *                                                 i32 velocitySourceLen, velocitySourceLen UTF-8 bytes }
 * i32  registryParticleExprCount; registryParticleExprCount * { i32 particleId,
 *                                                                 i32 fieldLen, fieldLen UTF-8 bytes,
 *                                                                 i32 sourceLen, sourceLen UTF-8 bytes }
 *                                  (§10.4's new "show the current expression source"
 *                                  requirement — one entry per particle whose mass/radius was
 *                                  last set from a parsed expression string; empty for every
 *                                  particle that never had one, which is the common case, and
 *                                  a `*SourceLen 0` above means the same for a named
 *                                  emitter/wind that never had one either, same "empty means
 *                                  absent" convention every other optional string in this
 *                                  format already uses)
 * i32  registryLightCount;      registryLightCount      * { i32 nameLen, nameLen UTF-8 bytes }
 *                                  (§10.3's outliner reaching named lights, same name-list shape
 *                                  as registryForceCount/registryConstraintCount/
 *                                  registrySurfaceCount above — an unnamed Light still lights the
 *                                  scene via the unconditional lights section below, it's just
 *                                  not individually reachable here; its live color/intensity/
 *                                  position travel through the registryFieldCount section above
 *                                  like any other EditableFields entity, not duplicated here)
 * i32  registryCustomEmitterCount; registryCustomEmitterCount * { i32 nameLen, nameLen UTF-8 bytes }
 *                                  (CustomEmitters, which the outliner lists with the emitters
 *                                  above; their editable values travel as kind=3 field entries)
 * i32  colliderCount
 * colliderCount * { u8 kind (0=plane, 1=sphere, 2=box), i32 nameLen, nameLen UTF-8 bytes,
 *                    f64 px, py, pz,
 *                    kind==0: f64 nx, ny, nz, f64 renderHalfSize
 *                    kind==1: f64 radius
 *                    kind==2: f64 hx, hy, hz }
 * i32  eventCount
 * eventCount * { u8 kind (0=forceBreak, 1=particleDestroyed, 2=particleSpawned, 3=sound),
 *                kind==0: i32 nameLen, nameLen UTF-8 bytes
 *                kind==1 or 2: i32 particleId
 *                kind==3: u8 soundKind (SoundKind ordinal), f64 x, y, z, f64 loudness, f64 time,
 *                         f64 duration }
 * i32  availableSceneCount; availableSceneCount * { i32 nameLen, nameLen UTF-8 bytes }
 * i32  activeSceneNameLen; activeSceneNameLen UTF-8 bytes
 *                           (§9.6's scene library — an empty list and an empty name for every
 *                           demo that isn't a `SceneLibrary`-backed runner, the same "absent
 *                           means empty" convention the rest of this format already uses rather
 *                           than a new sentinel)
 * i32  lightCount
 * lightCount * { u8 kind (0=ambient, 1=directional, 2=point), f64 r, g, b, f64 intensity,
 *                f64 px, py, pz, i32 nameLen, nameLen UTF-8 bytes }
 *                (the name - empty for an unnamed light - ties this entry to its outliner/panel
 *                entry, e.g. so a light's panel can toggle drawing a point light as a ball)
 *                (§10.2's `[stretch]` "Lighting & materials" — px/py/pz is unused (still sent,
 *                always zero) for an ambient light, which has no position; an empty list is
 *                every scene built before this field existed, and the viewer falls back to its
 *                own hardcoded default lighting rather than going dark, see Light's own doc
 *                comment)
 * i32  hiddenByDefaultGroupCount; hiddenByDefaultGroupCount * { i32 nameLen, nameLen UTF-8 bytes }
 *                (groups whose particles the viewer starts with "show particles" unchecked when
 *                this scene loads - a default only, seeded into the viewer's own per-group
 *                toggle state once per scene load, so a person can still check the box to show
 *                them again; unlike visibleIds, which removes dots outright. Empty for every
 *                scene that doesn't ask for it.)
 * i32  connectionStyleCount
 * connectionStyleCount * { i32 nameLen, nameLen UTF-8 bytes, u8 shape (0=line, 1=cylinder),
 *                          f64 radius, f64 r, g, b, f64 roughness, f64 opacity, u8 joints }
 *                (§10.2's [ConnectionStyle] table, deduplicated - each connection above names
 *                its entry by index)
 * i32  arrowColorGroupCount
 * arrowColorGroupCount * { i32 arrowGroupIndex, sampleCount * { u8 r, g, b } }
 *                (per-arrow colors for the arrow groups above that set any - sampleCount is that
 *                group's own; an arrow without a color of its own is sent as the default arrow
 *                color, 255/170/51. Groups with no colored arrow aren't listed.)
 * i32  shownByDefaultArrowCount; shownByDefaultArrowCount * { i32 nameLen, nameLen UTF-8 bytes }
 *                (forces whose "show arrows" toggle starts checked when this scene loads - the
 *                arrow counterpart of hiddenByDefaultGroups; arrows otherwise start hidden)
 * u8   sky; if sky >= 1: f64 r, g, b; if sky == 2: f64 r, g, b again
 *                (the background the scene asks for: 0 = none, the viewer keeps its own;
 *                1 = one flat color; 2 = a gradient, the first color overhead and the second
 *                at the horizon)
 * u8   solidParticleColors
 *                (1: the per-particle colors above draw as opaque dots, not additive glow)
 * f64  trailSeconds
 *                (seconds of fading trail the viewer draws behind each visible particle, from
 *                positions it has already been sent; 0 = none)
 * u8   hasAccelerations; if set: particleCount * { f32 ax, ay, az }
 *                (each particle's acceleration over the last step, in the same order as the
 *                particle block at the top - only sent while the viewer asks for it, for its
 *                acceleration arrows. f32 because it's only ever drawn; a particle with no
 *                value yet is sent as zero)
 * i32  optionCount; optionCount * { i32 nameLen, name, i32 choiceCount, choiceCount * { i32 len,
 *                choice }, i32 selectedIndex, u8 toggle }
 *                (§9.6 scene options, shown as menus - or, toggle 1, as a checkbox whose choices
 *                are "off" and "on"; picking one sends set_scene_option)
 * i32  lineLegendLabelLen, label; if > 0: i32 unitLen, unit, f64 min, f64 max, i32 stopCount,
 *                stopCount * { u8 r, g, b }
 *                (what the connections' colours mean; 0 = no line legend)
 * i32  restCount; restCount * { i32 particleId, f32 x, y, z }; f64 deformationScale
 *                (particles' unloaded positions: the viewer draws each one deformationScale
 *                times as far from its rest position as it really is - its deformation slider
 *                starts there and follows changes to it. f32 is plenty for positions only ever
 *                drawn; restCount 0 = everything drawn where it is)
 * i32  controlCount; controlCount * { i32 nameLen, name, i32 unitLen, unit, f64 min, f64 max,
 *                f64 value, u8 hasCurrent, [f64 current] }
 *                (§9.6 scene controls: numbers the person sets with a slider or by typing,
 *                sending set_scene_control; current is where the thing driven has got to)
 * i32  puffCount; puffCount * { i32 particleId, f32 radius, f32 opacity, u8 r, g, b }
 *                (particles drawn as lit, translucent smoke puffs rather than dots - see
 *                [particlesim.render.Puff]. f32 because they're only ever drawn)
 * i32  readoutCount; readoutCount * { i32 nameLen, name, i32 unitLen, unit, f64 value,
 *                u8 hasFraction, [f64 fraction], i32 noteLen, note }
 *                (§9.6 readouts: numbers shown but not set - see [particlesim.render.SceneReadout])
 * i32  birdGlyphCount; birdGlyphCount * { i32 particleId, f32 roll }
 *                (particles drawn as a few-triangle bird pointing along its velocity, rolled
 *                [roll] radians to its right, instead of a dot - see SceneFrame.birdGlyphs)
 * i32  fishGlyphCount; fishGlyphCount * { i32 particleId, f32 yaw }
 *                (particles drawn as a small fish pointing along its velocity, turned [yaw]
 *                radians to its right - its tail beat - instead of a dot; SceneFrame.fishGlyphs)
 * i32  liquidCount (0: none); if > 0: f32 r, f32 g, f32 b, f32 radius, f32 opacity,
 *                liquidCount * i32 particleId
 *                (a liquid drawn as one smooth surface through these particles - see
 *                [particlesim.render.LiquidSurface])
 * i32  ballGlyphCount; ballGlyphCount * { i32 particleId, f32 qw, f32 qx, f32 qy, f32 qz }
 *                (particles drawn as a banded ball turned to their orientation, so their
 *                rolling shows (§12.5) - see SceneFrame.ballGlyphs)
 * i32  carGlyphCount; carGlyphCount * { i32 particleId, f32 heading, f32 length }
 *                (particles drawn as a car or lorry body [length] m back from the particle,
 *                pointing [heading] radians from +x toward +z - see [particlesim.render.CarGlyph])
 * ```
 *
 * The event section is §9.1's discrete-event channel ([SimEvent]) — everything above it in this
 * frame is continuous state (this instant's values); events are "something happened between the
 * previous frame and this one" and only appear the frame they happened, never resent. A caller
 * passing multiple physics steps' worth of events into one [encode] call (every demo's frame
 * covers `stepsPerFrame` steps, §9.1's pacing policy) is expected to have already collected them
 * across all of that frame's steps — this layer doesn't itself batch per-step, it just encodes
 * whatever list it's handed.
 *
 * The collider section is §10.2's "debug/`--render-all` mode... draws every collider as
 * wireframe" — [Collider] has no renderer-declaration equivalent of its own (unlike particles/
 * surfaces/forces), so this is unconditional, not opt-in: any [particlesim.collision.Collider]
 * a caller passes gets drawn, there's no way to reference one by name from a renderer
 * declaration the way §10.2 lets you target a group or surface. A plane is infinite, so the
 * viewer draws a finite quad centered on its position — [PLANE_RENDER_HALF_SIZE] sets that
 * quad's half-extent, sent over the wire (rather than duplicated as a second hardcoded
 * constant in the JS client) so there's exactly one source of truth for it; this is a debug
 * visualization choice, not a physical or DSL-exposed property of the collider itself.
 * [particlesim.debug.DebugRenderer.broadcast] filters this list to `active` colliders only
 * (§10.4) before it ever reaches [encode] — a deactivated collider is meant to be hidden as well
 * as inert, and hiding it here (rather than sending an `active` flag per entry and pushing the
 * skip into client JS) means the geometry payload for an inactive collider is never sent at all.
 * It still exists in the *registry* section below regardless of `active`, which is what the
 * outliner's reactivate toggle reads from.
 *
 * The registry section (§10.3's outliner prerequisite, [SceneRegistry]) carries names — plus,
 * for groups only, current member ids, since a group's §10.3 visibility toggle needs to know
 * *which particles* it hides, not just that the group exists (constraints/surfaces have no such
 * client-side toggle yet, so they stay name-only; a *named* force's arrow visibility is instead
 * keyed by the arrow-group section's own name field below, not this registry). Colliders are the
 * one other kind that carries a per-entry flag here: §10.4's activation toggle needs the outliner
 * to know a deactivated collider's current state even though (per the collider section below) it
 * no longer appears in the wireframe draw list while inactive — losing that name from *every*
 * per-frame section would strand the toggle with nothing to re-enable (an inactive collider still
 * needs a name to reach it via §10.4's write-back messages, same reasoning as a group's checkbox
 * needing to persist regardless of that group's own current membership). No other per-frame
 * numeric state (a force's live magnitude, a constraint's current target) is attached here yet —
 * that data either has a home elsewhere in this same frame (a named force's line/arrow renderer,
 * if it has one) or doesn't exist yet (a separate, later piece of §10.4). Sent unconditionally
 * (no `has`-flag, unlike `camera`/`visibleIds`)
 * because an absent registry and an empty one mean the same thing here, matching how
 * `sphereRadii`/`meshes`/`arrowSamples` already default to "present but zero-length" rather than
 * a nullable flag — every demo built before this defaults to an empty [SceneRegistry] and pays 4
 * zero-valued `i32`s per frame, not a new branch to skip. A mesh's `nameLen` is `0` (not a
 * `has`-flag either) when its [SurfaceRenderer.surface] is unnamed — an empty name never matches
 * anything in the outliner, so the two states collapse harmlessly into one.
 *
 * The field-value section (§10.4) is this frame's *read path* for live editing: a flattened
 * `(kind, name, field) -> value` list, one entry per [particlesim.physics.EditableFields] field
 * a named force or constraint currently exposes — not nested under the force/constraint name
 * lists above, since most forces/constraints expose none and a flat list of only the ones that
 * do is simpler to decode than a per-entity field count that's usually zero. This is a snapshot
 * of the *current* value, computed fresh every frame directly from the live object — never
 * cached — so an edit applied by one client shows up in every other connected client's next
 * frame without any extra invalidation logic.
 *
 * Every particle carries velocity alongside position — unconditionally, doubling the per-particle
 * payload from 28 to 52 bytes, not opt-in — so that §10.3's selection & inspection ("a particle's
 * position/velocity... live numeric readout") has something to read without a second wire
 * section keyed by id. Mass and radius ([ParticleStore.mass]/[ParticleStore.radius]) are the
 * identical case, one step further down §3's list of expression-capable per-particle fields —
 * added here rather than as a `(kind, name, field)` field-value entry like a force/constraint's,
 * since particles are id-addressed with no name and a selection-scoped per-client emission
 * (the alternative) would need per-connection frame customization this codebase has nowhere else
 * ([particlesim.debug.DebugRenderer.broadcast] sends one identical buffer to every connection).
 * Growing `PARTICLE_SIZE` from 52 to 68 bytes is the more expensive of this frame's per-particle
 * additions (it scales with every particle, not just a named group's members like the registry
 * section does), worth remembering if a future large-N scenario ever needs to trim frame size —
 * accepted for now since this is a debug tool talking to `localhost`, not a bandwidth-constrained
 * remote link. This is a *different* radius than the [sphereRadii] section below: that one is an
 * opt-in, author-declared render size (§10.2); this is the physics/collision radius. Editing one
 * doesn't move the other — a demo that passes an explicit `sphereRadii` override (e.g.
 * `FlagDebugDemo`'s pole spheres) will show no visible change when a particle's collision radius
 * is edited, an accepted gap, not a bug.
 *
 * [connectionNames] tags a connection back to the named [particlesim.physics.Spring]/
 * [particlesim.physics.Damper]/[particlesim.physics.MeshSprings] it belongs to — infrastructure
 * for a not-yet-built feature (a group's own tab surfacing "every spring/damper where all
 * endpoints belong to this group," see `todo/TODO.md`), not consumed by any panel yet. Keyed by
 * `(a, b)` exactly like [lineColors] already is, including the same limitation: two different
 * named forces sharing one connection pair (e.g. a `Spring` and a `Damper` between the same two
 * particles) collide in one map key, and whichever was inserted last wins — accepted here for
 * the same reason [lineColors] already accepts it (a connection is visually one line; today's
 * demos never actually name both a spring and a damper on the same pair, so this has never
 * mattered in practice, checked by inspection rather than assumed).
 *
 * [visibleIds], when supplied, is the *only* set of particles the viewer draws as a standalone
 * dot/sphere — every particle still travels in the main particle list (needed for connection
 * endpoints and mesh vertices regardless), but one with no renderer of its own (§10.2: "the
 * individual cloth particles have no renderer of their own — the mesh already shows them")
 * stays invisible as a dot. `null` (the default) draws every particle, unchanged from every
 * demo built before this — a real behavior change only for a caller that opts in.
 */
object BinaryFrame {
    private const val HEADER_SIZE = 8 + 8 + 4 // t, step, particleCount
    private const val PARTICLE_SIZE = 4 + 8 + 8 + 8 + 8 + 8 + 8 + 8 + 8 // id, x, y, z, vx, vy, vz, mass, radius
    private const val CONNECTION_HEADER_SIZE = 4 // connectionCount
    private const val CONNECTION_FIXED_SIZE = 4 + 4 + 8 + 8 + 8 + 4 // a, b, r, g, b, styleIndex (nameLen+bytes is variable)
    private const val CONNECTION_STYLE_FIXED_SIZE = 1 + 8 + 8 + 8 + 8 + 8 + 8 + 1 // shape, radius, r, g, b, roughness, opacity, joints
    private const val CAMERA_FLAG_SIZE = 1
    private const val CAMERA_SIZE = 9 * 8 // position, lookAt, up
    private const val SPHERE_HEADER_SIZE = 4
    private const val SPHERE_SIZE = 4 + 8 // id, radius
    private const val PARTICLE_COLOR_HEADER_SIZE = 4
    private const val PARTICLE_COLOR_SIZE = 4 + 1 + 1 + 1 // id, r, g, b (u8 channels)
    private const val PUFF_SIZE = 4 + 4 + 4 + 3 // id, radius, opacity, r, g, b
    private const val MESH_HEADER_SIZE = 4
    private const val MESH_ENTRY_HEADER_SIZE = 1 + 1 + 4 // wireframe, pickable, triangleCount
    private const val TRIANGLE_SIZE = 4 + 4 + 4 // a, b, c
    private const val MESH_UV_HEADER_SIZE = 4 // uvCount
    private const val MESH_UV_ENTRY_SIZE = 4 + 8 + 8 // particleId, u, v
    private const val MESH_MATERIAL_SIZE = 8 + 8 + 8 + 8 + 8 // r, g, b, roughness, opacity
    private const val LIGHT_HEADER_SIZE = 4 // lightCount
    private const val LIGHT_ENTRY_SIZE = 1 + 8 + 8 + 8 + 8 + 8 + 8 + 8 // kind, r, g, b, intensity, px, py, pz
    private const val AMBIENT_LIGHT_KIND: Byte = 0
    private const val DIRECTIONAL_LIGHT_KIND: Byte = 1
    private const val POINT_LIGHT_KIND: Byte = 2
    private const val ARROW_GROUP_HEADER_SIZE = 4 // arrowGroupCount
    private const val ARROW_GROUP_SAMPLE_COUNT_SIZE = 4
    private const val ARROW_SIZE = 8 * 6 // origin xyz, vector xyz
    private const val VISIBLE_FLAG_SIZE = 1
    private const val VISIBLE_HEADER_SIZE = 4
    private const val REGISTRY_LIST_HEADER_SIZE = 4 // count, once per kind
    private const val STRING_HEADER_SIZE = 4 // nameLen
    private const val COLLIDER_HEADER_SIZE = 4
    private const val COLLIDER_ENTRY_HEADER_SIZE = 1 + 24 // kind, position
    private const val PLANE_KIND: Byte = 0
    private const val SPHERE_KIND: Byte = 1
    private const val BOX_KIND: Byte = 2
    private const val EVENT_HEADER_SIZE = 4
    private const val EVENT_KIND_SIZE = 1
    private const val EVENT_PARTICLE_ID_SIZE = 4
    private const val FORCE_BREAK_KIND: Byte = 0
    private const val PARTICLE_DESTROYED_KIND: Byte = 1
    private const val PARTICLE_SPAWNED_KIND: Byte = 2
    private const val SOUND_KIND: Byte = 3
    /** u8 soundKind, f64 x, y, z, f64 loudness, f64 time, f64 duration. */
    private const val EVENT_SOUND_SIZE = 1 + 8 * 6
    private const val FORCE_KIND: Byte = 0
    private const val CONSTRAINT_KIND: Byte = 1
    private const val LIGHT_FIELD_KIND: Byte = 2
    private const val EMITTER_FIELD_KIND: Byte = 3
    private const val SCALAR_KIND: Byte = 0
    private const val VECTOR_KIND: Byte = 1

    /** Half-extent of the finite quad drawn for an (infinite) [PlaneCollider] — a debug-render
     * choice, not a modeled property; see this file's own doc comment. */
    const val PLANE_RENDER_HALF_SIZE = 3.0

    /** The viewer's default arrow color (its `ARROW_COLOR`, 0xffaa33) - what an uncolored arrow
     * in a group with other colored arrows is sent as. */
    val DEFAULT_ARROW_COLOR = Color(1.0, 170.0 / 255.0, 51.0 / 255.0)

    fun encode(
        t: Double,
        step: Long,
        store: ParticleStore,
        ids: List<Int>,
        connections: List<Pair<Int, Int>>,
        camera: CameraPose? = null,
        lineColors: Map<Pair<Int, Int>, Color> = emptyMap(),
        connectionNames: Map<Pair<Int, Int>, String> = emptyMap(),
        sphereRadii: Map<Int, Double> = emptyMap(),
        particleColors: Map<Int, Color> = emptyMap(),
        meshes: List<SurfaceRenderer> = emptyList(),
        arrowGroups: List<NamedArrowSamples> = emptyList(),
        visibleIds: Set<Int>? = null,
        registry: SceneRegistry = SceneRegistry.build(),
        colliders: List<Collider> = emptyList(),
        events: List<SimEvent> = emptyList(),
        availableScenes: List<String> = emptyList(),
        activeScene: String = "",
        lights: List<Light> = emptyList(),
        hiddenByDefaultGroups: Set<String> = emptySet(),
        connectionStyles: Map<Pair<Int, Int>, ConnectionStyle> = emptyMap(),
        shownByDefaultArrows: Set<String> = emptySet(),
        skyColor: Color? = null,
        solidParticleColors: Boolean = false,
        accelerations: Map<Int, Vector3>? = null,
        trailSeconds: Double = 0.0,
        options: List<SceneOption> = emptyList(),
        lineLegend: ColorLegend? = null,
        restPositions: Map<Int, Vector3> = emptyMap(),
        deformationScale: Double = 1.0,
        controls: List<SceneControl> = emptyList(),
        puffs: Map<Int, Puff> = emptyMap(),
        /** With [skyColor], makes the sky a gradient: [skyColor] overhead, this at the horizon. */
        skyHorizonColor: Color? = null,
        readouts: List<SceneReadout> = emptyList(),
        birdGlyphs: Map<Int, Double> = emptyMap(),
        fishGlyphs: Map<Int, Double> = emptyMap(),
        liquid: particlesim.render.LiquidSurface? = null,
        ballGlyphs: Set<Int> = emptySet(),
        carGlyphs: Map<Int, particlesim.render.CarGlyph> = emptyMap(),
    ): ByteBuffer {
        @Suppress("NAME_SHADOWING") val ballGlyphs = ballGlyphs.filter { store.contains(it) }
        @Suppress("NAME_SHADOWING") val carGlyphs = carGlyphs.filterKeys { store.contains(it) }
        // A wall of revolution has no wireframe kind; its scene draws it as a mesh.
        @Suppress("NAME_SHADOWING") val colliders = colliders.filter { it !is RevolvedWallCollider }
        val coloredArrowGroups = arrowGroups.withIndex().filter { (_, g) -> g.samples.any { it.color != null } }
        val styleTable = connectionStyles.values.distinct()
        val styleIndex = styleTable.withIndex().associate { (i, style) -> style to i }
        val fieldEntries = collectEditableFields(registry)
        val emitterEntries = collectEmitterEntries(registry, t)
        val windEntries = collectWindEntries(registry, t)
        val particleExpressionEntries = collectParticleExpressionSources(store)
        val size = HEADER_SIZE + ids.size * PARTICLE_SIZE +
            CONNECTION_HEADER_SIZE + connections.sumOf { CONNECTION_FIXED_SIZE + stringSize(connectionNames[it] ?: "") } +
            4 + styleTable.sumOf { stringSize(it.name) + CONNECTION_STYLE_FIXED_SIZE } +
            CAMERA_FLAG_SIZE + (if (camera != null) CAMERA_SIZE else 0) +
            SPHERE_HEADER_SIZE + sphereRadii.size * SPHERE_SIZE +
            PARTICLE_COLOR_HEADER_SIZE + particleColors.size * PARTICLE_COLOR_SIZE +
            MESH_HEADER_SIZE + meshes.sumOf {
                MESH_ENTRY_HEADER_SIZE + stringSize(it.surface.name ?: "") + it.surface.triangles.size * TRIANGLE_SIZE +
                    stringSize(textureUrlOf(it)) + MESH_UV_HEADER_SIZE + uvsToEmit(it).size * MESH_UV_ENTRY_SIZE +
                    MESH_MATERIAL_SIZE + meshExtrasSize(it)
            } +
            ARROW_GROUP_HEADER_SIZE + arrowGroups.sumOf {
                stringSize(it.name) + ARROW_GROUP_SAMPLE_COUNT_SIZE + it.samples.size * ARROW_SIZE
            } +
            VISIBLE_FLAG_SIZE + (if (visibleIds != null) VISIBLE_HEADER_SIZE + visibleIds.size * 4 else 0) +
            nameListSize(registry.forces.keys) + nameListSize(registry.constraints.keys) +
            nameListSize(registry.surfaces.keys) + groupListSize(registry.groups) +
            boolNameListSize(registry.colliders.keys) + boolNameListSize(registry.groupEnabled.keys) +
            fieldEntryListSize(fieldEntries) +
            emitterEntryListSize(emitterEntries) +
            windEntryListSize(windEntries) +
            particleExpressionEntryListSize(particleExpressionEntries) +
            nameListSize(registry.lights.keys) + nameListSize(registry.customEmitters.keys) +
            COLLIDER_HEADER_SIZE + colliders.sumOf { colliderEntrySize(it) } +
            EVENT_HEADER_SIZE + events.sumOf { eventEntrySize(it) } +
            nameListSize(availableScenes) + stringSize(activeScene) +
            LIGHT_HEADER_SIZE + lights.sumOf { LIGHT_ENTRY_SIZE + stringSize(it.name ?: "") } +
            nameListSize(hiddenByDefaultGroups) +
            4 + coloredArrowGroups.sumOf { 4 + it.value.samples.size * 3 } +
            nameListSize(shownByDefaultArrows) +
            1 + (if (skyColor != null) 24 else 0) + (if (skyColor != null && skyHorizonColor != null) 24 else 0) + 1 + 8 +
            1 + (if (accelerations != null) ids.size * 12 else 0) +
            4 + options.sumOf { stringSize(it.name) + 4 + it.choices.sumOf { c -> stringSize(c) } + 4 + 1 } +
            stringSize(lineLegend?.label ?: "") +
            (if (lineLegend != null && lineLegend.label.isNotEmpty()) stringSize(lineLegend.unit) + 8 + 8 + 4 + lineLegend.stops.size * 3 else 0) +
            4 + restPositions.size * 16 + 8 +
            4 + controls.sumOf { stringSize(it.name) + stringSize(it.unit) + 24 + 1 + (if (it.current != null) 8 else 0) } +
            4 + puffs.size * PUFF_SIZE +
            4 + readouts.sumOf { stringSize(it.name) + stringSize(it.unit) + 8 + 1 + (if (it.fraction != null) 8 else 0) + stringSize(it.note) } +
            4 + birdGlyphs.size * 8 +
            4 + fishGlyphs.size * 8 +
            4 + (if (liquid != null && liquid.ids.isNotEmpty()) 20 + liquid.ids.size * 4 else 0) +
            4 + ballGlyphs.size * 20 +
            4 + carGlyphs.size * 12
        val buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

        buffer.putDouble(t)
        buffer.putLong(step)
        buffer.putInt(ids.size)
        for (id in ids) {
            val p = store.position(id)
            val v = store.velocity(id)
            buffer.putInt(id)
            buffer.putDouble(p.x); buffer.putDouble(p.y); buffer.putDouble(p.z)
            buffer.putDouble(v.x); buffer.putDouble(v.y); buffer.putDouble(v.z)
            buffer.putDouble(store.mass(id))
            buffer.putDouble(store.radius(id) ?: Double.NaN)
        }
        buffer.putInt(connections.size)
        for (connection in connections) {
            val (a, b) = connection
            val color = lineColors[connection] ?: Color.DEFAULT_LINE
            buffer.putInt(a); buffer.putInt(b)
            buffer.putDouble(color.r); buffer.putDouble(color.g); buffer.putDouble(color.b)
            putString(buffer, connectionNames[connection] ?: "")
            buffer.putInt(connectionStyles[connection]?.let { styleIndex.getValue(it) } ?: -1)
        }
        if (camera != null) {
            buffer.put(1)
            putVector(buffer, camera.position)
            putVector(buffer, camera.lookAt)
            putVector(buffer, camera.up)
        } else {
            buffer.put(0)
        }
        buffer.putInt(sphereRadii.size)
        for ((id, radius) in sphereRadii) {
            buffer.putInt(id); buffer.putDouble(radius)
        }
        buffer.putInt(particleColors.size)
        for ((id, color) in particleColors) {
            buffer.putInt(id)
            buffer.put(colorChannelToByte(color.r))
            buffer.put(colorChannelToByte(color.g))
            buffer.put(colorChannelToByte(color.b))
        }
        buffer.putInt(meshes.size)
        for (mesh in meshes) {
            buffer.put(if (mesh.wireframe) 1 else 0)
            buffer.put(if (mesh.pickable) 1 else 0)
            putString(buffer, mesh.surface.name ?: "")
            buffer.putInt(mesh.surface.triangles.size)
            for (tri in mesh.surface.triangles) {
                buffer.putInt(tri.a); buffer.putInt(tri.b); buffer.putInt(tri.c)
            }
            putString(buffer, textureUrlOf(mesh))
            val uvs = uvsToEmit(mesh)
            buffer.putInt(uvs.size)
            for ((particleId, uv) in uvs) {
                buffer.putInt(particleId); buffer.putDouble(uv.u); buffer.putDouble(uv.v)
            }
            val material = mesh.effectiveMaterial
            buffer.putDouble(material.color.r); buffer.putDouble(material.color.g); buffer.putDouble(material.color.b)
            buffer.putDouble(material.roughness); buffer.putDouble(material.opacity)
            putMeshExtras(buffer, mesh)
        }
        buffer.putInt(arrowGroups.size)
        for (group in arrowGroups) {
            putString(buffer, group.name)
            buffer.putInt(group.samples.size)
            for (sample in group.samples) {
                putVector(buffer, sample.origin)
                putVector(buffer, sample.vector)
            }
        }
        if (visibleIds != null) {
            buffer.put(1)
            buffer.putInt(visibleIds.size)
            for (id in visibleIds) buffer.putInt(id)
        } else {
            buffer.put(0)
        }
        putNameList(buffer, registry.forces.keys)
        putNameList(buffer, registry.constraints.keys)
        putNameList(buffer, registry.surfaces.keys)
        buffer.putInt(registry.groups.size)
        for ((name, memberIds) in registry.groups) {
            putString(buffer, name)
            buffer.putInt(memberIds.size)
            for (id in memberIds) buffer.putInt(id)
        }
        buffer.putInt(registry.colliders.size)
        for ((name, collider) in registry.colliders) {
            putString(buffer, name)
            buffer.put(if (collider.active) 1 else 0)
        }
        buffer.putInt(registry.groupEnabled.size)
        for ((name, enabled) in registry.groupEnabled) {
            putString(buffer, name)
            buffer.put(if (enabled) 1 else 0)
        }
        buffer.putInt(fieldEntries.size)
        for (entry in fieldEntries) {
            buffer.put(
                when (entry.kind) {
                    "force" -> FORCE_KIND
                    "constraint" -> CONSTRAINT_KIND
                    "emitter" -> EMITTER_FIELD_KIND
                    else -> LIGHT_FIELD_KIND
                },
            )
            putString(buffer, entry.name)
            putString(buffer, entry.field)
            when (val value = entry.value) {
                is FieldValue.Scalar -> { buffer.put(SCALAR_KIND); buffer.putDouble(value.value) }
                is FieldValue.Vector -> { buffer.put(VECTOR_KIND); putVector(buffer, value.value) }
            }
        }
        buffer.putInt(emitterEntries.size)
        for (entry in emitterEntries) {
            putString(buffer, entry.name)
            buffer.putDouble(entry.rate)
            putString(buffer, entry.rateSource ?: "")
            buffer.putInt(entry.maxAlive)
            buffer.put(if (entry.evictOldest) 1 else 0)
        }
        buffer.putInt(windEntries.size)
        for (entry in windEntries) {
            putString(buffer, entry.name)
            putVector(buffer, entry.velocity)
            putString(buffer, entry.velocitySource ?: "")
        }
        buffer.putInt(particleExpressionEntries.size)
        for (entry in particleExpressionEntries) {
            buffer.putInt(entry.particleId)
            putString(buffer, entry.field)
            putString(buffer, entry.source)
        }
        putNameList(buffer, registry.lights.keys)
        putNameList(buffer, registry.customEmitters.keys)
        buffer.putInt(colliders.size)
        for (collider in colliders) {
            when (collider) {
                is PlaneCollider -> buffer.put(PLANE_KIND)
                is SphereCollider -> buffer.put(SPHERE_KIND)
                is BoxCollider -> buffer.put(BOX_KIND)
                is RevolvedWallCollider -> error("filtered out above")
            }
            putString(buffer, collider.name ?: "")
            putVector(buffer, collider.position)
            when (collider) {
                is PlaneCollider -> { putVector(buffer, collider.unitNormal); buffer.putDouble(PLANE_RENDER_HALF_SIZE) }
                is SphereCollider -> buffer.putDouble(collider.radius)
                is BoxCollider -> putVector(buffer, collider.halfExtents)
                is RevolvedWallCollider -> error("filtered out above")
            }
        }
        buffer.putInt(events.size)
        for (event in events) {
            when (event) {
                is SimEvent.ForceBreak -> { buffer.put(FORCE_BREAK_KIND); putString(buffer, event.name) }
                is SimEvent.ParticleDestroyed -> { buffer.put(PARTICLE_DESTROYED_KIND); buffer.putInt(event.particleId) }
                is SimEvent.ParticleSpawned -> { buffer.put(PARTICLE_SPAWNED_KIND); buffer.putInt(event.particleId) }
                is SimEvent.Sound -> {
                    buffer.put(SOUND_KIND)
                    buffer.put(event.kind.ordinal.toByte())
                    buffer.putDouble(event.position.x); buffer.putDouble(event.position.y); buffer.putDouble(event.position.z)
                    buffer.putDouble(event.loudness)
                    buffer.putDouble(event.time)
                    buffer.putDouble(event.duration)
                }
            }
        }
        putNameList(buffer, availableScenes)
        putString(buffer, activeScene)
        buffer.putInt(lights.size)
        for (light in lights) {
            val position = if (light is Light.Positioned) light.position else Vector3(0.0, 0.0, 0.0)
            buffer.put(
                when (light) {
                    is Light.Ambient -> AMBIENT_LIGHT_KIND
                    is Light.Directional -> DIRECTIONAL_LIGHT_KIND
                    is Light.Point -> POINT_LIGHT_KIND
                },
            )
            buffer.putDouble(light.color.r); buffer.putDouble(light.color.g); buffer.putDouble(light.color.b)
            buffer.putDouble(light.intensity)
            putVector(buffer, position)
            putString(buffer, light.name ?: "")
        }
        putNameList(buffer, hiddenByDefaultGroups)
        buffer.putInt(styleTable.size)
        for (style in styleTable) {
            putString(buffer, style.name)
            buffer.put(if (style.shape == ConnectionShape.CYLINDER) 1 else 0)
            buffer.putDouble(style.radius)
            buffer.putDouble(style.material.color.r); buffer.putDouble(style.material.color.g); buffer.putDouble(style.material.color.b)
            buffer.putDouble(style.material.roughness)
            buffer.putDouble(style.material.opacity)
            buffer.put(if (style.joints) 1 else 0)
        }
        buffer.putInt(coloredArrowGroups.size)
        for ((index, group) in coloredArrowGroups) {
            buffer.putInt(index)
            for (sample in group.samples) {
                val c = sample.color ?: DEFAULT_ARROW_COLOR
                buffer.put(colorChannelToByte(c.r)); buffer.put(colorChannelToByte(c.g)); buffer.put(colorChannelToByte(c.b))
            }
        }
        putNameList(buffer, shownByDefaultArrows)
        val horizon = skyHorizonColor.takeIf { skyColor != null }
        buffer.put(if (skyColor == null) 0 else if (horizon == null) 1 else 2)
        if (skyColor != null) { buffer.putDouble(skyColor.r); buffer.putDouble(skyColor.g); buffer.putDouble(skyColor.b) }
        if (horizon != null) { buffer.putDouble(horizon.r); buffer.putDouble(horizon.g); buffer.putDouble(horizon.b) }
        buffer.put(if (solidParticleColors) 1 else 0)
        buffer.putDouble(trailSeconds)
        buffer.put(if (accelerations != null) 1 else 0)
        if (accelerations != null) {
            for (id in ids) {
                val a = accelerations[id] ?: Vector3.ZERO
                buffer.putFloat(a.x.toFloat()); buffer.putFloat(a.y.toFloat()); buffer.putFloat(a.z.toFloat())
            }
        }
        buffer.putInt(options.size)
        for (option in options) {
            putString(buffer, option.name)
            buffer.putInt(option.choices.size)
            for (c in option.choices) putString(buffer, c)
            buffer.putInt(option.choices.indexOf(option.selected))
            buffer.put(if (option.toggle) 1 else 0)
        }
        putString(buffer, lineLegend?.label ?: "")
        if (lineLegend != null && lineLegend.label.isNotEmpty()) {
            putString(buffer, lineLegend.unit)
            buffer.putDouble(lineLegend.min); buffer.putDouble(lineLegend.max)
            putColors(buffer, lineLegend.stops)
        }
        buffer.putInt(restPositions.size)
        for ((id, p) in restPositions) {
            buffer.putInt(id)
            buffer.putFloat(p.x.toFloat()); buffer.putFloat(p.y.toFloat()); buffer.putFloat(p.z.toFloat())
        }
        buffer.putDouble(deformationScale)
        buffer.putInt(controls.size)
        for (control in controls) {
            putString(buffer, control.name)
            putString(buffer, control.unit)
            buffer.putDouble(control.min); buffer.putDouble(control.max); buffer.putDouble(control.value)
            buffer.put(if (control.current != null) 1 else 0)
            if (control.current != null) buffer.putDouble(control.current)
        }
        buffer.putInt(puffs.size)
        for ((id, puff) in puffs) {
            buffer.putInt(id)
            buffer.putFloat(puff.radius.toFloat())
            buffer.putFloat(puff.opacity.toFloat())
            buffer.put(colorChannelToByte(puff.color.r)); buffer.put(colorChannelToByte(puff.color.g)); buffer.put(colorChannelToByte(puff.color.b))
        }
        buffer.putInt(readouts.size)
        for (readout in readouts) {
            putString(buffer, readout.name)
            putString(buffer, readout.unit)
            buffer.putDouble(readout.value)
            buffer.put(if (readout.fraction != null) 1 else 0)
            if (readout.fraction != null) buffer.putDouble(readout.fraction)
            putString(buffer, readout.note)
        }
        buffer.putInt(birdGlyphs.size)
        for ((id, roll) in birdGlyphs) {
            buffer.putInt(id)
            buffer.putFloat(roll.toFloat())
        }
        buffer.putInt(fishGlyphs.size)
        for ((id, yaw) in fishGlyphs) {
            buffer.putInt(id)
            buffer.putFloat(yaw.toFloat())
        }
        if (liquid == null || liquid.ids.isEmpty()) {
            buffer.putInt(0)
        } else {
            buffer.putInt(liquid.ids.size)
            buffer.putFloat(liquid.color.r.toFloat()); buffer.putFloat(liquid.color.g.toFloat()); buffer.putFloat(liquid.color.b.toFloat())
            buffer.putFloat(liquid.radius.toFloat())
            buffer.putFloat(liquid.opacity.toFloat())
            for (id in liquid.ids) buffer.putInt(id)
        }
        buffer.putInt(ballGlyphs.size)
        for (id in ballGlyphs) {
            buffer.putInt(id)
            for (c in store.orientation(id)) buffer.putFloat(c.toFloat())
        }
        buffer.putInt(carGlyphs.size)
        for ((id, car) in carGlyphs) {
            buffer.putInt(id)
            buffer.putFloat(car.heading.toFloat())
            buffer.putFloat(car.length.toFloat())
        }

        buffer.flip()
        return buffer
    }

    /** Decodes a buffer written by [encode] — not needed by the JS client (which parses the
     * same layout directly via `DataView`), but real, tested infrastructure rather than
     * dead code: round-trip symmetry is exactly what proves the layout is self-consistent
     * (see `BinaryFrameTest`), and it's what a future JVM-side consumer (the `[stretch]`
     * native viewer, or tooling) would use. Never mutates [buffer]'s own position — operates
     * on a [ByteBuffer.duplicate], since a caller may still need to send the original.
     */
    fun decode(buffer: ByteBuffer): DecodedFrame {
        val buf = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val t = buf.double
        val step = buf.long
        val particleCount = buf.int
        val particles = (0 until particleCount).map {
            val id = buf.int
            val x = buf.double
            val y = buf.double
            val z = buf.double
            val vx = buf.double
            val vy = buf.double
            val vz = buf.double
            val mass = buf.double
            val radius = buf.double
            DecodedParticle(id, Vector3(x, y, z), Vector3(vx, vy, vz), mass, if (radius.isNaN()) null else radius)
        }
        val connectionCount = buf.int
        val connections = (0 until connectionCount).map {
            val a = buf.int
            val b = buf.int
            val color = Color(buf.double, buf.double, buf.double)
            val name = getString(buf)
            val styleIndex = buf.int
            DecodedConnection(a, b, color, name.ifEmpty { null }, styleIndex)
        }
        val hasCamera = buf.get().toInt() != 0
        val camera = if (hasCamera) {
            CameraPose(position = getVector(buf), lookAt = getVector(buf), up = getVector(buf))
        } else {
            null
        }
        val sphereCount = buf.int
        val spheres = (0 until sphereCount).map { DecodedSphere(buf.int, buf.double) }
        val particleColorCount = buf.int
        val particleColors = (0 until particleColorCount).map {
            val id = buf.int
            val color = Color(byteToColorChannel(buf.get()), byteToColorChannel(buf.get()), byteToColorChannel(buf.get()))
            DecodedParticleColor(id, color)
        }
        val meshCount = buf.int
        val meshes = (0 until meshCount).map {
            val wireframe = buf.get().toInt() != 0
            val pickable = buf.get().toInt() != 0
            val name = getString(buf)
            val triangleCount = buf.int
            val triangles = (0 until triangleCount).map { Triangle(buf.int, buf.int, buf.int) }
            val textureUrl = getString(buf)
            val uvCount = buf.int
            val uvs = (0 until uvCount).associate { buf.int to UV(buf.double, buf.double) }
            val material = Material(color = Color(buf.double, buf.double, buf.double), roughness = buf.double, opacity = buf.double)
            val flatShading = buf.get().toInt() != 0
            val vertexColors = (0 until buf.int).associate {
                buf.int to Color(byteToColorChannel(buf.get()), byteToColorChannel(buf.get()), byteToColorChannel(buf.get()))
            }
            val legendLabel = getString(buf)
            val legendUnit = getString(buf)
            val legendMin = buf.double
            val legendMax = buf.double
            val stops = (0 until buf.int).map { Color(byteToColorChannel(buf.get()), byteToColorChannel(buf.get()), byteToColorChannel(buf.get())) }
            val legend = if (legendLabel.isEmpty()) null else ColorLegend(legendLabel, legendUnit, legendMin, legendMax, stops)
            val fieldCount = buf.int
            val scalarFields = if (fieldCount == 0) emptyList() else {
                val vertices = (0 until buf.int).map { buf.int }
                (0 until fieldCount).map {
                    val fieldName = getString(buf)
                    val unit = getString(buf)
                    val min = buf.double
                    val max = buf.double
                    val stops = getColors(buf)
                    val values = vertices.associateWith { buf.float.toDouble() }.filterValues { !it.isNaN() }
                    ScalarField(fieldName, unit, min, max, stops, values)
                }
            }
            DecodedMesh(wireframe, triangles, name, textureUrl, uvs, material, pickable, flatShading, vertexColors, legend, scalarFields)
        }
        val arrowGroupCount = buf.int
        val arrowGroups = (0 until arrowGroupCount).map {
            val name = getString(buf)
            val sampleCount = buf.int
            val samples = (0 until sampleCount).map { ArrowSample(origin = getVector(buf), vector = getVector(buf)) }
            DecodedArrowGroup(name, samples)
        }
        val hasVisibleIds = buf.get().toInt() != 0
        val visibleIds = if (hasVisibleIds) {
            val visibleCount = buf.int
            (0 until visibleCount).map { buf.int }.toSet()
        } else {
            null
        }
        val registry = DecodedRegistry(
            forces = getNameList(buf),
            constraints = getNameList(buf),
            surfaces = getNameList(buf),
            groups = getGroupList(buf),
            colliders = getColliderRegistryList(buf),
            groupEnabled = getBoolNameList(buf),
            fields = getFieldEntryList(buf),
            emitters = getEmitterEntryList(buf),
            winds = getWindEntryList(buf),
            particleExpressions = getParticleExpressionEntryList(buf),
            lights = getNameList(buf),
            customEmitters = getNameList(buf),
        )
        val colliderCount = buf.int
        val colliders = (0 until colliderCount).map {
            val kind = buf.get()
            val name = getString(buf)
            val position = getVector(buf)
            when (kind) {
                PLANE_KIND -> DecodedCollider.Plane(name, position, normal = getVector(buf), renderHalfSize = buf.double)
                SPHERE_KIND -> DecodedCollider.Sphere(name, position, radius = buf.double)
                BOX_KIND -> DecodedCollider.Box(name, position, halfExtents = getVector(buf))
                else -> error("unknown collider kind byte: $kind")
            }
        }
        val eventCount = buf.int
        val events = (0 until eventCount).map {
            when (val kind = buf.get()) {
                FORCE_BREAK_KIND -> SimEvent.ForceBreak(getString(buf))
                PARTICLE_DESTROYED_KIND -> SimEvent.ParticleDestroyed(buf.int)
                PARTICLE_SPAWNED_KIND -> SimEvent.ParticleSpawned(buf.int)
                SOUND_KIND -> SimEvent.Sound(
                    kind = SoundKind.entries[buf.get().toInt()],
                    position = Vector3(buf.double, buf.double, buf.double),
                    loudness = buf.double,
                    time = buf.double,
                    duration = buf.double,
                )
                else -> error("unknown event kind byte: $kind")
            }
        }
        val availableScenes = getNameList(buf)
        val activeScene = getString(buf)
        val lightCount = buf.int
        val lights = (0 until lightCount).map {
            val kind = buf.get()
            val color = Color(buf.double, buf.double, buf.double)
            val intensity = buf.double
            val position = getVector(buf)
            val name = getString(buf).ifEmpty { null }
            when (kind) {
                AMBIENT_LIGHT_KIND -> Light.Ambient(color, intensity, name)
                DIRECTIONAL_LIGHT_KIND -> Light.Directional(position, color, intensity, name)
                POINT_LIGHT_KIND -> Light.Point(position, color, intensity, name)
                else -> error("unknown light kind byte: $kind")
            }
        }
        val hiddenByDefaultGroups = getNameList(buf).toSet()
        val connectionStyles = (0 until buf.int).map {
            val name = getString(buf)
            val shape = if (buf.get().toInt() == 1) ConnectionShape.CYLINDER else ConnectionShape.LINE
            val radius = buf.double
            val color = Color(buf.double, buf.double, buf.double)
            val roughness = buf.double
            val opacity = buf.double
            val joints = buf.get().toInt() != 0
            ConnectionStyle(name, shape, radius, Material(color, roughness, opacity), joints)
        }
        val arrowColors = (0 until buf.int).associate {
            val index = buf.int
            index to (0 until arrowGroups[index].samples.size).map {
                Color((buf.get().toInt() and 0xff) / 255.0, (buf.get().toInt() and 0xff) / 255.0, (buf.get().toInt() and 0xff) / 255.0)
            }
        }
        val coloredArrowGroups = arrowGroups.mapIndexed { i, group ->
            val colors = arrowColors[i] ?: return@mapIndexed group
            group.copy(samples = group.samples.mapIndexed { j, sample -> sample.copy(color = colors[j]) })
        }
        val shownByDefaultArrows = getNameList(buf).toSet()
        val skyKind = buf.get().toInt()
        val skyColor = if (skyKind >= 1) Color(buf.double, buf.double, buf.double) else null
        val skyHorizonColor = if (skyKind == 2) Color(buf.double, buf.double, buf.double) else null
        val solidParticleColors = buf.get().toInt() != 0
        val trailSeconds = buf.double
        val accelerations = if (buf.get().toInt() != 0) {
            particles.associate { it.id to Vector3(buf.float.toDouble(), buf.float.toDouble(), buf.float.toDouble()) }
        } else {
            null
        }
        val options = (0 until buf.int).map {
            val name = getString(buf)
            val choices = (0 until buf.int).map { getString(buf) }
            val selected = choices[buf.int]
            SceneOption(name, choices, selected, toggle = buf.get().toInt() != 0)
        }
        val lineLegendLabel = getString(buf)
        val lineLegend = if (lineLegendLabel.isEmpty()) null else {
            val unit = getString(buf)
            ColorLegend(lineLegendLabel, unit, buf.double, buf.double, getColors(buf))
        }
        val restPositions = (0 until buf.int).associate { buf.int to Vector3(buf.float.toDouble(), buf.float.toDouble(), buf.float.toDouble()) }
        val deformationScale = buf.double
        val controls = (0 until buf.int).map {
            val name = getString(buf)
            val unit = getString(buf)
            val min = buf.double; val max = buf.double; val value = buf.double
            SceneControl(name, unit, min, max, value, if (buf.get().toInt() != 0) buf.double else null)
        }
        val puffs = (0 until buf.int).associate {
            buf.int to Puff(buf.float.toDouble(), buf.float.toDouble(), Color(byteToColorChannel(buf.get()), byteToColorChannel(buf.get()), byteToColorChannel(buf.get())))
        }
        val readouts = (0 until buf.int).map {
            val name = getString(buf)
            val unit = getString(buf)
            val value = buf.double
            val fraction = if (buf.get().toInt() != 0) buf.double else null
            SceneReadout(name, unit, value, fraction, getString(buf))
        }
        val birdGlyphs = (0 until buf.int).associate { buf.int to buf.float.toDouble() }
        val fishGlyphs = (0 until buf.int).associate { buf.int to buf.float.toDouble() }
        val liquidCount = buf.int
        val liquid = if (liquidCount == 0) null else {
            val color = Color(buf.float.toDouble(), buf.float.toDouble(), buf.float.toDouble())
            val radius = buf.float.toDouble()
            val opacity = buf.float.toDouble()
            particlesim.render.LiquidSurface((0 until liquidCount).map { buf.int }, color, radius, opacity)
        }
        val ballGlyphs = (0 until buf.int).associate { buf.int to List(4) { buf.float.toDouble() } }
        val carGlyphs = (0 until buf.int).associate { buf.int to particlesim.render.CarGlyph(buf.float.toDouble(), buf.float.toDouble()) }
        return DecodedFrame(
            t, step, particles, connections, camera, spheres, particleColors, meshes, coloredArrowGroups, visibleIds, registry,
            colliders, events, availableScenes, activeScene, lights, hiddenByDefaultGroups, connectionStyles, shownByDefaultArrows,
            skyColor, solidParticleColors, accelerations, trailSeconds, options, lineLegend, restPositions, deformationScale, controls,
            puffs, skyHorizonColor, readouts, birdGlyphs, fishGlyphs, liquid, ballGlyphs, carGlyphs,
        )
    }

    private fun putVector(buffer: ByteBuffer, v: Vector3) {
        buffer.putDouble(v.x); buffer.putDouble(v.y); buffer.putDouble(v.z)
    }

    private fun getVector(buffer: ByteBuffer): Vector3 = Vector3(buffer.double, buffer.double, buffer.double)

    /** [Color] channels are `[0,1]` `Double`s; the wire's u8 channels are `[0,255]` - clamped
     * before rounding so a caller's slightly-out-of-range value (e.g. an unclamped ramp
     * endpoint) degrades to opaque black/white instead of wrapping via [Int]-to-[Byte]
     * truncation. */
    private fun colorChannelToByte(c: Double): Byte = (c.coerceIn(0.0, 1.0) * 255.0).roundToInt().toByte()

    private fun byteToColorChannel(b: Byte): Double = (b.toInt() and 0xFF) / 255.0

    private fun stringSize(s: String) = STRING_HEADER_SIZE + s.toByteArray(StandardCharsets.UTF_8).size

    /** "" (absent, same convention every other optional string here uses) unless [mesh] names a
     * known [particlesim.render.TextureAssets] entry - deliberately not validated against the
     * registry here (an unknown name just 404s client-side rather than failing frame encoding,
     * the same "don't crash the sim over a rendering concern" stance colliders/meshes already
     * take elsewhere in this file). */
    private fun meshExtrasSize(mesh: SurfaceRenderer): Int {
        val legend = mesh.legend
        return 1 + 4 + (mesh.vertexColors?.size ?: 0) * (4 + 3) +
            stringSize(legend?.label ?: "") + stringSize(legend?.unit ?: "") + 8 + 8 + 4 + (legend?.stops?.size ?: 0) * 3 +
            scalarFieldsSize(mesh)
    }

    private fun scalarFieldVertices(mesh: SurfaceRenderer): List<Int> =
        mesh.scalarFields.flatMap { it.values.keys }.distinct()

    private fun scalarFieldsSize(mesh: SurfaceRenderer): Int {
        if (mesh.scalarFields.isEmpty()) return 4
        val n = scalarFieldVertices(mesh).size
        return 4 + 4 + n * 4 + mesh.scalarFields.sumOf { stringSize(it.name) + stringSize(it.unit) + 8 + 8 + 4 + it.stops.size * 3 + n * 4 }
    }

    private fun putColors(buffer: ByteBuffer, colors: List<Color>) {
        buffer.putInt(colors.size)
        for (c in colors) { buffer.put(colorChannelToByte(c.r)); buffer.put(colorChannelToByte(c.g)); buffer.put(colorChannelToByte(c.b)) }
    }

    private fun getColors(buf: ByteBuffer): List<Color> =
        (0 until buf.int).map { Color(byteToColorChannel(buf.get()), byteToColorChannel(buf.get()), byteToColorChannel(buf.get())) }

    private fun putMeshExtras(buffer: ByteBuffer, mesh: SurfaceRenderer) {
        buffer.put(if (mesh.flatShading) 1 else 0)
        val colors = mesh.vertexColors ?: emptyMap()
        buffer.putInt(colors.size)
        for ((id, c) in colors) {
            buffer.putInt(id)
            buffer.put(colorChannelToByte(c.r)); buffer.put(colorChannelToByte(c.g)); buffer.put(colorChannelToByte(c.b))
        }
        val legend = mesh.legend
        putString(buffer, legend?.label ?: "")
        putString(buffer, legend?.unit ?: "")
        buffer.putDouble(legend?.min ?: 0.0)
        buffer.putDouble(legend?.max ?: 0.0)
        val stops = legend?.stops ?: emptyList()
        buffer.putInt(stops.size)
        for (c in stops) {
            buffer.put(colorChannelToByte(c.r)); buffer.put(colorChannelToByte(c.g)); buffer.put(colorChannelToByte(c.b))
        }
        buffer.putInt(mesh.scalarFields.size)
        if (mesh.scalarFields.isNotEmpty()) {
            val vertices = scalarFieldVertices(mesh)
            buffer.putInt(vertices.size)
            for (id in vertices) buffer.putInt(id)
            for (field in mesh.scalarFields) {
                putString(buffer, field.name)
                putString(buffer, field.unit)
                buffer.putDouble(field.min); buffer.putDouble(field.max)
                putColors(buffer, field.stops)
                for (id in vertices) buffer.putFloat((field.values[id] ?: Double.NaN).toFloat())
            }
        }
    }

    private fun textureUrlOf(mesh: SurfaceRenderer): String = mesh.textureName?.let { "/textures/$it.png" } ?: ""

    /** Empty unless [mesh] actually declares a texture - UV data is exactly as static as the
     * texture image itself, so a mesh with no [SurfaceRenderer.textureName] (e.g. the
     * trampoline, or `buildFlag`'s own surface reused by `flagOnRope`/`multiShape`, neither of
     * which texture-maps it) sends none every frame, even if its [Surface.uvs] happens to be
     * populated - matches this file's own "nothing ships unless it opts in" convention. */
    private fun uvsToEmit(mesh: SurfaceRenderer): Map<Int, UV> = if (mesh.textureName != null) mesh.surface.uvs ?: emptyMap() else emptyMap()

    private fun nameListSize(names: Collection<String>) =
        REGISTRY_LIST_HEADER_SIZE + names.sumOf { stringSize(it) }

    private fun groupListSize(groups: Map<String, Set<Int>>) =
        REGISTRY_LIST_HEADER_SIZE + groups.entries.sumOf { (name, members) -> stringSize(name) + 4 + members.size * 4 }

    /** Size of a `{name, u8 bool}` list — [registry.colliders]'s `active` flag and
     * [registry.groupEnabled] share this shape (the size doesn't depend on the flag's value,
     * only the name), so one helper covers both instead of two near-identical ones. */
    private fun boolNameListSize(names: Collection<String>) =
        REGISTRY_LIST_HEADER_SIZE + names.sumOf { stringSize(it) + 1 }

    /** §10.4's read path, flattened: one entry per [EditableFields] field a named force or
     * constraint currently exposes. Recomputed fresh every [encode] call — see this file's own
     * doc comment on why that's deliberate, not a missed caching opportunity. */
    private fun collectEditableFields(registry: SceneRegistry): List<RegistryFieldEntry> {
        val entries = ArrayList<RegistryFieldEntry>()
        for ((name, force) in registry.forces) {
            if (force !is EditableFields) continue
            for ((field, value) in force.editableFields()) entries += RegistryFieldEntry("force", name, field, value)
        }
        for ((name, constraint) in registry.constraints) {
            if (constraint !is EditableFields) continue
            for ((field, value) in constraint.editableFields()) entries += RegistryFieldEntry("constraint", name, field, value)
        }
        // Every named Light is EditableFields (see Light's own doc comment) - no per-entity
        // instanceof check needed, unlike forces/constraints above where most implementations
        // don't opt in.
        for ((name, light) in registry.lights) {
            for ((field, value) in light.editableFields()) entries += RegistryFieldEntry("light", name, field, value)
        }
        for ((name, emitter) in registry.customEmitters) {
            for ((field, value) in emitter.editableFields()) entries += RegistryFieldEntry("emitter", name, field, value)
        }
        return entries
    }

    private fun fieldEntryListSize(entries: List<RegistryFieldEntry>): Int =
        REGISTRY_LIST_HEADER_SIZE + entries.sumOf { entry ->
            1 + stringSize(entry.name) + stringSize(entry.field) + 1 + when (entry.value) {
                is FieldValue.Scalar -> 8
                is FieldValue.Vector -> 24
            }
        }

    /** §10.4's emitter read path: one entry per named [particlesim.lifecycle.Emitter] in the
     * registry (every emitter is named - see [SceneRegistry]'s own doc comment - so unlike
     * [collectEditableFields] there's no per-entity opt-in check here). `rate` is the live
     * evaluated number at this frame's [t]; `rateSource` (§10.4, new requirement) is the
     * expression string it was last set from, alongside it rather than instead of it. */
    private fun collectEmitterEntries(registry: SceneRegistry, t: Double): List<RegistryEmitterEntry> =
        registry.emitters.map { (name, emitter) ->
            RegistryEmitterEntry(
                name, emitter.currentRate(t), emitter.currentRateSource(), emitter.maxAlive,
                emitter.currentCapPolicy() == EmitterCapPolicy.EVICT_OLDEST,
            )
        }

    private fun emitterEntryListSize(entries: List<RegistryEmitterEntry>): Int =
        REGISTRY_LIST_HEADER_SIZE + entries.sumOf { stringSize(it.name) + 8 + stringSize(it.rateSource ?: "") + 4 + 1 }

    /** §10.4's `Wind.velocity` read path: one entry per named [Wind] force in the registry -
     * kept off the generic `fields`/[EditableFields] list the same reason [collectEmitterEntries]
     * keeps `rate` off it: the value is a live-evaluated expression, and [collectEditableFields]
     * has no `t` to evaluate one against. `velocity` is the live evaluated vector at this
     * frame's [t]; `velocitySource` (§10.4, new requirement) is the expression string it was
     * last set from. `density` is unaffected - it keeps traveling in the ordinary `fields` list
     * exactly as before. */
    private fun collectWindEntries(registry: SceneRegistry, t: Double): List<RegistryWindEntry> =
        registry.forces.entries.mapNotNull { (name, force) ->
            (force as? Wind)?.let { RegistryWindEntry(name, it.currentVelocity(t), it.currentVelocitySource()) }
        }

    private fun windEntryListSize(entries: List<RegistryWindEntry>): Int =
        REGISTRY_LIST_HEADER_SIZE + entries.sumOf { stringSize(it.name) + 24 + stringSize(it.velocitySource ?: "") }

    /** §10.4's new "show the current expression source" requirement, particle mass/radius's
     * read path - see [RegistryParticleExpressionEntry]'s own doc comment for why this list is
     * naturally sparse rather than one entry per live particle. */
    private fun collectParticleExpressionSources(store: ParticleStore): List<RegistryParticleExpressionEntry> {
        val entries = ArrayList<RegistryParticleExpressionEntry>()
        for ((id, source) in store.massSources()) entries += RegistryParticleExpressionEntry(id, "mass", source)
        for ((id, source) in store.radiusSources()) entries += RegistryParticleExpressionEntry(id, "radius", source)
        return entries
    }

    private fun particleExpressionEntryListSize(entries: List<RegistryParticleExpressionEntry>): Int =
        REGISTRY_LIST_HEADER_SIZE + entries.sumOf { 4 + stringSize(it.field) + stringSize(it.source) }

    private fun colliderEntrySize(collider: Collider): Int {
        val shapeSize = when (collider) {
            is PlaneCollider -> 24 + 8
            is SphereCollider -> 8
            is BoxCollider -> 24
            is RevolvedWallCollider -> error("not drawn")
        }
        return COLLIDER_ENTRY_HEADER_SIZE + stringSize(collider.name ?: "") + shapeSize
    }

    private fun eventEntrySize(event: SimEvent): Int = EVENT_KIND_SIZE + when (event) {
        is SimEvent.ForceBreak -> stringSize(event.name)
        is SimEvent.ParticleDestroyed -> EVENT_PARTICLE_ID_SIZE
        is SimEvent.ParticleSpawned -> EVENT_PARTICLE_ID_SIZE
        is SimEvent.Sound -> EVENT_SOUND_SIZE
    }

    private fun putString(buffer: ByteBuffer, s: String) {
        val bytes = s.toByteArray(StandardCharsets.UTF_8)
        buffer.putInt(bytes.size)
        buffer.put(bytes)
    }

    private fun putNameList(buffer: ByteBuffer, names: Collection<String>) {
        buffer.putInt(names.size)
        for (name in names) putString(buffer, name)
    }

    private fun getString(buffer: ByteBuffer): String {
        val len = buffer.int
        val bytes = ByteArray(len)
        buffer.get(bytes)
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun getNameList(buffer: ByteBuffer): List<String> {
        val count = buffer.int
        return (0 until count).map { getString(buffer) }
    }

    private fun getGroupList(buffer: ByteBuffer): List<DecodedGroupEntry> {
        val count = buffer.int
        return (0 until count).map {
            val name = getString(buffer)
            val memberCount = buffer.int
            val memberIds = (0 until memberCount).map { buffer.int }.toSet()
            DecodedGroupEntry(name, memberIds)
        }
    }

    private fun getColliderRegistryList(buffer: ByteBuffer): List<DecodedColliderEntry> {
        val count = buffer.int
        return (0 until count).map {
            val name = getString(buffer)
            val active = buffer.get().toInt() != 0
            DecodedColliderEntry(name, active)
        }
    }

    /** Decodes a `{name, u8 bool}` list — see [boolNameListSize] for why colliders' `active`
     * flag has its own typed decoder ([getColliderRegistryList]) while [registry.groupEnabled]
     * (no other per-entry data to carry) uses this generic one instead. */
    private fun getFieldEntryList(buffer: ByteBuffer): List<DecodedFieldEntry> {
        val count = buffer.int
        return (0 until count).map {
            val kindByte = buffer.get()
            val kind = when (kindByte) {
                FORCE_KIND -> "force"
                CONSTRAINT_KIND -> "constraint"
                LIGHT_FIELD_KIND -> "light"
                EMITTER_FIELD_KIND -> "emitter"
                else -> error("unknown field-entry kind byte: $kindByte")
            }
            val name = getString(buffer)
            val field = getString(buffer)
            val value = if (buffer.get() == SCALAR_KIND) FieldValue.Scalar(buffer.double) else FieldValue.Vector(getVector(buffer))
            DecodedFieldEntry(kind, name, field, value)
        }
    }

    private fun getEmitterEntryList(buffer: ByteBuffer): List<DecodedEmitterEntry> {
        val count = buffer.int
        return (0 until count).map {
            val name = getString(buffer)
            val rate = buffer.double
            val rateSource = getString(buffer).ifEmpty { null }
            val maxAlive = buffer.int
            val evictOldest = buffer.get().toInt() != 0
            DecodedEmitterEntry(name, rate, rateSource, maxAlive, evictOldest)
        }
    }

    private fun getWindEntryList(buffer: ByteBuffer): List<DecodedWindEntry> {
        val count = buffer.int
        return (0 until count).map {
            val name = getString(buffer)
            val velocity = getVector(buffer)
            val velocitySource = getString(buffer).ifEmpty { null }
            DecodedWindEntry(name, velocity, velocitySource)
        }
    }

    private fun getParticleExpressionEntryList(buffer: ByteBuffer): List<DecodedParticleExpressionEntry> {
        val count = buffer.int
        return (0 until count).map {
            val particleId = buffer.int
            val field = getString(buffer)
            val source = getString(buffer)
            DecodedParticleExpressionEntry(particleId, field, source)
        }
    }

    private fun getBoolNameList(buffer: ByteBuffer): Map<String, Boolean> {
        val count = buffer.int
        val result = LinkedHashMap<String, Boolean>(count)
        repeat(count) {
            val name = getString(buffer)
            val value = buffer.get().toInt() != 0
            result[name] = value
        }
        return result
    }
}

data class DecodedParticle(val id: Int, val position: Vector3, val velocity: Vector3, val mass: Double, val radius: Double?)

data class DecodedConnection(val a: Int, val b: Int, val color: Color, val forceName: String? = null, val styleIndex: Int = -1)

data class DecodedSphere(val id: Int, val radius: Double)

data class DecodedParticleColor(val id: Int, val color: Color)

/** [name] is `""` when the mesh's [particlesim.surface.Surface] is unnamed — see [BinaryFrame]'s
 * own doc comment for why that collapses with "no name" instead of using a separate flag.
 * [textureUrl] is `""` for a flat-shaded mesh (§10.2); [uvs] is empty whenever the source
 * [particlesim.surface.Surface.uvs] was null, which is every mesh that existed before texturing.
 * [material] is always a concrete, resolved value (never absent) — see
 * [particlesim.render.SurfaceRenderer.effectiveMaterial]. */
data class DecodedMesh(
    val wireframe: Boolean,
    val triangles: List<Triangle>,
    val name: String = "",
    val textureUrl: String = "",
    val uvs: Map<Int, UV> = emptyMap(),
    val material: Material = Material(),
    val pickable: Boolean = true,
    val flatShading: Boolean = false,
    val vertexColors: Map<Int, Color> = emptyMap(),
    val legend: ColorLegend? = null,
    val scalarFields: List<ScalarField> = emptyList(),
)

/** One named group and its current member ids (§10.3's group visibility toggle needs to know
 * which particles a group's checkbox actually hides). */
data class DecodedGroupEntry(val name: String, val memberIds: Set<Int>)

/** One force's arrow samples, decoded — see [particlesim.render.NamedArrowSamples] for why the
 * name travels alongside the samples instead of being a separate lookup. [name] is `""` for an
 * unnamed force, same convention as [DecodedMesh.name]. */
data class DecodedArrowGroup(val name: String, val samples: List<ArrowSample>)

/** A [particlesim.collision.Collider], decoded for §10.2's debug-render-all wireframe drawing
 * — see [BinaryFrame]'s own doc comment for why this is unconditional rather than opt-in like
 * every other renderer here. [name] is `""` for an unnamed collider, same convention as
 * [DecodedMesh.name]. */
sealed class DecodedCollider {
    abstract val name: String
    abstract val position: Vector3

    data class Plane(override val name: String, override val position: Vector3, val normal: Vector3, val renderHalfSize: Double) : DecodedCollider()
    data class Sphere(override val name: String, override val position: Vector3, val radius: Double) : DecodedCollider()
    data class Box(override val name: String, override val position: Vector3, val halfExtents: Vector3) : DecodedCollider()
}

/** One [particlesim.physics.EditableFields] field's current value, keyed by which named force
 * or constraint owns it — see [BinaryFrame]'s own doc comment on the field-value section for why
 * this is a flat list rather than nested under the owning entity. Used internally by [encode]
 * only (never decoded back into this type — the wire-facing counterpart is [DecodedFieldEntry]). */
private data class RegistryFieldEntry(val kind: String, val name: String, val field: String, val value: FieldValue)

/** [RegistryFieldEntry], decoded. [kind] is `"force"` or `"constraint"`. */
data class DecodedFieldEntry(val kind: String, val name: String, val field: String, val value: FieldValue)

/** One named [particlesim.lifecycle.Emitter]'s §10.4 read path - used internally by [encode]
 * only, mirroring [RegistryFieldEntry]'s split from its decoded counterpart. [rateSource] is
 * §10.4's new "show the current expression source" requirement - `null` (encoded as an empty
 * string, same "empty means absent" convention [DecodedMesh.name] already uses) when [rate]
 * wasn't set from a parsed expression string. */
private data class RegistryEmitterEntry(val name: String, val rate: Double, val rateSource: String?, val maxAlive: Int, val evictOldest: Boolean)

/** [RegistryEmitterEntry], decoded. `evictOldest == true` means
 * [particlesim.lifecycle.EmitterCapPolicy.EVICT_OLDEST], matching
 * [particlesim.debug.SceneControlMessage.SetEmitterCapPolicy]'s own convention. */
data class DecodedEmitterEntry(val name: String, val rate: Double, val rateSource: String?, val maxAlive: Int, val evictOldest: Boolean)

/** One named [Wind] force's §10.4 `velocity` read path - used internally by [encode] only,
 * mirroring [RegistryEmitterEntry]'s split from its decoded counterpart. [velocitySource] is
 * [RegistryEmitterEntry.rateSource]'s counterpart for [velocity]. */
private data class RegistryWindEntry(val name: String, val velocity: Vector3, val velocitySource: String?)

/** [RegistryWindEntry], decoded. */
data class DecodedWindEntry(val name: String, val velocity: Vector3, val velocitySource: String? = null)

/** One particle's mass or radius §10.4 expression-source read path - the id-addressed
 * counterpart to [RegistryEmitterEntry.rateSource]/[RegistryWindEntry.velocitySource]. Unlike
 * those two (one entry per named force, source always present in the list, empty string when
 * absent), this list only ever contains entries for particles that actually have a known source
 * ([particlesim.core.ParticleStore.massSources]/[particlesim.core.ParticleStore.radiusSources]
 * are already sparse) - naturally empty for a scene where mass/radius has never been live-edited
 * via an expression string, so this section costs nothing in the common case. [field] is
 * `"mass"` or `"radius"`. */
private data class RegistryParticleExpressionEntry(val particleId: Int, val field: String, val source: String)

/** [RegistryParticleExpressionEntry], decoded. */
data class DecodedParticleExpressionEntry(val particleId: Int, val field: String, val source: String)

/** One named collider's §10.4 activation state — kept in the registry (unlike the unconditional
 * wireframe [DecodedCollider] section) so an inactive collider's name is still reachable to
 * reactivate it, even though it's no longer drawn. */
data class DecodedColliderEntry(val name: String, val active: Boolean)

/** §10.3's outliner data — see [SceneRegistry] for what "named" means per kind and why groups
 * carry member ids while the other three kinds are plain name lists. */
data class DecodedRegistry(
    val forces: List<String> = emptyList(),
    val constraints: List<String> = emptyList(),
    val surfaces: List<String> = emptyList(),
    val groups: List<DecodedGroupEntry> = emptyList(),
    val colliders: List<DecodedColliderEntry> = emptyList(),
    val groupEnabled: Map<String, Boolean> = emptyMap(),
    val fields: List<DecodedFieldEntry> = emptyList(),
    val emitters: List<DecodedEmitterEntry> = emptyList(),
    val winds: List<DecodedWindEntry> = emptyList(),
    val particleExpressions: List<DecodedParticleExpressionEntry> = emptyList(),
    val lights: List<String> = emptyList(),
    val customEmitters: List<String> = emptyList(),
)

data class DecodedFrame(
    val t: Double,
    val step: Long,
    val particles: List<DecodedParticle>,
    val connections: List<DecodedConnection>,
    val camera: CameraPose?,
    val spheres: List<DecodedSphere> = emptyList(),
    val particleColors: List<DecodedParticleColor> = emptyList(),
    val meshes: List<DecodedMesh> = emptyList(),
    val arrowGroups: List<DecodedArrowGroup> = emptyList(),
    val visibleIds: Set<Int>? = null,
    val registry: DecodedRegistry = DecodedRegistry(),
    val colliders: List<DecodedCollider> = emptyList(),
    val events: List<SimEvent> = emptyList(),
    val availableScenes: List<String> = emptyList(),
    val activeScene: String = "",
    val lights: List<Light> = emptyList(),
    val hiddenByDefaultGroups: Set<String> = emptySet(),
    /** Indexed by [DecodedConnection.styleIndex]. */
    val connectionStyles: List<ConnectionStyle> = emptyList(),
    val shownByDefaultArrows: Set<String> = emptySet(),
    val skyColor: Color? = null,
    val solidParticleColors: Boolean = false,
    /** Particle id to acceleration, or null when the frame carried none. */
    val accelerations: Map<Int, Vector3>? = null,
    val trailSeconds: Double = 0.0,
    val options: List<SceneOption> = emptyList(),
    val lineLegend: ColorLegend? = null,
    val restPositions: Map<Int, Vector3> = emptyMap(),
    val deformationScale: Double = 1.0,
    val controls: List<SceneControl> = emptyList(),
    val puffs: Map<Int, Puff> = emptyMap(),
    val skyHorizonColor: Color? = null,
    val readouts: List<SceneReadout> = emptyList(),
    val birdGlyphs: Map<Int, Double> = emptyMap(),
    val fishGlyphs: Map<Int, Double> = emptyMap(),
    val liquid: particlesim.render.LiquidSurface? = null,
    /** Ball glyphs' orientations, `[w, x, y, z]`, by particle id. */
    val ballGlyphs: Map<Int, List<Double>> = emptyMap(),
    val carGlyphs: Map<Int, particlesim.render.CarGlyph> = emptyMap(),
)
