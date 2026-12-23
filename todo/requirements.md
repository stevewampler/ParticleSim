# ParticleSim — Requirements

Status: draft, under active iteration
Target platform: JVM (Java/Kotlin)

## 1. Overview

ParticleSim is a general-purpose particle physics simulator. It simulates
sets of point particles and triangulated surfaces built from particles,
subject to configurable forces and constraints, defined with a type-safe
Kotlin DSL. Simulations can be watched in real time or run headless at
large scale with results recorded for later playback.

## 2. Core Concepts

- **Particle**: the atomic simulated entity. Has 3D position, velocity,
  acceleration, and mass.
- **Force**: something that contributes to a particle's acceleration each
  timestep (gravity, spring, damper, wind, drag, custom).
- **Constraint**: an override that fixes some part of a particle's state
  (position, velocity, or net force) regardless of what forces compute.
- **Surface**: a mesh of triangles whose vertices are particles, used to
  simulate cloth/flags/membranes and to give forces (e.g. wind) a surface to
  act on.
- **Simulation**: a Kotlin-DSL-defined collection of particles, surfaces,
  forces, constraints, and time/run parameters.
- **Group**: a named, reusable set of particles (e.g. by tag or ID range)
  that forces/constraints/renderers can target instead of listing individual
  particles.

## 3. Particle Model

Each particle has:
- `position`: 3D vector (m)
- `velocity`: 3D vector (m/s)
- `acceleration`: 3D vector (m/s²), derived each step from net force / mass
- `mass`: scalar (kg), **may be an expression**, evaluated per timestep

All quantities use SI units throughout, documented explicitly so mixed-unit
bugs aren't possible.

### Mass as an expression

Mass may be a constant or a native Kotlin lambda evaluated at each
timestep, e.g.:

```kotlin
mass(2.5)                                    // constant
mass { t -> 2.0 + 0.1 * sin(t) }             // function of time
mass { t -> 1.0 + 0.01 * velocity.length() } // function of other particle state [stretch]
```

**Recommendation**: start with expressions that are functions of time `t`
and the particle's own current state (position, velocity, id). Expressions
referencing *other* particles' state or global aggregates (e.g. "average
neighbor mass") should be `[stretch]` — they complicate evaluation order and
performance.

### Other properties

Beyond the core state above, a particle can optionally carry:
- `radius` (m, expression-capable): one canonical size, used by both
  rendering (§10, sphere style) and collision (§12.1) by default — either
  can override it independently if a particle needs to render larger or
  smaller than it collides, but most particles only need to set this once.
- `spawnTime` (s): set automatically when the particle comes into
  existence — `0` for particles declared upfront, or the simulation time
  at which an emitter (§14.1) created it. Used to evaluate `lifetime`.
- `lifetime` (s, optional, expression-capable): if set, the particle is
  automatically destroyed once `t - spawnTime` exceeds it (§14.2).
- `[stretch]` a generic custom-attribute bag (arbitrary key/value data) for
  forces or diagnostics that need per-particle data the core model doesn't
  cover — an extensibility valve rather than a growing list of built-in
  fields.

`id` and `tags`, used for group targeting, are covered in §4.2.

## 4. Simulation Definition Language

A simulation is described with the **Kotlin DSL** — a type-safe builder
API, written and compiled as real Kotlin, giving full access to functions,
loops, `for`/`when`, reusable generators, and external libraries. The
engine, recorded output, and viewers only ever see the in-memory model it
builds (particles, surfaces, forces, constraints, colliders, groups, time
settings); nothing downstream is aware a scene came from Kotlin rather than
some other format.

A declarative YAML front-end existed alongside the DSL for a while (see
`todo/TODO.md`'s Phase 7 and its "second pass" section, both now marked
superseded) and was removed once it became clear that maintaining two
front-ends against one evolving model cost more than the safe-to-load-as-
data property it bought. Don't reintroduce a second, data-only authoring
surface without discussing it first — if that need comes back, revisit this
section rather than quietly rebuilding YAML support.

### 4.1 Expression language (shared)

To keep expression-capable fields "powerful but intuitive" without turning
them into a general scripting language, any field documented as
*expression-capable* accepts either a literal value or a string containing
a small, sandboxed math expression grammar — this is also the format the
viewer's live-editing panel (§10.4) sends when a user types a new value
for such a field, since that's plain text over the wire, not a Kotlin
lambda:
- Arithmetic: `+ - * / ^`, parentheses
- Functions: `sin cos tan sqrt abs min max clamp noise(...) ...`
- Built-in variables: `t` (sim time, s), `dt` (timestep, s), and (where
  applicable) the entity's own `position`, `velocity`, `id`
- Vector literals: `[x, y, z]`, with component-wise math

`noise(...)` is **seeded, deterministic gradient noise** (value or simplex,
implementation's choice), indexed by position and/or time depending on its
arguments — not a call to a system RNG. It has to behave this way or it
silently breaks the determinism requirement in §11 the moment anyone uses
it for a gusty wind field (§5.2) or similar.

Every expression is **type-checked at parse time** — scalar vs. vector
mismatches (e.g. adding a vector to a scalar, or a field expecting a
scalar getting a vector expression) are an error the moment the string is
parsed, not a runtime surprise four thousand steps into a run. Mixing
scalar and vector operands is the most likely authoring mistake in this
grammar.

This one expression engine is shared across mass, force magnitude/
direction, constraint values, and anything else marked expression-capable,
so the mental model is consistent everywhere — and it's exactly what the
Kotlin DSL accepts wherever a plain literal isn't enough but a full lambda
would be overkill (§4.3).

**Scene queries (camera only)**: camera expressions (§10.1) additionally
get a *scene query* API — `position(id)`, `centroid(group)`,
`normal(surface, triangleIndex)`, and similar — to reference other
particles/groups/surfaces by name, not just an entity's own state. This is
a deliberately different risk profile than letting a *physical* quantity
like mass (§3) depend on other particles: camera expressions are evaluated
once per frame purely for rendering and never feed back into the physics
step, so the performance/determinism concerns that keep cross-particle
mass expressions `[stretch]` don't apply here.

**Implementation**: a small hand-rolled recursive-descent parser, not an
existing general-purpose JVM expression library. The grammar is
deliberately tiny (arithmetic, ~10 functions, vectors, scene queries), and
since it must stay safely sandboxed for untrusted text arriving over the
wire from the viewer, owning the parser guarantees the sandbox boundary is
exactly what's intended — no risk of a general-purpose library exposing
more than meant to (e.g. via reflection).

### 4.2 Particle definition and groups

Particles can be defined individually (`particles.single { ... }`) or
generated in bulk — grids (`particles.grid(rows, cols, spacing) { row, col
-> ... }`), random distributions within a volume (§14.1's
`VectorDistribution`s), or an explicit Kotlin loop — bulk generation is
essential for large-N scenarios and is exactly what a real loop is for.
Every particle can carry an optional `id` and one or more `tags`; `groups`
are named selectors over tags/ids/ranges that other sections (forces,
constraints, colliders, renderers) reference.

**Groups are a first-class runtime concept**, not just a builder-time
convenience resolved once when a scene is constructed: emitters (§14.1)
spawn new particles into a group *during* a run, so group membership has to
be something the live engine can update, not a static list baked in at
build time.

**Validation**: a malformed scene fails fast — Kotlin's own type system
catches structural mistakes at compile time, and the builders `require()`
the rest (e.g. a negative mass, a reference to an undeclared group) so an
invalid simulation errors out when it's built, not deep inside the physics
loop. Two *semantic* cases need explicit checks beyond what the type
system catches on its own, since they're the most common authoring
mistakes:
- A group selector (tag/id/range) that matches **zero particles** is a
  warning, not a silent no-op — a typo'd tag name should be visible
  immediately, not discovered by "why isn't this force doing anything."
- A renderer (§10.2) or force reference targeting an **unknown name** is a
  build-time error, not something that's only noticed when nothing renders.

### 4.3 The Kotlin DSL

The Kotlin DSL is a type-safe builder using trailing-lambda syntax, the
same style as the Gradle Kotlin DSL or Ktor's routing DSL — it stays
readable for simple scenes while giving full access to Kotlin (functions,
loops, `for`/`when`, reusable generators, external libraries) for complex
ones. Anywhere §4.1's expression grammar would otherwise be needed, the
DSL instead accepts a **native Kotlin lambda** — this is the direct answer
to "can we just define functions": yes, as real closures, not expression
strings.

```kotlin
simulation {
    duration = 6.0
    dt = 0.005

    val pole = particles.grid(rows = 1, cols = 20, spacing = 0.1) { row, col ->
        position = Vector3(col * 0.1, 2.0, 0.0)
    }.group("pole-edge")

    val flag = particles.grid(rows = 15, cols = 20, spacing = 0.1) { row, col ->
        position = Vector3(col * 0.1, 2.0 - row * 0.1, 0.0)
        mass = { t -> 0.02 + 0.002 * sin(t) }   // native function, not a string
    }.group("flag")

    surface("flag-cloth", from = flag)
    constraints { fixedPosition(group = pole) }

    forces {
        gravity(group = flag, accel = Vector3(0.0, -9.8, 0.0))
        wind(group = "flag-cloth") { t ->
            val gust = 1.0 + 0.5 * sin(t * 2.0)
            Vector3(3.0 * gust, 0.0, 1.5 * sin(t * 0.7))
        }
    }
}
```

Compare to the flag example in §7.3 — same scenario, same underlying model,
just authored with real code instead of data when the loop-driven grid
generation and closures are worth it.

**Trust boundary**: a Kotlin DSL file *is* JVM code — running one means
compiling and executing arbitrary logic, the same trust model as running
someone's `build.gradle.kts`. It should only be used for scenarios the
user authors or explicitly trusts, never for loading a simulation
definition from an untrusted source. There is currently no data-only
authoring format that would be safe for that case (see §4's note on the
removed YAML front-end) — an untrusted scenario simply isn't something
this project supports loading today.

### 4.4 Choosing between them

There's no longer a choice to make here: the Kotlin DSL (plus
hand-written builders in `particlesim.examples` for one-off scenarios) is
the only authoring surface. This section is kept as a placeholder — see
§4's note above for why a second, data-only front-end (YAML) was tried and
then removed, and don't reintroduce one without discussing it first.

### 4.5 Shape library

A **shape** is a reusable, parameterized scene fragment — particles,
forces, constraints, surfaces, and colliders bundled as one unit and
referenced by name when building a scene, rather than authored inline
every time. A flag, a flagpole, a tire, a ball are all shapes: each is a
self-contained little scenario (in the flag's case, literally §7.3's
worked example) that a larger scene can drop in one or more copies of,
at a chosen position, without re-describing its internals.

For the Kotlin DSL, this is barely a new mechanism — it's what
`buildFlag`/`buildBallBounce`/`buildSparks`-style functions already are
(a function that returns a self-contained scenario fragment), just
formalized enough to *compose*: a scene that wants three flags and two
balls needs to instantiate a shape more than once without their
particles/groups colliding. That means every shape instantiation takes
a **placement** (a position, and where relevant an orientation, applied
to every particle/collider the shape creates) and an **instance name**
used to namespace its internal group names, dotted (`"$instanceName.$local"`)
— a flag's `cloth`/`pole` groups become `flag1.cloth`/`flag1.pole` for one
instance and `flag2.cloth`/`flag2.pole` for another. No instance name
(the default) leaves names unprefixed, exactly reproducing a shape's
original single-instance behavior — the same particle-by-stable-id
referencing already used everywhere else means nothing outside the shape
needs to know its ids, only its namespaced group names. Implemented as
`ShapePlacement` (`particlesim.examples`), proven against two different
shapes (`buildFlag`, `buildBallBounce`) sharing one scene
(`ShapeCompositionTest`, `MultiShapeDebugDemo`).

YAML had an equivalent `shape_definitions:`/`shapes:` mechanism
(`particlesim.yaml.ShapeRegistry`, a pre-processing pass that namespaced,
offset-translated, and param-substituted a shape's body), removed along
with the rest of the YAML front-end (§4). See `todo/TODO.md`'s "YAML
front-end second pass," Phase 8, for the retrospective on how it worked
while it existed.

## 5. Forces

Forces are optional and composable — a simulation declares whichever set it
needs. Any individual force declaration can optionally carry a `name`, so
it can be referenced later — most importantly by a renderer (§10.2).
Unnamed forces behave identically; they just can't be individually
targeted for visualization.

### 5.1 Pairwise forces (between two specific particles or within a group)
- **Spring**: Hooke's law about a configurable `restLength` — the natural
  length at which the force on both particles is zero. Stiffness is
  **direction-dependent**: `stiffness` is the default/symmetric spring
  constant (expression-capable, as always), with optional
  `extensionStiffness` and `compressionStiffness` independently overriding
  it for the stretched (`length > restLength`) and compressed
  (`length < restLength`) cases respectively — whichever of the two isn't
  given falls back to `stiffness`. This is what lets a rope or cable go
  slack under compression (`compressionStiffness ≈ 0`) while staying stiff
  under tension, or lets a surface's structural springs (§7.1) buckle more
  softly than they stretch. Can optionally be breakable — see §5.4.
- **Damper**: force proportional to relative velocity along the
  connecting axis; typically paired with a spring to prevent oscillation
  blow-up. Damping coefficient is **direction-dependent**, similar in
  spirit to the spring's stiffness split but keyed on a different signal:
  `damping` is the default/symmetric coefficient (expression-capable), with
  optional `extensionDamping` and `compressionDamping` independently
  overriding it depending on the *sign of the relative velocity* along the
  axis at that step — extending (separating, length increasing) vs.
  compressing (approaching, length decreasing) — rather than on position
  relative to `restLength` the way spring stiffness (§5.1) is. Whichever
  isn't given falls back to `damping`. This is the standard behavior of a
  real shock absorber, which is typically tuned softer on the compression
  (bump) stroke and stiffer on the extension (rebound) stroke, or vice
  versa. Applies whether or not the damper is paired with a spring, since
  it depends only on relative velocity, not rest length.
- **Truss**: a pin-jointed structure's members as one force, each member
  axial-only with its own stiffness `EA / L` (area, Young's modulus, rest
  length), optionally tension-only (tie bars, wire rope) or compression-only
  (a buffer, a backstop that only bears once it touches), with a rest length
  that can change while running (a hoist paying out rope) and damping along
  the member proportional to its stiffness. Reads back each member's axial
  force and stress for colouring. A wire rope reeved over sheaves is a
  *reeving*: several of its members (each span between sheaves) carrying a
  number of falls each, every part at the one tension the whole rope's
  stretch gives (`Σ falls × span` against its unstretched length, which the
  winch sets), so a span of `n` falls pulls with `n T` and the lead line's
  pull bears on the structure it runs down; it parts all at once. Added for the `towerCrane`, `luffingCrane`, `gantryCrane`,
  `crawlerCrane`, `crawlerLuffingJib`, `guyDerrick` and `stiffLegDerrick` scenes (§9.6).
- **Moment joints**: rigid (moment-resisting) connections where straight
  members meet. Particles have no rotation, so a joint holds the *angle*
  between two members' chords at their shared node: turning one against the
  other takes a moment `k (θ - θ0)`, applied as `-M ∂θ/∂x` on the three
  particles (no net force or torque). Each joint acts in its own members'
  plane, so a column gets one joint with each beam it meets. Damped on the
  angle's rate. Under failure (§5.4) a joint yields at its plastic moment
  (a plastic hinge, its rest angle following) and fractures past a plastic
  rotation, carrying nothing more. Added for the `earthquake` scene's moment
  frame (§9.6): beam-to-column joints at the beam's `6 E I / L`, column
  bases at the column's `4 E I / h`.
- **Beam bending**: a member split into straight pieces bends at the nodes
  between them. Moment joints can't do this, because their angle is
  singular for chords in line. Each bend is three particles in a line; the
  middle one's offset square to the outer two's chord, `q`, has energy
  `½ k |q − q₀|²`. With `k = 4 E I / h³` for pieces `h` long, this is
  discretised Euler-Bernoulli: the moment there is `k |q| h / 2`.
  - The forces are the exact gradient, so they have no net force or
    torque.
  - A pin-ended member of `n` pieces buckles at `4 E I sin²(π/2n) / h²`.
    That comes out of the geometry, the axial load pushing on the bend: 8
    E I / L² for two pieces, within 1.3% of Euler for eight.
  - Under failure it hinges at its plastic moment and stays bent. The
    set is held fixed in space, which is exact while the member hasn't
    turned far since.
  - This is member buckling and yielding between the ends; local
    buckling of a flange or web isn't modelled.
  - In the `earthquake` scene, each moment-frame column is two pieces with
    a node at mid-height.
- **Weighted attachment**: a stiff zero-length spring holding one particle
  at a weighted blend of others (weights summing to one), the reaction
  shared back by the same weights - so it couples without any net force or
  torque. Changing the weights between steps is how a drive moves things:
  the crane's trolley along its jib, its turntable around the mast top, a
  gantry's wheels along their rails (each foot blended between its rail's
  two fixed ends). Reads back the force it applies - a support's reaction.
- **Ground contact**: a group's particles standing on level ground as a
  stiff compression-only spring-damper - pushed up, never pulled down -
  with Coulomb friction: each sticks where it touched down, held by a
  tangential spring-damper, until that needs more than μ times the normal
  force, then slides at that limit. Reads back what the ground pushes each
  particle with. Unlike a plane collider's resting contact (§12.5, §12.7),
  which projects the particle back and scales its velocity, it reports a
  reaction and holds a sideways load - what lets the `crawlerCrane` scene
  (§9.6) stand on its pads, lift off one side and tip over. Moving every
  sticking point along between steps is a crawler's tracks driving it: the
  pads are dragged after them by friction, slipping past μN.
- **Bull wheel**: a slewing drive that only twists - a torque toward a
  target angle (stiffness on the lag, damping on the rate) about a
  vertical axis, shared out over a group as forces tangential to it, so
  for particles spread round the axis it is a pure couple with no net
  force. Lets the `guyDerrick` scene (§9.6) swing a mast that is pinned
  at its foot and held at its top by guys, without its drive carrying any
  of the mast's load.
- **Truss wind**: wind on a truss's members and on bluff bodies hung on
  it, as quasi-steady drag in the square of the relative wind - the way
  codes load lattice steelwork and rope, unlike §7.2's pressure on a
  surface, which is linear in it. Each member is a cylinder in cross-flow:
  only the wind across it counts, `F = ½ρ(Cd·D)L|v⊥|v⊥`, half to each end;
  each body (a group: a ballast stack, a cab, a load) feels
  `½ρ·CdA·|v|v` at its mean position. The wind blows harder higher up by a
  power law, and it reads its velocity from an expression (§4.1) - the
  crane scenes (§9.6) drive it from their `wind`, `wind direction` and
  `gusts` controls rather than §10.4's velocity editor, which stays
  specific to §5.2's wind. In still air it does nothing.
- **Soft bubble contacts**: bubbles in a liquid and in a foam (the `foam`
  scene, §9.6), after Durian's bubble model. Touching bubbles squash
  rather than collide hard: overlapping by `δ` they push apart with
  `2πγδ` (Laplace pressure over the flattened contact), γ the liquid's
  surface tension. Each bubble's inertia is its added mass (half its
  volume of liquid), buoyancy goes with how much of it is under the
  surface, and it feels quadratic drag in the liquid and film damping in
  the foam. Bubbles change between steps: gas diffuses through each film
  from the smaller bubble to the larger (Laplace pressure `4γ/R`), so the
  foam coarsens; films rupture at random and two bubbles merge, with
  volume and momentum conserved; bubbles on top pop after a random drain
  time (§14.2 destruction); a bubble that shrinks too small is gone. Liquid
  drains out of the foam: each bubble's liquid fraction relaxes toward what
  its height above the liquid holds, where the Plateau borders' capillary
  suction balances the liquid's weight (`φ = 0.33 (γ / ρghR)²`), and drier
  films break and pop sooner. A popping bubble's cap shatters into film
  drops (§14.1 creation) flung up at a fraction of the film's retraction
  speed (Culick's `√(2γ/ρh)`), which fall back under Stokes drag and are
  gone where they land. The straw that blows them is an emitter in all but
  name (§14.1).
- **Lennard-Jones atoms** (new requirement, 2026-12-21): every pair in a
  group within a cutoff feels `U(r) = 4ε[(σ/r)¹² − (σ/r)⁶]` - a steep
  repulsion close in, a weak attraction farther out, at rest at
  `2^(1/6) σ`. Cut off at `2.5 σ` and shifted to zero there, so a pair
  crossing the cutoff changes no one's energy. Neighbours come from the
  shared spatial grid (§9.3, §12.4), cells a cutoff across. Optionally in
  **periodic boundaries**: a box whose opposite faces are the same place,
  each pair as far apart as their nearest images (the box at least two
  cutoffs across), and a particle leaving through one face coming back
  through the other. The grid then also holds shifted copies of the
  particles within a cutoff of a face, so the search itself is unchanged.
  Each chunk sums the whole force on its own share of the particles, so
  the result is the same for any thread count (§11). With a heat bath
  (§5.2) it makes the `molecules` scene (§9.6): an argon cluster that
  melts into a droplet when warmed and boils away when hot. **Pressure**
  (new requirement, 2026-12-22) by the virial: `P = (Σ m v² + Σ r·f) / 3V`
  over the box, each pair's `r · f` by their nearest images - with a
  droplet in the box, its vapour's pressure. Averaged over 10 τ for the
  scene's readout, since one moment's swings by its own size.

### 5.2 Field forces (applied to a group of particles)
- **Uniform gravity**: constant acceleration vector (e.g. `[0, -9.8, 0]`),
  applied to a named group — not necessarily all particles, so some can be
  exempt (e.g. anchored points, or objects meant to float).
- **Wind**: a force field with direction and strength, both **expression-
  capable** (function of time and/or position) so wind can gust, oscillate,
  or vary spatially. Applies to particles directly and/or to surface
  triangles (see §7.2). *(New requirement, resolved)* `velocity` is
  live-editable from the viewer (§10.4) as a single expression string —
  the whole `VectorExpr` (e.g. `[15*sin(t), 0, 15*cos(t)]`), not
  decomposed into named direction/gust sub-parameters. Decomposing gust
  into independent amplitude/frequency numbers was considered and
  rejected: the shared expression language (§4.1) already lets one string
  encode any gust/direction behavior, so a second, narrower gust-specific
  UI would just duplicate that grammar for no added capability — the same
  "one opaque expression, edited wholesale" pattern already used for
  particle mass/radius (§9.4/§10.4) and emitter rate. `density` stays a
  separate, independently editable numeric field exactly as it worked
  before this change.
- **Drag / air resistance**: force opposing velocity, proportional to speed
  (linear) or speed² (quadratic), useful for damping runaway simulations and
  for realistic cloth/flag behavior. Its coefficient is live-editable
  (§10.4). It may be given an air velocity, in which case it opposes velocity
  *relative to that air*, so light particles end up drifting with it (the
  `fireworks` scene's smoke, §14); that air velocity is then live-editable
  too, as `wind`. The air velocity may instead be a field of position and
  time (linear drag only, new requirement 2026-12-04) - e.g. a wind that
  slackens in the lee of a house, so blown snow drifts there (the
  `snowfall` scene, §9.6).
- **Buoyancy**: an upward push of `mass × acceleration × e^(-age/decay)`,
  age counted from spawn - hot gas rising, then hanging once it has cooled.
  With a drag it becomes a rise speed (the fireworks' smoke, §14).
- **Turbulence**: drag (`coefficient × u`) along a swirling air velocity
  `u(position, t)`, added to a drag toward the mean wind. `u` is curl noise
  (the curl of three noise fields, Bridson et al. 2007), so it's
  divergence-free and can't herd particles into clumps; its RMS per
  component, eddy size and eddy lifetime are live-editable. It spreads a
  cloud gradually, neighbouring particles sharing an eddy.
- **N-body gravity**: pairwise Newtonian gravity between particles in a
  group (`F = G·m1·m2/r²`). Distinct from uniform gravity. Expensive at
  scale — see §9.3 on spatial partitioning / performance.
- **Gravity from sources on test particles**: a few heavy particles (one
  group) pull on many light ones (another) that pull back on nothing, each
  source a Plummer-softened point mass (`G·M·m·d / (|d|² + ε²)^{3/2}`).
  Costs sources × targets a step instead of N-body's square of the total,
  at the price of the light particles' own gravity. Pair it with N-body
  gravity on the sources. Worked example: the `galaxyCollision` scene
  (§9.6) - Toomre & Toomre's (1972) two galaxies, each a disc of test
  particles round a central mass, on a parabolic encounter; prograde
  passages tear out long tails, retrograde ones don't.
- **Walker**: a person walking, as a point load on whatever it stands on -
  pushed toward a walking speed along a horizontal heading (capped), plus
  a walker's footfall (vertical, `±0.4 g` at the step rate, ~2 Hz) and
  sway (sideways, `±0.04 g` at half the step rate - the Millennium Bridge
  effect). No force while falling. Worked example: the `suspensionBridge`
  scene (§9.6), whose walker bounces and sways the rope bridge, and with
  breakable ropes (§5.4) a heavy one brings it down.
- **Lorentz force**: `q (E + v × B)` on a group of charged particles, the
  fields given as functions of position (a uniform field, or the exact
  field of circular current loops from elliptic integrals). It is applied
  as the Boris pusher would move the charge - half the electric kick, a
  rotation about B that keeps the speed exactly, the other half kick -
  folded into a force so that the integrator's `v += F/m·dt` lands where
  Boris puts it. A plain `q v × B` under semi-implicit Euler gains energy
  every gyration; this way a charge in a magnetic field keeps its energy
  however long it runs. So the force needs the step the integrator uses,
  and gyration must be resolved (`qB·dt/m` well under 1). Worked example:
  the `plasma` scene (§9.6), a magnetic bottle whose loss cone empties as
  `1 − cos θc` predicts, with the E × B drift when an electric field is on.
- **Space charge and Coulomb collisions**: a charged group's repulsion on
  itself is Coulomb's law, which for like charges with the same charge to
  mass is Newtonian gravity with the sign turned. It reuses N-body gravity
  (§5.2) with a negative constant. Each simulated
  charge can stand for many real ones (a macroparticle: same charge to
  mass, weight `W`, so `G = −k W q² / m²`). Its effect on the velocity
  distribution - the many small-angle scatterings that are a plasma's
  collisions - is a separate between-steps operator (Takizuka & Abe's
  binary collisions). Charges are paired at random within cells. Each pair's
  relative velocity is turned through a random angle whose spread follows
  from the cell's density, `ln Λ` and the step. Momentum and energy are kept
  exactly. It can be sped up by a factor, since real collision times are far
  longer than a scene runs. Pairing draws from its own seeded stream in a
  fixed order, so results don't depend on the thread count (§11). In the
  `plasma` scene (§9.6), collisions keep the bottle leaking after its loss
  cone has emptied. Space charge spreads the cloud, drives more out of the
  ends, and turns it faster round the axis. The repulsion isn't the shared
  grid: like gravity, Coulomb's force is long-range, so a hard-cutoff grid
  isn't valid for it (§9.3, §12.4). It's summed by a Barnes-Hut tree
  (§9.3), so the same cloud can be split into thousands of macroparticles
  (the weight scaled to keep its charge, the softening its spacing).
- **Charges of both signs** (new requirement, 2026-12-22): ions and
  electrons together - `Coulomb`, each species a group with its charge -
  attract each other and repel their own kind. One Barnes-Hut tree over all
  the charges, a far cell standing in with its net charge and its dipole
  about its centre, both softened as the pairs are: in a near-neutral
  plasma the force on a charge is the small difference of large pulls and
  pushes, so a cell acts mostly through how its charges are displaced. Its
  check is the plasma oscillation: a ball of electrons displaced from its
  ions oscillates as a whole at `ωp / √3`. Electrons aren't yet in the
  `plasma` scene's bottle (see `todo/TODO.md`).
- **Heat bath** (new requirement, 2026-12-21): holds a group at a
  temperature, live-editable, by Langevin dynamics - a drag `−γmv` and a
  random Gaussian kick `√(2γmkT/dt)` in each direction, which on average
  balance at `3/2 kT` of kinetic energy a particle. `γ` sets how tightly;
  at 0 it does nothing and the group keeps its own energy. The kicks are
  drawn from a stream seeded by the step and the particle's id, so they
  don't depend on visiting order or thread count (§11). Used with
  Lennard-Jones atoms (§5.1) in the `molecules` scene (§9.6).

- **Vortex particles** (new requirement, 2026-12-21): an inviscid flow
  carried by its vorticity. Each particle of a group carries a vorticity
  strength `α` (a vector, kept by the method by id), and the velocity
  anywhere is the Biot-Savart law's sum over them, softened over a core
  `σ` (the Rosenhead-Moore kernel): `u(x) = (1/4π) Σ αⱼ × (x − xⱼ) /
  (|x − xⱼ|² + σ²)^{3/2}`. The particles don't accelerate: each step sets
  their velocity to the flow's and moves them (second-order Runge-Kutta),
  and the flow stretches their vorticity, `dα/dt = (α · ∇) u`, from the
  same sum's gradient. Tracers (smoke) go wherever the flow takes them. It
  has the shape of softened gravity's sum, so it's summed by the same
  Barnes-Hut tree (§9.3), each cell carrying its strengths' sum at their
  centre weighted by their size - for the tracers; the particles' flow on
  each other is summed exactly by default, as the tree's slightly
  unsymmetric errors seed waves that, with no viscosity, break rings up.
  A wall is the method of images: each particle mirrored behind it with
  its strength reflected, so nothing flows through. Each target's sum is
  its own, so runs of them share the thread pool with the same result for
  any thread count (§11). The `smokeRings` scene (§9.6): one ring, two
  leapfrogging, or one spreading on a wall.

### 5.3 Custom forces `[stretch]`
Expression-defined force fields for cases not covered above, plus the
plugin escape hatch from §4.1 for arbitrary JVM logic.

### 5.4 Breakable forces

A spring or damper connection can be declared **breakable**. `breakThreshold`
(expression-capable — e.g. a maximum stretch/compression distance or force
magnitude) is the default/symmetric limit, checked every step; optional
`extensionBreakThreshold` and `compressionBreakThreshold` independently
override it for the stretched and compressed cases, mirroring the
direction-dependent stiffness in §5.1 — whichever isn't given falls back
to `breakThreshold`. Once the relevant threshold is exceeded, the
connection is permanently removed from the simulation for the rest of the
run. It does not reform.

- This pairs naturally with §5.1's asymmetric stiffness: a rope can have a
  finite `extensionBreakThreshold` (snaps under too much pull) while
  `compressionBreakThreshold` is left effectively unbounded, since a slack
  rope (`compressionStiffness ≈ 0`) has nothing to meaningfully break under
  compression in the first place.
- Breaking emits a discrete **event** into the per-frame state stream
  (§9.1), alongside the continuous particle and camera data, so a viewer
  can react (visual/audio cue) and a recorded run preserves exactly when
  and where each break happened. A spring/damper renderer (§10.2) can also
  show the break *coming* — a `breakProximity`-colored line gives a visual
  warning before the event fires, not just a reaction after.
- Since structural springs inside a surface are generated automatically
  from mesh topology (§7.1), marking them breakable is what makes a
  surface **tearable** for free — e.g. the flag from §7.3 tearing loose
  from its pole-side edge, or ripping mid-sheet, under a strong enough wind
  gust — without needing separate tearing logic.
- Removing a force can't inject energy, but its *neighbors* can still see a
  sharp force discontinuity the instant it's gone — a spring that was
  holding a taut connection back suddenly isn't, and the particles on
  either end can whip hard enough to trip the blow-up detector in §13.2,
  especially in a cascading tear. That's expected, not a bug, but it means
  breaking isn't quite the stability non-event it might look like.
- **Ordering**: if multiple connections exceed their threshold in the same
  step, all of them break simultaneously at the end of that step, using
  the forces computed at the step's start — not evaluated one at a time
  with forces recomputed in between. One-at-a-time evaluation would make
  the outcome depend on an arbitrary iteration order; end-of-step batch
  removal keeps it deterministic (§11) regardless of how breaks are
  discovered internally.
- Break checks happen once per **physics step** — i.e. once per sub-step
  when sub-stepping (§8, §13.1) is active, not once per rendered/recorded
  frame. This means a sub-stepped run can observe a break at a different
  moment than a non-sub-stepped run of the same scene would, since the
  physics is genuinely being evaluated at finer granularity — sub-stepping
  isn't a pure stability knob with zero behavioral consequence.
- **Truss member failure** (§5.1's truss, switchable per scene): a member
  yields in tension at its yield stress (plastic flow, the stretch kept),
  buckles in compression at a Rankine stress from its slenderness and then
  loses strength as it folds on (to 30% within 1% more shortening - what
  lets a collapse spread), and tears past a rupture strain; wire rope snaps
  at its breaking force. A member given a crush strain also tears once it
  has folded that much shorter - crushed, its end connections sheared off
  (the `demolition` scene's frame: 20%, its wall braces 5% - a buckled
  brace's connections fracture after a few percent). Torn members carry nothing and aren't drawn.
  A truss has no bending, so the `demolition` scene's beams and columns
  are each two pieces through a node at their middle, bending there
  (`BeamBending`, §5.1; updated 2026-12-22): half of each bay's slab rides
  on its beams' middles, so a floor's load bends them; a beam hinges at
  its plastic moment and, like a column, breaks once its hinge has turned
  0.05 rad - both pieces torn, as failure tears any member. (Before, a
  beam tore when either end's velocity changed by more than `√(2E/m)`
  within 20 ms - the slab's kinetic energy relative to it more than its
  three plastic hinges' energy through 0.05 rad, about 7.7 m/s; that rule
  remains as an option, off.) Turning
  failure off stops new failure without undoing what has happened. The
  `towerCrane`, `luffingCrane`, `gantryCrane`, `crawlerCrane`, `crawlerLuffingJib`, `guyDerrick` and
  `stiffLegDerrick` scenes' checkbox; the
  elastic lattice (§7) has its own.
- **Elastic lattice failure** (the `iBeam` scene's checkbox): each cube of
  the solid yields by von Mises - it carries a plastic strain, and past the
  yield stress that grows along the stress deviator just enough to bring it
  back (radial return, elastic-perfectly-plastic) - so plain tension yields
  at the yield stress and pure shear at `yield / √3`. The part of a cube's
  deformation that isn't an even strain (bending within the cube) yields
  separately past a quarter of the yield strain, or plastic hinges lock. A
  spring stretched past the rupture strain tears for good; cubes see a tear
  from the next step on, so the result doesn't depend on visiting order
  (§11).
  A truss member can also be cut on command (`Truss.cut`, between steps),
  which tears it exactly as failure would - how the `demolition` scene's
  charges work (§9.6).
- `[stretch]` Extending breakability to the custom forces in §5.3, or to
  constraints (§6) themselves (e.g. an anchor that gives way under enough
  load), rather than just spring/damper connectors.

### 5.5 SPH fluid

A named group of particles can be given **Smoothed Particle Hydrodynamics**
(SPH) behavior instead of, or alongside, the forces above — the CPU/Kotlin-
engine counterpart to a GPU compute-shader fluid solver, reusing this
project's existing `Force`/spatial-partitioning machinery rather than adding
a second, viewer-side physics stage (§9's decoupled simulation/visualization
architecture keeps the viewer a thin generic renderer). Each particle's
local density is estimated from nearby group members via a smoothing kernel
(`smoothingRadius`), compared against a target `restDensity` to derive a
pressure force that pushes overcrowded regions apart, plus a `viscosity`
force that damps relative velocity between neighbors — Müller et al. 2003's
real-time formulation. Pressure is clamped to non-negative, trading away
genuine (but real-time-unstable) SPH surface tension for a free surface that
settles instead of collapsing into clumps.

Reuses the same spatial-partitioning index collision broad-phase already
uses (§9.3's "shared spatial partitioning" intent) for neighbor search,
since SPH's smoothing radius is exactly the kind of real, physical cutoff
that index is valid for — unlike N-body gravity's unbounded pairwise sum.
Containing the fluid (a box, a basin) is not a separate mechanism: it's
ordinary colliders (§12) — typically a floor plus walls — targeting the
fluid's group through the existing collision system, the same as any other
particle group.

`restDensity`, `gasConstant`, `viscosity`, and `smoothingRadius` are tightly
coupled to the scene's own particle spacing and mass — a value borrowed from
real water (1000 kg/m^3) describes a spacing/mass this simulation isn't
using, and plugging it in directly starts the fluid far from its own
kernel's actual equilibrium, exploding or collapsing on the first step. A
scene author is expected to measure `restDensity` from the packing they
actually build (evaluate the kernel once against a real interior particle of
the initial lattice) rather than guess a textbook figure — see the
`buildFluid` worked example.

Each particle's density, then its force, depends only on that step's
positions, so both passes can run in parallel slices (an optional
executor) and give the same result bit for bit as one thread (§9.3, §11).

Worked example: the `damBreak` scene (§9.6) - a water column behind a gate
in a narrow flume, released into a surge that crosses an obstacle and
climbs the far wall. Walls containing a fluid should have no Coulomb
friction: friction on each particle holds a thin advancing sheet still.

**XSPH velocity smoothing** (Monaghan 1989), optional and called once a
step after integration: each particle's velocity moves a fraction ε of the
way toward its neighbours' kernel-weighted mean. It conserves momentum
(each pair's exchange is equal and opposite) and keeps the water moving
coherently - in particular it stops a few particles squeezed out of water
piling into a corner from being launched far faster than the water around
them (the dam break's far wall: a jet 3.4 m high with ε = 0, about a metre
with ε = 0.03). It reuses the step's own neighbour lists and densities, so
it costs about a third of the force pass, not a second one.

**Sticky, stretchy liquids** (new requirement, 2026-12-21): Clavet,
Beaudoin and Poulin 2005's viscoelastic particle fluid, for water, honey
and slime - a stepper of its own, working on positions rather than forces:
each step predicts the particles' positions, relaxes them, and takes their
velocity from how far they went. **Double density relaxation**: a density
and a *near* density from each particle's neighbours within `h`; the
pressure goes negative where the liquid is thin and pulls it together -
surface tension, so a blob rounds up - and the near pressure keeps
neighbours apart. **Viscosity**: a pair loses some of its speed toward or
away from each other, linearly (both ways - Clavet's only closing, which
leaves a slumping heap unslowed) and quadratically (closing only).
**Springs** for elasticity: they form between neighbours at their
distance, give way plastically once stretched or squeezed past a yield
ratio, and are gone once their rest length passes `h`, so a strand
stretches and holds, then snaps. **Walls** are planes with friction,
optionally sticky - liquid near one is pulled onto it, so it hangs from
a ceiling. Neighbours come from the shared spatial grid (§9.3); the
relaxation is Gauss-Seidel in the group's order on one thread, and
springs are kept in the order they formed, so the result is fixed (§11).
The `stickyFluid` scene (§9.6): a layer under a shelf, a block dropped
in a box, or a stream poured from a nozzle (new requirement, 2026-12-22)
into a drain that takes the liquid away - particles made and removed as
it runs (§14) - whose water jet pinches off into drops below it. **Slime**
is a Maxwell fluid: stiff springs that give way with no yield, but slowly,
so it's elastic over a fraction of a second and flows over seconds - it
creeps into a strand and drips from a shelf it holds hard enough not to
peel off whole, and dropped, it lands in a mound rather than splatting.

### 5.6 Flocking

A named group can be given **self-propelled flocking** behaviour: each
member steers itself, like a bird in a starling murmuration. The steering
terms are:

- **Topological neighbours.** Each bird responds to a fixed *number* of
  nearest flockmates (`neighbours`, 7 by default), however far apart they
  are, rather than to everything within a radius. Ballerini et al. (PNAS
  2008) measured about 6-7 for real starlings. This is what keeps a
  stretched, thinning flock together. `perceptionRadius` only caps how far
  a bird can see at all.
- **Separation, alignment and cohesion** over those neighbours, after
  Reynolds' boids.
- **Cruise speed.** Each bird relaxes back toward a preferred speed.
- **Roost attraction.** Birds are pulled back horizontally toward a roost
  centre once outside a radius, and vertically toward its altitude, so the
  flock stays over its site. This follows Hildenbrandt, Carere & Hemelrijk
  (2010).
- **Predator evasion.** Birds flee any member of an optional predator group
  within a flee radius.
- **Limited field of view.** An optional blind cone behind each bird
  (`blindAngle`): its neighbours for alignment and cohesion are the nearest
  birds it can see. Hemelrijk & Hildenbrandt (PLOS ONE 2011) use 2 × 45°.
  Separation still works all round, from every bird within the separation
  distance; a blind separation leaves only the bird behind braking, and the
  flock flies slow.
- **Banked turns.** A bird turns by tilting its lift, so its sideways
  steering is capped at `(g cos(pitch) + upward steering) × tan(maxBankAngle)`:
  pulling up allows a harder turn, and a bird diving faster than gravity
  can't turn. 90° turns the cap off.
- **Rolling takes time** (optional, `rollInTime`/`rollOutTime`). Each bird
  carries its own bank angle, easing toward the bank its steering asks for
  (faster rolling in than back out, after Hemelrijk & Hildenbrandt's 10:1
  weights), and its sideways steering is whatever that bank gives. This is
  per-bird state, so the force is a stateful force whose state a checkpoint
  carries (§9.5); each bird's angle is touched only by the chunk computing
  it, so determinism holds (§11).
- **Lift goes with speed squared** (optional, `liftScalesWithSpeed`): banking
  tilts a fixed lift, so a banked bird sinks, as in Hildenbrandt et al.
  (2010), and so does a slow one; gravity then also acts along the path, so
  climbing costs speed and diving gains it.

Every term is an acceleration, and the total is capped. No gravity applies
except through the lift option above, since lift balances it. Every weight is live-editable (§10.4).

A companion **pursuit** force makes a predator group chase the nearest
member of a target group. It hunts in bouts: it rests, optionally waiting at
a rest point, then chases. That gives the flock time to re-form.

The k-nearest search is exact and is added to the same spatial grid that
collision broad-phase and SPH use (§9.3's "shared spatial partitioning").
It searches outward ring by ring, visiting only each ring's shell of cells,
breaks distance ties by id (§11), and can skip ids a filter rejects (the
blind cone).
Each bird reads only the state at the start of the step, so the work
strides across chunks (§9.3), and results are bit-identical for any chunk
count or thread count.

Worked example: `buildMurmuration` and the `murmuration` scene (§9.6).
Starlings fly at 10 m/s with about 1-2 m between neighbours, and a falcon
makes passes. The scene's dusk sky and solid dark dots use §10.2's scene
sky color and solid particle colors.

**Agents that change a shared field (stigmergy).** Self-propelled agents
can also steer by a field they lay down themselves, rather than by each
other: a grid of concentrations on the ground that agents deposit into,
sense ahead of themselves, and that evaporates (a half-life) and diffuses
between steps. Ants foraging are the worked example (`antColony`, §9.6):
two trail pheromones, one laid while searching (pointing home), one while
carrying (pointing to food), each agent turning toward the stronger of its
two antennae when the difference is above what it can smell. A field can
also repel: ants that find a source exhausted go home laying a "no entry"
mark that cancels the attractive trail where it lies, so the colony leaves
a dead trail without waiting for it to fade. The world the agents act in
can change too - new food sources appear at random, from their own seeded
stream so the agents' stream is untouched. The agents
are ordinary particles moved by a steering force (velocity relaxed toward
the heading at walking speed); headings, sensing and depositing run
between steps in a fixed order with one seeded random stream, so results
don't depend on the thread count (§11). A field is not a force and isn't
drawn as particles: the scene shows it by tinting a ground mesh's vertex
colours (§10.2).

**Agents that live, eat, divide and die (§14).** The same between-steps
behaviour can create and destroy the agents themselves: the worked example
is a bacterial culture (`bacteria`, §9.6).
- **Grazers** take up a nutrient field (a non-evaporating `PheromoneField`
  in agar) at the Monod rate, `μ m N / (K + N)`, losing `1/Y` of it for
  each unit of growth. Cells from an old culture lag before growing at
  their best (Baranyi's model: a readiness `q` that grows at `μ`, the
  growth rate scaled by `q / (1 + q)`). A daughter stays stuck to its
  mother by an adhesive bond (a spring that tears if stretched), and stuck
  cells don't glide, so a clone grows as a colony.
- **Hunters** engulf smaller cells they touch, including smaller hunters,
  gaining a fraction of the prey's mass and spilling the rest back. Some
  starving hunters encyst: dormant, still, respiring a tenth as fast,
  until prey comes within reach.
- **Every cell** respires its upkeep. It divides into two halves at twice
  a newborn's mass, and dies under half of one, its mass going back to the
  agar.
- **Mass and size.** Each cell's mass and radius are particle properties,
  set as it grows. Division spawns a particle and death or being eaten
  destroys one, through the usual lifecycle and group cleanup (§14).
- **Conservation.** In a closed chamber, cells + nutrient + respired is
  exactly conserved. Fed, drops of nutrient land at random, and a kind
  that has all but died out drifts back in at the edge.
- **Determinism.** Decisions run serially in id order from one seeded
  stream, so the result doesn't depend on the thread count (§11).

**Agents following a road.** Agents can also be held to a path and steer
only along it, each reacting to the one ahead: cars on a ring road, each
driven by a car-following rule (the Intelligent Driver Model), the force
being that rule's acceleration along the road plus what holds the car to
its lane. The first worked example is the `ringRoad` scene (§9.6),
Sugiyama's experiment, where a jam forms with no bottleneck because evenly
spaced traffic at that density is unstable; one car under a smoothing rule
can keep it from forming.

The same holds on a network of roads (the `traffic` scene, §9.6): each road
is one-way, and a two-way street is two roads side by side. A road is a stretch of a path (lines, arcs, Béziers - curvature taken from
each piece's own formula, so the centripetal force is smooth) with lanes at
offsets, each lane linking at its end to a lane of the next road, directly
or through a junction connector built from one lane's end to the other's
start. Drivers follow the car ahead in their lane - or a red light, or the
end of a lane that doesn't go their way - and change lanes by MOBIL (gain
in acceleration net of the cost to the drivers behind, and safe for the one
cut in front of). Each picks its next road by weights as it comes onto a
road, so it has that road to get into lane, and gives up and goes another
way if it can't; a driver stuck at a lane's end is let in. Or, with
**routes** (new requirement, 2026-12-22), each driver heads for a
destination road, drawn by weights for the trip from where it is (the
town's: by length, 15% of trips crossing between highway and town), and at
each fork takes the next road on the quickest way there at the limits - a
next-road table from Dijkstra, built once - picking another destination on
arrival; a missed turn just reroutes from wherever it leads. A routed driver
first at its line, stopped a minute with no room past the junction, goes
another way that has room, which breaks gridlock rings of left-turn lanes
round a block. The viewer draws each vehicle as a car body (a body, a glass
cabin, wheels) or a lorry (a cab and a box), pointing along its lane and
coloured by its speed (`carGlyphs`, §9.1's frame: a heading and a length
per particle, the heading given rather than taken from the velocity, so a
car stopped at a light still points the right way). Signals are fixed
time with amber and all-red - or **actuated** (new requirement, 2026-12-22):
a detector zone before each stop line, where any car calls its phase and a
car moving through holds the green a passage time more, between a minimum
and a maximum green; the green ends on a gap or at its maximum, only if
another phase is called (resting in green otherwise), and uncalled phases
are skipped. A stopped car doesn't hold the green, so a queue that can't
get out past the junction doesn't waste it. The controller runs serially
in the network between steps, its state the network's. Amber is decided once, and a driver who goes on
the amber may still go only while the junction is all red. Nobody enters a
junction without room beyond it. A connector can give way to others: a left
turn across oncoming traffic waits at its line until none of the oncoming
straight-on connectors has a car on it, and nobody heading into them would
reach their line within a critical gap (4.5 s, after the Highway Capacity
Manual's 4.1 s for a left turn). Oncoming drivers who are stopping at their
own line don't count, nor does anyone queued behind them, so turners clear
when the oncoming traffic stops for the amber. At a signal, on green, the
first turner pulls into the junction while the oncoming stream goes by and
waits there, a third of the way along its connector, short of the oncoming
lanes (new requirement, 2026-12-22) - past its line, so it clears on the
amber even if the light changes - and one more only once it's gone. A connector can also have a
phase of its own at the signal of the road it leaves - a turn arrow: the
town's crossroads gives each street's left turns a protected arrow, from a
left-only lane, before the street goes straight on. The town's loop is
two-way too, each carriageway a road on its own path concentric with the
loop (so distance along a road is distance along its lanes, round corners
too); where a street meets it, the outer carriageway's lefts into the street
give way to the inner one's straight-on and right turns. Lane changes glide over: the lane spring's
target moves smoothly to the new lane. All decisions are made between steps
in a fixed order (lane changes applied one by one), so results don't depend
on the thread count (§11).

## 6. Constraints

A constraint pins some aspect of a particle's state, overriding what the
force/integration step would otherwise produce:
- **Fixed position**: particle does not move (e.g. a flag's pole-side edge).
  Position may itself be an expression of time, allowing controlled/scripted
  motion (e.g. shaking the pole) `[stretch]`.
- **Fixed velocity**: particle moves at a constant (or expression-defined)
  velocity regardless of forces acting on it.
- **Fixed force**: a specific external force is always applied to the
  particle in addition to (or instead of) computed forces — useful for
  actuators or scripted disturbances.

Constraints are declared per-particle or per-group, same selector mechanism
as forces. Particles under a **fixed position or fixed velocity** constraint
are treated as infinite mass in collision response (§12.5) — they can't be
pushed by a collision, only push back. A **fixed force** constraint is
excluded from this rule: it doesn't pin any state, it's just an externally
supplied force term, so a particle with a small constant thruster force
attached must still behave as normal (movable, non-infinite) mass in
collisions.

A fixed position can also be driven: the `earthquake` scene's column bases
(§9.6) each keep their starting position plus the ground's displacement at
the end of the step, and move at its velocity - the finite difference of
that displacement over the step, as for a moving collider (§12.5). They're
pinned in collision response like any fixed position. The building's
damping is measured against the same moving ground (mass-proportional
damping of each node's velocity relative to it), so it damps the sway, not
the riding along. The ground moves three ways: seeded synthetic shaking (two
horizontal components, the second at 0.85 of the first, and a vertical one
at two-thirds of the horizontal peak, quicker), or a recorded accelerogram -
the 1940 El Centro record's three components (north-south, east-west and
vertical, from the same USGS record), its acceleration integrated exactly
between samples after a quadratic baseline correction, all scaled by the one
factor that brings the stronger horizontal to the strength asked for. The
building is braced steel, a steel moment frame, or a reinforced concrete
moment frame. The concrete frame uses cracked stiffness per ACI 318
(columns 0.70 Ig, beams 0.35 Ig). Its bars carry tension and its concrete
crushes in compression, and its hinges lose strength at 0.05 rad (ASCE 41).
Its columns can fail in shear (new requirement, 2026-12-22): a column's
shear is what its end moments drive through it, each end capped at the
column's plastic moment, checked along each face against ACI 318's
`Vc + Vs` at its present axial load. A column failed in shear carries no
moment, but stands until its storey has drifted past Elwood and Moehle's
drift for its axial load; then it lets go of it. A modern frame's close
hoops make it stronger in shear than in bending, so it never fails this
way; a fifth choice, a 1960s concrete frame - the same sections and bars,
with ties sized for gravity alone - fails in shear first.

## 7. Surfaces

A **surface** is a set of triangles whose three vertices are each a
particle reference. Surfaces let a mesh of particles be treated as a
continuous sheet for rendering and for forces that need a surface (area,
normal) to act on — most importantly wind pressure.

### 7.1 Structural forces
Surfaces are typically held together by springs+dampers along triangle
edges (structural + shear + bend springs, the standard mass-spring cloth
model) — declared using the same spring/damper primitives from §5.1,
generated automatically from the mesh topology rather than listed edge by
edge.

### 7.2 Surface forces (wind pressure)
Wind (and other field forces) can act on a triangle as a whole: force is
computed from wind velocity relative to the triangle, its normal, and its
area, then distributed to the three vertex particles. This is what makes a
flag "catch" the wind rather than each vertex reacting independently.

Two requirements this depends on: the force must be **two-sided** — a
fluttering flag flips which way its triangles face many times a second, so
the pressure calculation has to use the sign of (wind · normal) rather than
assuming the normal always points into the wind, or the flag would stop
catching wind mid-flap. And triangles generated from a surface's mesh
topology (§7.1) must have **consistent winding order**, so every triangle's
normal points the same logical way (e.g. outward) — inconsistent winding
would make neighboring triangles compute wind force in opposite directions
for what's supposed to be one continuous sheet.

Two optional refinements. **Skin friction**: a drag along the triangle,
proportional to the square of the relative wind's part along it — a flag
streams edge-on to the wind, so the pressure alone hardly pulls on it, and
this (its skin friction and flutter drag together) is what loads it from
the hoist as the wind's square. **A height profile**: the wind velocity
scaled by a function of height at each triangle — e.g. the logarithmic
slowing toward the ground over terrain of a given roughness length, so
cloth lying on the grass isn't blown as hard as a flag on a pole. **Gusts**:
a fluctuating velocity that varies from place to place, added at each
triangle's centroid - e.g. eddies carried downwind with the wind (Taylor's
frozen turbulence), which drive the travelling waves that make a flag snap
at its fly. A steady, uniform wind leaves a flag in a gale streaming nearly
flat.

This pressure model is quasi-steady: it can't produce a moment that grows
with how fast a section twists, so it can't reproduce aeroelastic
**flutter** (the Tacoma Narrows mechanism). That is a separate,
deck-specific force: a self-excited twisting moment per deck cross-section
in Scanlan's flutter-derivative form (`M = ½ρB⁴ω·A2*(Vr)·α̇`, with `A2*` a
function of reduced velocity `Vr = U/(fB)` that crosses from stabilizing to
destabilizing), applied as a pure couple across the deck, reading its wind
speed from the same wind expression, and saturating at large twist so it
reaches a limit cycle rather than diverging. Its coefficients are fitted
per scene, not general. Because flutter derivatives depend on frequency,
the force can take the structure's twist mode shapes and frequencies and
give each mode's share of the motion its own reduced velocity, so a
stiffer mode goes unstable at a higher wind than a softer one; without
them it uses one frozen frequency. A scene can draw it as per-slice arrows
colored by whether the moment is feeding the twist or damping it (§10.2
arrows may carry a per-arrow color, and a scene may ask for a force's
arrows to start shown).

Breaking (§5.4) on a mesh can be specified as a **strain** - a fraction of
each edge's rest length - so one material limit applies to edges of any
length, and a scene may break a whole group of mesh edges at once between
steps (e.g. a bridge bay tearing apart once both its girders have failed).
A surface force that pushes on triangles (wind) can be told to stop
pushing on triangles whose corners are no longer held together.

### 7.3 Worked example: a flag

> A rectangular grid of particles forms a triangulated sheet. Particles
> along the left edge are constrained to fixed positions along a pole.
> Structural/shear/bend springs hold the sheet's shape. A wind force with
> time-varying direction and strength acts on every triangle. Run in
> real-time viz mode to watch it ripple.

This scenario should work as a first-class example in the eventual example
library — it exercises surfaces, constraints, structural springs, and
variable field forces together.

*(New requirement)* Extend this worked example with a pole and a rope,
replacing the flag's current direct pole-edge attachment:
- **Pole**: the flag stands beside a vertical pole, the same composition
  §4.5's shape library already supports — `buildFlagpole` (a static line
  of particles pinned with `FixedPosition.atCurrentPositions`, purely a
  visual/structural anchor) placed next to a `buildFlag` instance, as
  `MultiShapeScene` already demonstrates. Not physically connected to the
  flag today; that connection is exactly what the rope below adds.
- **Rope**: a new flexible connector (spring-chain of particles, the same
  primitive already used for e.g. §9.4's drag chain) whose top end is
  fixed to the pole's *top* particle and whose bottom end is fixed partway
  up the pole (not at the base) — a halyard-style loop, not a straight
  line down the pole's full height.
- **Flag attachment**: the flag's pole-side edge attaches to the rope's
  *top* portion (the segment nearest the pole's top), not directly to the
  pole itself the way it does today via `FixedPosition.atCurrentPositions`
  on that edge. This makes the flag's attachment dynamic — it can now
  sway with the rope — rather than rigidly fixed, a real behavior change
  to the existing worked example, not just an added decoration.

## 8. Time Control & Integration

- Simulation `duration` (s) and `dt` (fixed timestep, s) are required
  top-level YAML settings.
- **Integration method** is configurable: semi-implicit (symplectic) Euler
  as the default (stable and cheap for spring systems), with RK4 available
  for higher accuracy `[stretch]`, and explicit Euler available for
  teaching/comparison purposes `[stretch]`. See §13.1 for the stability
  limits this default is subject to and when to reach for the alternatives.
- **Sub-stepping**: stiff spring systems (e.g. taut flag cloth) may need a
  smaller physics dt than the recording/render dt — sub-stepping should be
  supported so visual/recording rate and stability rate can differ
  `[stretch]`. Not a pure stability knob with no other effect, though: it
  changes how often physics is actually evaluated, which changes exactly
  when a break threshold (§5.4) gets crossed.

## 9. Execution Modes

### 9.1 Real-time / interactive
Simulation steps and a viewer renders it live. Time control (pause,
speed multiplier, step-once) is expected. The sim engine and viewer are
**decoupled**: the engine exposes state through a stable interface — a
WebSocket using a compact binary framing (not JSON, since particle state
is high-frequency and the bandwidth/parse cost would otherwise bite at
large N and in drag-interaction latency, §9.4) for the web (three.js)
viewer (§10), the sole first-class viewer — so the engine never assumes
anything about who's attached. A native viewer **[DROPPED, 2026-11-30]** would have reused
this same protocol; should one ever return, it should reuse this same protocol (over localhost, or in-process) rather
than getting a second interface — decoupling the engine from any specific
viewer is still the point, even with only one viewer being built now. Each
frame of state carries continuous data
(particle/surface state, the computed camera pose from §10.1) plus
discrete **events** (e.g. force breaks, §5.4, and particle spawn/destroy,
§14.2), so viewers and recordings have one channel to consume rather than
several. Named forces with an active renderer (§10.2) also contribute
their current value (e.g. a spring's live stretch/force magnitude, a
wind sample) to this same stream — forces have no other presence in the
state stream otherwise, so this only costs anything for a force someone
actually chose to visualize.

For interactive mode specifically, this interface is **bidirectional**: the
viewer also sends a small set of input commands back to the engine —
currently just picked-particle drag targets (§9.4) — rather than being a
pure one-way broadcast. Manual camera control (§10.1) does *not* go through
this channel; it's resolved entirely on the viewer side, since it never
affects the simulation itself.

**Pacing policy**: real-time mode targets sim-time tracking wall-clock time
1:1. If the physics can't keep up, the engine never skips or coarsens
physics steps to catch up — that would silently break determinism (§11).
Instead it falls behind and lets rendered/recorded frames drop (the viewer
shows the most recent state it has, rather than every step), which costs
smoothness, not correctness. The interactive loop paces against absolute
frame deadlines, so a late frame is made up by not sleeping before the next
(never by skipping steps), and only a loop more than a few frames behind
gives up and restarts its deadlines. A frame is a fractional number of
steps when `dt` doesn't divide it (2 ms is 8.33 steps a frame); the
remainder carries to the next frame, so the steps still add up to real
time. After a scene switch or restart the
viewer ignores frames still in flight from before it, so the old scene's
camera and clock don't leak into the new one. A `duration` (§8) is required for a run, so an
open-ended interactive session with no fixed end is `[stretch]` — for now,
set a long `duration` and pause/step manually via the time controls above.

### 9.2 Batch / record-and-playback
For large particle counts where real-time computation isn't feasible, the
engine runs headless, computing and storing per-frame (or per-N-frames)
particle state to disk. A separate playback viewer then scrubs/plays the
recorded run — same viewer, decoupled from live vs. recorded source.
- **Recording format: Arrow IPC *File* format, sharded** into fixed-size
  chunks (e.g. one file per N frames) — not Parquet, and not a single
  unsharded stream. Each frame is one record batch, written incrementally
  as it's produced (unlike Parquet, which is organized around row groups
  and doesn't append naturally frame-by-frame during a long headless run).
  The File format's footer gives real random-access seeking — necessary
  for playback scrubbing (§9.4) — without a custom index; pure Arrow IPC
  *streaming* format has no footer and can't seek, which rules it out
  despite being simpler. **Sharding** is what makes this robust to a long
  run crashing mid-write: an Arrow IPC File is only readable once its
  footer is written, so an unsharded file would lose everything if the
  process dies before closing; sharding bounds the loss to at most one
  in-progress shard, with everything before it staying valid. A shard
  boundary is also where a full state checkpoint is written (§9.5).
  Scrubbing to frame N is shard arithmetic (fixed frames/shard) plus that
  shard's own footer lookup.
- **Every frame carries an explicit particle-id column**, not just a
  per-frame alive-set flag — positional identity across frames can't be
  relied on once particle count is dynamic (§14), so a given row has to
  say *which* particle it is, not just that some particle occupies that
  slot this frame.
- `[stretch]` **Parquet export**: after a run (or from its shards),
  convert to a single Parquet file for pandas/Spark-style analytical
  tooling — this is where the original "readable by non-JVM tools"
  motivation lives, without forcing the live write path to fight Parquet's
  row-group structure or pulling `parquet-mr`'s heavier dependency
  footprint into the recording hot path. Arrow IPC files are already
  directly readable from Python via `pyarrow` without this conversion, so
  export is a convenience, not the primary interchange mechanism.
- Selective recording: choose which attributes to persist (position always;
  velocity/mass/force optional) to control file size `[stretch]`.
- `[stretch]` Compression (Arrow IPC supports LZ4/ZSTD natively via writer
  options) and/or delta-encoding between frames.

### 9.3 Performance for large N
- **Particle memory layout**: physics-hot per-particle fields — position,
  velocity, acceleration, mass, radius — are stored as **struct-of-arrays**
  (parallel primitive `DoubleArray`s indexed by particle slot), not one
  object per particle. On the JVM, object-per-particle means an object
  header plus a separate heap object for each `Vector3` field, which costs
  GC pressure and cache-unfriendly pointer chasing in exactly the loop
  that runs every step for every particle. This is the single decision
  that determines whether the 50,000-particle example in §10.2 is actually
  reachable, so it's made now rather than left to a later refactor.
  - **Particles are referenced everywhere by their stable `id` (§4.2),
    never by object reference** — forces, constraints, groups, and
    renderers already operate on ids/selectors, not particle objects. This
    is what keeps the SoA decision from leaking into every other system:
    nothing outside the storage layer ever holds a direct reference into
    it, so the backing representation can be optimized without touching
    anything downstream.
  - An internal `ParticleStore`-type abstraction owns the backing arrays
    and exposes id-keyed accessors. The Kotlin DSL's particle builder
    (§4.3) reads and writes through a thin per-particle handle backed by
    it, so `position = Vector3(...)` in DSL code (as in the §4.3 example)
    still reads like an ordinary field assignment despite writing into SoA
    arrays underneath.
  - **Sparse/cold per-particle data** — tags, per-particle renderer
    overrides, the `[stretch]` custom-attribute bag (§3) — does *not* need
    this treatment. It's not iterated every step for every particle, so an
    ordinary id-keyed map is fine and considerably simpler than forcing
    everything into parallel arrays.
  - **Spawn/destroy** (§14) needs an id→slot indirection: ids are never
    reused (§14.3), but slot indices in the backing arrays should be, via
    a free-list of reclaimed slots, to avoid unbounded array growth over a
    long-running emitter-heavy simulation.
- Pairwise forces (N-body gravity, and naively, spring lookups) are O(n²)
  without care. **Collision** (§12.4) now has a uniform-grid broad phase
  (`particlesim.collision.SpatialGrid`) — done, not `[stretch]`, since a
  concrete scenario (`SpatialGridDebugDemo`, 2000 particles) made the
  brute-force cost real. **N-body gravity does not share this structure**,
  a deliberate revision of this section's original plan: a uniform grid is
  *exact* for collision (a hard physical cutoff — two spheres can only
  overlap within `radiusA + radiusB`, so cell size just needs to exceed
  that and nothing is ever missed) but gravity sums a contribution from
  every pair with no cutoff at all, so handing it only grid-neighbor pairs
  would silently drop every long-range term — a correctness bug, not "a
  suboptimal cell size," which is what this section originally assumed.
  Accelerating gravity at scale therefore needs its own structure —
  Barnes-Hut (aggregating distant mass rather than dropping it) rather
  than a second, differently-tuned grid. Done (`BarnesHutGravity`): an
  octree whose cells each know their mass and centre of mass; a cell seen
  under an opening angle θ (0.5 by default: a few parts in a thousand)
  acts as one particle at its centre, so a force costs `n log n`, not `n²`.
  Each fixed chunk builds the same tree from the group's members in order
  and sums the force on its own share, so the result doesn't depend on the
  thread count (§11). The pair sum stays for small groups and exact
  momentum.
- **Multi-threaded force accumulation, without sacrificing determinism**
  (§11): naive parallel reduction — multiple threads racing to add into a
  shared per-particle force accumulator — is not reproducible, since
  floating-point addition isn't associative and the arrival order depends
  on OS thread scheduling. The fix is **fixed-chunk deterministic
  reduction**: partition the particle/pair set into a *fixed number* of
  logical chunks — a constant, independent of how many threads or cores
  are actually available — where each chunk accumulates into its own
  private per-particle accumulator array (cheap given the SoA layout
  above: just more `DoubleArray`s indexed the same way). Once every chunk
  finishes, chunks are summed into the final per-particle force in fixed
  chunk-index order, regardless of which thread finished which chunk when.
  Result: bit-identical output for a given seed and chunk count, on any
  machine — not just reruns on the same one — for the cost of a few extra
  arrays and an ordered merge pass, not a re-architecture.
- Particle count is not necessarily fixed for the duration of a run (§14) —
  spatial partitioning and any preallocated buffers need to support
  insert/remove, not just a static build at `t = 0`.
- `[stretch]` GPU compute (e.g. via a compute shader) for very large N.

### 9.4 Interactive particle manipulation

In real-time mode, a viewer can let the user click-select a particle and
drag it with the mouse to see how that motion propagates through connected
forces (springs, surfaces) to the rest of the system — a direct way to
probe a simulation's behavior without editing YAML/Kotlin and re-running.

- **Picking** (raycasting from screen space to the nearest particle) is
  resolved entirely on the viewer side, using state it already has — the
  engine doesn't need to know about cameras or screen coordinates.
- **While held**, the picked particle is driven exactly like a fixed-
  position constraint (§6), except the target position comes from the live
  input stream (§9.1) each frame instead of an expression — reusing the
  existing constraint mechanism rather than adding a parallel one. Each
  drag target the viewer sends is stamped with the **physics step index**
  it's meant for, not just a wall-clock timestamp — necessary for a
  recorded run to replay the drag against the exact same step it actually
  happened on (§11), since viewer frame rate and physics step rate aren't
  the same thing.
- **On release**, the constraint is removed and the particle's velocity is
  set from its recent drag motion (estimated from the last frame or two of
  positions), so letting go while moving imparts a natural "throw" instead
  of a dead stop.
- Only meaningful with a live engine attached — applies to §9.1, not
  headless batch runs (§9.2). For a recorded run to replay exactly when it
  included drag input, the drag targets themselves must be part of what's
  recorded, same as any other event affecting the run (§5.4).
- ~~`[stretch]` Forking~~ **[DROPPED, 2026-11-30]**: scrub a recorded playback to a chosen frame and
  branch off into a new live interactive session starting from that
  recorded state, rather than manipulation only being available during the
  original live run. Built on the checkpoint mechanism in §9.5, not the
  per-frame recording alone — see there for why.

### 9.5 Checkpointing

A **checkpoint** is a complete, resumable snapshot of simulation state at
one instant — categorically different from §9.2's per-frame recording,
which is rendering-oriented (positions/attributes over time for playback)
rather than a full internal-state dump. Two things depend on this being a
real mechanism rather than something inferred from playback data: resuming
a long batch run after a crash (§13.2), and forking a new live session off
a recorded point (§9.4, `[stretch]`).

- **Cadence**: a checkpoint is written at every recording shard boundary
  (§9.2) — reuses the recording's existing periodic sync point rather than
  a second independent schedule.
- **What's captured**: full per-particle state (id, position, velocity,
  spin - angular velocity and orientation, §12.5 - radius, `spawnTime`, `lifetime`), current group membership (§4.2 — this
  is dynamic and can't be rederived from the static YAML/Kotlin definition
  alone, since emitters mutate it at runtime), the set of already-broken
  spring/damper connections (§5.4 — a one-way runtime mutation not present
  in the original definition), each emitter's spawn-accumulator phase and
  RNG sub-stream state (§14.1, §11), each custom emitter's own state
  (§14.1 - e.g. the fireworks launcher's random streams, shells in flight and
  per-star bookkeeping, as plain values it captures and restores itself),
  each stateful force's own state by force name (e.g. flocking's per-bird
  bank angles, §5.6), and the current sim time `t` / physics step index.
- **What's deliberately *not* captured, because it's cheap to recompute**:
  mass — a pure function of `(t, particle state)` per §3, recomputed on
  resume rather than stored — and the particle store's internal slot/
  free-list bookkeeping (§9.3): since everything outside the store already
  references particles only by stable `id`, never by slot, the store
  rebuilds itself from the checkpoint's particle list in any order.
- **Format**: the bulk per-particle data is naturally columnar, so it
  reuses the same Arrow IPC tooling as §9.2, plus a small JSON sidecar for
  the non-columnar scene metadata (broken-connection pairs, per-emitter
  state, `t`, format version) — avoids a third serialization format for
  one small piece of state.
- **Resuming a batch run** (§13.2): restart pointing at the last complete
  checkpoint plus the same simulation definition; the engine reconstructs
  state and continues stepping, appending a *new* shard rather than
  touching the (possibly corrupt) interrupted one.
- ~~**Forking from playback**~~ **[DROPPED, 2026-11-30]** (§9.4; kept for the record): because determinism (§11) holds
  exactly — including under multi-threading, per §9.3's fixed-chunk
  reduction — a fork doesn't need a checkpoint at the precise requested
  frame. It resumes from the nearest earlier checkpoint and
  deterministically fast-forwards to the target frame (reproducing the
  recorded frames exactly along the way) before handing control to live
  input. This is what makes the fork idea buildable on a bounded number of
  checkpoints instead of needing one every single frame.

### 9.6 Scene library & switching

A **scene library** is a named catalog of complete, runnable simulations —
every worked example and demo this project builds belongs in it, present
and future — distinct from §4.5's shape library: a shape is a composable
*fragment* (particles/forces/constraints/surface/colliders) meant to be
instantiated one or more times *into* a larger scene; a scene-library
entry is a whole simulation in its own right, including things a shape
doesn't carry — spawn/emitter logic (§14.1), interactive drag rules
(§9.4), scripted camera (§10.1), and its own registry (§10.3). The
simplest possible scene-library entry (a single shape run standalone,
nothing else) is a special case of the general one, not the general case
itself.

- **Selectable and switchable at any time**: the running viewer offers a
  picker (§10.3) listing every scene in the library by name; choosing one
  tears down whatever's currently running and starts the chosen scene from
  its initial state, without dropping the viewer's connection or requiring
  a page reload — the same connection just starts receiving frames from a
  different simulation. Deliberately not "restart the process and
  reconnect": an interactive session is meant to survive a scene change
  the same way it already survives §9.1's pause/step/speed controls.
- **What a switch resets**: sim time `t`/step back to zero; the particle
  store/groups/forces/constraints rebuilt from the new scene's own
  definition (never merged with the old one); the registry (§10.3)
  rebuilt to match; the camera reset to the new scene's own scripted pose
  (§10.1), if it has one. Viewer-side ephemeral state the new scene has no
  way to know about — selection, hidden-group/-surface toggles, the event
  log — is cleared too, the same "nothing carries over" rule applied
  consistently on both sides of the connection.
- **One dispatch/reset path, not one per scene**: every scene's viewer
  input (drag targets, §9.4; scene-control edits, §10.4) is drained and
  applied through one generic mechanism shared by every scene, not — as
  today's individual demos each do it — a hand-rolled copy of that
  dispatch loop per demo, each handling its own subset of message types.
  That duplication is exactly what let one demo silently ignore a whole
  class of edits before anyone noticed (a real bug hit during §10.4's own
  build-out); a scene library would only multiply the number of copies
  that duplication risks, so unifying the dispatch path is part of this
  requirement, not a separate cleanup.
- **Determinism** (§9.3, §11) holds per scene exactly as it already does
  for a single long-lived run: loading the same named scene twice must
  produce identical frames from `t=0`, the same guarantee already
  required of a fresh process start.
- A scene-library entry is addressed by name and backed by a Kotlin DSL
  function returning a scenario (e.g. the existing `buildFlag`-style
  builders, §4.4) — one catalog, one authoring surface.
- **Reusable scene components**: a structure that's meant to appear in
  more than one scene — the user's case is the 1940 and 1950 Tacoma
  Narrows bridges, each its own scene now and later side by side in one —
  is packaged with everything a scene would otherwise hand-roll for it,
  not just its physics (that's §4.5's shape): how it's drawn (meshes,
  styled connections, arrows, colors) and what it does around each step
  (arming break limits, reacting to broken members, collisions, an
  initial disturbance, settling time it needs). Several components share
  one particle store and group namespace (each placed with its own
  instance name and offset, §4.5) and are stepped together in one
  integrator step, their frames merged; a scene made of components is
  then just the list of them plus a camera and lights.
  Components may also **share forces**: one wind, one gravity and one
  flutter force acting on several structures, so editing one value in the
  outliner changes it for all of them (the user's case: comparing the two
  Tacoma bridges in the same conditions). A shared force has to give each
  structure exactly what its own copy would - so a wind can weight each
  surface's share of its density (an open truss catches less), and a
  flutter force keeps each structure's own mode shapes and frequencies.

## 10. Visualization & Rendering

- Supports both **2D** (e.g. top-down or side projection) and **3D** views
  of the same simulation.
- **Render styles** for particles: `dot`, `sphere` (using the particle's
  `radius`, §3, by default; can be overridden independently), with the
  style system designed to add more later (`[stretch]`: velocity
  trails/traces, custom meshes/glTF per particle). These, and force
  visualization, are configured through **renderers** (§10.2) — nothing
  renders unless something explicitly targets it.
- Surfaces render as shaded/wireframe triangle meshes (also configured via
  a renderer, §10.2).
- Color can be mapped from an attribute (velocity magnitude, mass, force
  magnitude) — a small, reusable "color by attribute" mechanism `[stretch]`.
- Basic scene aids: ground grid, axes.
- As decided in §9.1, the **web viewer (WebGL/three.js)** is the sole
  first-class viewer — orbit/pan/zoom camera controls, raycasting-based
  picking (§9.4), and mesh/sphere/line/arrow rendering are all close to
  built-in there, and building against the WebSocket binary protocol from
  day one keeps the engine/viewer decoupling (§9.1) real rather than
  aspirational. A native (JavaFX/LWJGL) viewer was `[stretch]` and is now
  dropped **[DROPPED, 2026-11-30]** — the state contract still stays clean enough that one
  would be possible, but none is planned.

### 10.1 Camera

The camera has both an automated (scripted) mode and a manual (user-
driven) mode; a viewer can switch between them at any time.

**Automated**: camera position and orientation (e.g. a look-at target plus
an up vector) are declared the same way as any other expression-capable
quantity (§4.1), or, in the Kotlin DSL (§4.3), a native lambda — so a
camera can be a function of time, or of scene state via the scene-query
API (§4.1): follow a particle's position, orbit around a group's centroid,
align to a surface's normal, and so on.

```kotlin
camera {
    lookAt(target = position("flag-tip"), up = Vector3(0.0, 1.0, 0.0))
    position { t ->
        centroid("flag") + Vector3(sin(t * 0.3) * 5.0, 2.0, cos(t * 0.3) * 5.0)
    }
}
```

The **engine**, not the viewer, evaluates the camera function each step,
and includes the resulting pose (plain position + orientation numbers) in
the per-frame state stream (§9.1) alongside particle data. This keeps
viewers simple — no expression/lambda evaluator needed client-side, so a
web viewer behaves identically whether the camera was authored via a YAML
expression or a Kotlin lambda — and makes a recorded run's camera path
replay exactly during playback (§9.2), regardless of authoring format.

**Manual**: a viewer supports direct camera control (orbit/pan/zoom, or
fly-style movement) as standard viewer-local interaction. This never
round-trips through the engine or affects the recorded stream, since it's
purely a matter of how the (already-known) scene is being looked at —
unlike interactive particle manipulation (§9.4), which does affect the
simulation. Interacting with the viewport switches the viewer into manual
mode; an explicit action returns it to the scripted camera.

### 10.2 Renderers

A **renderer** is a standalone, optional declaration: it targets an
existing group, named force (§5), or surface by name and says how to draw
it. Renderers live entirely outside the physics definition — adding,
removing, or changing one has zero effect on how the simulation runs, only
on what's visible, the same decoupling principle as §9.1's engine/viewer
split. **Nothing renders unless a renderer targets it** — an unconfigured
particle group, force, or surface is simply invisible. This is deliberate:
a 50,000-particle N-body run doesn't need (or want) every particle
rendered, and most forces — especially ambient ones like uniform gravity —
are rarely worth visualizing at all.

**Debug-render override**: opt-in rendering is the right default for a
finished scenario, but it means every *new* scenario shows nothing at all
until an author has also written renderers for it — and for a physics
simulator, watching it is the primary debugging tool, not a nice-to-have.
A debug/`--render-all` mode ignores renderer declarations entirely and
draws every particle as a dot, every pairwise force as a line, and every
collider as wireframe, so there's always a way to *see* a simulation while
it's being built, before its real renderers exist.

**Particle & surface renderers**: `dot`, `sphere` (§10, using the group's
particles' `radius` by default), or a shaded/wireframe mesh for a surface.
A named surface with no explicit `SurfaceRenderer` still gets a plain
flat-shaded default (same "driven by type, not by scene" rule as field-
force arrows above) rather than leaving the outliner's "show mesh" toggle
reachable but inert — an explicit renderer (a texture, wireframe, custom
material) always overrides it. Particles need no such fallback: every
particle already draws as a dot with no renderer declared at all (§10's
own `--render-all` baseline), so there's no "named but unrendered" gap
for groups the way there was for field forces and surfaces.

**Liquid surface**: a scene can name a set of particles to draw as one
smooth liquid surface instead of dots (`LiquidSurface`: the ids, a colour,
a radius, an opacity; one per frame, its own `BinaryFrame` section). The
viewer builds it each frame with marching cubes over a metaball field - one
ball per particle at the given radius, each tinted with that particle's own
colour where it has one - and stops drawing those particles as dots. It's a
viewer-side drawing only; the particles' physics is untouched (§9.1). The
`damBreak` scene draws its water this way by default.

**Per-particle color**: a scene can additionally send a per-particle
render-color override — computed server-side (e.g. the campfire worked
example maps each particle's own age fraction, `(t - spawnTime) /
lifetime`, to a yellow → red gradient) and carried in `BinaryFrame`'s own
per-particle color section, distinct from (and denser than) the
`breakProximity`-style connection coloring above: one color per live
particle per frame, not one per named force. A particle with no entry
keeps the viewer's default dot color. The viewer additionally renders a
colored particle with additive blending, reading as a glow appropriate
for something emissive — applied only to particles carrying a wire color,
so every other scene's plain dots are unaffected. This is real color, not
a full material (no roughness/opacity/lighting response): the
"per-particle/per-dot materials... never in scope" line below still
holds for anything beyond flat color.
A surface mesh can also render with an **image texture** instead of its
shaded material — no longer `[stretch]`: built for §7.3's flag, an actual
striped-flag graphic mapped onto its surface rather than a flat solid
color. The two gaps this needed closed: **UV coordinates**
(`particlesim.surface.UV(u, v)`, sparse `Surface.uvs: Map<Int, UV>?` —
still nothing per-`Triangle`, and still only generated for the
grid-generated case, `Grid.uvs(ids)` falling out directly from each
vertex's row/col position; an arbitrary/non-grid surface would still need
them supplied explicitly, which nothing does yet) and a way to
**reference an image asset** from a surface's renderer declaration
(`SurfaceRenderer.textureName`, a static asset served once from
`ViewerHttpServer`'s `/textures/` route and referenced by URL — not
pushed through the binary per-frame protocol (§9.1) the way per-frame
mesh/particle state is, since a texture image doesn't change every step
the way vertex positions do; `BinaryFrame` gates emitting a mesh's
`textureUrl`/`uvs` on the *renderer's* `textureName` being set, not on
`Surface.uvs` merely being populated, so a surface that carries UVs but
isn't textured — e.g. §7.3's rope/pole reusing the flag's surface — sends
none of this over the wire). See `todo/TODO.md`'s own entry for the
wire-cost-gating regression test and the client-side colorSpace fix.
UVs may also run past `[0, 1]`, meaning the image **tiles**: a long
surface (a bridge roadway, its lane markings repeating every 40 ft) maps
one repeat of road per image rather than stretching one image over the
whole span. The viewer switches a texture to repeat wrapping only for
meshes whose UVs leave `[0, 1]`, so a `[0, 1]`-mapped image (the flag)
keeps clamped edges.
Related to, but distinct from, the `[stretch]` **Lighting & materials**
item below: that's about general per-object material properties (color,
shininess) with no asset involved, this is specifically about mapping an
external image onto a mesh's surface.

**Force renderers**:
- Directional field forces (wind, uniform gravity) render as **arrows**
  sampled on a grid over a region — since a field isn't localized to
  specific particles, its renderer needs a sampling region and resolution
  rather than just a group target. A scene may still declare its own
  `ArrowRenderer` with a hand-tuned region (e.g. the flag demo's `windArrows`,
  scoped to the gust rather than just the cloth) — that always wins — but
  a named field force with no such declaration is no longer unreachable:
  the engine fills in a default region/resolution, snapshotted once from
  the scene's particle bounds the first time that force is seen and then
  held fixed in world space from then on — a field force's value is the
  same everywhere in space, so its rendered arrows must not visibly
  follow whatever object the region happened to be sized from as that
  object moves (the flag waving shouldn't drag gravity's own arrows along
  with it). This makes the viewer's per-force "show arrows" toggle driven
  by the force's *type* (any `UniformFieldForce`) rather than by which
  scene it happens to be in. A field force may name the particles its
  default region should frame (a crane's wind frames the crane, not the
  240 m of ground it stands on) and its own arrow length per unit of
  value (a crane's wind draws half a metre per m/s, where the shared
  default suits scenes a few metres across); the crane wind (§5.1's
  `TrussWind`) is a field force this way, its arrows showing the wind at
  each height. `[stretch]` streamlines as a denser alternative to
  discrete arrows.
- Pairwise connections (spring/damper, §5.1, and render-only ones like a
  pole's segments) take a per-connection **connection style**: a shape
  (a 1px **line**, or a lit solid **cylinder** of a given radius - what
  makes a pole, rope, cable or girder read as a real object the scene's
  lights shade, see "Lighting & materials" below), a material (color,
  roughness, opacity), and optional joint spheres so a bending rope stays
  continuous. A connection with no style draws as a plain line. Styles are
  named so the viewer can list and restyle them live (§10.3); a viewer-side
  restyle never touches the physics. Lines get no thickness control, since
  WebGL ignores line width - thickness means a cylinder. Independently of
  its style, a connection can be colored (and, `[stretch]`, thickness-mapped)
  by a derived attribute of its current state, which wins over the style's
  own color:
  - `stretch` / `force`: current deformation or force magnitude.
  - `breakProximity` (only meaningful on a breakable connection, §5.4): the
    ratio of current deformation (or force) to whichever break threshold
    applies right now — `extensionBreakThreshold` or
    `compressionBreakThreshold` — using the same direction-dependent logic
    §5.4 already uses to decide when it actually breaks, so `0` is at rest
    and `1` is the instant before breaking. This is what lets a spring
    visibly redden (or thin, or thicken — the mapping direction is a style
    choice) as it approaches its limit, e.g. a flag's structural springs
    (§7.1) warning of an imminent tear (§5.4) well before it happens,
    rather than the break being a total surprise.
  - Default mapping is green → yellow → red as the chosen attribute
    goes 0 → 1 (the user's choice, Nov 2026, replacing an earlier
    colorblind-safe blue → orange default) — the familiar traffic-light
    reading, knowingly trading away deuteranopia-safety (green vs red is
    close to worst-case for one of the most common color vision
    deficiencies; the yellow middle and the brightness difference help
    somewhat). Same "map a derived attribute to
    color/thickness" idea as particle color-by-attribute, just applied to
    a connection instead of a single particle.
- **Scene sky color and solid particle colors**: a scene may set the
  background color the viewer draws (`SceneFrame.skyColor`, null = the
  viewer's own dark default). With `skyHorizonColor` as well, the sky is a
  gradient: `skyColor` overhead, fading to the horizon color low down, most
  of the change near the horizon (a dome drawn behind everything, centred
  on the camera). It may also ask for its per-particle colors to
  be drawn as plain opaque dots (`solidParticleColors`) instead of the
  additive glow suited to fire and sparks. Both were added for the
  `murmuration` scene's dark starlings against a dusk sky (§5.6). Dots are
  drawn instanced, one draw call for all the opaque dots and one for all
  the glowing ones, so a flock's thousands of birds don't cost a draw call
  each.
- **Particle trails**: a scene may ask for `SceneFrame.trailSeconds` of
  fading trail behind each visible particle, like a long exposure. The
  viewer draws them from positions it has already been sent and prunes by
  simulation time, so they add nothing to the wire but the one number. The
  trails are additive, so overlapping ones brighten, and they're never
  picked. They're ribbons, not GL lines (which WebGL draws 1 pixel wide):
  as wide as the particle is drawn at its head, narrowing to 40% at the
  tail, never under 1 pixel. Added for the `fireworks` scene (§14).
- **Smoke puffs**: a scene may draw particles as smoke
  (`SceneFrame.puffs`: a radius, an opacity and a colour per particle)
  rather than dots - soft translucent balls lit by the scene's own lights,
  as a scattering cloud: half of each point light's illuminance reaches a
  puff (its distance floored at the puff's radius), plus ambient and
  directional light, soft-clipped so a puff beside a bright light keeps its
  colour. Smoke adds the light it scatters and dims what's behind it by a
  quarter of its opacity, so unlit smoke at night barely shows. Hidden with
  its groups' "show particles" toggles. Added for the `fireworks` scene's
  burst smoke, lit by each burst's flash (§14).
- **Sound**: a scene may send `SimEvent.Sound` events on §9.1's event
  channel: a kind (launch, boom, crackle, whistle), a position, a
  loudness, the sim time it happened and a duration (for a whistle). The viewer synthesizes each one with the Web Audio
  API (no audio files), pans it and fades it with distance from the camera,
  and starts it late by its distance over the speed of sound (343 m/s),
  divided by the playback speed. It's off until the display panel's
  "sound" box is ticked, since browsers allow sound only after a click.
  Pausing holds delayed sounds; unticking or a scene change cuts them off.
  Sound never affects physics. Added for the `fireworks` scene (§14).
- **Unpickable meshes**: a `SurfaceRenderer` may set `pickable = false` for
  scenery (the `murmuration` scene's ground). The viewer's mouse picking
  (§9.4 drag, double-click delete, §10.3 right-click) ignores that mesh, so
  clicks pass through it. It still draws and stays in the outliner.
- **Per-surface `colorBy` (vertex colors and colour fields), line legends,
  and deformation exaggeration**: a `SurfaceRenderer` may paint each vertex
  its own color, with a `ColorLegend` (label, unit, range, stops) the
  viewer draws as a color bar, or send `scalarFields` (per-vertex values,
  each with a name, unit, range and ramp) for the viewer to color by. The
  person picks the field from the legend's menu, and can auto-scale to the
  frame's own range (kept symmetric for signed fields). A scene may also
  send a `lineLegend` explaining its connection colors. All of this
  follows the global "forces & stresses" switch (§10.3). A frame may
  carry particles' rest positions, so the viewer draws deflections too
  small to see (a steel beam sagging millimetres) exaggerated by a
  "deformation" slider. The slider follows the scene's suggested scale
  whenever that changes. Display only, never physics. Added for the
  `iBeam` scene, whose surface shows stress from an elastic lattice solid
  (§5.1, §7) that can yield and tear (§5.4).
- **Scene options** (§9.6): a scene may offer named choices
  (`SceneOption`), which the viewer shows as menus in an "options" section -
  or, for an on/off choice declared as a toggle, a checkbox. Picking one
  sends `set_scene_option` to the scene (e.g. `iBeam`'s "failure" checkbox,
  "springs: hidden/stretch/force", and "section", a cross-section cut whose
  cap is coloured by the stress inside the steel).
- **Scene controls** (§9.6): a scene may offer numbers to set
  (`SceneControl`: name, unit, range, value, and optionally where the thing
  it drives has actually got to), shown in a "controls" section as a slider
  and a number box, with the current value beside them. Setting one sends
  `set_scene_control`; it isn't an edit, so "pause on edit" doesn't apply
  (e.g. `towerCrane`'s slew, radius, hook height and load).
- **Scene readouts** (§9.6): numbers a scene reports but the person can't
  set (`SceneReadout`: name, unit, value, optionally a fraction of some
  limit, and a note), shown in a "readouts" section. A fraction draws a bar
  - green, amber from 90%, red past 100% (the row too) - as a crane's load
  moment indicator warns. Every crane scene shows its load chart this way:
  the rated load where it's working and the hook's load as a % of it,
  from the actual hook mass as the load comes on, not the load asked for.
- **Bird glyphs** (§10.2): particles a scene marks are drawn as a small
  bird - five flat triangles - pointing along their velocity and rolled to an
  angle the scene sends with them (the murmuration's bank angles), instead of
  a dot.
- N-body gravity and custom forces (§5.3) are lower priority / `[stretch]`
  — N-body isn't localized to a renderable pair (force exists between
  every pair), and custom forces don't have a defined shape yet.
- **Lighting & materials** — no longer `[stretch]`: built for §12.8's
  trampoline worked example, replacing its flat default blue-grey mat with
  a dark glossy surface lit by a deliberately non-default rig (see
  `todo/TODO.md`'s own entry for the full retrospective). `particlesim.
  render.Light` (`Ambient`/`Directional`/`Point`, the standard three.js
  set per §9.1/§10's viewer commitment) and `Material` (color, roughness,
  opacity) are Kotlin model types; `SceneFrame.lights: List<Light>` and
  `SurfaceRenderer.material: Material?` carry them into a scene, resolved
  server-side to an always-concrete `effectiveMaterial` (untextured falls
  back to the historical default blue-grey, textured falls back to
  untinted white so the texture's own color isn't double-tinted) so the
  wire format never needs a "was declared" flag. What's still unbuilt: the
  YAML front-end has no `lights:`/`material:` blocks yet (only the Kotlin
  DSL can declare either — the example below doesn't show them), so this
  joins TODO.md's other tracked post-Phase-7 YAML gaps; and per-particle/
  per-dot materials beyond flat color (see this section's own per-particle
  color note above), spot lights, and shadows were never in scope.

```yaml
renderers:
  - target: flag              # particle group (§4.2)
    kind: sphere
  - target: wind               # named force (§5)
    kind: arrows
    region: { min: [-5, -1, -5], max: [5, 5, 5] }
    resolution: 1.0
  - target: flag-cloth         # surface (§7)
    kind: mesh
  - target: flag-structural-springs   # named breakable force (§5, §5.4)
    kind: line
    colorBy: breakProximity
```

> Extending the flag example (§7.3): the flag surface itself renders as a
> shaded mesh, the pole-edge particles render as small spheres so the
> anchor is visible, and the wind force gets an arrow renderer sampled
> around the flag. The individual cloth particles have no renderer of
> their own — the mesh already shows them — but the structural springs
> (§7.1) do get a `breakProximity`-colored line renderer, so in a strong
> enough gust you'll see the cloth redden right at the seam that's about
> to tear (§5.4) before it actually does.

### 10.3 Viewer UI

Renderers (§10.2) decide *what* draws; this section is how a person
actually controls and inspects that in the running viewer — global
display toggles, per-object visibility, selection, and enough live
readout to debug a scene without a separate tool.

- **Scene picker**: a persistent control listing every scene in the
  library (§9.6) by name; switching is available at any time the viewer
  is connected, not just at startup.
- **The scene panel** (scene, options, controls, display, time, stats,
  camera bookmarks) scrolls when it's taller than the window, and each of
  its sections opens and closes by clicking its heading, like Lightroom's
  panels (alt-click opens only that one). Which are closed is remembered
  across reloads; all start open.
- **Global toggles**: scene aids not tied to any particular object —
  the ground grid and axes (§10) — can be switched on/off independent of
  everything else. Both start hidden in every scene; once switched on,
  they stay on across scene changes. One more global switch, **forces & stresses**, hides
  every force visualization (all arrow-sampled forces, §10.2) and every
  colorBy color such as break proximity or member stress (§10.2, with its
  legend) at once. It's a master gate over the per-object state, not an
  edit of it: each force's own "show arrows" choice is kept and comes back
  when the switch is turned on again.
- **Velocity and acceleration arrows**: two more global switches draw an
  arrow on every particle for its velocity, and for its acceleration over
  the last step. Each group's panel has its own "show velocity arrows" and
  "show acceleration arrows" boxes (on by default) to leave that group
  out; an arrow is left out if its particle is in any unchecked group,
  the same rule as "show particles". Each kind has one global length
  slider, on top of an automatic scale set per scene. Acceleration is
  measured server-side as each particle's change in velocity over a
  frame's last step, so it includes constraints and collisions, and it's
  only sent while the viewer asks for it (§9.1's frame grows by 12 bytes
  per particle while it is). The global switches carry over when the
  scene changes; the group boxes and the automatic scale don't.
- **An outliner**: a persistent, always-available list of every group,
  named force, constraint, collider, surface, emitter, and light in the
  scene, regardless of whether anything currently renders it. This is the
  answer to "how do I reach an object's UI when it isn't visible" —
  right-click-in-3D (below)
  only works on something already on screen, so a parallel list is what
  makes an *invisible* force or an unrendered group's settings reachable
  at all. Selecting an entry opens the same per-object panel a right-click
  would.
- **Per-object panel**: for a group, force, constraint, collider, or
  surface — independent visibility toggles for whatever that object type
  can render (a group's particles, a force's arrows/lines, a surface's
  mesh), plus whatever renderer-specific settings apply (§10.2's `kind`,
  `colorBy`, sphere-vs-dot, region/resolution for arrows). Reachable via
  the outliner or via right-click.
- **Right-click to open**: right-clicking a rendered object in the 3D
  view opens its per-object panel directly, without going through the
  outliner first — the fast path for something already visible. This
  includes a directional field force's arrow renderer (§10.2, e.g. wind):
  right-clicking any one sampled arrow selects the *force* that produced
  it (by the arrow group's source-force name), the same way right-
  clicking a mesh triangle already selects its owning surface — a field
  force has no single particle to click, so its arrows are the only
  clickable surface it has.
- **Selection & inspection**: selecting an object (via the 3D view or the
  outliner) shows live numeric readout for it — a particle's position/
  velocity, a force's current magnitude, a breakable connection's current
  `breakProximity` — useful for debugging a scene without external
  tooling.
- **Color legend**: whenever a `colorBy` gradient (§10.2) is active
  anywhere in the scene, a small legend shows what the gradient's two
  ends mean, so "green → yellow → red" isn't something to memorize per scene.
- **Stats overlay**: live particle count, step rate, and how far physics
  time is lagging wall-clock time — the last of these is a direct,
  user-visible readout of §9.1's pacing policy (frames drop before
  physics ever coarsens), rather than a silent internal detail.
- **Camera bookmarks**: save and return to a handful of named manual
  camera views (§10.1) — e.g. top-down, side-on, following a group's
  centroid — instead of re-orbiting from scratch every time.
- **Time controls** (pause, speed multiplier, step-once) are already
  specified in §9.1 but are UI surface, not just engine capability —
  listed here as part of what this viewer needs to actually expose, not
  a new requirement. The Space bar pauses and resumes, from anywhere but
  a text field.
- **Live parameter tweaking**: editing an entity's numeric parameters
  from its per-object panel, with the change taking effect in the
  running simulation. Deliberately distinct from everything else in this
  section: every other item here is the viewer *reading* engine state,
  the same direction §9.1's state stream already flows; this is the
  viewer *writing back*, generalizing §9.4's drag-target channel
  (currently the only case of viewer-to-engine input, narrowly typed to
  "a position") into something that can carry an arbitrary named
  parameter edit instead. Fully specified below (§10.4) — no longer
  `[stretch]` as a design, though none of it is built yet.
- **Per-entity-type UI modules, self-registered**: each entity kind's
  per-object panel is owned by a module —
  `{kind, getNames(registry)?, renderPanel(), updateLive()?}` — that
  registers itself with the viewer via `registerEntityKind`, claiming the
  outliner section the page already declares for that kind rather than
  building DOM from scratch, so registering is purely additive to what's
  already on the page. Introducing a new visualizable kind means writing
  and registering a module, not editing shared dispatch code every other
  kind already depends on. `getNames` is the one optional hook: a kind
  with no outliner presence (particles — see "Selection & inspection"
  above; there are potentially thousands, never listed) omits it, and is
  reachable only via 3D-view selection setting `selectedKind`/`selectedName`
  directly, never via an outliner click. Proven against three kinds —
  **groups** (a visibility toggle, live "N drawable" info text, and live
  centroid/avg-speed inspection, exercising every hook a module can have),
  **forces** (a per-force arrow-visibility toggle, real only when that
  force has arrow samples in the current frame — see §10.2's arrow-sample
  wire format, now grouped by source-force name for exactly this reason),
  **constraints/surfaces/colliders** (migrated onto this same module
  system from an older hardcoded dispatch path that predated it — see
  `todo/TODO.md`), and **emitters/lights** (editable fields only, same
  minimal shape as constraints — a light has no renderer of its own to
  toggle, just `color`/`intensity`/`position` to edit, see `todo/TODO.md`'s
  own entry). Each kind's own module is where kind-specific rendering
  settings live, this generalization's whole point — a new visualizable
  kind's control panel, not one more hardcoded case in shared dispatch
  code.

### 10.4 Live editing (viewer writes back into the running simulation)

Specified in full via a direct entity-by-entity walkthrough with the user;
nothing below is built yet. Two cross-cutting decisions apply to every
entity type before the per-type detail:

- **"Pause on edit: Yes/No"** is a single simulation-wide toggle, not a
  per-entity setting — when on, any edit anywhere pauses the run (via the
  existing time controls, §10.3) so the effect can be inspected at rest;
  when off, edits apply to the live run.
- **Edits are queued and applied at a step boundary, never mid-step** —
  the same pattern §9.4's drag target and §10.3's `SceneControlMessage`
  already use (drained once per frame/physics-step at a defined point,
  not mutated at an arbitrary time from the WebSocket I/O thread). This
  isn't just consistency for its own sake: §9.3/§11's fixed-chunk
  deterministic reduction assumes every chunk reads the same parameter
  value for a given step, so a force/constraint parameter mutated
  mid-step, read by chunk 0 before the edit and chunk 3 after, would
  silently break both determinism and chunk-order-independence. Applying
  every edit only between steps avoids the question entirely.
- *(New requirement, built)* Every expression-capable field's edit control
  shows the **expression that's currently in effect**, not just its
  momentarily-evaluated numeric value, so a user can see what they're
  about to change before overwriting it wholesale. Covers particle mass/
  radius, `Emitter.rate`, and `Wind.velocity` — every field that was
  already expression-string-editable (collider position live-editing
  isn't built at all yet, so it's out of scope). Each of these fields
  still displays the live evaluated number/vector each frame — the right
  thing to *show at rest*, since the alternative (freezing the display at
  the original formula while a time-varying value keeps moving underneath
  it) would be misleading in its own way — with a second, read-only
  `expr: ...` line beside it, shown only when a source is actually known
  (most particles' mass/radius never had one — see below). `ScalarExpr`/
  `VectorExpr` now carry an optional `source: String?`, set only by
  `ExpressionParser.parseScalar`/`parseVector`; `ParticleStore` gained a
  small separate `HashMap<Int, String>` per field (mass/radius) to retain
  it even for a *constant* expression, which otherwise gets evaluated
  once and discarded at creation with nothing else surviving. `source` is
  deliberately excluded from `ScalarExpr.Constant`/`VectorExpr.Constant`'s
  equality (kept out of the `data class`'s primary constructor) so two
  constants with the same value stay equal regardless of what source text
  either one remembers — existing round-trip tests comparing a
  parser-produced value against a directly-constructed one depend on
  this.

Most of what follows also surfaces a real implementation gap, not just a
UI one: `Spring`/`Damper`/`MeshSprings`' stiffness/damping and most
force/constraint fields (`UniformGravity.acceleration`, `NBodyGravity.g`/
`softening`, `Wind.density`, `FixedVelocity.velocity`, ...) are `private
val`s fixed at construction today. Making any of them live-editable means
making them mutable state the physics loop reads fresh each step, subject
to the queued-at-a-boundary rule above — a real code change per field,
not just wiring an existing value into the wire protocol. Fields already
expression-capable (`Wind.velocity`, any collider's position, `Emitter
.rate`) are comparatively cheap, since the machinery to vary them already
exists; a plain constant is the more common case, though.

**Colliders** (`PlaneCollider`/`SphereCollider`/`BoxCollider`):
- Position — already expression-capable; live-editing means authoring/
  overriding that expression.
- Orientation (a plane's `normal`) — currently a fixed `Vector3` set at
  construction, not an expression. Live-editing this needs the same
  expression-capable treatment position already has, not just a mutable
  field.
- Shape fields (`radius`, `halfExtents`).
- **Activation**: a live boolean, distinct from `SceneControlMessage
  .RemoveCollider`'s permanent removal — a deactivated collider is fully
  inert *and* hidden, reactivatable from its own tab. No special handling
  for anything resting on it: deactivating a collider a pile is resting
  on means the pile falls through immediately, the same as if the
  collider had never been there. This is intended behavior, not an edge
  case to guard against.
- Per-rule physics parameters (restitution, friction, damping) belong to
  the collider *rule*, not the collider itself, and one collider can be
  referenced by multiple rules — out of scope for this pass; only the
  collider's own geometry/activation are covered here.

**Particles & groups**:
- **Selection is dual**: picking a particle — from a group's member list
  in its own tab, or by clicking it in the 3D view — selects both the
  particle and its group, opening both panels together. Both entry
  points drive the same selection state.
- **Mass, radius**: editable both per-particle (an override) and
  per-group (bulk, applied to every current member) — both controls
  shown together whenever a particle is selected.
- **Position, velocity**: per-particle only, no group-level bulk control.
  The existing drag-and-throw interaction (§9.4) *is* this entity's
  position/velocity editing UI — not replaced by a numeric-only form.
- **A group's springs/dampers**: a group's tab also exposes the
  stiffness/damping parameters of every `Spring`/`Damper`/`MeshSprings`
  where **all** endpoints belong to that group — found by scanning
  membership (these forces target explicit particle ids, not a group
  name, so there's no live "targets this group" reference to follow).
  A spring with endpoints split across two different groups belongs to
  neither group's tab under this rule; that case doesn't arise in any
  shape built so far (every structural spring set is generated within
  one shape's own group), so it isn't specced further here.
  *(New requirement)* The same tab should also expose each connection's
  **breaking limits** (§5.4's `breakThreshold`/`extensionBreakThreshold`/
  `compressionBreakThreshold`) as editable, alongside stiffness/damping —
  today these are `private val`s fixed at construction, with no
  `editableFields()` entry at all, so a surface's tear-resistance (e.g.
  the flag's structural springs, §7.3) can't be tuned live the way its
  stiffness already can. Requested specifically for a surface's springs,
  but the field lives on `Spring`/`Damper` themselves, so this is the
  same per-group scan as stiffness/damping above, not a surface-specific
  mechanism.
- **Group enable/disable**: same fully-inert-and-hidden/reactivatable-
  from-its-tab semantics as a collider's activation, above.
- Rendering: a per-particle render override, plus per-group color
  override and visibility toggle.

**Forces** (`UniformGravity`, `NBodyGravity`, `Wind` — standalone, not a
surface's auto-generated `MeshSprings`, which is covered under "particles
& groups" above via its owning group): the existing per-force tab
(§10.3's self-registered module, currently just an arrow-visibility
toggle) gains real numeric-parameter editing — `acceleration`, `g`/
`softening` respectively, and for `Wind`, `density` (built) plus
`velocity` (§5.2, new requirement — built) as a single editable
expression-string field, mirroring particle mass/radius and emitter rate
rather than decomposing into separate direction/gust parameters. `Wind`
is associated with a specific surface via its triangle list, the
same "belongs to" lookup as a group's springs, not a named-group target
like the other two. Right-clicking one of `Wind`'s sampled arrows
(§10.2/§10.3, built) opens this same tab directly, the arrow-picking
counterpart to right-clicking a mesh triangle to open its surface's tab.

**Constraints**:
- `FixedPosition`: only the shared-position variant (one `Vector3` for
  the whole group) is editable. The per-particle-pinned variant (e.g.
  `atCurrentPositions`, used for the flag's pole edge) is view-only —
  editing it would mean editing individual entries in a map, which isn't
  in scope here.
- `FixedVelocity`: the group's `velocity` is editable.
- `DragConstraint`: **no tab at all**. It's explicitly documented as an
  ephemeral, viewer-driven object never meant to be outliner-listed —
  the existing drag-and-throw interaction is already its complete UI.

**Surfaces**: keep their own tab, separate from the underlying group's —
a mesh render-style toggle (shaded vs. wireframe) and read-only
generation parameters (grid dimensions, etc. — not live-editable, since
the mesh is built once at construction). No dedicated mass control: a
surface's particle mass is edited entirely through its group's tab
(above), and its structural stiffness/damping through that same group's
spring/damper controls.

**Emitters**: not currently in the outliner at all (no `EMITTERS`
section exists alongside groups/forces/constraints/surfaces/colliders)
— this is a new tab category. Editable: `rate` (already expression-
capable) and `maxAlive`/`capPolicy`. The per-spawn distributions
(`position`, `velocity`, `mass`, `radius`, `lifetime` — each a
`VectorDistribution`/`ScalarDistribution`, not a single value) are
**not** live-editable for now — a distribution is a shape/range, not a
value a simple control naturally edits, and nothing has needed it yet.
Any edit here only ever affects particles spawned *after* the edit;
already-alive particles from this emitter are never retroactively
touched.

## 11. Non-Functional Requirements

- **Units**: SI throughout (meters, kg, seconds, Newtons); documented in one
  place, no implicit unit conversions.
- **Coordinate convention**: right-handed, **+Y up** — pinned explicitly
  rather than left implicit in examples, since handedness/up-axis matters
  the moment anything crosses a tool boundary (glTF import, §10; a web
  viewer using three.js, which is also +Y-up by convention; any exported
  recording data, §9.2).
- **Determinism**: given the same YAML and a fixed random seed, a run
  should be exactly reproducible — important for debugging and for any
  stochastic force (e.g. turbulent wind noise) or spawning behavior
  (emitters, §14.1). This holds even under multi-threading, via the
  fixed-chunk deterministic reduction in §9.3 — determinism was
  deliberately not relaxed for parallel runs. `noise()` (§4.1) is
  inherently safe here since it's a pure function of position/time, not a
  stateful stream; emitters (§14.1) need their own per-emitter RNG
  sub-stream instead of a single shared one, since a shared stream
  consumed by whichever emitter/thread gets there first isn't
  reproducible.
- **Validation**: scene construction fails fast with actionable error
  messages (§4.2).
- **Format versioning**: the recording format (§9.2) carries an explicit
  version field from the start. Adding one later, once files exist in the
  wild, means writing a migration; adding one now is a single field.
- **Extensibility**: new force types, constraint types, and render styles
  should be addable without changing core DSL/engine code — a
  registry/plugin pattern internally, even before the `[stretch]` public
  plugin escape hatch is exposed.
- **Diagnostics**: logging of total system energy/momentum over time —
  promoted out of `[stretch]` to a core requirement. It's useful for
  sanity-checking that forces are implemented correctly (a spring-only
  system without damping should conserve energy; if it doesn't, something's
  wrong), and it doubles as the cheapest correctness test this project has
  (§13.5) — worth having from the start, not deferred. See §15 for how
  this and other checks turn into an actual testing strategy.

## 12. Collision Detection & Response

Collisions are **opt-in per pair of groups** — most simulations (e.g. the
flag example in §7.3) never enable collision at all, so it must add zero
overhead when unused.

### 12.1 Collidable particles

A particle that should participate in collisions needs a `radius` (§3) —
by default the same canonical radius used for rendering, though collision
can override it independently if a particle should collide as a different
size than it renders. Particles without a `radius` never participate in
collision detection.

### 12.2 Colliders

Not everything worth colliding against should have to be built out of
simulated particles. A new top-level `colliders` concept defines
infinite-mass geometry — infinite mass meaning collision forces never
displace it, not that it can't be authored to move (§12.5):
- **Plane** (e.g. ground, walls): point + normal.
- **Box**: axis-aligned or oriented, min/max extents.
- **Sphere**: center + radius.
- **Wall of revolution** (new requirement, 2026-12-05): a thin wall
  spun about a vertical axis from a profile of (radius, height) points,
  holding particles *inside* it - a glass hourglass, a silo and its
  hopper, a funnel. Open at both ends (a closed vessel adds a plane for a
  floor or lid); a particle just through the wall is pushed back in, one
  well outside is left alone. Drawn by its scene as a mesh, not as a
  collider wireframe (§10.2).

Colliders don't have simulated mass or inertia — nothing pushes back on
one — but the point/center fields are **expression-capable**, so a moving
wall or floor is possible without making it a full particle. The
collider's motion is properly accounted for in collision response, not
just its position — see §12.5. Colliders are separate from `surfaces`
(§7): a surface is made of simulated particles and deforms; a collider is
a geometric primitive with no particles behind it, moving or not. The
ground grid already mentioned as a scene aid in §10 is a natural default
render of a plane collider.

### 12.3 Collision groups & filtering

Using the same group-selector mechanism as forces (§5) and constraints
(§6), a `collisions` section declares which group pairs are checked against
each other, e.g. "particles in group `debris` collide with collider
`ground` and with each other, but not with group `flag`". This keeps
collision checks scoped to what the simulation actually needs and is the
main lever for performance.

### 12.4 Detection

- **Broad phase**: a uniform grid (§9.3, `particlesim.collision.SpatialGrid`)
  sized to the finer of the two group's contact radii — done for
  particle-particle collision (`ParticleCollisionSystem`). `SurfaceCollisionSystem`
  looks at a small surface's triangles one by one, but gives a surface of
  32 or more its own uniform grid each pass (cells a third of its largest
  triangle across, each triangle listed in every cell its padded box
  touches, in triangle order) - so the deepest contact, ties included, is
  exactly what looking at them all gives. A cheap bounding-box test
  rejects most triangles either way. **Not** shared with N-body gravity — see §9.3's own note on
  why a hard-cutoff grid isn't valid for gravity's unbounded interaction
  range, a correction to this section's original "one structure serves
  both" plan.
- **Narrow phase**: sphere–sphere (particle–particle), sphere–plane,
  sphere–box, sphere–sphere-collider (particle–static sphere), and
  sphere–member (`SegmentCollisionSystem`): a sphere against the capsule
  round the line between two particles, a truss member. The point struck,
  a fraction `s` along, has its mass shared by lever arm
  (`1/m_eff = 1/m + (1−s)²/m_a + s²/m_b`). The impulse goes `(1−s)` and
  `s` to the two ends, so momentum is kept. The members go into the shared
  grid, listed at points no more than a cell apart; each sphere looks in
  the cells round it.
- **Timing**: discrete, checked once per integration step by default —
  simplest to implement and reason about. Fast-moving particles — or now,
  fast-moving colliders (§12.5) — can tunnel through a thin collider (or a
  particle) between steps; continuous collision detection (CCD) to
  prevent this was `[stretch]` and is dropped **[DROPPED, 2026-11-30]** (no scene
  tunnels in practice), leaving §8's sub-stepping as a cheaper
  partial mitigation (smaller dt = less tunneling risk either way).
- **Particle vs. triangulated surface** (a particle colliding with a flag
  or cloth, rather than with a plane/box/sphere collider) — no longer
  `[stretch]`: built for §12.8's trampoline worked example
  (`particlesim.collision.SurfaceCollisionSystem`, point-vs-triangle via
  `Triangle.closestPoint`, reusing a static collider's own restitution/
  friction/rest-clamp formulas but with an equal-and-opposite reaction
  impulse split across the deformable surface's three vertex particles by
  barycentric weight — the genuinely new part a static `Collider` never
  needed). §7.3's pole/rope extension now applies this same mechanism to a
  second pairing: the rope and pole can't pass through the flag's surface
  either (`buildFlagOnRopeScenario`'s `poleRopeCollidable` group vs.
  `flag.surface`, see `todo/TODO.md`'s own entry for the wiring detail).
  A third: the `demolition` scene's floors are a surface whose vertices are
  the frame's own nodes, colliding with those same nodes - so a rule can
  `skipOwnTriangles`, letting a vertex ignore the triangles it's a corner of
  (it's always touching those) while still hitting the rest.
- **Surface self-collision** (cloth colliding with itself) — no longer
  `[stretch]`: built for §7.3's flag, so the flag's own particles can't
  pass through its own surface as it billows and folds under wind
  (`particlesim.collision.SurfaceSelfCollisionRule`/
  `SurfaceSelfCollisionSystem`, wired into `FlagScene`; see
  `todo/TODO.md`'s own entry for the exclusion-topology/tuning detail).
  The torn flag (§14.3) uses it too, rebuilt on each repaired surface, so
  torn pieces land on each other rather than through. A documented
  approximation, not a from-first-principles cloth solver — a broad phase
  in the shared grid (§12.3; triangles by centroid) then vertex against
  triangle, no continuous collision detection, and a
  single resolve() pass can correct the same tight fold from two
  different vertices' queries in one step (each nudge pushes the two
  layers apart, so this doesn't diverge, but it isn't a simultaneous
  solve either).

### 12.5 Response

- **Moving colliders**: every "relative velocity along the normal"
  computation in this section is between the particle and the *collider's*
  velocity, not an assumed-stationary surface — the same relative-velocity
  pattern §5.1's damper already uses between two particles, just with a
  collider standing in for the second side. A collider's instantaneous
  velocity is a **finite difference** of its position expression
  (`(pos_now - pos_prev) / dt`, at the current physics step's `dt`,
  §8/§13.1) — not a symbolic derivative, which would mean adding
  differentiation to the expression engine (§4.1) for a case finite
  difference already handles at the same numerical fidelity everything
  else in this engine already operates at. Velocity defaults to zero on a
  collider's very first evaluation, before a previous position exists.
  This is what makes a moving wall or paddle actually transfer momentum
  instead of just visually repositioning underneath a particle that never
  reacts to it.
- **Restitution**: a coefficient `e` per collision-group-pair (0 =
  perfectly inelastic, 1 = perfectly elastic), applied along the collision
  normal using standard impulse-based resolution. Expression-capable (§4.1)
  like everything else in the DSL — e.g. restitution that varies with
  impact speed — rather than a plain constant.
- **Damping** (optional): a collision-group-pair can also declare a damper
  along the collision normal, reusing the same asymmetric damping fields
  as a pairwise damper (§5.1) — `damping`, `extensionDamping`,
  `compressionDamping` — keyed the same way, by the sign of relative
  velocity at contact: still closing/penetrating (`compressionDamping`)
  vs. separating/rebounding (`extensionDamping`). This layers a
  continuous, velocity-dependent dissipation on top of restitution's
  instantaneous impulse — useful for a "soft" contact that absorbs energy
  differently going in than coming back out, e.g. a ball that lands with a
  mushy thud but rebounds crisply.
- **Friction** (tangential, opposing relative sliding velocity at the
  contact point) is `[stretch]`. Once promoted to core, it should follow
  the same asymmetric spirit as restitution/damping above, but keyed on
  the split that's physically relevant for a *tangential* force:
  **static vs. kinetic** friction coefficients (`staticFriction`,
  `kineticFriction`), not compression/extension — friction acts
  perpendicular to the collision normal, so the along-the-normal
  stretch/compression split from §5.1's damper doesn't apply here the same
  way. `staticFriction` governs while relative tangential velocity is
  ~zero (holding); `kineticFriction` takes over once sliding starts — the
  standard Coulomb friction model, and why real contacts tend to "stick"
  until enough force overcomes static friction, then slide more easily.
  Expression-capable like everything else once built.
- **Penetration correction**: since discrete detection can let particles
  overlap slightly before a collision is caught, apply a small positional
  correction (push particles/collider surface apart along the normal) in
  addition to the velocity impulse, to avoid visible sinking/jitter — see
  §13.4 for why this correction must be applied gradually, not all at once.
  On its own, this is exactly the recipe for a particle at rest to jitter
  forever rather than actually stop — see §12.7 for what closes that gap.
- **Constrained particles** (§6, fixed position/velocity) behave as
  infinite mass in collision response — they affect what they collide with
  but are never themselves moved by a collision, consistent with how they
  already ignore forces.
- **Contact passes** (new requirement, 2026-12-04): particle-particle
  contacts can be swept several times a step, each pass re-reading the
  live positions over the same candidate pairs (found once a step). One
  pass is the plain single sweep. A heap many particles deep needs
  several - each pass carries support one more layer down - or it stays
  soft and spreads flat whatever its friction; with enough passes it
  stands at an angle of repose that rises with friction (e.g. the
  avalanche scene, §9.6). Over the passes, Coulomb's limit on a contact's
  friction is against its whole normal impulse that step, not the
  current pass's alone (which after the first is nearly nothing).
- **Support sweep for deep piles** (new requirement, 2026-12-05):
  however many passes, a pile tens of particles deep carries a standing
  downward velocity - a few steps' worth of gravity that the passes
  never cancel and the penetration correction keeps undoing. It never
  comes to rest (§12.7), and it presses on an opening like a liquid's
  head, so grain drains from a hopper like water. An opt-in final sweep
  over the step's contacts, bottom up, with each pair's lower particle
  treated as immovable ("shock propagation", Guendelman, Bridson &
  Fedkiw 2003), carries the support all the way up in one sweep. It
  gives up momentum conservation and stops the push of what's above from
  reaching what's below, which right over a hopper's outlet throttles
  the flow, so the caller picks which particles carry it (e.g. the
  hourglass scene, §9.6, leaves out the grain just over the neck).
- **Coulomb's limit on static friction** (new requirement, 2026-12-05):
  `staticFriction` stops a resting contact's sliding however lightly
  it's pressed, so a particle can hold on any slope - and grain piles in
  towers. An opt-in `staticLimit` caps it at that times the contact's
  normal impulse, so a particle holds only on slopes gentler than
  `atan(staticLimit)`: an angle of repose. Unlimited by default.
- **Rolling contacts** (new requirement, 2026-12-21): opt-in per rule
  (`rolling`, on particle-particle and particle-collider rules; off by
  default, so every scene without it is unchanged bit for bit). Particles
  are solid spheres (`I = 2/5 m r²`) with an angular velocity and an
  orientation (a unit quaternion, turned exactly through `ω dt` each
  step; §9.3's store keeps both, §9.5's checkpoint carries them).
  Friction then acts against the *slip* at the contact point, `Δv -
  (r_a ω_a + r_b ω_b) × n`, with effective inverse mass `3.5 (1/m_a +
  1/m_b)`, and spins both particles; between particles it conserves
  momentum and angular momentum. `rollingResistance` μ_r adds a torque
  against the relative roll of at most `μ_r · r_a r_b/(r_a + r_b) · N`
  - rough, angular grains - so a ball holds on slopes gentler than
  `atan(μ_r)`. A sleeping particle (§12.7) stops spinning, and one
  spinning in place isn't at rest. The viewer draws such particles as
  banded balls turned to their orientation (`ballGlyphs`, §9.1's frame).
  Not yet on surface or segment contacts. The hourglass (§9.6) rolls its
  grains by default: its heap stands at sand's angle rather than 57°.
- **A wall solved with the passes** (new requirement, 2026-12-17): the
  passes can run a caller's step after each one - e.g. a wall's contacts
  for the particles near it - so a chain of contacts ending at the wall
  is solved as a whole. Solved once after the passes, an arch's feet
  slide down the wall it stands on: the hourglass (§9.6) does this at its
  neck once the flow pauses, and with the grain over a stalled neck
  carrying the support sweep and sleeping, a tight neck jams. The pairs'
  search can run on a thread pool in fixed runs of particles joined in
  order, the same pairs whatever the thread count (§11).

### 12.6 Worked example: a ball bouncing on the ground

> A single particle with `radius: 0.2` falls under uniform gravity toward a
> plane collider at `y = 0`. A `collisions` rule between the particle's
> group and the ground collider sets `restitution: 0.7`, plus asymmetric
> collision damping (§12.5): `compressionDamping: 3.0` (soft, absorbing
> impact) and `extensionDamping: 0.2` (crisp rebound). Run in real-time viz
> mode to watch it bounce, settle noticeably faster than restitution alone
> would produce, and come to rest.

This is a good complementary example to the flag (§7.3): minimal setup,
exercises colliders, restitution, and asymmetric collision damping without
needing surfaces or springs — and, with §12.7, actually comes to rest
rather than jittering forever.

### 12.7 Resting contact & sleeping

Discrete collision detection (§12.4) plus gravity plus fractional
penetration correction (§12.5) is, on its own, the standard recipe for a
particle at rest on a surface to jitter forever instead of stopping — each
step it sinks slightly, gets partially pushed back out, and the resulting
micro-bounce never quite decays to zero. Two complementary mechanisms
close this gap.

**Contact velocity clamping**, every step: when a particle's relative
normal velocity at a contact is below a small threshold `restVelocity`,
and it's within `restPenetration` of the surface, the normal component of
its velocity is zeroed directly rather than having restitution (§12.5)
applied to it — there's no physically meaningful bounce to compute for a
velocity already indistinguishable from rest. This alone stops the jitter
from growing, but the particle still does full physics work every step.

**Sleeping**, temporal hysteresis: a particle that has stayed slower than
`restSpeed` continuously for `restDuration` is marked
**asleep** — excluded from force accumulation and integration entirely,
effectively frozen at its current position, until something wakes it.
This is *not* the same as a fixed-position constraint (§6): it's a
temporary, engine-managed optimization rather than an authored guarantee,
and it reverses on its own the moment the particle is disturbed.
- **The rest test is speed alone**, not contact: `restDuration` below
  `restSpeed` already excludes a particle merely passing slowly through the
  top of a throw, and one hanging still with balanced forces is at rest
  too. A scene whose field forces vary in time (gusting wind) can narrow
  where particles may sleep (a `maySleep` test), since a sleeper feels no
  field forces and a gust could have moved it again.
- **Waking propagates**: an awake particle moving faster than `wakeSpeed`
  that touches a sleeping one, or comes within a small gap of touching,
  wakes it (checked during the normal broad-phase pass, §12.4; pairs of two
  sleepers are skipped there, since they can't disturb each other). This
  covers both landing on a sleeper and sliding out from under one, so a
  heap whose support goes falls in a cascade. A slower neighbour, one at
  rest on the sleeper, doesn't wake it: the sleeper holds it as if pinned
  (infinite mass in the contact response), like solid ground. A moving
  collider touching a sleeper wakes it; a still one doesn't. A
  spring/damper connecting an awake particle to a sleeping one wakes the
  sleeping end (a single connection, or any unbroken edge of a mesh's
  springs, §7.1), since the awake end pulling on it means it isn't actually
  at equilibrium; and an interactive drag (§9.4) or any runtime change to
  a particle's forces/constraints wakes it immediately.
- `restVelocity`, `restPenetration`, `restSpeed`, `restDuration` and
  `wakeSpeed` are per-system defaults (0.05 m/s, 0.5 s, 0.1 m/s for the
  sleep ones), not per-collision-pair — this is a stability/performance
  mechanism, not another creative dial, so simple beats configurable here.
- **Determinism** (§11) still holds: a particle's sleep/wake state each
  step is decided from the same fixed-chunk-reduced state (§9.3), not a
  separate racy check, so which particles are asleep at a given step is
  exactly reproducible like everything else. The sleep pass runs
  single-threaded once a step, after collisions, in a fixed order; a
  checkpoint (§9.5) carries who is asleep and how long the others have been
  at rest, so a resumed run sleeps exactly as the original.
- Sleeping particles skip the force/integration hot loop entirely, which
  is also a genuine performance win at scale (§9.3) beyond just fixing the
  jitter — a large pile of settled particles costs almost nothing once
  they're asleep.

### 12.8 Worked example: a trampoline

> A taut, roughly square surface (§7) — much stiffer structural springs
> than the flag's, and its rim particles pinned to a fixed frame (§6)
> instead of just one edge — sits horizontally a short drop below a ball
> (§12.6's single collidable particle). The ball falls onto the trampoline
> surface, the surface deforms downward under the impact, and its own
> restoring spring force launches the ball back up — a bounce that comes
> from the surface's actual deformation, not a fixed-shape collider's
> restitution coefficient.

This is the concrete scenario that promotes particle-vs-triangulated-
surface collision (§12.4) out of pure speculation: the ball needs to
collide with the trampoline's current (deformed) shape every step, not a
static proxy shape standing in for it. Everything else the trampoline
needs already exists once that lands — a surface (§7) with structural
springs (§7.1) and a rim pinned via `FixedPosition` (§6) is the same
mechanism the flag's pole edge already uses, and the ball itself is
§12.6's worked example unchanged. A shape library entry (§4.5) for
"trampoline" is the natural way to package it once built, the same as a
flag or a ball would be.

## 13. Numerical Stability

Yes, this is achievable, but it isn't a property of any single component —
it falls out of deliberate choices across integration, timestep, spring
stiffness, mass, and force singularities, several of which are already
mentioned elsewhere in this doc. This section consolidates the concrete
techniques and points back to where each already lives.

### 13.1 Integrator choice & the stiffness/timestep relationship

- Explicit (forward) Euler is excluded as an option entirely — it's
  unstable for even moderately stiff springs, which rules it out for
  anything involving §7's structural springs.
- Semi-implicit (symplectic) Euler, the current default (§8), is only
  **conditionally stable**: stable as long as `dt` is small enough relative
  to a spring's stiffness and the masses it connects — roughly
  `dt < 2·√(m/k)` per spring, using whichever of `extensionStiffness` /
  `compressionStiffness` (§5.1) is larger for that spring, since that's the
  binding constraint. It's a good default because it's cheap and,
  unlike explicit Euler, tends to dissipate rather than inject energy, so
  it degrades gracefully rather than exploding outright near the limit —
  but the limit still exists.
- **This formula is optimistic, not a design target.** `dt < 2·√(m/k)` is
  the marginal-stability limit for one isolated spring, using its own mass.
  A spring connecting two particles is actually governed by their *reduced*
  mass, and a coupled mesh — the structural/shear/bend network in §7.1 is
  exactly this case — is bounded by the largest eigenvalue of the whole
  mesh's stiffness matrix, which is meaningfully tighter than any
  single-spring estimate. Marginal stability also isn't *usable* stability:
  whatever `dt` auto sub-stepping derives from this bound should apply a
  safety factor (roughly 0.1–0.5× the formula's result), not use it as-is.
- For scenes that push stiffness toward that limit (e.g. a taut, high-
  stiffness flag cloth), two complementary strategies:
  - **Auto sub-stepping** (§8, `[stretch]`): derive a safe per-step `dt`
    from the stiffest spring/lightest mass currently in the scene and
    automatically sub-step within one recorded/rendered frame, instead of
    requiring the author to hand-tune `dt` against a formula.
  - ~~**Implicit integration** `[stretch]`~~ **[DROPPED, 2026-11-30]**: backward Euler / implicit
    midpoint, unconditionally stable regardless of stiffness, at the cost
    of solving a small linear system per step — the standard approach in
    production cloth solvers (Baraff & Witkin-style). Was worth offering as a
    selectable integrator for scenes where sub-stepping alone gets too slow.
    Confirmed as a real future enhancement rather than core v1 scope: the
    primary target (real-time flags/cloth at moderate stiffness) should be
    well served by sub-stepping alone.

### 13.2 Runtime safety net

- **Mass** (§3) can be an expression; nothing stops an author from writing
  one that reaches zero or negative at some `t`. The engine must guard
  against non-positive mass — reject at validation time when statically
  checkable (e.g. a constant), otherwise clamp to a small positive epsilon
  and warn at runtime — rather than dividing by zero.
- **Force singularities**: both spring forces and N-body gravity (§5) have
  a `1/r` or `1/r²` term that spikes as two particles approach the same
  position. Apply a small softening length (a minimum `r` used in the force
  calculation) — the standard N-body technique — rather than letting a
  near-coincidence produce an unbounded force. The default softening length
  is **configurable per force type**, not one global constant — springs
  and N-body gravity operate at very different distance scales, so a
  single default couldn't sensibly serve both.
- **Blow-up detection**: check for NaN/Infinity in position or velocity
  after each step and fail fast with an error naming the offending
  particle and force, rather than silently propagating garbage. This
  matters most for batch/record mode (§9.2), where an undetected blow-up
  could waste a long headless run before anyone notices at playback — and
  since a run can resume from its last checkpoint (§9.5) rather than
  restarting from scratch, failing fast here costs at most the frames
  since the last shard boundary, not the whole run.
- **Expression evaluation is also NaN/Infinity-checked**, at the moment any
  expression-capable field (§4.1) evaluates — not just downstream once a
  bad value has already propagated into a position/velocity blow-up. The
  error names the specific field path (e.g. `flag.mass`, `wind.strength`)
  that produced it, catching a broken expression at its source instead of
  wherever its effects happen to surface a few steps later.

### 13.3 Precision

Use double precision (64-bit) for all particle state and force
accumulation, not single precision. Long runs (large `duration` over small
`dt`, §8) accumulate floating-point error over many steps, and double
precision is cheap on the JVM relative to the stability headroom it buys.

### 13.4 Collision-specific stability

Penetration correction (§12.5) can itself introduce jitter if applied too
aggressively — fully resolving penetration in a single step can produce
bouncing that wasn't physically there. Correction strength should be
tunable (e.g. correct only a fraction of the penetration per step) rather
than hard-coded to fully resolve in one step.

### 13.5 Diagnostics as an early-warning system

The energy/momentum logging required by §11 doubles as a stability
diagnostic: a spring-only system that's supposed to conserve energy but
visibly gains it over time is a direct, early signal that `dt` is too
large for the current stiffness — well before the simulation visibly
explodes.

## 14. Particle Creation & Destruction

Particles don't have to all exist for the full duration of a run — new ones
can be spawned during a simulation (sparks, smoke, fireworks) and existing
ones removed (expired, left a region, destroyed on impact). This turns the
particle set from a fixed collection declared once into a population that
changes over time.

Worked example: `FireworksShow` and the `fireworks` scene (§9.6), which
spawn stars where each shell bursts and destroy them by lifetime (§14.2).
Some stars spawn more as they burn out (crackling sparks, a split shell's
second bursts), reading their state before §14.2's destruction removes them.
Every burst and launch also leaves smoke, and burning stars leave a trail of
smaller puffs. The smoke rises while hot (buoyancy, §5.2), drifts on a
breeze whose eddies spread it (turbulence, §5.2), and is destroyed by
lifetime like the stars.

### 14.1 Creation: emitters

An **emitter** is the primary spawning mechanism: a spawn rate
(particles/sec, expression-capable so it can vary over time — bursts,
ramps) plus initial-property distributions for each new particle's
position (within a region/volume), velocity, mass, radius, and lifetime.
The core distribution shapes supported natively are **uniform-in-box**,
**uniform-in-sphere**, and **point-with-spread** (a fixed origin plus a
random cone/range, typical for sparks and debris) — covering the common
fire/smoke/spark/firework cases. Anything more exotic (custom shapes,
non-uniform distributions) is left to the Kotlin DSL's programmatic
generators (§4.3).

Newly spawned particles are automatically added to a target group (§4.2),
so any force, constraint, collision rule, or renderer already targeting
that group applies to them with no extra wiring — reusing the existing
group mechanism rather than special-casing spawned particles.

Each emitter draws from its own independent, deterministically-seeded RNG
sub-stream (§11, §14.4) — not a single stream shared across emitters —
so the same master seed reproduces the same spawn sequence for a given
emitter regardless of how many other emitters or threads are running.

A **custom emitter** spawns by its own rules rather than at a rate - the
fireworks launcher, whose bursts appear wherever a shell happens to be when
its fuse runs out. It still belongs with the emitters: the viewer lists it
under EMITTERS, its settings are editable there like a force's fields
(§10.4), and a checkpoint carries its state (§9.5) - which it captures and
restores itself, as plain values, since only it knows what it has in flight.
Its randomness must be exactly replayable for that: the launcher counts
every step of its seeded generators, whatever was drawn, and a restore
replays that many.

`[stretch]` Explicit/event-triggered spawn — e.g. spawning fragment
particles when a spring breaks (§5.4) — is a natural extension but more
speculative than rate-based emitters; scope emitters as the core mechanism
first.

**Particle budget**: an emitter with an expression-capable spawn rate and
no `lifetime` set on its spawned particles will otherwise happily allocate
until the process runs out of memory. Every emitter needs a hard cap on
live particle count, with a defined policy for what happens at the cap —
stop emitting, or evict the oldest — plus a warning when it's hit, rather
than that being a silent behavior change.

### 14.2 Destruction

A particle can be destroyed by:
- **Lifetime expiry**: once `t - spawnTime` exceeds its `lifetime` (§3), if
  one was set.
- **Expression condition**: an expression-capable per-group destroy
  condition evaluated each step (e.g. leaves a bounding region), reusing
  the shared expression engine (§4.1).
- **Collision-triggered**: destroyed on impact with a specific
  collider/group (§12) — e.g. a spark disappearing when it hits the
  ground.
- `[stretch]` **Interactive**: explicit delete via the viewer, alongside
  interactive dragging (§9.4).

### 14.3 Cleanup semantics

- Destroying a particle automatically removes any forces or constraints
  that reference it, rather than leaving a dangling reference — the same
  cleanup already required when a spring breaks (§5.4).
- Particle IDs (§4.2) are never reused while any live reference could still
  point to them, to avoid a stale reference silently resolving to a
  different particle later.
- A particle that's also a surface vertex (§7) can be destroyed too (built
  with cloth tearing, once a `[stretch]` goal). Forces that hold particles
  by the many rather than as one pair — a mesh's springs, wind on its
  triangles, a truss, moment joints — are told first and drop whatever
  reaches a destroyed particle, as if it had broken. The surface itself is
  then **repaired**: every triangle with a destroyed corner, or with an edge
  whose spring has torn, is taken out, so what remains names live particles
  only and can still be drawn, collided with and blown on (§7.2). The same
  repair is what opens a tear in a cloth whose springs break (§5.4). A cloth
  can also wear through: yarns at a free edge (the boundary of the cloth as
  it is now) wear with every fold as it flaps, faster in stronger wind, so a
  flag frays from its fly in; scraps left in no whole triangle catch the
  wind as a drag on each particle, so they blow away rather than drop.
  Constraints that pin particles by id aren't covered: a scene shouldn't
  destroy a pinned particle.

### 14.4 Architectural ripple

Allowing the particle count to change during a run touches several things
already designed around a fixed, upfront N:
- **Performance** (§9.3): spatial partitioning and any preallocated buffers
  need to support insert/remove, not just a static build at `t = 0`.
- **Recording/playback** (§9.2): the columnar per-frame format needs a
  per-frame alive-set, or spawn/destroy events layered on top — the same
  discrete-event channel already carrying force breaks and camera pose
  (§9.1) is the natural place for these.
- **Determinism** (§11): each emitter draws from its **own independent RNG
  sub-stream**, seeded deterministically from the run's master seed plus
  the emitter's stable name/id — not one RNG shared across emitters (or
  threads), since whichever one happens to consume the next value first is
  a function of scheduling, not the seed.
- **Stability** (§13): a newly spawned particle can appear coincident with
  another particle or a collider surface — already covered by the
  softening length (§13.2) and gradual penetration correction (§13.4)
  designed for exactly this kind of near-coincidence, no special spawn-time
  handling needed.

## 15. Testing & Validation Strategy

Physics bugs are unusually cheap to catch here, for two reasons already
decided elsewhere in this doc: determinism (§11) holds exactly, so a given
scenario either produces byte-identical results or a real behavior change
happened — no flaky in-between to account for — and several forces and
collision responses have known closed-form solutions to check against,
rather than needing to eyeball a render. This section is deliberately
lean for a solo project: no CI pipeline, no coverage targets, just the
specific tests that catch real physics bugs cheaply.

### 15.1 Analytic tests

The highest-value, cheapest tests: run a short scenario and compare
against a known closed-form result, with a tolerance appropriate to the
integrator's accuracy (§13.1).
- **Harmonic oscillator**: a single spring-mass system's period should
  converge toward `2π√(m/k)` as `dt` shrinks.
- **Projectile motion**: uniform gravity only, apex height and range
  against `v²sin²θ/2g` and `v²sin2θ/g`.
- **Two-body circular orbit**: N-body gravity (§5.2) between two
  particles — orbital radius should stay stable over many periods, which
  also makes it a good integrator-drift regression check.
- **Bounce apex ratio**: using the §12.6 ball-bounce fixture directly,
  successive bounce heights should follow `h_n = h_0 · e^(2n)` for
  restitution `e` (§12.5) — the cheapest possible test of collision
  response.
- **Truss statics**: a determinate truss (a loaded tripod, a crane jib on
  its hinge and tie, a luffing jib on its foot pins and luffing rope, a
  gantry girder on a rigid and a flexible leg, a guyed mast pinned at its
  foot) settles to the member forces and reactions the method of joints,
  method of sections or moments about the hinge gives - and a derrick's
  boom takes a tip load's thrust by the triangle of forces at its tip.
- **Pendulum**: a hook on a crane's rope swings with period `2π√(L/g)`.
- **Wind on a hanging load**: a crane's hook in a steady wind hangs out at
  `tan θ = F / W` - the wind's horizontal force on it (and the share of its
  rope's that it carries) over its weight.
- **Tipping**: a machine standing on ground contacts (§5.1) is held up
  with the reactions' centre under its centre of mass, and tips when its
  centre of mass passes over the support outline's edge - the load that
  does it is the moment balance about that edge.
- **Rolling** (§12.5): a ball thrown sliding along the floor ends up
  rolling at 5/7 of its speed; one on an incline rolls down at
  `5/7 g sin θ` where a sliding one would hold; rolling resistance μ_r
  slows a rolling ball at `5/7 μ_r g` and holds one below `atan(μ_r)`;
  friction between two particles conserves momentum and angular
  momentum and leaves no slip; poured grain with μ_r = 0.3 heaps at
  28-38°, free-rolling grain rolls off the table.
- **Kelvin's ring speed**: a thin vortex ring (§5.2) of circulation `Γ`,
  radius `R` and core `σ` travels at `Γ/(4πR)(ln(8R/σ) − 1)` - the
  constant is the core's, 1 for this kernel, found by summing over a
  finely divided ring. It keeps its radius and its impulse `½ Σ x × α`
  as it goes, and the stretching matches the flow's gradient.
- **Lennard-Jones pair**: two atoms at `2^(1/6) σ` stay at rest; pulled
  2% apart they swing about it at the well's curvature, period
  `2π√(μ/U'')` with `U'' = 57.15 ε/σ²`. The force is the shifted
  potential's slope, zero past the cutoff, and across a periodic box's
  face a pair feels its nearest images. A pair's virial is `r · f`, by
  the nearest images too, and a thin hot vapour's pressure is the ideal
  gas's, `N k T / V`, within 10%.
- **Equipartition**: a heat bath (§5.2) brings particles - free, or a
  Lennard-Jones liquid - to `3/2 kT` each; with it off, the liquid keeps
  its energy (wobbling, not drifting).
- **Energy/momentum conservation**: promotes the runtime diagnostic
  already required in §11/§13.5 from *logged* to *asserted* — a closed
  spring-only system without damping should conserve energy within a
  bounded tolerance, not drift monotonically.

### 15.2 Golden-file regression tests

A small handful of representative scenarios (the flag, §7.3; the ball
bounce, §12.6; an N-body config; an emitter-heavy scenario, §14.1) run for
a fixed short duration, sampling a compact set of values (positions/
velocities of a few named particles at a few sampled times) into a plain,
diffable text format — deliberately *not* reusing the production Arrow IPC
recording (§9.2) for this, since a golden test wants a minimal, stable
artifact decoupled from that format's own evolution. Compare against a
checked-in reference. A failing golden test means either a real bug or an
intentional behavior change; regenerating the reference is a deliberate,
reviewed action, never automatic.

### 15.3 Component tests

Ordinary unit tests for the pieces most likely to have localized bugs: the
expression parser (§4.1 — parsing, evaluation, and the parse-time
scalar/vector type-checking already required there), scene-construction
validation (§4.2 — malformed input produces the expected error), and
force/collision geometry in isolation (spring force magnitude for known
inputs, sphere–plane/sphere–box intersection correctness, §12.4; the
deck flutter moment of §7.2 against its formula, as a zero-net-force
couple, and with the sign of its power `M·α̇` flipping at the critical
reduced velocity; drag in moving air pushing a still particle along the
wind, and nothing on one moving with it; buoyancy fading with age;
turbulence divergence-free, at its RMS, smooth in space and changing over
its eddy time, §5.2; a sticky liquid's surface tension rounding a cube
into a ball with no gravity, its springs forming at neighbours' distance,
yielding past the yield ratio and breaking past `h`, honey slumping slower
than water, sticky walls holding honey up, slime dripping from a shelf
on a long strand after seconds yet keeping its shape dropped, and a
poured water stream pinching into drops, §5.5). A custom emitter's
checkpoint (§9.5, §14.1) is tested end to end: run, capture, write and
read back, restore into a fresh one, and both carry on identically to the
bit. These
don't need a running simulation at all, just JUnit 5 (already wired into
the build) against individual functions.

### 15.4 When this gets built

Tests start in **Phase 2**, alongside the integrator and forces they're
testing — not deferred to a later "polish" pass. A physics engine without
tests from the start accumulates bugs faster than it can be trusted.
Golden-file infrastructure can start as soon as there's a deterministic
run to sample, using the simple text format above; it doesn't need to
wait for §9.2's real recording format to exist.

## 16. Open Questions (to resolve while iterating on this doc)

- **§10.3 UI implementation approach**: whether the outliner/inspector/
  per-object panels are built as part of the three.js viewer page itself
  or as a separate control-panel layer (e.g. a small UI library
  purpose-built for exactly this kind of live-scene-tree/property-panel
  need) is unresolved — affects how much of §10.3 is "more JS in the
  existing viewer" vs. a new piece of the stack.
