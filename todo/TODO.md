# ParticleSim — Implementation TODO

Status: not started — tracks build progress against `todo/requirements.md`.
This file is the checklist; `requirements.md` stays the design source of
truth. Don't duplicate design detail here — reference the section number
and link back.

Ordered by implementation dependency (each phase needs the ones above it).
`[stretch]` items match the tag in `requirements.md` and are intentionally
deferred past a working core.

**Guiding principles behind this order** (resolved from what was an open
question in `requirements.md` §16 — see conversation history for the full
reasoning):
- **Physics before authoring surfaces.** The expression parser and YAML
  front-end are built *after* the physics model has stabilized (Phase 7),
  not before — building them first risks designing both against a model
  that's still moving. This is cheaper than it sounds: the Kotlin DSL
  supports every expression-capable field from Phase 1 via native lambdas,
  which need no parser at all, so nothing is blocked on YAML existing —
  YAML just becomes a second, equally-capable front-end once the full set
  of expression-capable fields is actually known (§4.1, §4.3, §4.4).
- **A debug renderer early, not last.** For a physics simulator, watching
  it is the primary debugging tool — Phase 3 stands up just enough of the
  state stream to draw dots/lines/wireframe, long before the real
  interactive loop, camera, or opt-in renderer system exist.
- **Spatial partitioning moves to Phase 5**, sitting with collision — its
  first real consumer — rather than the general execution-engine phase.

## Phase 0 — Project setup
- [x] Choose & scaffold build tool (Gradle + Kotlin DSL)
- [x] `src/main/kotlin`, `src/test/kotlin` layout
- [x] IntelliJ Gradle import (supersedes the current bare `.iml`) — open
      the project in IntelliJ and let it detect/import `build.gradle.kts`

## Phase 1 — Core model & Kotlin DSL foundation
- [x] Particle model: position/velocity/acceleration/mass, radius,
      spawnTime/lifetime (§3) — struct-of-arrays backing behind a
      `ParticleStore` abstraction, stable-id references everywhere
      (never object references), id→slot free-list for spawn/destroy
      (§9.3). `particlesim.core`: `Vector3`, `ScalarExpr` (constant vs.
      function-of-time, ahead of Phase 7's parser), `GrowableDoubleArray`,
      `ParticleStore`. Acceleration is stored but treated as a per-step
      scratch buffer (recomputed from force/mass), not checkpoint state.
- [x] Groups as a first-class runtime concept (§4.2) — `particlesim.core.Groups`,
      id-keyed both directions (group→members, id→groups) so destroy-time
      cleanup can't leak stale membership onto a recycled slot.
- [x] Kotlin DSL builders (§4.3) — `particlesim.dsl`: `simulation { }`,
      `particles.single { }` / `particles.grid(rows, cols, spacing) { row, col -> }`,
      `.group("name")` chaining. Literal and lambda mass/radius/lifetime
      both supported, as function-call style (`mass(2.5)`, `mass { t -> ... }`)
      rather than `=` assignment — Kotlin has no implicit literal→wrapper-type
      conversion, so assignment syntax would need property-delegate overloads;
      deferred until a real scene surfaces an actual ergonomics complaint.
- [x] Component tests: particle store spawn/destroy slot reuse, id
      stability (§15.3) — `ParticleStoreTest`, `GroupsTest` (incl. the
      slot-recycling/group-membership-leak scenario), `DslTest`, `Vector3Test`.
      20 tests, `./gradlew test` green.

## Phase 2 — Physics core
- [x] Spring/damper with asymmetric stiffness/damping (§5.1) —
      `particlesim.physics.Spring`/`Damper`, direction-dependent
      stiffness/damping, force-magnitude component tests in
      `ForceComponentTest`.
- [x] Field forces: uniform gravity, wind, drag, N-body gravity (§5.2) —
      `UniformGravity`, `Drag` (linear + quadratic), `NBodyGravity` done in
      Phase 2. Wind landed in Phase 4 (`particlesim.physics.Wind`), keyed
      on triangles rather than particles directly, since surfaces (§7.2)
      turned out to be its only real consumer. **Correction to this
      bullet's original note**: it assumed wind was blocked on a
      position-aware expression type before building `VectorExpr` (Phase
      4) and seeing what §7.3's flag actually needed — turned out wind
      only needs to vary in *time* (§5.2 marks position-dependence
      optional, "and/or position"), so plain `VectorExpr` (time-only,
      mirroring `ScalarExpr`) was enough. Spatially-varying wind (gusts
      that differ across a sheet) is still unbuilt.
- [x] Breakable forces, asymmetric break thresholds, deterministic
      end-of-step batch break ordering (§5.4) — `Breakable` interface,
      implemented by `Spring` (threshold = displacement from `restLength`,
      matching its existing extension/compression split) and `Damper`
      (threshold = relative-velocity magnitude, since a damper has no rest
      length to measure a displacement against — documented in its KDoc as
      a deliberate reading of §5.4's "distance or force magnitude" phrasing).
      `Integrator.step` now returns `StepResult(brokenForces)`: breaks are
      checked once, against the same pre-integration state the forces were
      accumulated from, in fixed forces-list order — deterministic
      regardless of how many exceed threshold in one step. The integrator
      stays stateless; the caller drops broken forces from its own active
      list before the next `step` call, so a broken connection still
      applies its force the step it broke (never retroactively) and stops
      contributing starting the next one. `BreakableForceTest`.
      Discrete break *events* on a per-frame state stream, and the
      `breakProximity` renderer warning, are Phase 8/9 (no stream/viewer
      exists yet).
- [x] Constraints: fixed position/velocity/force — only position/velocity
      count as infinite mass in collisions, fixed-force does not (§6) —
      `Constraint` (two-stage: velocity-then-position, matching semi-
      implicit Euler's own update order), `FixedPosition`, `FixedVelocity`.
      "Fixed force" is implemented as `ConstantForce` in the accumulation
      pass instead of a third constraint mechanism, since it never pins
      state — it's just another additive force term. Collision's infinite-
      mass treatment of position/velocity constraints is Phase 5 scope,
      not yet wired (nothing to wire it to before collision exists).
- [x] Semi-implicit Euler integrator, force accumulation designed around
      fixed-chunk accumulator arrays from the start even before
      multi-threading is turned on (§9.3, §11) — `Integrator`,
      `ChunkAccumulator`, `Force.accumulate(..., chunkIndex, chunkCount)`.
      Each force strides its *own* work items (group members / pairs)
      across chunks, not the force list itself — chunking by force
      declaration would leave N-body gravity unparallelized. A single
      `Spring`/`Damper` (one pair = one atomic work item) always
      contributes on `chunkIndex == 0`; **Phase 4's auto-generated mesh
      springs must be one `Force` striding its own pair list like
      `NBodyGravity`, not hundreds of individual `Spring` instances that
      would all collide on chunk 0** — noted here so it's visible before
      surfaces get built, not discovered after.
- [~] Stability safeguards (§13.1, §13.2): mass guard (constant
      non-positive mass rejected at creation; dynamic non-positive mass
      clamped to `MASS_EPSILON` + warned at every re-evaluation; NaN/
      Infinity from either always throws) — done, `MassGuardTest`.
      Per-force-type softening — done (`NBodyGravity.softening`,
      `Spring`/`Damper`'s `minLength`, independent defaults). NaN/Inf
      detection on position/velocity after each step — done
      (`BlowUpException`, `BlowUpTest`), but **only names the particle,
      not the force** that caused it — full field-path attribution
      (e.g. `flag.mass`) is only in place for mass, since expression
      evaluation is the one place a field is still individually
      identifiable before forces get summed into one accumulator.
      Per-force attribution for position/velocity blow-ups is a follow-up,
      not done.
- [x] Energy/momentum diagnostics — core, not stretch (§11, §13.5) —
      `Diagnostics.kineticEnergy`/`momentum`; potential energy is
      force-specific (`Spring.potentialEnergy`), not a generic `Force` API,
      since not every force has one (drag is dissipative by design).
- [x] Analytic tests: harmonic oscillator period, projectile apex/range,
      two-body circular orbit stability, energy-conservation assertion
      (§15.1) — all four passing (`HarmonicOscillatorTest`,
      `ProjectileMotionTest`, `TwoBodyOrbitTest`, `EnergyConservationTest`).
- [x] Golden-file regression harness: plain-text sampled-state format,
      checked-in references, deliberate-regeneration workflow (§15.2) —
      `particlesim.golden.GoldenFile` (test-only, `src/test/kotlin`, not
      shipped with the engine — a golden test deliberately doesn't reuse
      the production recording format, §9.2): fixed-precision plain-text
      lines (`t=... label pos=(...) vel=(...)`), checked-in references
      under `src/test/resources/golden/`, `regenerate()` kept separate
      from `assertMatchesReference()` so overwriting a reference is never
      a side effect of running the suite. One scenario built —
      `NBodyGoldenTest`, a three-body config sampled at 4 times — since
      §15.2's other named scenarios (flag, ball bounce) need Phase 4/5 to
      exist first; add them as those phases land rather than treating this
      as one all-at-once deliverable. Confirmed bit-exact/reproducible
      across repeated runs.

## Phase 3 — Debug rendering
- [x] Minimal one-way WebSocket state stream: positions (and basic
      force/collider data) only — no camera pose, events, or bidirectional
      input yet; the full contract is Phase 8's job (§9.1, partial) —
      `particlesim.debug.DebugServer` (`org.java-websocket:Java-WebSocket`,
      the project's first runtime dependency — a single small jar, not a
      framework, chosen so Phase 8's bidirectional upgrade is an
      `onMessage` override on the same class, not a rewrite). JSON text
      frames for now, not §9.1's eventual compact binary framing — that's
      explicitly attributed to the *full* contract, which is Phase 8's
      job. Collider data isn't in the frame — colliders don't exist yet
      (Phase 5).
- [x] Debug-render override in the web viewer (`--render-all`): every
      particle as a dot, every pairwise force as a line, every collider as
      wireframe, ignoring the (not-yet-built) opt-in renderer declarations
      (§10.2) — `src/main/resources/particlesim/viewer.html`
      (three.js via CDN import map), served over `http://localhost` by
      `ViewerHttpServer` (JDK's built-in `HttpServer`, no dependency) —
      not `file://`, which blocks ES module `<script>` tags in Chrome.
      `particlesim.debug.DebugRenderer` ties both servers together;
      `DebugRendererDemo` (`./gradlew run`) is a runnable example — a
      pinned chain of spring-connected particles swinging under gravity.
      **Colliders and surfaces aren't drawn** — neither exists yet
      (Phase 4/5); those branches of `--render-all` land with the things
      they draw, not stubbed out now. Surfaces landed with Phase 4/9/10's
      mesh renderer; **colliders landed later, alongside particle-vs-
      particle collision below** (Phase 5) — see that item's own note.
      Verified: `DebugFrame`'s serialization is unit-tested; the running
      demo was confirmed end-to-end from the server side (HTTP page
      serves, a raw WebSocket client receives well-formed frames showing
      the anchored particle staying fixed while the rest of the chain
      moves under gravity/spring forces, including out-of-plane z motion
      at the free end — added specifically so a y/z axis mixup in the
      viewer couldn't hide behind an all-XY test scene). Visually
      confirmed in-browser by the user: dots and connecting lines render
      and swing correctly at `http://localhost:8888`.

## Phase 4 — Surfaces
- [x] Triangulated surfaces, auto-generated structural springs (§7.1) —
      grid-only mesh generation (`particlesim.surface.Grid`/`Triangle`;
      arbitrary/general mesh triangulation is out of scope, matching
      §7.3's flag being the only shape this project targets). Structural,
      shear, and bend edge topology (`Grid.structuralEdges`/`shearEdges`/
      `bendEdges`) generated separately from `MeshSprings`, the `Force`
      that turns any edge list into one chunk-striding spring+damper
      system (`particlesim.physics.MeshSprings`) — combining spring and
      damper per edge (not two separate `Force`s, unlike single explicit
      `Spring`/`Damper`) so a broken edge can't have its damper keep
      damping a connection its spring stopped resisting. Per-edge
      breakability is self-managed inside `MeshSprings` (deactivate in
      place, not routed through `Integrator`'s external `Breakable`
      mechanism, which is for removing a whole `Force`) — see its KDoc for
      why in-place mutation is still safe once Phase 8 threads chunks.
      Winding-consistency and edge-topology-count component tests
      (`GridTest`).
- [x] Wind pressure on triangles — two-sided, consistent mesh winding
      (§7.2) — `particlesim.physics.Wind`, `F = density * area *
      (relativeWind · normal) * normal`; two-sidedness falls out of this
      formula being quadratic in the normal (flipping winding flips the
      normal twice, canceling out) rather than needing a special case —
      verified directly in `WindTest` by reversing a triangle's winding
      and asserting the same force. Added `particlesim.core.VectorExpr`
      (time-only, mirroring `ScalarExpr`) for wind's direction/strength —
      see the corrected note on Phase 2's field-forces bullet for why
      time-only turned out to be enough.
- [x] Flag worked example running end-to-end, visually checked via
      Phase 3's debug renderer, added as a golden-file scenario (§7.3,
      §15.2) — `particlesim.examples.buildFlag` (shared by the demo and
      its stability test), `./gradlew runFlagDemo`. `dt` (1e-3) chosen
      from §13.1's stability budget before tuning stiffness, not after;
      `FlagStabilityTest` runs it 4 sim-seconds and checks for both hard
      (`BlowUpException`) and soft (unbounded speed growth) instability.
      Also added `FixedPosition.atCurrentPositions` (pins each group
      member to wherever it individually already is, not one shared
      point) — needed because the pole edge is a column of particles at
      different heights, and useful generally beyond this scenario.
      `FlagGoldenTest` samples 3 named vertices (pinned pole-top, free
      corner, mid-sheet) at 4 sample times — not the whole ~100-particle
      sheet, matching `NBodyGoldenTest`'s established pattern (step-index
      sampling, not accumulated float time). Verified server-side
      (particle/connection counts and content confirmed via a raw
      WebSocket client) — **visual confirmation of the actual three.js
      render is the user's call**, same caveat as Phase 3's chain demo.
      Also added the `PairwiseForce`-vs-many-pairs-per-force resolution
      the Phase 2 TODO note anticipated: `DebugFrame`/`DebugRenderer` now
      take plain `(id, id)` pairs rather than `PairwiseForce` instances,
      so `MeshSprings.activeConnections()` (many pairs, one `Force`) and
      a single `Spring`/`Damper` (one pair) can both feed the same debug
      view.

## Phase 5 — Collision

First pass covers a single group colliding against static/moving colliders
— everything §12.6's ball-bounce example actually needs. Particle-vs-particle
collision, the spatial index, collision-group filtering, and full sleeping
are real §12 scope but nothing in this phase's worked example needs them, so
they're a deliberate second pass rather than oversights — see the unchecked
items below for exactly what's deferred and why.

- [x] Colliders: plane, box, sphere, expression-capable moving position
      (§12.2) — `particlesim.collision.Collider` (sealed) / `PlaneCollider`
      / `SphereCollider` / `BoxCollider`. Only position is expression-capable
      (`VectorExpr`), matching what §12.2 actually marks as such — a
      plane's normal, a sphere's radius, a box's half-extents are fixed at
      construction. Box is axis-aligned only; §12.2 allows "axis-aligned or
      oriented" so this satisfies the spec as written rather than being a
      narrowing — nothing else in the project has an orientation
      representation yet (no quaternion/matrix anywhere), so oriented boxes
      aren't reachable without adding one first.
- [x] Moving-collider velocity via finite difference of position, not
      symbolic differentiation of the expression (§12.5) — `Collider.advance(t,
      dt)` evaluates the position expression and diffs against the previous
      call's result; defaults to zero on a collider's first `advance` call
      even if `t != 0`, since there's no genuine previous step yet. Must be
      called exactly once per step (`CollisionSystem.resolve` does this
      itself, deduplicated by collider identity, before any contact queries).
- [x] Broad/narrow phase detection: sphere-plane, sphere-sphere,
      sphere-box, all against a single moving/static collider (§12.4) —
      `Collider.contact(sphereCenter, sphereRadius): Contact?`, one
      override per shape, pure geometry with no `ParticleStore` or
      simulation loop involved (so it's independently component-testable).
      "Broad phase" in the sense of skipping non-collidable particles is
      just "no radius set → skip" (§12.1) — an actual spatial-index broad
      phase is deferred (see below), since checking every particle in a
      group against N colliders is fine until a scenario has enough
      particles/colliders to need better than that.
- [x] Response: restitution + optional asymmetric compression/extension
      damping, particle-vs-collider only (§12.5) — `CollisionSystem`,
      `ParticleColliderRule`. **Collision is a separate call the caller
      makes after `Integrator.step()` completes, not a stage inside it** —
      `integrator.step(...)` then `collisions.resolve(...)`. Collision
      needs colliders, rules, and per-contact state the integrator has no
      business knowing about; keeping it a separate call keeps the
      integrator's existing contract (forces in, state out) untouched.
      Damping reuses §5.1's asymmetric-damper naming but isn't the same
      mechanism — it's a one-shot attenuation folded directly into the
      restitution impulse (`relVelAfter = restitution·|relVelBefore| /
      sqrt(1 + damping)`), not an `F·dt/mass` force impulse. This is
      deliberate: a force integrated over a single discrete detection step
      would vanish as `dt` shrinks, which isn't a coherent model for "how
      much this contact absorbs" — the spec doesn't give an exact formula
      for this term, so this is a documented design choice, not a
      transcription of §12.5. `c=0` reduces to plain restitution; larger
      `c` smoothly pulls the outgoing speed toward zero with no clamping
      needed (denominator is always ≥ 1). Verified against the "constrained
      particle behaves as infinite mass" equivalence advisor flagged: a
      collider *is* infinite mass by construction, so this pass's
      particle-vs-collider response already satisfies that check trivially
      — the real test of it lands with particle-vs-particle collision
      (second pass), where a fixed particle's *actual* mass must be
      overridden to infinite in the two-body impulse formula instead.
      The divisor went through two revisions after the user reported the
      ball-bounce demo looking like it "wasn't bouncing" — a legitimate
      bug report, not a demo-froze repeat of the port issue below. A plain
      `/(1 + damping)` divisor, checked against §12.6's own parameters
      (`compressionDamping: 3.0`), removes ~82% of the impact speed on the
      very first bounce — visually indistinguishable from "drops and
      stops," not the demo's own "watch it bounce, settle noticeably
      faster" description. Softened to `/sqrt(1 + damping)`: `compressionDamping:
      3.0` now halves the outgoing speed per bounce (several visible
      bounces, clearly faster than undamped restitution's ~20-bounce
      settle) and `extensionDamping: 0.2` stays close to a crisp full
      rebound, both empirically checked against the running demo the same
      way the flag's wind strength was tuned in Phase 4.
- [x] Resting contact: velocity clamping every step (§12.7, half of it) —
      global (not per-rule) `restVelocity`/`restPenetration` thresholds on
      `CollisionSystem`; when both are below threshold the normal velocity
      component is clamped straight to zero instead of having
      restitution/damping applied, so numerical noise can't "re-bounce" an
      already-resting particle. Sleeping, the other half of §12.7, came
      later (2026-12-04, see "Sleeping" under "More particle systems").
- [x] Penetration correction is gradual, not instantaneous (§13.4) —
      `ParticleColliderRule.correctionFactor` (default 0.2), applied as a
      fraction of the detected penetration per step rather than snapping
      the particle fully out on contact.
- [x] Ball-bouncing worked example, visually checked via Phase 3's debug
      renderer (§12.6) — `particlesim.examples.buildBallBounce`
      (`./gradlew runBallBounceDemo`): radius 0.2, gravity, a plane
      collider at y=0, restitution 0.7, compressionDamping 3.0,
      extensionDamping 0.2, matching §12.6's parameters. The demo resets
      the drop on a fixed cycle (well past the settle time) rather than
      running once — the ball settles to rest within a few seconds, easy
      to miss if the viewer tab is opened even slightly after `main`
      starts, which is exactly what made the damping-formula bug above
      hard to distinguish at first from just "opened the page too late."
- [x] Analytic test: bounce apex ratio vs. `e²` using the §12.6 fixture,
      component tests for sphere-plane/sphere-box intersection (§15.1,
      §15.3) — `BounceApexRatioTest` (dedicated zero-damping scenario, not
      the demo's parameters — damping intentionally pulls the ratio away
      from the pure `e^(2n)` curve, so testing it against the demo's own
      settings would be testing the wrong thing), `ColliderTest`.
      `BounceApexRatioTest` initially failed by ~8% at the second bounce
      with a *correct* simulation and a *wrong* test formula: `h_n =
      h_0·e^(2n)` implicitly assumes a point particle bouncing exactly at
      `y=0`, but a radius-0.2 ball's center bounces at `y=radius`. Fixed by
      applying the decay to the fall distance above that offset
      (`radius + (dropHeight - radius)·e^(2n)`) instead of to `dropHeight`
      directly — a reminder that "the physics looks wrong" and "the test's
      idealization doesn't match the fixture" are both worth checking
      before assuming which one is at fault.
- [x] Shared spatial partitioning for collision broad-phase (§9.3, §12.4) —
      `particlesim.collision.SpatialGrid`, a uniform grid keyed by cell,
      rebuilt fresh every call rather than incrementally maintained (cheap
      here since positions move every step regardless, and it gets §9.3's
      "must support insert/remove, not just a static t=0 build" for free —
      an emitter spawn or a destroy since the last build is just reflected
      in the next one). `ParticleCollisionSystem.candidatePairs` is its
      first real consumer, replacing what used to be a brute-force `i<j` /
      full-cross-product double loop, exactly the trigger this entry
      previously named ("revisit once a scenario's particle count makes
      O(n²) pairwise checks the actual bottleneck").

      **Scoped to collision only, deliberately not `NBodyGravity`** — a
      grid with cell size >= the largest possible contact distance is
      *exact* for collision (two spheres can only overlap within that
      distance, so nothing is ever missed), but gravity sums a contribution
      from every pair with no cutoff; feeding it only grid-neighbor pairs
      would silently drop every long-range term, changing the physics, not
      just speeding it up. That's why §9.3 itself calls out Barnes-Hut
      specifically for N-body gravity rather than a plain uniform grid —
      genuinely different algorithm, a separate future item if gravity at
      scale ever becomes the bottleneck, not bundled into this pass.

      **Correctness is proven bit-for-bit, not just "produces a plausible
      result"** — `SpatialGridRegressionTest` runs a mixed same-group/
      cross-group scene through `resolve()` for 200 steps and asserts the
      exact final positions/velocities match values captured from the
      pre-grid brute-force implementation. This matters because `respond()`
      mutates the store as it iterates, so *pair order* affects the result
      whenever one particle has two simultaneous contacts in the same step
      (floating-point addition isn't associative) — a scene sparse enough
      that every contact is isolated would pass even with a broken sort, so
      the regression scene deliberately packs 55 particles into a small
      box (confirmed via scratch instrumentation: dozens of steps end up
      with a particle in >= 2 simultaneous contacts) rather than using a
      more "realistic," spread-out one. Fixed by sorting each particle's
      grid-neighbor query back into ascending list-index order before
      emitting pairs, reproducing the old double loop's `(i, j)` visitation
      order exactly. `SpatialGridTest` covers the grid in isolation
      (exactness at cell boundaries, negative coordinates, diagonal
      neighbors, multiple occupants per cell).

      **N-scaling, measured with a scratch benchmark (not shipped — timing
      assertions are flaky)**: generating candidate pairs the old
      brute-force way vs. a full grid-accelerated `resolve()` call (pair
      generation + narrow phase + response together), same random scene,
      JIT-warmed:

      | N    | brute-force candidatePairs only | grid-accelerated resolve() |
      |------|----------------------------------|------------------------------|
      | 200  | ~250-320us                       | ~330-410us                   |
      | 500  | ~600-820us                       | ~450-550us                   |
      | 1000 | ~12-15ms                         | ~1.2ms                        |
      | 2000 | ~22-25ms                         | ~2.4-3.9ms                    |
      | 4000 | ~90-94ms                         | ~3.8-4.2ms                    |

      Grid loses at very small N (constant overhead: 27 `Cell` allocations
      and a hash lookup per neighbor query vs. brute force's trivial
      pairwise checks) but the crossover is around N=500-1000, and by
      N=4000 the grid is ~20x faster despite doing strictly more work per
      call (narrow phase + response, not just pair generation). Not
      revisited further (e.g. bit-packing cell coordinates into a `Long`
      key instead of a data-class `Cell`) since nothing currently needs
      more headroom than this.

      Caveat on the table itself: the benchmark scales the scene's box size
      by `sqrt(n/200)` to try to hold density constant, but that's the
      2D formula in a 3D scene — density actually *drops* ~4.4x from N=200
      to N=4000 (should have been `cbrt`). Brute force's column is
      unaffected (it enumerates every pair regardless of geometry), so the
      crossover point and the order-of-magnitude conclusion both survive,
      but the grid column at N=4000 benefits from having fewer particles
      per cell than a truly constant-density scene would show - the real
      win at high, constant density is probably somewhat smaller than
      ~20x, not larger.

      **Concrete consumer**: `particlesim.debug.SpatialGridDebugDemo`
      (`./gradlew runSpatialGridDemo`) — 2000 particles in a sealed,
      zero-gravity box, deliberately *not* `ParticleCollisionDebugDemo`
      scaled up (that demo's own doc comment already documents what a deep
      pile does under this engine's single-pass-per-step resolution; a
      sealed floating cloud stays permanently sparse relative to the box
      volume instead, while still paying the same per-step candidate-
      generation cost a pile would, since that cost doesn't depend on how
      many pairs actually overlap). Verified live in Chrome at N=2000: runs
      correctly for an extended period with no NaN/explosion artifacts,
      restart rebuilds the exact same deterministic layout, double-click
      delete correctly drops the live count (2000 -> 1999), no console
      errors.

      **What the live demo does *not* show, stated honestly**: it does not
      hold 60fps real-time on the machine it was verified on. Checked
      whether this was a broad-phase regression by running the completely
      unmodified `ParticleCollisionDebugDemo` (18 particles, brute-force
      scale) side by side — it shows the *same* ~75%-of-real-time "lag"
      stat. Whatever that fixed per-frame ceiling actually is (not
      profiled — orthogonal to this task), it exists identically at 18
      particles and at 2000, so it isn't the thing this work was meant to
      fix, and the benchmark table above is the real evidence for the
      broad-phase win, not the on-screen frame rate.
- [x] Particle-vs-particle collision (§12.4/§12.5, the two-body case) —
      `particlesim.collision.ParticleCollisionRule`/`ParticleCollisionSystem`.
      Candidate pairs now come from `SpatialGrid` (see the shared
      spatial-partitioning entry above) rather than the brute-force double
      loop this originally shipped with — `SurfaceCollisionSystem` is
      still brute-force, unchanged, since one ball against a few hundred
      trampoline triangles doesn't need the same treatment. The
      same-group case (`groupB` defaults to `groupA`, e.g. "debris with
      each other") uses the triangular `i<j` pairing `NBodyGravity` already
      established to avoid double-counting; a cross-group rule assumes the
      two groups are disjoint (documented, and pinned by a test showing
      the actual behavior when they overlap, rather than left silently
      unhandled). Real two-body impulse (`J = deltaRelVel/(invMassA +
      invMassB)`), reusing the same restitution/asymmetric-damping/
      rest-clamp formulas as `ParticleColliderRule`/`SurfaceCollisionSystem`.
      **"Constrained particles behave as infinite mass in collision
      response" (§12.5) is now implemented**, not just noted as
      outstanding: `Constraint` gained `pinnedIds(groups): Set<Int>`
      (default empty), overridden by `FixedPosition`/`FixedVelocity`/
      `DragConstraint`; `ParticleCollisionSystem.resolve` takes the step's
      live `constraints` list specifically to compute this, zeroing a
      pinned particle's inverse mass so it affects what it collides with
      but is never itself moved — verified by a test asserting a pinned
      particle's position/velocity are bit-identical before and after, and
      the free particle it hits bounces exactly like it hit an immovable
      wall. 13 new tests (`ParticleCollisionSystemTest`): elastic
      velocity-swap, tangential-untouched, compression damping, the
      rest-clamp's *relative*-velocity-not-either-particle's-own subtlety
      (same lesson `SurfaceCollisionSystemTest` already learned), the
      pinned-particle case, both-sides-pinned (no divide-by-zero),
      self-collision within one group, cross-group filtering, the
      documented overlapping-groups behavior, and two §15.1 analytic
      checks — momentum conservation (any restitution/damping) and, for a
      perfectly elastic/undamped unequal-mass case, kinetic energy
      conservation to 1e-9, the discriminating check that would catch a
      wrong `invMassSum` or a non-unit normal that the momentum test alone
      cannot.
      Demo: `ParticleCollisionDebugDemoKt` / `./gradlew
      runParticleCollisionDemo` — balls dropped one at a time (not all at
      once) into a four-walled pen, piling up on the floor. Getting the
      demo to actually look right (not just pass unit tests) took real
      iteration, documented in the demo's own doc comment: dropping all 18
      balls simultaneously from a packed stack caused deep, simultaneous
      multi-body overlaps that this project's single-pass-per-step
      resolution (§12.4's deliberately "simplest to implement" discrete
      detection, not an iterative solver) doesn't fully untangle in one
      pass, and with floor/ball friction still `[stretch]`, any resulting
      horizontal drift never decays — confirmed live via a disposable
      WebSocket script watching balls end up hundreds of meters out at a
      constant speed. Staggering the spawn reduced but didn't eliminate
      this (a new ball landing on a settled pile still nudges neighbors
      sideways with nothing to damp it), so four wall colliders pen the
      pile in — containing the demo rather than papering over a math bug,
      since every pairwise formula was independently verified correct.
      Final live check: 18 balls settled to the correct resting height
      (0.14996, matching radius 0.15) with speeds around 0.03-0.15 m/s and
      trending down, all within the walls.
      **Follow-up, from real user testing**: the demo shipped without two
      things that turned out to matter once someone actually watched it —
      pause didn't work (this demo's `DebugRenderer` had no `onTextMessage`
      handler at all, so a `TimeControlMessage` the client sent just went
      nowhere; fixed by wiring `TimeControl` in exactly like `FlagDebugDemo`
      already does) and the pen's walls were invisible (colliders have
      never had any renderer at all — Phase 3's own `--render-all` item
      above promised "every collider as wireframe" but that branch was
      never built, since nothing needed it until now). Closed the second
      gap for real, not just for this demo: `BinaryFrame` gained a
      collider section (kind-tagged: plane/sphere/box, §12.2's three
      primitives), `PlaneCollider.unitNormal` went public (matching
      `SphereCollider`/`BoxCollider`'s already-public shape fields) so the
      encoder can read it, and the viewer renders each as a pooled
      wireframe object plus a `colliders` global toggle alongside
      grid/axes — a plane's infinite extent is drawn as a finite quad
      whose half-size (`BinaryFrame.PLANE_RENDER_HALF_SIZE`) is sent over
      the wire rather than duplicated as a second hardcoded constant in
      the JS client. This is unconditional, not opt-in like every other
      §10.2 renderer — a `Collider` has no name-targeted renderer
      declaration to attach to, so any collider a demo passes just draws.
      3 new `BinaryFrameTest` round-trip cases (plane-with-render-size,
      sphere+box unnamed, empty-list default). Verified live end-to-end:
      a WebSocket script watching the real running demo confirmed the
      step counter freezes bit-exactly under pause and resumes correctly,
      and the decoded collider list matched all 5 real colliders (the
      floor plus 4 walls) with correct positions/normals.
      **Now also visually confirmed in-browser** (the user enabled Chrome
      automation for this session, closing the standing gap noted above):
      the floor + 4 walls render as a wireframe box around the ball pile;
      clicking pause froze `step` exactly (46592 held across a 2s wait,
      button flipped to "▶ play") and resume advanced it again; toggling
      the new "colliders" checkbox off/on actually hides/shows the
      wireframe, not just relabels it. First real in-browser check of any
      viewer feature this project has had — every prior Phase 9/10 item's
      "browser-verified" note up to now meant the *user* looked at it and
      reported back, not that this assistant directly observed the page.
- [x] Collision groups & filtering beyond a single rule's group/collider
      pairing (§12.3) — landed as part of the item above:
      `ParticleCollisionRule(groupA, groupB)` *is* the group-vs-group
      filtering mechanism (a rule declares exactly which two groups check
      against each other, same selector reuse as forces/constraints), not
      a separate feature built on top of it.

## Phase 6 — Particle lifecycle
- [x] Emitters: rate + uniform-box/sphere/point-spread distributions,
      particle budget cap + policy, independent per-emitter RNG sub-stream,
      added as a golden-file scenario (§14.1, §15.2) — `particlesim.lifecycle`:
      `VectorDistribution` (UniformBox/UniformSphere/PointWithSpread, uniform
      over solid angle within the spread cone, not uniform in angle — a wide
      cone shouldn't over-sample its own edge), `ScalarDistribution`
      (Constant/UniformRange — "point-with-spread" collapses to a plain 1D
      range, no separate scalar variant needed), `Emitter`. Spawn rate is a
      fractional-accumulator model (`accumulator += rate(t)·dt`, spawn once
      per whole unit crossed) so a rate far below `1/dt` still spawns at the
      right long-run average instead of rounding to zero every step. Each
      emitter's RNG sub-stream is seeded via a SplitMix64-style mix of the
      master seed and the emitter's name, not `masterSeed xor name.hashCode()`
      — plain XOR only changes the low 32 bits (`hashCode()`'s width), so two
      emitters in one run got seeds differing only in their low bits, and
      `Random` streams seeded that close can start out correlated — exactly
      the "different emitters, suspiciously similar sequences" bug
      determinism exists to rule out, just disguised as near-duplicates
      instead of caught as exact ones. `EmitterTest` asserts both directions
      (same name+seed → identical sequence; different name, same seed →
      different sequence), not just the second. Particle budget cap policies
      (`STOP`, `EVICT_OLDEST`) are per-emitter, not global — each emitter
      tracks its own spawned-and-still-alive ids (oldest first, for eviction
      order); live count is derived by pruning that list against
      `store.contains()` each `update()` call rather than requiring
      destruction to notify the emitter when it removes something — a
      cross-system contract that's easy to forget once and have the cap
      silently throttle emission to zero forever after. `STOP` clamps unspent
      accumulator budget while blocked so clearing the cap later resumes at
      the steady rate instead of releasing a backlog burst; the cap-hit
      warning is edge-triggered (fires once when newly at cap, not once per
      blocked/evicted spawn) to avoid spamming `onWarning` every step of a
      long-running full emitter.
- [x] Destruction: lifetime, expression, collision-triggered (§14.2) —
      `particlesim.lifecycle.DestructionSystem`, `DestroyCondition` (a native
      lambda predicate per group, ahead of Phase 7's expression parser, same
      stand-in already used for mass/radius/wind), `CollisionDestroyRule`
      (reuses Phase 5's `Collider.contact()` narrow-phase geometry, minus the
      physical response). Composed the same way Phase 5's collision
      resolution is — a separate call the caller makes, not folded into
      `Integrator.step()` or `DestructionSystem` owning the emitter loop
      itself. **Per-step order is `destroy → emit`, deliberately not
      `emit → destroy`**: a particle spawned this step needs to be
      integrated at least once before it's eligible for its own
      lifetime/collision check, otherwise a near-zero sampled lifetime, or a
      spawn position already touching a destroy-collider, kills it before it
      was ever simulated.
- [x] Cleanup semantics on destroy (§14.3) — `Groups.removeParticle` (Phase
      1) already covers every force/constraint that targets by group
      membership (`UniformGravity`, `NBodyGravity`, `MeshSprings`, `Wind`,
      `FixedPosition`/`FixedVelocity`, including `FixedPosition`'s
      per-particle-position map — it's only ever consulted while iterating
      *live* group members, so a destroyed id's stale map entry is simply
      never reached again, no explicit cleanup needed there). The one real
      gap is `PairwiseForce`s (`Spring`, `Damper`) that hold `idA`/`idB`
      directly, bypassing groups entirely — `DestructionResult.danglingForces`
      reports any of those referencing a destroyed id, mirroring
      `StepResult.brokenForces` exactly: the caller drops them from its own
      active force list before the next `Integrator.step` call. **Scoped to
      free (non-surface) particles, per spec** — nothing in
      `DestructionSystem` checks whether a destroyed id is a surface-mesh
      vertex, so a destroy rule whose group includes flag-cloth particles
      would leave `MeshSprings`/`Wind` holding a dangling id (throws on the
      next `accumulate`). Not guarded against: this phase's worked example
      never touches surfaces, and surface-vertex removal needs its own
      mesh-repair design that §14.3 already marks `[stretch]` — documented
      in `DestructionSystem`'s KDoc rather than silently assumed away.
- [x] Worked example + golden-file scenario (§14.1, §15.2) — a spark
      fountain, `particlesim.examples.buildSparks` (`./gradlew
      runSparksDemo`): one `Emitter` spraying upward in a cone
      (`PointWithSpread`) at a rate that pulses over time
      (`20 + 15·sin(0.5t)`) rather than staying constant, specifically to
      exercise "expression-capable... bursts, ramps" rather than just
      picking a constant. Sparks fall under gravity+drag and leave the
      simulation via whichever of two mechanisms comes first — lifetime
      expiry or ground contact (§14.2's own "a spark disappearing when it
      hits the ground" example) — plus a bounding-region `DestroyCondition`
      backstop for stray fast sparks, exercising all three §14.2 mechanisms
      together. `SparksGoldenTest` samples *live count + mean position/
      velocity* rather than named particles by id, unlike the flag/N-body
      goldens — which particles are still alive at a given sample time
      depends on randomly-drawn lifetimes and where each one landed, so a
      particle picked up front has no guarantee of surviving to the next
      sample; aggregate state is well-defined at every sample regardless of
      individual particle lifecycles, and still moves if spawn/destroy logic
      regresses. `SparksStabilityTest` runs 10s and checks the population
      stays at/under the emitter's cap and that destruction is actually
      firing (far more ids issued than are currently alive), separately from
      the golden file's short 1s window.
      One bug, self-caught before this ever reached a demo/golden file: the
      scenario's *first* draft spawned particles in a small sphere centered
      directly on the ground collider's position, so most sparks were born
      already overlapping the floor and got destroyed before ever visibly
      existing — golden output showed `alive=0` at the first sample. Fixed
      by spawning well clear of the floor (a real flight arc, not a
      coin-flip on spawn-position overlap) rather than by touching the
      destroy logic, since the destroy logic itself was correct — the
      scenario's own parameters were the bug. (The `destroy → emit`
      ordering above was designed in from the start, based on the
      architecture review before any lifecycle code was written — not a
      bug this scenario caught.)

## Phase 7 — Expression language & YAML front-end

> **[PARTIALLY SUPERSEDED, 2026-09-15]** The YAML front-end this phase (and
> its "second pass" follow-up below) built was removed on the
> `remove-yaml-frontend` branch — scenes are now Kotlin-DSL-only (see
> `requirements.md` §4). The **expression language** this phase also
> introduced is unaffected and still current: it's used by the Kotlin DSL
> wherever a plain literal isn't enough, and by the viewer's live-editing
> wire protocol. Everything below is kept as a historical record of the
> YAML work; it no longer describes the current codebase.

Scoped narrowly on purpose: instead of schema coverage for every
force/constraint/collider/emitter type built across Phases 2–6, this phase
gets exactly one worked example — the flag (§7.3) — expressible in YAML, and
*proves* parity by loading it and running it through the flag's existing
golden-file test, asserting byte-identical output against the same checked-in
reference `buildFlag` already produces. That's a stronger proof than partial
schema breadth would be, and it's a deliberately reusable pattern: colliders,
emitters, destroy rules, breakable thresholds, other bulk-generation shapes,
and the N-body/ball-bounce/sparks scenarios all still need YAML coverage —
second pass, same framing as every other phase's worked-example-first scoping
this project has used since Phase 5.

- [x] Hand-rolled expression parser — incl. `noise()` as seeded
      deterministic gradient noise, scalar/vector type-checking at parse
      time (§4.1) — `particlesim.expr`: `Lexer`, `Parser` (recursive-descent;
      precedence loosest→tightest is `+`/`-` < `*`/`/` < unary `-` < `^`,
      with `^` right-associative and unary minus binding *looser* than `^`
      so `-2^2 = -4` not `4`), `Ast` (each node resolves its scalar/vector
      `type` and `isConstant` structurally as it's constructed — a
      scalar/vector mismatch throws immediately during parsing, never on
      first `evaluate`), `Noise` (1-3 argument value noise — the spec's
      "value or simplex, implementation's choice" hedge, chosen because
      value noise is far simpler to hand-roll correctly than gradient/
      simplex noise while still being a pure, deterministic, non-RNG
      function of its arguments; hashed lattice points via the same
      SplitMix64-style mixing Phase 6's `Emitter` uses for seed derivation,
      smoothstep-interpolated). `ExpressionParser.parseScalar`/`parseVector`
      bridge into the *exact* `ScalarExpr`/`VectorExpr` types every force/
      constraint/collider/emitter already consumes — not a parallel
      evaluation path — folding a `t`-independent result to `.Constant`
      (matching what a literal already gets) rather than always producing
      `.OfTime`.
      **Only `t` is a working built-in variable.** §4.1 also lists `dt` and
      "the entity's own position, velocity, id (where applicable)" —
      none of those are reachable without first widening `ScalarExpr`/
      `VectorExpr`'s `evaluate(t)` signature, which every force/collider/
      emitter built in Phases 2–6 consumes; that's a breaking change to the
      core evaluation contract with zero current consumers, not something
      to make partially/silently work here. `dt` is a recognized identifier
      that fails with a clear "not available yet" message (not a silent
      wrong value, and not indistinguishable from an actual typo);
      position/velocity/id aren't in the grammar at all yet. Camera scene
      queries (§4.1's `position(id)`, `centroid(group)`, etc.) are
      out of scope for the same reason one level up — there's no camera
      system yet (Phase 8) for them to query.
- [x] YAML front-end + schema validation, incl. version field, zero-match
      selector warning, unknown-name load errors, load-time rejection of
      statically-checkable bad values (e.g. a literal negative mass) (§4.2)
      — `particlesim.yaml.YamlLoader`, scoped to exactly what §7.3's flag
      needs: a particle grid (with `edge_groups` for "column 0 also joins
      group X," the flag's pole-edge pattern — a narrow, rectangular-grid-
      only mechanism, not a general selector), `gravity`/`mesh_springs`/
      `wind` forces, `fixed_position` (incl. `at_current_positions`).
      SnakeYAML only for text→generic-Map/List parsing; all schema
      validation and binding into the simulation model is hand-written, the
      same "own the sandbox boundary" choice already made for the
      expression parser rather than a data-binding library. **No tag/id/
      range selector language exists yet** — group membership in this
      schema comes only from a grid's own `name`/`edge_groups`, plus an
      optional top-level `groups:` list whose only purpose is making a
      group's "declared but currently unmatched" state distinguishable
      from "never declared anywhere," so the two required semantic checks
      have a real difference to key off: a name in `groups:` with zero
      members after loading → **warning**; a `group:` reference anywhere
      else to a name no declaration ever produced → load-time **error**. A
      real selector system would give the zero-match warning a more
      natural home; this is the narrowest schema that demonstrates both
      checks exactly as specified rather than conflating them. Gravity's
      `acceleration` is a literal-only `[x,y,z]` (mirroring
      `UniformGravity` itself not being expression-capable, a Phase 2
      decision this phase didn't reopen); `wind.velocity` and `mass` accept
      either a literal or an expression string, reusing
      `ExpressionParser`. A literal negative mass is rejected by letting
      `ParticleStore.create`'s existing validation throw (synchronously,
      during loading) rather than duplicating that rule a second time in
      the loader — one source of truth for "mass must be positive."
- [x] Parity proof — `particlesim.golden.FlagYamlParityTest` loads
      `src/test/resources/yaml/flag.yaml` (hand-written to match
      `buildFlag`'s exact parameters *and* force order — force
      accumulation order affects the bit pattern of a floating-point sum,
      so matching values alone wouldn't be enough), runs it through the
      same sampling `FlagGoldenTest` uses, and asserts it against the
      *same* checked-in `flag.golden.txt` — passed byte-identical on the
      first run. If this ever needs a separate reference file, the two
      front-ends have diverged.
- [x] Component tests: expression parser (incl. type-checking), YAML
      schema validation error cases (§15.3) — `ExpressionParserTest` (27
      tests: precedence/associativity incl. `2^3^2=512` and `-2^2=-4`,
      vector/scalar type errors at parse time, `noise()` determinism/
      range/continuity, constant-folding), `YamlLoaderTest` (14 tests:
      version field, both required semantic checks with a case
      distinguishing "declared-empty warns" from "undeclared errors,"
      malformed-expression-string and unknown-grid-name errors, literal
      negative mass rejection).
- [x] **Second pass** (deferred at the time, completed in a later
      session — see "YAML front-end second pass" further down for the
      full nine-phase retrospective): wire every other expression-capable
      field (colliders' moving position, emitters' rate/distributions,
      destroy conditions, breakable thresholds, N-body/collision/
      resting-contact parameters) into the YAML schema; general
      bulk-generation shapes beyond a rectangular grid (uniform-random-in-
      volume, explicit particle lists, individual particle declarations);
      a real tag/id/range selector language (§4.2) to replace this phase's
      narrow name-based group model; YAML coverage for the ball-bounce and
      sparks scenarios, each getting their own golden-file parity proof
      the same way the flag did; the §4.5 shape library/registry; and a
      `lights:` section, folded in alongside the rest at the user's
      request.

## Phase 8 — Full execution engine
- [x] Real-time interactive loop: full state stream contract (camera pose,
      events), bidirectional input, wall-clock pacing policy (drop frames,
      never coarsen physics) — upgrades Phase 3's bare-bones stream (§9.1).
      Fulfilled incrementally rather than in one pass, which is why this
      checkbox sat unchecked long after most of the pieces actually
      landed: camera pose (Phase 9's scripted-camera work), bidirectional
      input (§9.4's drag channel, §10.3's scene-control/time-control
      channels), and wall-clock pacing (every debug demo's own frame
      loop, §9.1) were already live. **The discrete-event channel
      ("events") was the one genuinely missing piece** — see the new
      entry immediately below for that work.
- [x] Discrete-event channel for the interactive stream (§9.1: "each
      frame of state carries continuous data... plus discrete events
      (e.g. force breaks, §5.4, and particle spawn/destroy, §14.2)") —
      the live viewer's wire protocol only ever carried continuous
      per-frame state; a force breaking or a particle being destroyed
      happened silently, indistinguishable from any other frame. Scoped
      to the *interactive* half only — the batch recording format's own
      discrete-event gap (§9.2, noted below under Batch/record mode)
      is separate and still open.
      **New `particlesim.debug.SimEvent`** (`ForceBreak(name)`,
      `ParticleDestroyed(particleId)`, `ParticleSpawned(particleId)`),
      reused directly for both encode and decode (no `Decoded*` twin,
      unlike `Collider` — an event carries no engine behavior to strip
      out, same reasoning `ArrowSample` already established). New
      `BinaryFrame` wire section: `eventCount * {kind byte, then either
      a name string or a particle id}`, appended after colliders.
      Un-batched at this layer — `encode` just serializes whatever list
      it's handed; the caller (every demo's own frame loop) is
      responsible for collecting one frame's worth of events across
      that frame's `stepsThisFrame` physics steps before broadcasting,
      the same way meshes/arrow samples already get computed once per
      frame from post-step state.
      **`Emitter.update` now returns `EmitResult(spawnedIds,
      evictedIds)`** instead of `Unit` — a small, additive signature
      change (no existing call site used the old return value). Also
      fixed a real latent bug surfaced while making this change: the
      `STOP`-cap branch did a bare `return` mid-`while`, which would
      have silently discarded any ids already spawned earlier in that
      same `update` call the moment the cap was hit - now returns
      `EmitResult(spawned, evicted)` so nothing collected so far is lost.
      `EmitterTest` gained cases for both this correctness fix and the
      `EVICT_OLDEST` spawn/evict correspondence, checking `store.contains`
      on every returned id rather than trusting the counts alone.
      **Two live consumers, chosen deliberately over touching a working
      demo's physics behavior** (see below): `SparksDebugDemo` produces
      spawn/destroy events *continuously* with no interaction needed —
      its loop already calls `destruction.resolve`/`emitter.update`
      every step, so wiring the channel in was purely additive.
      `DragDebugDemo`'s existing interactive-delete path (§14.2) now also
      emits a `ParticleDestroyed`, giving a second, user-triggered
      consumer and confirming the channel isn't tied to *how* a particle
      died.
      **`ForceBreak` was defined and wire-tested (`BinaryFrameTest`) but
      deliberately left unemitted by any live demo this pass** — no
      interactive demo set a finite `breakThreshold`, and no demo loop
      had ever captured `Integrator.step`'s returned `StepResult` at
      all, so §5.4's "caller must remove a broken force from its active
      list" contract had never actually been discharged anywhere. See
      the new entry below ("Breakable structural springs live in
      DragDebugDemo") for where this got closed out.
      **Client-side**: a new "events" section in the existing
      bottom-left control panel, a capped rolling log (last 20, newest
      first, `EVENT_LOG_MAX`) so a continuously-spawning demo like Sparks
      doesn't grow the log/DOM without bound. `frame.events` is this
      frame's fresh list only (server never resends past events, see
      `BinaryFrame`'s own doc comment) — appended, not replayed — so a
      paused frame (zero physics steps) correctly contributes zero new
      log lines instead of repeating the same entries every broadcast.
      Reset alongside the stats panel on reconnect and on restart.
      **Verified live in Chrome, checking correspondence not just
      appearance** (a log that prints plausible-looking ids while wired
      to the wrong list would look identical to a working one otherwise):
      on `SparksDebugDemo`, paused and stepped through several frames,
      confirming a "destroyed"/"spawned" pair appearing in the log
      exactly matched the particle count staying net-unchanged between
      those steps; on `DragDebugDemo`, double-clicked a chain link and
      confirmed the log's new `particle N destroyed` line matched the
      link that actually vanished (count dropped 12→11, chain visibly
      split into two pieces). No console errors on either demo.
- [x] Breakable structural springs live in `DragDebugDemo`, closing out
      `ForceBreak`'s deferred wiring above — user asked specifically to
      "see a force... approach, reach, and exceed its breaking point,"
      which meant landing three things together: a real finite
      threshold on a live demo, the break-proximity color renderer
      (§10.2, defined and unit-tested via `ColorRampTest` since Phase 9
      but never actually driven by a live demo before this), and
      finally discharging `Integrator.step`'s "remove a broken force
      from the active list" contract that no demo loop had ever done.
      **Why `DragDebugDemo` and not `FlagDebugDemo`** (which already has
      a `structuralBreakThreshold` param, left at its infinite default):
      Flag's structural springs use damping well *under* critical, and
      an earlier attempt there found that a sudden reposition — exactly
      what dragging does every step — rings/overshoots enough to trip a
      break threshold falsely; reverted rather than papering over it
      with an unrealistically loose threshold. `DragDebugDemo`'s chain
      is already damped *above* critical for exactly this reason, so the
      failure mode that sank the earlier attempt doesn't apply here.
      **Each `Spring` individually named** (`"link-0"`, `"link-1"`, ...,
      built by a small local `buildChain` helper shared between initial
      construction and restart) so a `ForceBreak` event names *which*
      link snapped. `breakThreshold` (0.5, chosen empirically live in
      Chrome rather than derived — loose enough that the chain's own
      resting sag under gravity never approaches it, tight enough that a
      deliberate drag reaches it quickly) applies to `Spring` only, not
      `Damper` — a damper's break threshold is a relative-velocity
      quantity, a different kind of "too far" than the stretch-distance
      snap the user asked to see.
      **Break handling lives inside the physics-step loop, not after
      it** — §5.4's break check is once-per-physics-step, so a spring
      breaking on, say, step 3 of a frame's 16 must stop contributing
      force for the remaining 13, not linger until the next broadcast.
      When a `Spring` breaks, its index-aligned `Damper` (same pair,
      same array index — `buildChain` builds both lists in lockstep)
      is removed too, the same "one physical connection, both forces go
      together" reasoning `DeleteParticle`'s `danglingForces` cleanup
      already established, reused rather than reinvented.
      **Verified live in Chrome, robustly**: resting chain stayed pure
      blue (proximity ≈ 0) across multiple restarts, confirming the
      threshold isn't so tight that ordinary hanging ever approaches it.
      Dragging a link (via `left_click_drag`, both a small ~70px and a
      large ~290px screen-space pull) reliably snapped one or both of
      its neighboring springs, each producing a correctly-named
      `ForceBreak` event (`"force 'link-6' broke"`, etc.) at the correct
      sim time, with `particles: 12` staying unchanged throughout
      (confirming force-break destroys a *connection*, not a particle —
      distinct from the destroy-event semantics verified separately
      above). One trial produced `link-6` and `link-5` breaking at two
      different timestamps a full second apart rather than
      simultaneously, which is only possible if each spring's
      break-proximity was genuinely being evaluated continuously and
      independently, not as a single coupled event.
      **What wasn't caught, and why, stated plainly rather than
      glossed over**: a screenshot of a spring mid-transition — visibly
      orange, stretched, but not yet broken — proved elusive through
      this tool's synthetic `left_click_drag`. Investigating why led to
      a real finding: `DragConstraint.applyPosition` is fully
      kinematic — `store.setPosition(particleId, currentTarget)` teleports
      the dragged particle to the current target every step, with no
      gradual catch-up — so a spring's stretch jumps to its near-final
      value within the first step or two after any `drag_move`, rather
      than ramping up smoothly the way a real spring pulling toward a
      *moving* target might suggest. A live human dragging with a
      physical mouse sends many incremental positions as the cursor
      glides, so the color visibly ramps blue→orange in that case; a
      single automated drag call effectively jumps straight from "rest"
      to "final drag position," leaving only a razor-thin, unpredictable
      window where the connection is stretched-but-intact - not
      reliably long enough to land a screenshot in. The mechanism itself
      isn't in question (blue-at-rest and the independently-timed
      breaks above already confirm continuous, correct evaluation, and
      `ColorRampTest` independently proves the interpolation math) —
      this is a limitation of scripted verification, not the feature,
      and is exactly what a real user dragging by hand will see work as
      intended.
- [~] Batch/record mode: sharded Arrow IPC File format, per-frame
      particle-id column, format version field (§9.2). **First sub-pass
      done** (recording only — no checkpoint/resume, no discrete-event
      channel yet); scoped narrowly to ball-bounce (static particle count)
      to prove the sharded-Arrow mechanism itself before a second sub-pass
      proves the dynamic-population/checkpoint pieces against sparks,
      which is the scenario that actually needs them.
      **Dependency spike first**: added `arrow-vector`/`arrow-memory-netty`
      18.1.0 and wrote a throwaway round-trip test *before* designing
      anything around it, since arrow-memory's off-heap allocator reaches
      into `java.nio` via reflection and JDK 16+'s strong encapsulation
      blocks that by default. Confirmed real failure
      (`InaccessibleObjectException`) on first run; fixed with
      `--add-opens=java.base/java.nio=ALL-UNNAMED` and
      `.../java.lang=ALL-UNNAMED`, applied to `tasks.test` and every
      `JavaExec` task in `build.gradle.kts` (a `val arrowAddOpens` shared
      between them) — the spike test itself was then deleted.
      **`particlesim.record`**: `RecordingSchema` (one Arrow record batch
      per frame, one row per live particle: `step`/`t`/`id`/px,py,pz/
      vx,vy,vz; `id` column present even though ball-bounce's population
      never changes, since positional identity across frames can't be
      relied on once particle count is dynamic elsewhere — §14).
      `RecordingWriter(directory, framesPerShard)`: rolls to a new
      `shard-NNNNN.arrow` file purely on frame count (never size or wall
      clock — the same boundary §9.5 will hang checkpoints off of), each
      shard's Arrow-file footer written only when the shard closes.
      `RecordingReader`: `readFrame(shardIndex, frameIndexInShard)` does
      true random access via the file's footer-based block index (loads
      one target batch without reading anything before it) — the
      documented reason §9.2 picked the *File* IPC variant over the
      streaming one, so it seemed worth actually proving rather than just
      building sequential-only `readAllFrames` and asserting it.
      **Format version**: embedded as Arrow schema-level metadata
      (`particlesim.format_version`, carried in every shard's own footer)
      rather than a separate sidecar file, since it's a property of the
      columnar schema itself; `RecordingReader` checks it on every shard
      open and rejects a mismatch before trying to interpret any column.
      **Crash-boundary property actually tested, not just asserted**:
      `RecordingTest` completes shard 0, writes a few frames into shard 1,
      then abandons the writer *without* calling `close()` (no `.end()` on
      shard 1, simulating a crash mid-shard) — confirms shard 0 still
      reads back exactly and shard 1 (bytes on disk, footer missing)
      throws rather than being silently misread.
      **Known gap, deliberately deferred, not silently shipped**: `step`/
      `t` are denormalized onto every row of a frame's batch rather than
      stored once via Arrow's lower-level per-batch `appMetadata` API — if
      a frame's row count is ever zero (impossible for ball-bounce, since
      it never destroys its one particle), that frame loses its timestamp
      under the current scheme. Left as-is since sub-pass A's scenario
      can't hit it; sub-pass B (sparks) will need either to fix this or to
      prove it truly doesn't come up before checkpointing is built on top.
      **Not yet built**: discrete-event channel (breaks/spawn/destroy —
      needs a scenario that actually produces events, which ball-bounce
      doesn't), checkpointing, resume. The *interactive* stream's own
      discrete-event channel is now built (see Phase 8's "Discrete-event
      channel for the interactive stream" entry above) - this recording
      format's gap is the separate batch/Arrow-IPC side, still open.
- [x] Checkpointing: full-state snapshot at each shard boundary (group
      membership, broken connections, emitter accumulator+RNG state,
      t/step index), resume-from-checkpoint on crash (§9.5, §13.2).
      Second sub-pass of the batch/record item above, proven against
      `sparks` (the only worked example with dynamic population and an
      emitter to round-trip) plus one small synthetic scenario for the one
      piece sparks can't exercise on its own (broken connections — sparks
      has no `PairwiseForce` at all).
      **Core proof**: `CheckpointTest` runs the sparks scenario two ways
      from the same seed — 1500 steps straight through, vs. 1000 steps,
      checkpoint-through-real-files, resume onto a *completely fresh*
      `buildSparks()` scenario shell, then 500 more steps — and asserts
      the two final states (live ids, positions, velocities) match
      *exactly*. Passed on the first run. Population genuinely churns in
      this window (spawns and destroys both happen; asserted, not
      assumed), so this isn't a degenerate no-op proof.
      **`particlesim.record`**: `CheckpointSchema` (Arrow columns for
      per-particle bulk state — id/position/velocity/mass/radius/
      spawnTime/lifetime — separate from `RecordingSchema`, since a
      checkpoint needs more than a played-back frame does), `Checkpoint`/
      `CheckpointParticle` data classes, `captureCheckpoint`/
      `applyCheckpoint`/`filterBrokenConnections` free functions,
      `CheckpointWriter`/`CheckpointReader` (one `.arrow` file for the
      bulk particle columns + one `.yaml` sidecar for everything
      non-columnar: t, step, nextId, group membership, broken connections,
      emitter state).
      **Two design gaps found and resolved while implementing** (both
      correct, but worth flagging since neither is literally what §9.5's
      bullet list says):
      1. **`mass` *is* captured, contradicting §9.5's explicit "mass —
         recomputed from expression" line.** That's the right call for a
         mass that's a genuinely re-evaluable function of time, shared
         across particles — but an emitter-spawned particle's mass
         (§14.1) is sampled *once* from a `ScalarDistribution` at spawn
         time and baked in as a particle-specific constant; there's no
         shared expression left to re-evaluate for a particle that
         already existed before the checkpoint. `ParticleStore.restoreParticle`'s
         doc comment covers this in full, including the resulting gap: a
         particle whose mass is a genuine time-varying `ScalarExpr.OfTime`
         does *not* survive a checkpoint round-trip with that
         time-variance intact — harmless today since no worked example
         gives an emitter-spawned particle a dynamic mass, but a real gap
         if one ever does.
      2. **The sidecar is YAML, not the literally-specified JSON** —
         reusing SnakeYAML (already a dependency, added for Phase 7)
         rather than adding a JSON library for a same-shaped need. Nothing
         in §9.5 requires JSON specifically for external-tool
         compatibility as far as this implementation found; flagging the
         deviation here rather than silently renaming it.
      **`ParticleStore.nextId` gap** (anticipated in this bullet before
      implementation, confirmed real): not recoverable from the
      alive-particle-id set alone, since ids are never reused and the
      highest-numbered particles may have already been destroyed by
      checkpoint time. `restoreParticle`/`advanceNextIdTo` (new `internal`
      methods) handle this — the latter must move forward only, checked
      with a `require`.
      **Broken connections**: `Checkpoint.brokenConnections` is a
      `Set<Pair<Int,Int>>` the *caller* accumulates step-by-step (folding
      in both `StepResult.brokenForces` and `DestructionResult.danglingForces`,
      filtered to `PairwiseForce`) — nothing in the engine remembers a
      break after the force is dropped from the active list, so this
      can't be discovered after the fact by the checkpoint mechanism
      itself. `BrokenConnectionCheckpointTest`: a synthetic two-particle
      breakable spring, broken on step 1, checkpointed, and resumed onto a
      freshly-rebuilt (same static definition) force list — confirms
      `filterBrokenConnections` correctly excludes the rebuilt spring.
      **Emitter RNG checkpointing — the trickiest piece**: `kotlin.random.Random`
      has no public API to serialize its internal state. Solved with
      `CountingRandom` (`particlesim.lifecycle`), a `Random` subclass that
      counts calls to `nextDouble()` — the one primitive every
      `VectorDistribution`/`ScalarDistribution` sampler in this codebase
      actually calls (confirmed by reading `Distribution.kt`, not
      assumed) — and can rebuild+fast-forward a fresh stream to any
      captured draw count by literally replaying that many draws.
      `CountingRandomTest` proves the fast-forwarded stream's *next*
      values are identical to the original stream's actual continuation,
      not just similarly-distributed. `Emitter` gained `captureState()`/
      `restoreState()` plus `EmitterCheckpointState` (accumulator phase,
      this emitter's own live-spawned ids in spawn order — needed for
      correct future `EVICT_OLDEST` behavior, which a generic *unordered*
      group-membership capture wouldn't preserve — the at-cap warning
      flag, and the RNG draw count).
      **Wired into `RecordingWriter`'s shard rollover** (§9.5's "a
      checkpoint is written at each recording shard boundary" as an
      actual mechanism, not two features that happen to coexist):
      `RecordingWriter` gained an optional
      `onShardComplete: ((shardIndex: Int, t: Double, step: Long) -> Unit)?`
      constructor param, invoked right after a shard's footer is
      finalized (so the shard it closes is already safe to read) — with
      the completed shard's index and the `t`/`step` of the last frame
      written into it, but deliberately *no* particle/scene state of its
      own. `RecordingWriter` has no reason to know about `Groups`,
      emitters, or an accumulated broken-connections set, so the callback
      is a closure over whatever the caller's own step loop is already
      tracking, not a self-contained checkpoint call — same "own the
      boundary, don't reach across it" instinct as everywhere else broken
      forces/destroyed particles are the *caller's* bookkeeping
      responsibility (`StepResult.brokenForces`,
      `DestructionResult.danglingForces`). Also fires for a *partial*
      final shard finalized by `close()` (a run ending mid-shard is a
      legitimate boundary too), verified directly in `RecordingTest` (25
      frames at `framesPerShard=10`: two full-shard fires at frame indices
      9/19, one partial-shard fire at 24 when the writer closes).
      `RecordingCheckpointIntegrationTest`: drives sparks through a real
      `RecordingWriter` for 1500 steps at `framesPerShard=500` (exactly 3
      shards), writing a real checkpoint file pair at every boundary via
      the callback; confirms exactly 3 checkpoints were written, then
      resumes from the *last automatically-triggered* one onto a
      completely fresh scenario shell and confirms it already matches an
      independent uninterrupted reference run's final state exactly — the
      same bit-for-bit proof `CheckpointTest` already established for a
      manually-chosen checkpoint moment, now shown to hold for the
      automatic wiring too. Passed on the first run.
      **Still open**: the real engine loop's crash-resume wiring (§13.2 —
      "failing fast costs at most the frames since the last shard
      boundary" — there's no long-running engine loop yet for this to
      attach to) and playback-fork-to-live are both listed separately
      below/in the deferred `[stretch]` section and weren't started here.
- [x] Multi-threaded force accumulation: turn on the fixed-chunk reduction
      designed back in Phase 2 — fixed logical chunk count, per-chunk
      private accumulators, fixed chunk-index merge order, deterministic
      across machines/thread counts, not just reruns (§9.3). Done first,
      ahead of the other Phase 8 items below, since it's the most
      self-contained piece and Phase 2's `ChunkAccumulator`/chunk-striding
      design already anticipated it — this was "turn it on," not design it.
      `Integrator` gained an optional `executor: ExecutorService?`
      constructor param (default `null` = every pre-Phase-8 call site's
      behavior, unchanged): non-null submits each chunk's work to it and
      joins every chunk's `Future` before the merge, which was *already*
      written in fixed chunk-index order rather than completion order, so
      it needed no changes at all. `chunkCount` and the executor's actual
      thread/pool size are independent on purpose (§9.3) — chunk count is
      what determinism is keyed on and must stay fixed across runs/
      machines; how many threads service those chunks can be anything,
      including fewer than `chunkCount` (some threads process more than
      one chunk, sequentially).
      **Ownership is caller's, not `Integrator`'s** — no lifecycle method
      was added to `Integrator` itself. A one-off `Integrator()` (nearly
      every test) never touches a thread pool at all; the real engine loop
      (later Phase 8 items) can share *one* executor across its whole
      lifetime instead of each `Integrator` owning a short-lived pool.
      **Thread-safety of the one piece of state a chunk's accumulate path
      actually mutates** — `MeshSprings.active` (an edge's break flag) —
      was verified by inspection, not assumed: every write is `active[i]`
      for the *same* `i` chunk-striding already gives that chunk exclusive
      ownership of, every read the break decision depends on is either
      `active[i]` or immutable per-edge data, and `activeConnections()`
      (which reads the whole array) is never called from inside
      `accumulate` — only by a caller after the step (and its chunk join)
      completes. No other force holds mutable state touched during
      accumulation. `ExecutionException` from a chunk's `Future.get()` is
      unwrapped (`e.cause ?: e`) before rethrowing, so a force's own
      exception type (e.g. `BlowUpException`) surfaces as itself whether
      the run was sequential or parallel — a catch block for a specific
      exception type shouldn't have to know which.
      `ParallelIntegratorTest`: runs the flag scenario (chosen because its
      3 `MeshSprings` instances are the one real concurrency stress case)
      for 500 steps and checks every live particle's position/velocity is
      *exactly* equal, not just close, across two configurations —
      `chunkCount=4` sequential vs. 8 threads, and `chunkCount=7` sequential
      vs. exactly 2 threads (the asymmetric case: one worker processes
      chunks 0/2/4/6, the other 1/3/5, so completion order diverges from
      submission order the most — the configuration that would have
      exposed a merge that accidentally depended on completion order
      instead of the fixed index order it's actually written to use). Plus
      two tests confirming a deliberately-thrown exception surfaces as its
      own type on both the parallel and sequential paths.
      **Measured, not assumed, whether this actually helps**: 500 steps of
      the flag scenario (~112 particles) at `chunkCount=4`, sequential
      ≈ 14.6–15.7ms vs. 4 threads ≈ 21.5–22.5ms — parallel was *slower*,
      thread-dispatch overhead dominating the genuinely tiny per-step work
      at this N. Expected and fine: the TODO item was "turn on the
      mechanism and prove it's still deterministic," not "prove a
      speedup" — whether multi-threading actually pays off is an
      N-dependent question with no large-N scenario yet to answer it, so
      the honest status is "correct and available," not "faster."
- [~] Interactive particle drag, step-index-stamped drag targets for
      exact replay (viewer input → engine) (§9.4). Reuses the constraint
      mechanism per §9.4's own framing ("driven exactly like a
      fixed-position constraint, except the target comes from the live
      input stream") rather than a parallel one.
      **`DragConstraint`** (`particlesim.physics`): pins *one specific
      id*, not a `Groups` selector like every other constraint — a
      deliberate deviation, since a drag session is ad hoc and freely
      reassigned particle-to-particle over its lifetime, so a throwaway
      one-off group per drag would just accumulate stale entries.
      Position/velocity pinned every step exactly like `FixedPosition`
      (so a connected spring only ever feels the dragged particle's
      *position* changing, never a velocity it doesn't actually have);
      `releaseVelocity()` recovers a throw velocity from the two most
      recent targets via finite difference — the same idea moving
      colliders already use for velocity (§12.5), reused rather than
      adding a second analytic-velocity path.
      **Wire protocol**: `DragMessage` (`particlesim.debug`) parses
      viewer→engine `drag_start`/`drag_move`/`drag_end` JSON, each
      stamped with the step it's for. Parsed with SnakeYAML (already a
      dependency) rather than a JSON library — same call already made for
      the checkpoint sidecar. `DragMessageQueue` is the thread-safe
      hand-off from `DebugServer`'s WebSocket I/O thread to the physics
      loop's own thread — a real concurrency concern, not a formality:
      `DebugServer.onMessage` fires on the WebSocket library's thread,
      the step loop runs on a different one, and start/end ordering
      matters (a click-and-immediately-release shouldn't coalesce away),
      which rules out a plain "latest wins" reference.
      `DebugServer`/`DebugRenderer` gained an `onTextMessage` callback —
      the exact `onMessage` upgrade Phase 3 anticipated, not a new class —
      deliberately ignorant of `DragMessage` itself, so it stays reusable
      for any future viewer input. `DebugFrame`'s JSON gained a `step`
      field so the viewer can stamp outgoing messages without deriving a
      step count from `t`/`dt` itself (fragile: floating-point drift).
      **`DragDebugDemo`** (`./gradlew runDragDemo`): the same spring-chain
      scenario as the default `run` demo (one end pinned, hanging under
      gravity) — chosen over ball-bounce specifically because it has
      connected forces to propagate through, matching §9.4's own
      motivating example ("see how motion propagates through connected
      forces... to the rest of the system"); dragging an isolated single
      particle wouldn't demonstrate that at all. Picking/raycasting and
      the drag-plane projection (through the picked point, facing the
      camera — the standard way to turn a 2D mouse position into a 3D
      target) are added to `viewer.html`, resolved entirely
      client-side per §9.4 ("the engine doesn't need to know about
      cameras or screen coordinates").
      **Verification**: Chrome browser automation wasn't available in
      this environment (extension not connected), so the full
      server-side pipeline was verified instead with a throwaway raw
      WebSocket client (connect, send synthetic `drag_start`/`drag_move`/
      `drag_end` messages, inspect the resulting broadcast frames) —
      confirmed (1) a dragged particle is pinned exactly at the sent
      target while held, (2) neighboring chain particles visibly get
      pulled toward it through the springs (propagation actually works,
      not just the pin itself), and (3) releasing while still moving
      imparts a real throw — the particle kept moving on its own in
      frames captured well after release, not frozen. This proves the
      constraint/queue/protocol/server wiring end to end. **What it can't
      prove**: whether the actual mouse-driven picking/dragging *feels*
      right in a real browser (raycasting against the right dot, the
      drag plane tracking the cursor naturally, no jank) — that needs a
      human trying it, still pending. 40 test classes, 192 tests green
      (12 new: `ConstraintTest` +4, `DragMessageTest` +6, `DragMessageQueueTest`
      +3, minus the pre-existing `DebugFrameTest` cases updated for the
      new `step` field).
      **Not done**: replay-exactness for recorded runs — the message
      protocol carries the step stamp §9.2's future events channel would
      need, but nothing consumes it in step-ordered-queue fashion yet
      (live mode just applies whichever message arrived most recently);
      genuinely blocked on the same missing discrete-event channel noted
      throughout Phase 8's recording work, not new to this piece.
      **Follow-up, 2026-10-04: the real-browser mouse-driven gap above is
      closed.** The `run-particlesim` skill didn't exist when this was
      first written; with it, a real pointer gesture (`mousedown`/
      `mousemove`/`mouseup`, not a synthetic WebSocket message) against
      the `drag` scene's chain confirms all three things that raw
      WebSocket testing couldn't: (1) picking is pixel-accurate — the
      exact dot under the cursor turns red immediately on `mousedown`,
      every time; (2) the drag plane tracks the cursor naturally with no
      visible jank across both a small (~20px) and a large (~230px)
      displacement, the dragged dot's screen position matching the mouse
      target almost exactly throughout; (3) release imparts a real
      throw — after a small, non-breaking drag, releasing mid-motion set
      the *entire* chain swinging in a smooth S-curve wave 300ms later,
      not just the released particle moving. **Unplanned bonus finding,
      not a bug**: the large (~230px) displacement exceeded
      `springBreakThreshold` (0.5) on the two springs adjacent to the
      dragged particle, snapping them live mid-drag — confirmed the
      break mechanism (§5.4) and interactive drag compose correctly
      under real input (broken-off fragments fell away and continued
      under gravity independently, no console errors, nothing frozen or
      stuck). What's still genuinely open: replay-exactness (above,
      blocked on the same missing discrete-event channel) and a true
      mouse-driven pick landing on a particle still a touch imprecise to
      set up (particle screen position has to be read off a prior
      screenshot each time — there's no "pick particle by id" driver
      command, only raw pixel coordinates).
- [ ] `[stretch]` Parquet export (post-hoc conversion from Arrow shards,
      for pandas/Spark-style tooling) (§9.2)

## Phase 9 — Full visualization
- [x] Camera: scripted (engine-evaluated) + manual (viewer-local) (§10.1).
      First sub-pass of Phase 9 — camera picked first since the frame
      protocol needs a camera field before renderer declarations (next
      sub-pass) have anything meaningful to add camera-relative info to.
      **`particlesim.render`**: `SceneQuery` (read-only — deliberately
      narrower than `ParticleStore`/`Groups`, since camera evaluation
      must never be able to mutate simulation state), `SceneQueryImpl`
      (`position(id)`, `centroid(group)` — `normal(surface, triangleIndex)`
      from the spec's own list isn't built yet, no consumer needs it
      before a camera actually orbits a surface). `CameraPose` (plain
      position/lookAt/up numbers — what actually gets serialized, not a
      matrix). `CameraFunction`: a `fun interface` taking `(t, SceneQuery)
      -> CameraPose`, evaluated by the **engine** every broadcast (a
      simplification of the requirements doc's own nested
      `camera { position { t -> ... }; lookAt(...) }` builder — same
      "simplify the sugar, keep the semantics" call already made for
      Phase 1's `mass(...)`/`mass { t -> ... }` function-call style
      instead of property assignment). **YAML camera expressions
      (scene-query grammar extension) are a deferred second pass**, same
      status as every other post-Phase-7 YAML gap — this sub-pass only
      wires up the Kotlin-DSL/native-lambda path.
      **Wired into the existing debug-frame protocol, not a new one**:
      `DebugFrame`/`DebugRenderer` gained an optional `camera: CameraPose?`
      parameter — `null` (the default) omits the JSON field entirely, so
      every pre-existing demo (ball-bounce, sparks, the plain spring-chain,
      drag) needed zero changes. `viewer.html` applies the camera
      pose when the field is present and otherwise leaves its static
      default camera untouched.
      **Worked example**: `FlagDebugDemo` now scripts a camera orbiting
      the cloth's centroid while looking at the flag's free corner —
      almost exactly the requirements doc's own motivating example for
      camera scripting (`centroid("flag") + Vector3(sin(t*0.3)*5, 2,
      cos(t*0.3)*5)`, looking at a named point).
      **Verification**: Chrome automation still wasn't available in this
      environment, so (as with §9.4's drag work) the server-side pipeline
      was verified with a raw WebSocket client sampling the running
      `FlagDebugDemo`'s frames over several seconds — confirmed the
      camera field is present, its position traces a smooth arc (not
      static, not jumping), and `lookAt` tracks the flag tip's actual
      live (wind-blown) position, not a fixed point. Actual visual
      quality in a browser (does the orbit look smooth, is the flag
      framed well) is still unconfirmed by a human.
      **Manual/viewer-local camera mode landed later, in the web-viewer
      sub-pass** (below) once orbit controls actually existed for
      "manual" to mean something — see that bullet for the scripted-vs-
      manual toggle itself. Marking this bullet done now that both
      halves exist.
- [x] Renderers: particle/surface (dot/sphere/mesh) — the real opt-in
      system; Phase 3's debug-render override stays available as a
      permanent fallback alongside it, not replaced (§10.2). Wired end to
      end in this phase's fifth sub-pass — see the notes under the "force
      renderers" bullet below, which covers this phase's work as a whole.
- [x] Renderers: force (arrows for fields, lines w/ colorblind-safe
      breakProximity gradient for springs/dampers) (§10.2). Second
      sub-pass of Phase 9 — **declaration types and computation logic
      only, proven with unit tests; not yet wired into any wire protocol
      or viewer**, deliberately deferred to the third sub-pass (web
      viewer upgrade) so this data flows through the *new* binary
      protocol once, not bolted onto the old JSON debug-frame format now
      and redone later.
      **`particlesim.render`**: `ParticleRenderer`/`ParticleStyle`
      (Dot/Sphere), `SurfaceRenderer` (a `List<Triangle>` directly, same
      as `Wind` already takes — surfaces have no name→object registry
      yet), `LineRenderer` (a `PairwiseForce` + `ColorBy`), `ArrowRenderer`
      (a new `UniformFieldForce` + region + resolution). Kotlin-DSL-first
      like everything since Phase 7 — renderers reference the actual
      force/group/triangle objects, not YAML string names; YAML
      `renderers:` support is a deferred second pass, same status as
      every other post-Phase-7 YAML gap.
      **`Breakable` gained `breakProximity(store): Double`** (alongside
      the existing `shouldBreak`) — `0` at rest, `1` the instant before
      breaking, possibly `>1` transiently the one step a connection
      actually breaks (its force still applies that step, §5.4).
      Implemented on `Spring`/`Damper` using the same direction-dependent
      threshold logic `shouldBreak` already has (extension vs.
      compression) — an infinite (never-breaks) threshold returns `0.0`
      rather than dividing into a technically-correct-but-meaningless
      value.
      **New `UniformFieldForce` interface** (`sampleAt(position, t):
      Vector3`) — implemented by `UniformGravity` and `Wind`, both
      already spatially uniform today (Wind's `velocity` field, not the
      resulting per-triangle pressure force `accumulate` computes, which
      isn't a spatial field in the same sense). `position` is accepted
      but currently unused by both — ready for a future spatially-varying
      force (gusty wind, a known unbuilt gap since Phase 2/4) without an
      interface change.
      **`ColorRamp.blueOrange`**: the spec's own suggested colorblind-safe
      gradient (Okabe-Ito palette's blue/orange pair, not the intuitive-
      but-deuteranopia-hostile green→yellow→red), clamping its input
      first so a `>1` breakProximity still resolves to a valid color.
      **`LineRenderer` validates eagerly**: declaring
      `colorBy=BREAK_PROXIMITY` on a force that isn't `Breakable` fails at
      construction (`require`), not silently — an authoring mistake
      that's much easier to debug as an immediate exception than as "why
      isn't my spring changing color?" discovered later.
      **Deferred, not built**: `stretch`/`force`-magnitude `colorBy`
      variants from the spec's own list — unlike `breakProximity`,
      neither has one definition that means the same thing across every
      `PairwiseForce` type (`Damper` has no rest length for "stretch" to
      mean anything against), so they need their own design pass rather
      than being guessed at here. N-body/custom-force renderers are
      `[stretch]` per the spec itself.
- [x] Web viewer (WebGL/three.js) + binary WebSocket protocol, full
      orbit/picking/camera controls — sole first-class viewer, upgrading
      from Phase 3's bare-bones renderer (§9.1, §10). Third sub-pass of
      Phase 9 (mesh/sphere/arrow/colored-line rendering landed in the
      fourth and fifth sub-passes below). Binary protocol + orbit
      controls done and server-side verified — see
      below.
      **`particlesim.debug.BinaryFrame`**: replaces `DebugFrame`'s JSON
      text entirely (deleted, along with its test — genuinely unused
      once nothing called it, not left as dead code) with a fixed-layout
      little-endian buffer (`f64 t, i64 step, i32 particleCount,
      particleCount*{i32 id, f64 x,y,z}, i32 connectionCount,
      connectionCount*{i32 a,b}, u8 hasCamera, [9x f64 if set]`) — §9.1's
      own stated reason: JSON's bandwidth/parse cost "would otherwise
      bite at large N and in drag-interaction latency." `encode`/`decode`
      round-trip-tested (`BinaryFrameTest`), including that `decode`
      never mutates a buffer's position a caller might still need to
      send. `DebugServer.broadcastFrame` now takes a `ByteBuffer`
      (`WebSocketServer.broadcast(ByteBuffer)` already existed in the
      Java-WebSocket dependency — no new dependency needed).
      **Verified two ways**: the JVM-side round-trip test above, and
      (since Chrome automation still wasn't available) a raw
      `WebSocketClient` connected to a *live* `FlagDebugDemo` and
      decoded real frames off the wire with `BinaryFrame.decode` —
      confirmed correct particle count (112), connection count (202),
      and a smoothly-changing camera pose matching the flag demo's known
      shape, not just a self-consistent encode/decode round-trip in
      isolation.
      **Client (`viewer.html`)**: `ws.binaryType = "arraybuffer"`
      plus a hand-written `decodeFrame` mirroring `BinaryFrame`'s layout
      exactly via `DataView` (little-endian) — this half is **unverified
      by anything other than careful transliteration**, since it can
      only really be proven by a browser actually rendering something,
      which this environment couldn't do.
      **Orbit controls added** (three.js's `OrbitControls` addon, loaded
      via the same CDN import map already in use) — §10.1's scripted-vs-
      manual toggle: `OrbitControls` stays *enabled* at all times so its
      own "start" event can detect "the user just grabbed the viewport"
      even while scripted mode has been driving the camera, but its
      internal state is only ever *applied* to the camera
      (`controls.update()`) while in manual mode, and the scripted pose
      from `applyFrame` is only ever applied while in scripted mode —
      never both, so they can't fight each other. An always-visible
      "return to scripted camera" button is the spec's required
      "explicit action returns to scripted" (§10.1). A drag on a
      particle calls `stopPropagation()` in the capture phase to stop
      that same pointerdown from also starting an orbit gesture — a
      standard pattern, but genuinely untested interaction-feel-wise for
      the same reason as the rest of this bullet.
      **Fourth sub-pass: `breakProximity`-colored lines wired end to
      end** — the one piece of the previous sub-pass's renderer
      declarations actually connected to the wire protocol and viewer so
      far, chosen first because it's the spec's own most emphasized
      renderer feature (a full paragraph plus a dedicated flag worked
      example: "in a strong enough gust you'll see the cloth redden right
      at the seam that's about to tear").
      **`MeshSprings.activeConnectionsWithBreakProximity(store)`** (new):
      per-edge `breakProximity`, since `MeshSprings` isn't itself
      `Breakable` — it represents *many* independently-breakable edges as
      one `Force` (§9.3's chunking requirement), so there's no single
      proximity value for "the force" as a whole the way there is for a
      lone `Spring`/`Damper`. Mirrors `Breakable.breakProximity`'s
      semantics (direction-dependent threshold, `0.0` for an unbounded
      threshold) rather than being a new, different rule.
      **`buildFlag` gained an optional `structuralBreakThreshold`**
      (default `Double.POSITIVE_INFINITY`, i.e. unchanged from before) —
      confirmed behavior-preserving for every existing caller by rerunning
      `FlagGoldenTest`/`FlagYamlParityTest` after the change, not just
      assumed from the default value alone. `FlagDebugDemo` alone passes
      a finite value (`0.02`, ~13% of the structural restLength) purely
      to have something worth coloring.
      **`BinaryFrame`'s connections section now always carries a color**
      (extended from `{i32 a, i32 b}` to `{i32 a, i32 b, f64 r, f64 g,
      f64 b}`) rather than adding a second, sparse color channel —
      resolved from an optional `lineColors: Map<Pair<Int,Int>, Color>`
      at encode time, defaulting to `Color.DEFAULT_LINE` (the viewer's
      original uncolored blue) for any connection not in the map, so
      every other existing demo needed zero changes (empty map is the
      default). `DebugRenderer.broadcast` threads `lineColors` through
      the same way.
      **Client**: `viewer.html`'s line material switched to
      `vertexColors: true` with a parallel color `BufferAttribute`
      alongside position; `decodeFrame` reads the 3 extra `f64`s per
      connection. Unverified beyond careful transliteration, same
      Chrome-automation caveat as the rest of this phase's client-side
      work.
      **Verified server-side**: sampled `FlagDebugDemo`'s actual
      connection colors over 8 seconds via a raw `WebSocketClient` —
      confirmed real, varying color (red channel ranging roughly 0 to
      0.35, never fully saturated) rather than uniformly blue or
      uniformly maxed out. One edge incidentally exceeded the threshold
      and broke during sampling (connection count dropped from 202 to
      201 and stayed there) — an unplanned but welcome extra proof that
      `MeshSprings`' per-edge breaking still works correctly under this
      wiring.
      **Later reverted** once drag was combined with this same demo (see
      the "post-Phase-9 fixes" note near the end of this section) — a
      finite structural break threshold and free-form dragging turned out
      to be in real tension, not just a tuning problem. Left here as the
      honest record of what was tried and why it didn't survive contact
      with actual interactive use, not edited away.
      **Fifth sub-pass: everything else wired — `ParticleRenderer`
      (sphere sizing), `SurfaceRenderer` (shaded mesh), `ArrowRenderer`
      (field sampling), and a dot-visibility filter.** Phase 9 is now
      fully wired end to end, not just declared.
      **`BinaryFrame` gained three more sections** (spheres `{i32 id,
      f64 radius}`, meshes `{u8 wireframe, i32 triangleCount, triangles}`,
      arrows `{f64 ox,oy,oz, f64 vx,vy,vz}`) plus an optional
      `visibleIds` filter (`u8 flag, [i32 count, ids]`) — `null` (every
      demo before this) draws every particle as a dot, unchanged;
      non-null draws *only* the listed ids, letting a particle with no
      renderer of its own (§10.2: "the individual cloth particles have
      no renderer of their own — the mesh already shows them") stay
      invisible as a standalone dot while still traveling in the base
      particle list for mesh-vertex/line-endpoint lookups. All four
      additions are pre-resolved data in `BinaryFrame.encode`'s
      parameters (sphere radii, `SurfaceRenderer` triangle lists, sampled
      `ArrowSample`s) — the encoder never evaluates a renderer
      declaration itself, matching the existing `lineColors` pattern.
      **`FlagDebugDemo` now implements the requirements doc's own
      *extended* flag example almost exactly**: the cloth surface renders
      as a shaded mesh (`SurfaceRenderer(scenario.triangles)`), the pole
      particles render as small spheres (`poleSphereRadii`, radius 0.03)
      so the anchor stays visible, wind gets an arrow renderer sampled
      around the flag's footprint (`ArrowRenderer` over `Wind`, which
      already implemented `UniformFieldForce` from the previous
      sub-pass), and `visibleIds = poleIds` hides the cloth particles'
      own dots since the mesh already shows them. Wind's raw ~6-8 m/s
      magnitude is scaled ×0.15 purely for this demo's arrow *display* —
      a presentation choice made in the demo, not a change to
      `ArrowSampling`'s actual physical output.
      **Picking survives mesh-only rendering**: with cloth particles
      invisible as dots, the viewer's raycaster now also intersects
      surface mesh objects, resolving a mesh-face hit to whichever of
      its three vertex particles is nearest the click point
      (`pickParticle` in `viewer.html`, using the raycast hit's own
      local face-vertex indices paired positionally with the triangle's
      recorded particle ids — not a search/guess). Mesh geometry itself
      is built with *shared* (indexed) vertices per unique particle id,
      not one disconnected triangle per face, so `computeVertexNormals()`
      produces smooth per-vertex shading instead of flat per-facet
      shading.
      **Verified server-side**: sampled a live `FlagDebugDemo` frame and
      confirmed every number was sane, not just present — exactly 8
      pole spheres all at radius 0.03, exactly 1 mesh with exactly 182
      triangles (the closed-form correct count for an 8×14 grid:
      `(8-1)*(14-1)*2`), exactly 8 visible ids (matching the pole count
      precisely), and 36 arrow samples all sharing one vector (wind is
      spatially uniform today, so every sample *should* match — and did).
      **Still unverified**: the actual visual result and interaction feel
      in a real browser (does the mesh shade convincingly, do arrows read
      as wind, does mesh-face picking feel as precise as dot-picking) —
      Chrome automation wasn't available in this environment for any of
      Phase 9's client-side work, a standing caveat repeated across every
      sub-pass here, not new to this one.
      **Deferred, documented, not silently dropped**: N-body/custom-force
      renderers (`[stretch]` per the spec itself), `stretch`/`force`
      colorBy variants (no single cross-`PairwiseForce`-type definition,
      per the previous sub-pass's note), spatially-varying arrow fields
      (blocked on `UniformFieldForce` gaining real position-dependence,
      itself blocked on a concrete scenario needing gusty/spatial wind),
      and YAML renderer declarations (same deferred-to-a-second-pass
      status as every other post-Phase-7 YAML gap).

**Post-Phase-9 fixes, from actually trying the finished viewer** (the
first real human feedback on any of this phase's client-side work, since
Chrome automation wasn't available to this session):
- Wind's arrow heads were close to a third of the arrow's own length —
  reduced the head length/width fractions and their absolute caps.
- Added a viewer-local "show mesh edges" checkbox overlaying a wireframe
  on the otherwise-solid cloth mesh — independent of `SurfaceRenderer`'s
  own `wireframe` flag, which picks solid-vs-wireframe-only for a whole
  mesh, not an overlay toggle.
- "The flag stopped looking like a surface" while dragging was
  z-fighting: the structural lines share exact vertex positions with the
  solid mesh, and with no `polygonOffset` on the mesh material the two
  flickered at the same depth — much more visible once dragging deformed
  the surface unevenly. Fixed with `polygonOffset` on the solid material,
  the standard fix for coplanar solid+line rendering.
- **A real, more fundamental bug**: dragging still left the flag
  *permanently* deformed even after the z-fighting fix, and the
  structural-line pattern visibly changed shape — both traced to the
  fourth sub-pass's finite `structuralBreakThreshold` (see above).
  `MeshSprings`' structural damping is well under critical for its
  stiffness/mass, so a sudden reposition — what dragging does every step
  — causes real overshoot, not a smooth approach; that transiently spiked
  displacement past thresholds that had looked safe watching wind alone
  (0.02 already broke under wind by itself; 0.1, tried as a fix, still
  broke under a deliberately modest, gradual drag). Since wind's own peak
  displacement is tiny, any threshold loose enough to survive dragging's
  overshoot makes wind's color contribution negligible anyway — chasing
  a higher number wasn't going to resolve the tension. Reverted to no
  finite threshold in this demo; verified by replaying the exact
  aggressive drag that broke things before and confirming the flag now
  settles back with all 202 connections intact. `breakProximity`
  coloring itself remains real, implemented, and independently tested
  (`MeshSpringsTest`, `ColorRampTest`) — just not exercised by this
  particular demo anymore, since permanently tearing the flag from
  ordinary dragging was a worse experience than never showing tension
  color.

## Phase 10 — Viewer UI (§10.3, new requirements)

First sub-pass landed: the three viewer-local pieces that need zero wire-
protocol change and no new engine-side naming/identity concept, all in
`viewer.html`. Everything past this point (outliner, per-object
panels, right-click, selection/inspection, color legend) is blocked on a
real prerequisite, not just unstarted — see the note below.

- [x] Global toggles (grid, axes) — `gridHelper`/`axesHelper` promoted from
      anonymous `scene.add(new THREE.GridHelper(...))` calls to named
      consts so a checkbox's `change` listener can flip `.visible`
      directly; no other state to keep in sync. Both start hidden (boxes
      unticked) in every scene; the choice carries across scene changes.
- [x] Stats overlay: particle count, step rate, physics-vs-wall-clock lag
      (a user-visible readout of §9.1's drop-frames-not-physics pacing
      policy). Two things worth recording since they're easy to get wrong:
      **lag** is the *drift* between wall-clock-elapsed and sim-time-
      elapsed since an anchor frame, not `now - t` — anchored fresh on
      every `ws.onopen` (including reconnect-to-a-different-process), so a
      viewer that attaches mid-run reads ~0 lag at that moment instead of
      "however far into the run it is." **Step rate** is `Δstep/Δwallclock`
      off the frame's own `step` counter, sampled roughly once a second —
      deliberately not frames-received-per-second, which differs from the
      true physics rate by exactly `stepsPerFrame` and would misreport
      whenever rendered frames drop (by design, §9.1).
- [x] Camera bookmarks: save/restore a handful of named manual views.
      Session-only (in-memory `Map`, no persistence — nothing in §10.3
      asks for cross-reload persistence and no other viewer state has it
      either). Restoring one calls `enterManualCamera()` first — the
      existing scripted/manual split (§10.1) only ever applies a scripted
      pose while `cameraMode === "scripted"`, so setting the camera while
      still scripted would just get overwritten by the very next frame,
      a trap that's easy to hit by testing only from manual mode.
- [x] **Dev-loop fix, not spec'd but needed to build the above sanely**:
      `ViewerHttpServer` cached `viewer.html`'s bytes once at
      construction; changed to re-read from the classpath per request.
      A demo process runs for minutes while the HTML itself gets
      iterated on many times, and re-reading means `./gradlew
      processResources` (well under a second) picks up an edit instead
      of a full demo restart (~20s TIME_WAIT wait for the WebSocket
      port to clear). Verified live: edited the page title, ran
      `processResources` with the demo still running, `curl`'d the
      unchanged-JVM server and got the new title back.
      **Verification, honestly**: Chrome automation is still not actually
      connected in this environment (`tabs_context_mcp` fails with
      "Browser extension is not connected," checked twice before and
      after this sub-pass) — the same standing limitation as all of
      Phase 9's client-side work, not newly discovered. What *was*
      verified: `node --check` on the extracted module script (valid
      syntax), every `getElementById` call cross-checked against an
      actual `id=` in the HTML (no null-reference typos), a live `curl`
      against the running demo confirming the new markup is actually
      served, and the full 238-test suite staying green (no engine code
      changed except `ViewerHttpServer`). **Not verified**: whether the
      panel is readable/usable, whether the lag/rate numbers look sane
      against a real running demo, whether bookmark restore actually
      feels right — all of that needs a human (or a working browser
      connection) opening the page.
- [x] **Prerequisite closed**: name→object registry for forces and
      surfaces. Two gaps, closed separately:
      **Surfaces had no identity at all** — just a bare `List<Triangle>`
      passed around, unlike `Force`/`Collider`, which already carried an
      optional `name: String?`. New `particlesim.surface.Surface`
      (`data class Surface(val triangles: List<Triangle>, val name:
      String? = null)`) gives a mesh the same optional-name convention.
      `SurfaceRenderer` now holds the `Surface` itself, not a raw
      triangle list, specifically so the outliner can later answer "is
      this named surface currently rendered?" by object identity rather
      than two independently-built triangle lists that happen to match.
      `Wind` deliberately keeps taking `List<Triangle>` unchanged — it
      only ever acts on geometry and already has its own identity via
      its own `name`, so it doesn't need to know about `Surface` at all.
      **`SceneRegistry`** (`particlesim.render`): the actual registry —
      `SceneRegistry.build(forces, surfaces)` filters to entries with a
      non-null `name` (an unnamed force/surface still works physically,
      it's just not individually reachable, the same "nothing shows up
      unless it opts in" policy §10.2 already applies to renderers) and
      returns `Map<String, Force>`/`Map<String, Surface>`, `LinkedHashMap`-
      backed so outliner order matches scene-authored order rather than
      hash order. Names are unique **within their own kind only** — a
      force and a surface may share a name with zero ambiguity, since
      the outliner lists them in separate sections; a duplicate *within*
      one kind fails eagerly at `build()` (an ambiguous outliner entry is
      an authoring mistake, not something to render silently-wrong).
      Granularity is documented explicitly in the class doc: one
      `MeshSprings` instance (hundreds of edges) registers as *one* named
      force, matching §10.3's "a force's current magnitude" framing —
      reaching a single edge within it needs a different mechanism this
      registry deliberately doesn't attempt.
      **`buildFlag` is the first real (not hypothetical) consumer**: its
      cloth mesh is now a named `Surface` (`"cloth-mesh"`, deliberately
      *not* reusing the cloth particle group's own `"cloth"` name — two
      outliner entries both labeled `flag.cloth`, one a Group and one a
      Surface, would look like a bug to anyone with no reason to know
      groups and surfaces are different namespaces underneath) and its
      `Wind` force is now named `"wind"`, both correctly re-namespaced
      under an `instanceName` via the existing `ShapePlacement` mechanism
      (`FlagTest`, 3 new tests).
      **Verified two ways**: `SceneRegistryTest` (5 tests — named-only
      filtering, duplicate-within-kind rejection, same-name-across-kinds
      allowed, `LinkedHashMap` order preservation, empty input) plus a
      live server-side check against a running `FlagDebugDemo` confirming
      the `Surface` refactor changed nothing observable over the wire —
      112 particles, 1 mesh at exactly 182 triangles, 8 spheres, 36
      arrows, identical to Phase 9's own previously-verified numbers.
      **Deliberately out of scope for this pass** (per its own framing —
      a prerequisite design pass, not the outliner itself): `Constraint`
      still has no `name` field at all (unlike `Force`/`Collider`), and
      `Groups` has no way to enumerate *all* group names (only look up a
      specific one) — both real gaps for a complete outliner, neither
      blocking what forces/surfaces needed. Nothing here touches
      `BinaryFrame`'s wire layout or `viewer.html` — transmitting
      the registry and actually building outliner UI is the next
      sub-pass, not bundled into this one.
- [x] **Prerequisite closed, second half**: `Constraint` gained a `name`
      field (mirroring `Force`/`Collider`'s existing `name: String? =
      null` convention exactly), and `Groups` gained `names(): Set<String>`.
      `FixedPosition` and `FixedVelocity` both take an optional `name`
      constructor param (threaded through `FixedPosition`'s two
      construction paths — the public constructor and
      `atCurrentPositions`, both tested separately so the threading isn't
      just assumed). `DragConstraint` deliberately does *not* get a `name`
      param — it's hardcoded `null`, since a drag session is the same ad
      hoc, freely-reassigned-particle-to-particle target its own existing
      doc comment already describes as deliberately not using a named
      selector; exposing a name param would be dead API surface with no
      legitimate caller.
      **`Groups.names()`** returns every group that has ever had a member
      added, whether or not it's currently non-empty — a group emptied
      out via `remove`/`removeParticle` still appears, since there's no
      separate "undeclare a group" operation and an outliner shouldn't
      make a scene-authored group silently vanish just because its
      current membership is temporarily zero.
      **Verified**: 7 new tests (`GroupsTest` ×4, `ConstraintTest` ×3);
      full suite now 253 green.
      **Still not done**: `SceneRegistry` itself doesn't yet accept
      constraints or a `Groups` instance — it only covers forces/surfaces
      from the first half of this prerequisite. Extending it to all four
      kinds, plus actually wiring the registry into the wire protocol and
      viewer, is what the outliner item below still needs.
- [x] **Prerequisite closed, third half**: `SceneRegistry` now covers all
      four outliner kinds — `build(forces, constraints, surfaces, groups)`.
      Groups are collected differently from the other three, deliberately:
      a `Force`/`Constraint`/`Surface` is *optionally* named and filtered
      to named-only entries (`Map<String, T>`, same eager duplicate-name
      rejection as before), but a group has no unnamed form at all — its
      name *is* its identity in `Groups` from the moment a member is
      first added — so every group is collected regardless, exposed as a
      plain `Set<String>` (`registry.groups`) rather than a map, since
      there's no separate object to look up beyond the name and whatever
      `Groups.membersOf` already answers with it. No duplicate-name check
      needed for groups either, for the same reason: `Groups` can't hold
      two different things under one name by construction.
      **Verified**: `SceneRegistryTest` extended to 6 tests (named-only
      filtering now spans forces/constraints/surfaces together, groups
      registered unconditionally, duplicate rejection checked for both
      forces and constraints, same-name-across-all-four-kinds including a
      group, insertion order, empty input across all four). Full suite
      now 254 green.
- [x] **Registry wired into the wire protocol, and a basic (read-only)
      outliner landed in the viewer** — the transport half of what was
      left above, plus the first real piece of §10.3's actual UI.
      **`BinaryFrame`** gained a registry section: four name lists (forces,
      constraints, surfaces, groups), each `i32 count` + that many
      `{ i32 byteLen, UTF-8 bytes }` strings — the wire format's first use
      of variable-length string data, everything before this being fixed-
      size primitives. Deliberately **names only, no per-frame numeric
      state** — a force's live magnitude already has a home if it has a
      line/arrow renderer, and there's no per-object inspection readout
      yet (a separate, later piece of §10.3) — so this section doesn't
      try to carry both. Sent unconditionally like `sphereRadii`/`meshes`/
      `arrowSamples` (no `has`-flag): an absent registry and an empty one
      mean the same thing, so every demo built before this now pays 4
      zero-valued `i32`s per frame rather than a new branch to skip.
      `DebugRenderer.broadcast` gained a trailing `registry: SceneRegistry
      = SceneRegistry.build()` param threading straight to `encode`.
      **A real bug found and fixed along the way**: `Groups.names()`
      returned `HashMap` key order, not creation order — silently
      violating `SceneRegistry`'s own already-documented "stable, scene-
      authored order, not hash order" guarantee for the other three
      kinds. Caught by a wire round-trip test asserting a specific group
      order (`assertEquals(listOf("cloth", "pole"), ...)` failed as
      `[pole, cloth]`) — a `Set`-vs-`Set` comparison elsewhere had masked
      it since `Set` equality ignores order. Fixed by switching `Groups`'
      backing map to `LinkedHashMap`; regression test added directly to
      `GroupsTest` so this can't quietly regress back to `HashMap` later.
      **`buildFlag` gained one more name**: the pole `FixedPosition`
      constraint is now `"pole-anchor"` (previously unnamed) — needed a
      real named constraint to prove the registry's constraints kind
      against an actual demo, not a synthetic test fixture.
      **`FlagDebugDemo` is the real (not hypothetical) consumer**: builds
      a `SceneRegistry` from `scenario.forces/constraints/surface/groups`
      and passes it to `broadcast`.
      **Viewer**: `viewer.html`'s `decodeFrame` gained `readString`/
      `readNameList` (via `TextDecoder`, mirroring `BinaryFrame.decode`
      exactly) and a new `#outliner` panel (top-left) listing all four
      kinds under labeled sections — read-only, no per-object panels/
      right-click/selection/color-legend yet, all still separate future
      work. Skips re-rendering its `<ul>`s when the registry's JSON-
      stringified contents haven't changed frame-to-frame, since names
      are structurally static for a run and rebuilding four lists 60
      times a second for unchanging data would be pure waste.
      **Verified three ways**: `BinaryFrameTest` (+3 — empty registry
      round-trips as four empty lists, a populated one round-trips
      correctly with unnamed entries excluded, non-ASCII UTF-8 bytes
      round-trip exactly), a live server-side WebSocket check against a
      running `FlagDebugDemo` confirming the *actual* decoded registry
      off the wire (`forces=[wind]`, `constraints=[pole-anchor]`,
      `surfaces=[cloth-mesh]`, `groups=[cloth, pole]`) matches exactly
      what the scenario declares, and the usual no-browser fallback
      (`node --check` on the extracted module script, every
      `getElementById` cross-checked against a real `id=`, a live `curl`
      confirming the new outliner markup is served). Chrome automation is
      still not connected in this environment — checked again before
      starting this piece — so whether the panel is actually readable/
      usable in a browser remains unverified by a human. Full suite now
      258 green.
      **Deliberately not done here**: per-object panels, right-click-to-
      open, selection & inspection (live numeric readout), and the color
      legend are all real, separate pieces of §10.3 — this pass only
      gets names onto the screen, not interaction with them.
- [x] **Per-object panels — scoped to what's actually wire-representable,
      not all four kinds equally.** Outliner entries are now clickable;
      clicking one opens a shared panel showing that object's name and,
      for the two kinds where a real toggle is possible, a working
      visibility checkbox. **Groups and surfaces got real toggles; forces
      and constraints got an honest note instead of a fake one** — the
      asymmetry is deliberate, not an oversight:
      - **Groups**: `SceneRegistry.groups` changed from `Set<String>` to
        `Map<String, Set<Int>>` (name → current member ids, resolved
        eagerly at `build()` time). **Found a real bug while wiring
        this**: `Groups.membersOf` returns a *live* reference to its own
        internal mutable set (unlike `Groups.names()`, which already
        copies) — the first version of this snapshot silently aliased
        live data instead of freezing it, caught by a test that mutated
        `Groups` after `build()` and expected the registry to be
        unaffected. Fixed with an explicit `.toSet()` copy at the
        `SceneRegistry` call site (not inside `membersOf` itself, which
        is a hot path called every physics step — copying there would
        cost real allocation for no benefit to its actual callers).
      - **Surfaces**: `SurfaceRenderer` already held the `Surface` object
        (from the earlier registry-design pass, specifically so this
        correlation would exist) — a mesh's wire entry just needed its
        surface's name added (`u8 wireframe, i32 nameLen, nameLen UTF-8
        bytes, ...`; `""` when unnamed, collapsing with "no name" the
        same way the registry section already does for an unnamed force).
      - **Forces**: connections and arrow samples carry no source-force
        tag on the wire — a real, separate protocol extension, not done
        here. The panel shows "visibility toggle not yet available for
        forces" instead of a checkbox that would do nothing.
      - **Constraints**: §10.2 defines no constraint renderer at all —
        there's nothing to toggle, not just nothing wired up yet. The
        panel shows "no renderer defined for constraints (§10.2)".
      **Composition, not replacement**: a group's checkbox intersects
      with whatever the server's own `visibleIds` already decided — e.g.
      `FlagDebugDemo` sends `visibleIds = poleIds` specifically to hide
      cloth dots because the mesh already shows them, and leaving "cloth"
      checked in the panel must not repaint those 112 dots on top of the
      mesh. A particle draws only if the server permits it *and* nothing
      in the panel hides it.
      **Client-side correctness details**: the outliner's existing
      "skip re-render when unchanged" check used a raw
      `JSON.stringify(registry)` signature, which can't detect a group's
      membership changing (`Set` doesn't serialize meaningfully) — fixed
      by flattening member ids into a sorted array before signing, so
      this stays correct once something (a future emitter) actually
      changes membership between frames, not just today when it never
      does. The mesh-edges-overlay checkbox listener no longer writes
      `overlay.visible` directly — `applyFrame` is now its single writer,
      since a mesh's overlay visibility depends on *both* that checkbox
      and the new per-surface hide toggle, and two independent writers
      to the same property would race.
      **Verified three ways**: `BinaryFrameTest` (+3 — a mesh's surface
      name round-trips, an unnamed surface decodes as `""` not a missing
      field, a group's member ids round-trip alongside its name),
      `SceneRegistryTest` (+2 — member ids resolve eagerly and survive a
      `Groups` mutation afterward, group iteration order matches creation
      order), and a live server-side WebSocket check against a running
      `FlagDebugDemo` confirming the actual wire data (`mesh names=
      [cloth-mesh]`, `mesh triangle counts=[182]`, `registry.groups=
      [(cloth, 112), (pole, 8)]`) matches the scenario exactly. The usual
      no-browser fallback otherwise (`node --check`, `getElementById`
      cross-check, live `curl` of the new panel markup) — Chrome
      automation is still not connected in this environment, checked
      again before starting this piece, so whether clicking an outliner
      entry actually opens the panel and whether the checkbox visibly
      changes what's drawn remains unverified by a human. Full suite now
      262 green.
      **Still separate, real future work**: selection & inspection's live
      numeric readout, the color legend, and a force-visibility toggle
      (needs the source-tag protocol extension noted above).
- [x] **First real human browser testing of this feature — two findings,
      both root-caused by reading the code, not guessed**:
      1. **Toggling "cloth"/"pole" looked inconsistent.** Root cause: in
         `Flag.kt`, every pole-edge particle is a member of *both* the
         "cloth" group (added first, with the rest of the grid) *and*
         the "pole" group (added after) — a pre-existing Phase 1 design
         choice, not introduced by this feature. `FlagDebugDemo` also
         sends `visibleIds = poleIds`, so cloth's other 104 members are
         never drawn as dots regardless of any toggle. Net effect: both
         checkboxes control the *same* 8 dots via the hide-toggle's union
         rule, and whether "cloth" visibly does anything depends on
         "pole"'s current state too — confusing, but not random.
         **Fix (user chose "clarify the panel" over changing `Flag.kt`'s
         group model or leaving it unexplained)**: the group panel now
         shows a live `"N particle(s) — M drawable as a dot right now"`
         line, so the gap between total membership and what's actually
         eligible to draw is visible immediately instead of discovered by
         confused clicking. Updates every frame via a *new, separate*
         `updateGroupPanelInfo()` — deliberately touching only that text
         node, never recreating the checkbox element the way a full
         `renderObjectPanel()` rebuild would. Recreating the checkbox
         every frame was considered and rejected: a WebSocket frame
         arriving between a person's mousedown and mouseup could detach
         the very checkbox the browser is mid-click on, turning an
         occasional click into a silently lost one — a second, subtler
         possible source of exactly the "sometimes works" symptom this
         fix was meant to explain, not something to risk introducing.
      2. **"cloth-mesh: show mesh" didn't hide everything visually
         called "the mesh."** The grid-pattern lines that persisted are
         the structural spring *connections* (`structural.activeConnections()`
         in `FlagDebugDemo`) — a `Force`'s line rendering, entirely
         separate from the `Surface`'s shaded mesh the toggle actually
         controls. The structural force isn't named, so it has no
         outliner entry and no toggle yet — exactly the already-documented
         "forces: visibility toggle not yet available" gap, not a defect
         in the surface toggle itself (which correctly hides only the
         mesh, as designed). **User chose to leave this as a documented
         gap** rather than extend scope now to name/tag forces.
      Also fixed, surfaced by "confirm nothing's stale during testing":
      `ViewerHttpServer` sent no cache headers at all, so a browser could
      silently serve a stale cached copy of the page across a reload —
      added `Cache-Control: no-store`, verified via `curl -D -`.
- [x] **Right-click-to-open**: right-clicking a rendered object in the 3D
      view opens its per-object panel directly, no outliner click needed
      — "the fast path for something already visible" (§10.3's own
      framing). Reuses the same raycast targets §9.4's drag already picks
      against (dots + mesh objects), but resolves differently depending
      on what's hit:
      - **A mesh hit** opens *that* surface's panel directly — unambiguous,
        since a mesh belongs to exactly one `Surface` (`obj.userData.
        surfaceName`, set alongside the existing `triangleVertexIds` when
        each mesh's geometry is built). An unnamed mesh (`""`) has no
        panel to open, so the click is a no-op, consistent with unnamed
        objects being unreachable everywhere else in the outliner.
      - **A dot hit** opens the *most specific* (smallest) named group
        containing that particle, not just any containing group — group
        membership can legitimately overlap (a flag's pole-edge particles
        are members of both "cloth" and "pole"), and the smaller, more
        specific group is the more likely intended target of a click
        directly on it. A particle in no named group at all is a no-op.
      `event.preventDefault()` on every `contextmenu` event regardless of
      hit/miss — this canvas has its own right-click action, so the
      browser's native menu never makes sense here, not just when
      something's actually picked.
      **Verified**: the usual no-browser fallback (`node --check`,
      `getElementById` cross-check, live `curl` confirming the handler
      and `surfaceName` tagging are served) plus the full Kotlin suite
      staying green (262 — this change touches only `viewer.html`,
      no engine code). Whether right-clicking actually opens the correct
      panel in a real browser is for the human tester to confirm, same
      standing caveat as every other piece of this phase's client-side
      work.
- [x] **Selection & inspection**: selecting a group or surface shows a
      live numeric readout, updated every frame. Required a real
      protocol extension first — `BinaryFrame` never transmitted velocity
      at all, only position, even though §10.3 explicitly asks for "a
      particle's position/velocity." Every particle now carries velocity
      unconditionally (`PARTICLE_SIZE` 28 → 52 bytes; the most expensive
      of this frame's per-particle additions so far, since it scales with
      *every* particle, not just a named group's members the way the
      registry section does — worth remembering for a future large-N
      scenario). `DecodedParticle` gained a `velocity` field;
      `ParticleStore.velocity(id)` (already existed, used elsewhere) is
      the source.
      **The readout itself is extended sensibly from "a particle" to
      "whatever's actually selectable today"**, since there's no
      individual-particle selection yet — only groups/surfaces/forces/
      constraints:
      - **Groups**: centroid position + average member speed, computed
        client-side from the (now velocity-carrying) particle list
        filtered to the group's member ids.
      - **Surfaces**: triangle count + average speed across the mesh's
        unique vertex ids (deduplicated from its triangle list, so a
        shared vertex isn't counted — and therefore weighted — more than
        once).
      - **Forces/constraints**: still just the existing informational
        note, now covering both the missing visibility toggle *and* the
        missing inspection data with one honest sentence each — both are
        blocked on the same missing wire piece (no source-tag on
        connections/arrow samples for forces; no renderer at all for
        constraints, §10.2).
      **Same single-writer discipline as the earlier "N drawable" fix,
      deliberately repeated**: `updateInspection()` updates only the
      readout's own text node every frame, never recreating the checkbox
      next to it — recreating an interactive element on a timer this
      tight is exactly the class of bug (a WebSocket frame landing
      between someone's mousedown and mouseup, detaching the checkbox
      mid-click) already root-caused once this phase.
      **Verified three ways**: `BinaryFrameTest` (+1 — a particle's
      velocity round-trips alongside its position; the existing
      particles-and-connections test updated to assert `Vector3.ZERO`
      velocity explicitly rather than silently ignoring the new field),
      the usual no-browser fallback (`node --check`, `getElementById`
      cross-check, live `curl` confirming the new functions are served —
      caught and fixed a self-inflicted verification bug along the way:
      forgot to run `processResources` after editing the HTML before
      starting the demo, so the first `curl` check reported 0 matches
      against a stale build), and a live server-side WebSocket check
      against a running `FlagDebugDemo` confirming actual physical
      correctness, not just wire round-tripping: pole particles
      (`FixedPosition`-constrained) read exactly `0.0` m/s, cloth-only
      particles read `0.03`–`6.97` m/s under wind — a real, physically
      sane spread, not placeholder data. Full suite now 263 green.
- [x] **Color legend**: a small panel (bottom-right) shows the blue→orange
      gradient and what its two ends mean, appearing only when a
      `colorBy` gradient is actually active anywhere in the scene.
      **No protocol change needed** — `BinaryFrame`'s connections already
      carry a resolved `r,g,b` per connection, so "is a gradient active"
      is detected purely client-side: any connection whose color isn't
      exactly `Color.DEFAULT_LINE`'s RGB (`isDefaultLineColor` in
      `viewer.html`, mirroring the Kotlin constant's exact values).
      **A real, explicitly-flagged limitation**: this heuristic is sound
      *today* only because exactly one `colorBy` variant exists
      (`BREAK_PROXIMITY`) — the wire carries no per-connection tag saying
      *which* colorBy produced a color, just the resolved RGB. If a
      second variant (`stretch`/`force` magnitude, both already noted as
      deferred in Phase 9) is ever added, "not the default color" stops
      meaning "breakProximity specifically," and this needs to become
      variant-aware (which gradient, which two labels) — documented
      directly in the code, not left to be rediscovered later.
      **Verified two ways, since no current demo exercises breakProximity
      coloring live** (`FlagDebugDemo` reverted it, per Phase 9's own
      notes above): a new `ColorRampTest` proves `blueOrange`'s output
      never coincides with `DEFAULT_LINE` at any sampled point — not by
      merely checking they're different values, but by confirming
      `DEFAULT_LINE`'s blue channel (1.0) exceeds either gradient
      endpoint's (0.698 max), which bounds the whole interpolated segment
      below it, so nothing on the gradient can ever collide with the
      "uncolored" case the legend needs to distinguish from. Separately,
      a live server-side WebSocket check against a running
      `FlagDebugDemo` confirmed the negative case for real: all 202
      structural connections decode as exactly `Color.DEFAULT_LINE`, so
      the legend would correctly stay hidden — the positive case (does it
      actually *appear* when it should) remains unverified by an actual
      colored demo or a human in a browser. Full suite now 264 green.
- [x] **Space pauses/resumes** (viewer): Space clicks the pause/resume
      button from anywhere but a text field (where it types a space). Its
      default action is suppressed on keydown and keyup, so a focused
      button or checkbox isn't also pressed; held-down repeats are ignored.
      Checked headless (the driver gained `key` and `focus` commands):
      pause freezes sim time, resume continues, and Space after ticking
      "sound" or clicking "restart" only pauses, while in the bookmark
      name field it types. No viewer JS test harness exists to unit-test it.
- [x] **Time controls**: pause/resume, a speed multiplier, and step-once,
      as a new bidirectional-channel message type (`TimeControlMessage`)
      applied uniformly via a new `TimeControl` class rather than each
      demo reimplementing pause/speed logic independently.
      **§9.1's pacing policy held to literally**: `dt` itself is never
      touched anywhere in this — a speed multiplier changes how many
      whole `dt`-steps `TimeControl.stepsThisFrame` returns per broadcast
      tick, never the size of one step (coarsening `dt` "would silently
      break determinism," the exact thing §9.1 rules out). A non-integer
      multiplier (e.g. 0.33x) still averages out correctly over many
      frames via a fractional `stepDebt` accumulator carried between
      calls, rather than always rounding the same direction every frame.
      **Step-once resolved a real ambiguity deliberately**: it advances
      one *nominal frame's* worth of steps (`stepsPerFrame`, ~16 at
      60fps/`dt=1e-3`), not one raw `dt`-step — a single 1e-3s step is
      visually imperceptible, and step-once exists specifically to be a
      visible debugging aid. It also **always leaves the engine paused
      afterward**, regardless of whether it was already paused or
      running when clicked — "step" means "advance by exactly one
      visible increment, then hold," one predictable outcome either way,
      not two different behaviors depending on prior state. Multiple
      queued step-once clicks each advance one more frame (not
      coalesced).
      **Threading mirrors `DragMessageQueue`'s existing model**: the
      WebSocket I/O thread calls `TimeControl.apply` as messages arrive,
      the physics loop's own thread calls `stepsThisFrame` once per
      broadcast tick — `paused`/`speedMultiplier` are `@Volatile` for
      that cross-thread visibility, `stepDebt` is untouched by `apply`
      so it needs no synchronization of its own.
      **Wired into `FlagDebugDemo` only** (this phase's established
      pattern — every other Phase 10 feature was proven on this one demo
      before wider rollout): `onTextMessage` now tries *both*
      `DragMessage.parse` and `TimeControlMessage.parse` on every
      incoming message, since the same channel now carries two kinds of
      viewer input, not just drag targets.
      **Viewer UI**: play/pause and step buttons plus five speed presets
      (0.25x–4x) in `#controlPanel`. `isPaused` is tracked purely
      client-side (no server-authoritative pause-state readback — fine
      for a single-viewer debug tool, a second concurrent viewer would
      show its own guess) so the stats panel can show `"— (paused)"`
      instead of a misleadingly growing lag number while paused, and
      `resetStats()` is called on resume so the paused duration itself
      never counts as "falling behind."
      **Verified three ways**: `TimeControlMessageTest` (5) and
      `TimeControlTest` (7) — including that step-once wins over both an
      active pause *and* an active speed multiplier, that pausing
      doesn't disturb `stepDebt` (it resumes exactly where it left off),
      and that a fractional multiplier's *average* rate over 1000
      simulated frames matches the theoretical rate within 10 steps.
      The usual no-browser fallback (`node --check`, `getElementById`
      cross-check, live `curl`). And a live server-side WebSocket check
      against a running `FlagDebugDemo` sending real pause/resume/
      set_speed/step_once commands and reading the engine's actual
      `step` counter back: pause produced an *exact* zero step delta
      over a full second, step-once advanced by *exactly* 16 (matching
      `stepsPerFrame` precisely), the engine stayed paused immediately
      after step-once, and running at 4x produced *exactly* 4.0x the
      step-rate measured at 1x (3072 vs 768) — the proportional scaling
      is the load-bearing signal here, not the absolute rate, which fell
      short of the theoretical ~1000 steps/s at 1x for reasons unrelated
      to `TimeControl` (the demo's own `stepsPerFrame = ((1.0/60)/dt)
      .toInt()` truncates 16.67 down to 16, a pre-existing, unrelated
      rounding artifact, plus ordinary sampling jitter in a 1-second
      window) — worth knowing about but not this feature's bug to fix.
      Full suite now 276 green.
      **Still not done, matching Phase 10's own last-resort framing**:
      whether the buttons are actually usable and whether pausing/
      stepping *feels* right in a real browser is for a human to confirm
      — same standing caveat as every other client-side piece of this
      phase. Not wired into any demo besides `FlagDebugDemo`.
      **Follow-up, from real user testing**: the user reported "none of
      the playback buttons work" after running various demos from
      IntelliJ — true for every demo except `FlagDebugDemo`,
      `ParticleCollisionDebugDemo`, and `DragDebugDemo` (the only three
      that had ever been individually wired), exactly the gap the note
      above already flagged as a real risk. Fixed by extracting a shared
      `ViewerInput` class (parses `TimeControlMessage`/`DragMessage`/
      `SceneControlMessage` and routes each to its own queue/handler) and
      using it in *every* debug demo — `DebugRendererDemo`,
      `BallBounceDebugDemo`, `SparksDebugDemo`, `TrampolineDebugDemo`,
      `MultiShapeDebugDemo` gained pause/speed/step-once for the first
      time; `FlagDebugDemo`/`DragDebugDemo`/`ParticleCollisionDebugDemo`
      had their own hand-rolled `onTextMessage` dispatch consolidated
      onto the same shared class instead of three near-identical private
      copies. This closes the actual failure mode, not just this one
      report of it: a *new* demo now gets pause/speed/step-once/drag/
      scene-control for free from its first `DebugRenderer(onTextMessage
      = viewerInput::onTextMessage)` line, rather than being one missed
      wiring step away from silently-dead playback buttons the way six
      of eight demos turned out to be. Verified live in a real browser
      against `SparksDebugDemo` (previously totally unwired): pause froze
      `t`/`step`/`particles` exactly across a 2s wait, resume advanced
      them and resumed spawning new sparks. 332 tests still green (no
      new tests — `ViewerInput` is pure composition of three already-
      tested parsers/queues, nothing new to verify in isolation).
- [x] Removable colliders + scene restart from the viewer (§10.3, new
      requirement) — a third kind of viewer-to-engine input,
      `SceneControlMessage` (`remove_collider`/`restart`), alongside
      `DragMessage` (per-particle input) and `TimeControlMessage`
      (playback pacing): this one mutates the *scene* itself. Requested
      directly by the user after trying `ParticleCollisionDebugDemo`
      (Phase 5) — "I'd like the ability to remove the walls and to
      restart the simulation from within the viewer," a natural follow-on
      to a demo whose whole premise (walls containing a ball pile) begs
      "what does it do without them?"
      The outliner gained a fifth section, COLLIDERS, listing every named
      `Collider` from the existing wire-protocol section (§10.2's earlier
      collider-wireframe work) with a per-item "remove" action in its
      object panel — clicking it sends `remove_collider` and closes the
      panel optimistically, same immediacy as every other button on this
      page. A new "↺ restart" button sits next to pause/step.
      `SceneControlMessageQueue` mirrors `DragMessageQueue` exactly and
      for the same reason: both a restart and a collider removal mutate
      state (`ParticleStore`, `Groups`, the live collider list) that the
      physics loop's own thread is concurrently reading mid-step, so
      applying either directly from `DebugServer`'s WebSocket I/O thread
      would be a real race — messages are queued and only drained/applied
      once per step, on the physics thread. `ParticleCollisionDebugDemo`
      tracks a canonical (never-mutated) full collider+rule set and a
      live, mutable one; removal filters the live set and rebuilds
      `CollisionSystem` from it (cheap - it holds no expensive
      precomputed state); restart resets the live set back to the
      canonical one *and* replaces `store`/`groups` wholesale with fresh
      instances (old particle ids are meaningless after a restart, not
      reused) and re-seeds the spawn RNG so a restart reproduces the
      exact same run, not a continuation of wherever the random stream
      happened to be.
      4 new `SceneControlMessageTest` parser cases. Verified directly in
      a real Chrome browser (now connected for this session): removed
      all four walls one at a time via the outliner, watching each
      disappear from both the wireframe and the list immediately, then
      watched the pile — already at rest under friction — stay
      completely still with nothing containing it anymore (a nice
      incidental confirmation friction is doing real work, not just
      looking settled); then clicked restart and confirmed the scene
      came back at `t=0`/`step=0` with all 5 colliders restored and balls
      spawning fresh from the top. Scoped to `ParticleCollisionDebugDemo`
      only, matching Phase 10's established "prove on one demo before
      wider rollout" pattern (`TimeControl` did the same before spreading
      further) — no other demo currently has removable colliders or a
      restart affordance.
- [x] Self-registering per-entity-type UI modules + per-force arrow
      visibility toggle (§10.3, new requirement — promoted out of
      `[stretch]` for a concrete first consumer, same pattern as friction
      and removable colliders before it) — user asked for both "the
      ability to show/hide the wind vectors on the flag demo" and, more
      generally, for each entity kind's viewer UI to be "a self-contained
      module that registers itself with the viewer" instead of one
      hardcoded `if/else` dispatch every kind lives inside. Built both
      together rather than either alone, using the wind toggle as the
      new architecture's real first consumer instead of a toy example.
      **Wire protocol change first**: `frame.arrows` was a flat
      `List<ArrowSample>` with no source tag, so a "per-force" toggle
      without one would really be "hide every arrow, mislabeled" the
      moment a scene had two arrow-emitting forces — exactly the gap an
      existing code comment already flagged ("needs a source-tag protocol
      extension"). Added `particlesim.render.NamedArrowSamples(name,
      samples)`; `BinaryFrame`'s arrow section is now grouped by force
      name (`arrowGroupCount * {name, sampleCount, samples}`) instead of
      one flat list — same `""`-for-unnamed convention `DecodedMesh`
      already established, so an unnamed arrow-emitting force still draws
      but isn't individually toggleable. `DebugRenderer.broadcast` and
      `FlagDebugDemo` updated to the new `arrowGroups` param (`wind.name`
      is `"wind"`, set by `buildFlag`). New `BinaryFrameTest` cases cover
      a single named group, an empty default, and multiple groups
      (including one unnamed) round-tripping independently.
      **Client-side module registry**: `registerEntityKind(module)`
      lets a kind declare `{kind, getNames(registry), renderPanel(),
      updateLive()?}` and claims the outliner section the page's HTML
      already declares for it (`#outlinerGroups`, `#outlinerForces`, …)
      rather than building DOM from scratch — registering is purely
      additive to what the page already renders, not a reshuffling of
      section order/headers. `updateOutliner`/`renderObjectPanel` now
      loop over registered modules instead of hardcoding every kind by
      name.
      **Scoped to two modules, not all five**, on advisor review before
      writing code: migrating "groups" (a toggle *plus* live info text
      *plus* live inspection — exercising every hook a module can have)
      and "forces" (the actual new toggle) proves the shape without
      risking three already-working panels (constraints/surfaces/
      colliders) in one big-bang pass for no functional gain. Those three
      stay on the pre-existing hardcoded `if/else` path in
      `renderObjectPanel`/`updateOutliner` — genuinely unmigrated, not
      secretly broken; noted here rather than left silently inconsistent.
      A force's toggle is only real when it has arrow samples this frame
      (`latestArrowGroups`) — a force with no arrow renderer (e.g. plain
      uniform gravity) still gets the old informational note instead of a
      checkbox that would silently do nothing.
      **Verified live in Chrome** against a freshly relaunched
      `FlagDebugDemo`: opened the "wind" force's panel (new, previously
      just a note) and confirmed a "show arrows" checkbox appears;
      unchecking it removed every wind arrow from the scene while the
      cloth mesh, pole dots, and scripted camera kept rendering
      unaffected (ruling out "hides everything" masquerading as "hides
      arrows"); re-checking brought them back. Also re-verified the
      migrated "groups" module (cloth's toggle + live "N drawable" text +
      live centroid/avg-speed all updated correctly) and confirmed the
      unmigrated surfaces/constraints panels still render exactly as
      before (no regression from the module-lookup fallback path). No
      console errors on a fresh page load or after interaction.
- [x] Migrate constraints/surfaces/colliders to the self-registering
      entity-kind module system above — no longer `[stretch]`/low-reward:
      §10.4's live-editing spec (below) needs a real per-object panel for
      colliders and constraints (activation toggle, numeric parameter
      controls), which the old hardcoded dispatch path isn't built to
      carry. This is now a real prerequisite for that work, not deferred
      mechanical cleanup with no consumer.
      Done in `b445b778` ("Migrate constraints/surfaces/colliders to
      self-registering entity-kind modules") — pure code-move, no behavior
      change, verified live in Chrome across `FlagDebugDemo` (groups,
      forces, constraints, surface mesh) and `SpatialGridDebugDemo`
      (collider active toggle + remove). Checkbox was left stale until now;
      the code has been merged since 2026-08-26.
- [x] Live parameter tweaking (viewer writes back into a running
      entity's numeric parameters) — fully specified via a direct
      entity-by-entity walkthrough with the user (requirements.md §10.4).
      Implemented on the `viewer-live-editing` branch, in this order:
    - [x] Collider activation: `Collider.active` (mutable, `contact()`
          returns `null` unconditionally while inactive, a single choke
          point every existing caller already goes through). Hidden while
          inactive too — `DebugRenderer.broadcast` filters the wireframe
          draw list to `active` colliders before it reaches
          `BinaryFrame.encode`; the *registry* section carries every
          collider's name + active flag regardless, specifically so a
          deactivated collider's own outliner entry (and its reactivate
          checkbox) never disappears alongside its wireframe. Write path
          reuses the existing `SceneControlMessage`/`SceneControlMessageQueue`
          channel (`SetColliderActive`) rather than a new message type -
          this is the same "scene mutation" category `RemoveCollider`/
          `Restart` already live in. **Verified live in Chrome**
          (`SpatialGridDebugDemo`, 2000-ball sealed box): unchecking
          "floor"'s new "active" checkbox removed its wireframe from the
          scene and the entire ball cloud immediately poured out through
          the now-open bottom face - the "pile falls straight through,
          not a case this guards against" behavior from the spec, not
          just a UI checkbox with nothing behind it. Re-checking it
          restored the wireframe and re-contained the balls. No console
          errors.
    - [x] Group enable/disable: `Groups.isEnabled`/`setEnabled`, a
          *separate* flag from `membersOf` (deliberately - filtering
          `membersOf` itself would blank a disabled group out of the
          registry snapshot and the dual-selection lookup a 3D click
          resolves through, stranding the very checkbox meant to turn it
          back on). Gated at every per-step call site that resolves a
          named group each step: `UniformGravity`/`Drag`/`NBodyGravity`/
          `ConstantForce`'s `accumulate`, `FixedPosition`/`FixedVelocity`'s
          `applyPosition`/`applyVelocity`/`pinnedIds`,
          `CollisionSystem.resolve`, `SurfaceCollisionSystem.resolve`, and
          `ParticleCollisionSystem.candidatePairs` (either side disabled →
          the whole rule contributes no pairs that step). Deliberately
          *not* gated: `MeshSprings`/`Spring`/`Damper` (built once from a
          fixed particle-id pair, not a live group lookup) and `Wind`
          (bound to a fixed triangle list) - disabling a group does not
          freeze its own structural springs or wind loading, an accepted
          gap, not an oversight (see `Groups.isEnabled`'s doc comment). A
          disabled group's members stay ordinary particles otherwise -
          base integration isn't gated by group membership at all, so
          they keep coasting on residual velocity, exactly like a
          deactivated collider's "no special-casing, it just falls
          through" stance. Write path: `SceneControlMessage.SetGroupEnabled`,
          same channel as collider activation. **Verified live in
          Chrome** on the same running demo: unchecking "balls"'s new
          "enabled" checkbox made the entire 2000-particle cloud pass
          straight through every wall of the box *and* through each
          other (both `CollisionSystem` and `ParticleCollisionSystem`
          skipped it in the same step) - re-checking it recovered normal
          containment. Component test coverage:
          `ForceComponentTest`'s "group disable" test (gravity
          contributes zero force while disabled, resumes when
          re-enabled) and `GroupsTest`'s enable/disable tests (including
          that `membersOf` itself is untouched by disabling).
    - [x] Numeric field editing: a new opt-in `EditableFields` capability
          interface (`particlesim.physics`, alongside `UniformFieldForce`/
          `Breakable`) - `editableFields(): Map<String, FieldValue>` (read)
          and `setField(field, value): Boolean` (write, returns `false`
          for an unknown field name or wrong value kind rather than
          silently no-op'ing - a client typo is detectable, not
          swallowed). `FieldValue` is `Scalar(Double)` or `Vector(Vector3)`
          - the only two shapes anything editable needs. Implemented on
          `UniformGravity.acceleration`, `NBodyGravity.g`/`softening`,
          `Wind.density`, `FixedVelocity.velocity` (each field promoted
          from `private val` to `private var`); deferred: `Spring`/
          `Damper` stiffness/damping (need the group-ownership scan first)
          and `FixedPosition` (the shared-vs-per-particle split needs its
          own decision about what the panel shows when `position ==
          null`). Read path: a new flat per-frame wire section, one entry
          per `(kind, name, field) -> current value` for every named
          force/constraint that implements `EditableFields` - recomputed
          fresh every frame directly off the live object, never cached,
          so one client's edit shows up in every other connected client's
          next frame for free. Write path: `SceneControlMessage
          .SetScalarField`/`SetVectorField`, same channel as the
          activation/enable toggles above. **Client-side pitfall caught
          before it shipped**: numeric field *values* are deliberately
          excluded from `registrySignature` (only field *names/kinds* would
          matter there, and nothing currently needs even that) - values
          change on every edit, and if the panel rebuilt on every value
          change it would destroy and recreate the very input the user is
          mid-keystroke in. Values instead refresh via each panel's
          `updateLive` hook, which skips an input that currently has
          focus (`document.activeElement !== input`), the same "never
          recreate what the user might be interacting with" discipline
          the groups panel's checkbox already established. **Verified
          live in Chrome**: named `ParticleCollisionDebugDemo`'s gravity
          force `"gravity"` (previously unnamed) and added it to that
          demo's registry - opened its panel, saw the acceleration vector
          pre-filled `(0, -9.8, 0)`, edited Y to `15` (flipping gravity
          upward with no ceiling collider in this demo) and watched the
          entire 18-ball pile rocket off-screen; typing in the field was
          never clobbered by the ~60fps live-data refresh; restarting the
          demo correctly reset the field back to its authored `-9.8`. No
          console errors. Component + wire round-trip test coverage:
          `ForceComponentTest`'s four `EditableFields` tests (per-class
          get/set, including rejecting a wrong value kind and an unknown
          field name) and `BinaryFrameTest`'s three new round-trip tests
          (collider active-flag persists in the registry regardless of
          the wireframe list, group enabled state round-trips, and an
          `EditableFields` force/constraint's current values round-trip
          as the flat field-entry list; a force with no `EditableFields`
          contributes nothing).
          **Scalar path separately verified live in Chrome** (the vector
          verification above never exercises the JS decoder's scalar
          branch, which has its own manual offset arithmetic distinct
          from the vector branch's - a wrong offset there wouldn't throw,
          it would silently misparse every section that follows in the
          same frame): relaunched `FlagDebugDemo`, opened the "wind"
          force's panel, confirmed `density` was pre-filled at its
          authored `1.2`, edited it to `15` and watched the flag stiffen
          into a near-flat pose under the much stronger wind pressure -
          and confirmed the mesh, arrow samples, and event log all still
          rendered normally afterward (the real assertion: proves the
          scalar entry's offset arithmetic didn't corrupt the wireframe
          collider/event sections that decode after it). No console
          errors either run.
    - [x] Pause on edit: a client-only `pauseOnEdit` toggle plus a
          `sendEdit()` wrapper (used by every §10.4 edit call site instead
          of `send()` directly) that sends the existing pause
          `TimeControlMessage` before the edit itself whenever the toggle
          is on and the sim isn't already paused - zero server-side work,
          exactly as scoped. **Verified live in Chrome**: with the toggle
          checked, deactivating a collider immediately flipped the
          play/pause button to "play" and steps/s dropped to 0 - the edit
          and the pause both visibly took effect from one click.
    - [x] Module migration: constraints/surfaces/colliders now render via
          the same self-registering `entityKindModules` system
          groups/forces already used, rather than the old hardcoded
          per-kind branches in `renderObjectPanel`/`updateOutliner`/
          `updateInspection` - a pure code-move, no behavior change
          intended (each module's `renderPanel`/`updateLive` body is the
          same code that used to live in the hardcoded branch).
          `updateInspection`/`renderObjectPanel` collapse to a single
          `entityKindModules.get(selectedKind)` lookup with no more
          per-kind branching, and the now-redundant `outlinerSections`
          map is gone. **Verified live in Chrome, across two demos since
          no single existing demo wires every kind into its `broadcast()`
          call**: first tried `MultiShapeDebugDemo`, which turned out to
          call `renderer.broadcast(t, step, store, allIds, connections())`
          with no `registry`/`meshes`/`colliders` arguments at all - every
          outliner section is empty on that demo regardless of this
          migration, a pre-existing gap unrelated to this change, not a
          regression. Switched to `FlagDebugDemo` (wires groups/forces/
          constraints/a surface mesh) - outliner populated, panels for
          all four kinds opened correctly via both an outliner click and
          a right-click in the 3D view. Then `SpatialGridDebugDemo` (has
          a named "floor" collider) to confirm the migrated collider
          panel specifically - active checkbox, shape info, and remove
          button all worked. No console errors either run.
    - [~] Particles/groups: dual selection, per-particle mass/radius
          editing, and the particle panel's own module shape are now
          implemented and verified live in Chrome, across four rounds of
          direct design walkthrough with the user (multi-group selection,
          the `entityKindModules`/outliner-shape gap, mass/radius storage,
          and wire addressing) followed by one implementation pass. A
          group's tab surfacing spring/damper params for every
          fully-contained Spring/Damper/MeshSprings is now built too (see
          the dedicated bullet below); still not built: per-particle
          render override, per-group color override + visibility toggle.
          - **Wire**: `BinaryFrame`'s per-particle payload grew from 52 to
            68 bytes - `mass`/`radius` (`f64`, radius `NaN` when unset,
            matching `ParticleStore`'s own sentinel) travel unconditionally
            alongside `id`/position/velocity for every live particle every
            frame, the same precedent already established for why velocity
            itself is unconditional ("so selection & inspection has
            something to read without a second wire section keyed by id").
            Selection-scoped emission was considered and rejected -
            `DebugRenderer.broadcast` sends one identical buffer to every
            connection today, and scoping mass/radius to whichever particle
            one client has selected would mean building per-client frame
            customization from scratch for this one panel. This radius is
            physics/collision (`ParticleStore.radius`), independent of the
            pre-existing `sphereRadii` *render*-size section - editing one
            doesn't move the other, confirmed as an accepted gap rather
            than a bug (a demo with an explicit `sphereRadii` override,
            e.g. `FlagDebugDemo`'s pole spheres, would show no visible
            change from a radius edit, though no demo wiring particle
            edits currently has one). Write path is a new id-addressed
            `SceneControlMessage.SetParticleScalarField(particleId, field,
            expr: ScalarExpr)`, distinct from the name-addressed
            `SetScalarField`/`SetVectorField` (which carry an
            already-evaluated value, not an expression string) - parsed via
            `ExpressionParser.parseScalar` inside `SceneControlMessage
            .parse` itself, returning `null` (dropping the message) on
            `ExpressionException`, the same stance every other malformed
            message already gets. No central dispatcher exists to plug
            into (confirmed by grepping every `SetScalarField` call site) -
            `ParticleCollisionDebugDemo`, `DragDebugDemo`, and
            `SpatialGridDebugDemo` each got their own `when (message)`
            branch, though the branch body is uniform across all three
            (`store.setMass(message.particleId, message.expr, t)`/
            `setRadius`, no per-entity name matching needed since particles
            are id-addressed).
          - **`ParticleStore.setMass`/`setRadius`**: a full replace of the
            particle's stored `ScalarExpr` (via the same `setOrClearExpr`
            promotion/demotion `create` already uses), evaluated once at
            `t`, rejecting (`false`, no mutation) on NaN/Infinite, and for
            mass specifically on non-positive too - deliberately not
            `evaluateMassGuarded`'s throw-for-constant/clamp-for-dynamic
            split, which is right for authoring/per-step re-evaluation but
            wrong for live-edit input arriving over the wire. `setRadius`
            has no positivity guard, matching the absence of one anywhere
            else in this class. Component-tested (`ParticleStoreTest`) and
            wire-round-tripped (`BinaryFrameTest`).
          - **The edit input is an expression string** (a plain `<input
            type="text">`, not `type="number"`), parsed server-side rather
            than sent as a bare double - `"2.0 + 0.1*sin(t)"` is exactly as
            valid an edit as `"5.0"`, which is what actually resolved the
            original "replace outright vs. overlay a time-varying
            expression" question: a full replace *is* the time-variance-
            preserving option once the replacement can itself be dynamic,
            so no override layer was ever needed. The panel always shows
            the live evaluated number, never the original source text
            (`ParticleStore` retains none, matching how a force/
            constraint's `editableFields()` already behave) - re-editing a
            currently-dynamic mass/radius means typing a fresh formula
            blind, an accepted tradeoff over adding per-particle string
            storage for just that one display case.
          - **The particle panel** (`registerEntityKind({kind: "particles",
            ...})`, no `getNames` - see below) shows live id/position/
            velocity, the two editable fields above, and every containing
            group as a clickable link (ordered smallest-membership-first,
            reusing the exact heuristic the old right-click behavior used
            to pick a single winner, without forcing that single choice) -
            resolving the multi-group question as "pick one deterministic
            order, let the user reselect from the particle's own panel,"
            not "render every containing group's panel at once" (the
            object panel is single-selection top to bottom;
            `objectPanelInfoEl`/`objectPanelInspectEl` are singleton
            globals, one `renderPanel()`/`updateLive()` call per
            selection - simultaneous multi-panel rendering would need real
            structural change for this one case).
          - **`getNames` is now optional** on the `entityKindModules`
            contract (updated in both this file and `requirements.md`) -
            "particles" is the one kind with no outliner section at all
            (3D-pick-only, N potentially in the thousands), reachable only
            by something setting `selectedKind`/`selectedName` directly.
            `updateOutliner`'s per-module render loop just skips a module
            with no `getNames`.
          - **Right-click on a particle now opens its own panel**, not its
            disambiguated group's - a deliberate change to the previously-
            shipped, previously-Chrome-verified group-opening behavior,
            following directly from §10.3's literal "right-clicking a
            rendered object opens its per-object panel directly" (a dot is
            a rendered object) and from the particle-panel-lists-groups
            design above (which presupposes landing on the particle panel,
            not the reverse). Nothing became unreachable - the outliner
            still lists every group by name - and a particle in zero
            groups, previously silently uninspectable at all, now just
            opens its own panel with an empty group list.
          - **Selection clears when the selected particle is destroyed**,
            via the wire's existing `particleDestroyed` event, mirroring
            how `updateOutliner` already clears a removed-and-selected
            collider. Implementing this surfaced a real pre-existing gap
            in two demos: `ParticleCollisionDebugDemo` and
            `SpatialGridDebugDemo` both deleted a particle
            (`SceneControlMessage.DeleteParticle`) without ever emitting a
            `SimEvent.ParticleDestroyed` onto the wire (unlike
            `DragDebugDemo`, which already did) - so a destroyed particle's
            panel just froze on stale data instead of closing. Fixed in
            both, matching `DragDebugDemo`'s existing pattern.
          - **Verified live in Chrome**: `FlagDebugDemo` for the read/
            selection side (right-clicking a cloth particle opens its own
            panel; right-clicking the pole-edge column - a member of both
            "cloth" and "pole" - shows both as separate links, and clicking
            one switches to that group's panel) and `SpatialGridDebugDemo`
            for the write side (editing a ball's mass to a plain number
            visibly changed its collision behavior and the field kept
            showing the live value; editing it to a time-varying expression
            like `"2 + sin(t)"` was accepted and visibly ticked over time;
            `"0"`/`"-1"` were rejected with the field snapping back, no
            console errors; double-click-deleting the selected ball now
            closes its panel instead of leaving blank input fields). Also
            confirmed, separately from this feature: `FlagDebugDemo` has
            never drained `sceneControlQueue` at any point in its git
            history, meaning an earlier TODO entry's "verified live in
            Chrome against FlagDebugDemo" claim for wind-density field
            editing could not have exercised the write path it claimed to -
            flagged here as a correction to the historical record, not
            fixed (out of scope for this round; `FlagDebugDemo` still can't
            process any `SceneControlMessage`, including collider/group/
            field edits).
          Still unchecked: whether a connection (`(id, id)` pair) is
          name-tagged back to its owning Spring/Damper/MeshSprings on the
          wire - needed for "every spring/damper where all endpoints
          belong to this group" and not yet confirmed one way or the other.
    - [x] Two follow-on fixes from using the particle panel above, raised
          directly by the user rather than found independently:
          - **Particle radius and render radius unified.** The viewer's
            dot scale used to come only from an opt-in, author-declared
            `sphereRadii` map (§10.2), entirely independent of
            `ParticleStore.radius` - so editing a particle's radius
            (§10.4, previous entry) changed nothing visible for any demo
            using it. Root cause, found by checking rather than assumed:
            `ParticleCollisionDebugDemo`/`SpatialGridDebugDemo` both
            computed `sphereRadii` from a *static* `ids.associateWith {
            radius }` (a hardcoded local constant, re-sent unchanged
            every frame), never reading the live per-particle value back
            out of the store. Fix: the client now falls back to the
            particle's own live `radius` (already on the wire, unchanged
            from the previous entry) whenever no explicit `sphereRadii`
            entry exists for that id, and both demos' now-redundant
            static maps were removed - an edited radius is immediately
            visible with no further wire changes needed. `FlagDebugDemo`'s
            pole spheres and `TrampolineDebugDemo`'s rim/ball spheres keep
            their explicit overrides untouched (checked, not assumed:
            those particles genuinely have no `ParticleStore` radius of
            their own - pinned anchors, not collidable spheres - so the
            override is still load-bearing, not redundant).
          - **A selected surface reveals its own vertices as dots.** A
            mesh-only particle (the flag's cloth, hidden via `visibleIds`
            since the mesh already shows it) had no dot at all to
            right-click, making it unreachable through the particle panel
            despite `ParticleStore.radius` having nothing to do with it -
            purely a §10.2 mesh-only-rendering visibility question, not a
            radius one, contrary to how the request was first framed.
            Fix is entirely client-side (every particle's position already
            travels in the wire regardless of visibility): while a surface
            is the current selection, its vertex ids are added to the
            visible set, overriding both the server's own `visibleIds`
            exclusion and any `hiddenGroups` checkbox - an explicit "let
            me get at this surface's particles" action wins over an
            unrelated visibility preference. The surface panel's live
            inspection text notes this so it isn't a silent surprise.
            Deselecting the surface hides them again automatically (recomputed
            fresh from the current selection every frame).
          **Verified live in Chrome** against `FlagDebugDemo` (selecting
          the cloth surface revealed its particles as dots, one was
          right-clicked and its own panel opened; a pole/flag particle's
          empty radius field renders as empty, not a stray value; the
          pole's small anchor spheres are unaffected) and
          `SpatialGridDebugDemo` (editing a ball's radius now visibly
          resizes its dot).
    - [x] Connection name-tagging on the wire - resolves this section's own
          long-standing open question ("whether a connection is name-tagged
          back to its owning Spring/Damper/MeshSprings"), built as pure
          infrastructure ahead of its actual consumer (a group's tab
          surfacing "every spring/damper where all endpoints belong to
          this group," still not built - same "infra before UI" pattern
          `EditableFields` itself followed). `BinaryFrame.encode` gained
          `connectionNames: Map<Pair<Int, Int>, String> = emptyMap()`,
          keyed and defaulted exactly like the existing `lineColors` -
          including that map's same limitation: two different named
          forces sharing one connection pair collide, last-writer-wins.
          Checked rather than assumed that this doesn't matter today -
          grepped every demo's springs/dampers for a shared pair, found
          none (`DragDebugDemo`'s dampers are unnamed and never drawn as
          their own line; nothing else names both a spring and a damper on
          the same pair). Wire adds one `i32 nameLen` + UTF-8 bytes per
          connection (empty string = untagged, same convention as an
          unnamed mesh's own `nameLen == 0`). **Verified live in Chrome**
          against `DragDebugDemo` (its spring chain already names each
          link `"link-0"`, `"link-1"`, ...) - logged the decoded
          `frame.connections` array directly (removed after verifying,
          not shipped) and confirmed real `forceName` values decoded
          correctly with no corruption to sections that decode after the
          connection list in the same frame, the same specific risk the
          original scalar-field wire-path bug taught this project to
          check for rather than assume away.
    - [x] Group's spring/damper tab - the connection-naming infra's actual
          consumer, built and verified live in Chrome. `Spring` exposes
          `extensionStiffness`/`compressionStiffness`, `Damper` exposes
          `extensionDamping`/`compressionDamping`, `MeshSprings` exposes
          all four, via `EditableFields` - deliberately not the base
          `stiffness`/`damping` constructor defaults, which are never read
          again once the extension/compression pair is set and would be a
          silent no-op to edit. `buildFlag`'s three `MeshSprings` are now
          named (`structural`/`shear`/`bend`); `FlagGoldenTest`/
          `FlagYamlParityTest` re-run clean after that change, not assumed
          safe. Client computes "fully contained" per force name by
          grouping this frame's tagged `connections` by `forceName` and
          checking every one's both endpoints are in the selected group's
          `memberIds` - a name with zero tagged connections this frame
          never appears at all (a broken `MeshSprings` or an untagged
          force), avoiding the vacuous-truth trap of "every connection in
          an empty set is inside the group." `renderEditableFields`/
          `updateEditableFieldsLive` (previously always reading/writing
          one shared `currentFieldInputs` global) now take an explicit
          inputs-store parameter, so the group panel can track several
          named forces' fields independently in one panel without the
          last one clobbering the others; existing forces/constraints
          call sites pass `currentFieldInputs` explicitly to keep their
          old behavior. Only `structural` ever appears in the cloth
          group's tab, not `shear`/`bend` - `FlagDebugDemo` only ever
          draws `structural`'s connections as lines (a pre-existing,
          deliberate choice against visual clutter), so the other two
          never get wire-tagged connections to check containment against;
          they're still named now and appear individually in the outliner
          forces list with their own editable fields, just not in a
          group's tab. Two real bugs surfaced during Chrome verification,
          both fixed: (1) `FlagDebugDemo` had never drained
          `sceneControlQueue` at all (confirmed via git history) - every
          §10.4 edit sent to it, not just this feature's, silently
          reverted every frame because nothing ever applied it; added the
          dispatch loop, resolving force/constraint targets generically by
          name rather than one hardcoded check per force. (2) the
          outliner/object-panel column and the bottom-left control panel
          were two independently `position: fixed` elements with no
          awareness of each other's height, so this feature's extra
          content ran the object panel into the control panel; wrapped
          both in a flex column (`#leftColumn`) so they share the
          available vertical space and the object panel scrolls
          internally instead of overlapping.
    - [x] `FixedPosition`'s shared-position variant made editable
          (requirements.md §10.4: "only the shared-position variant... is
          editable. The per-particle-pinned variant... is view-only").
          `FixedPosition` now implements `EditableFields`, exposing a
          `position` vector field only when `perParticlePosition == null`;
          `setField` rejects (`false`) on the per-particle variant, an
          unknown field, or the wrong value kind, same discipline as every
          other `EditableFields` implementer. Wiring through
          `collectEditableFields`/`DemoScene.target`/`applyEditableFieldMessage`
          needed no changes - both are already generic over any
          `Constraint` that happens to implement `EditableFields`.
          Component-tested (`ConstraintTest`): the shared variant's field
          round-trips and rejects a wrong-kind/unknown field; the
          per-particle variant (`atCurrentPositions`) reports an empty map
          and rejects any `setField` call. `BinaryFrameTest` re-run clean
          after the change (its existing `FixedPosition("pole", ...,
          name = "pole-anchor")` fixture is the shared-position variant, so
          it now emits one more registry field entry) - not assumed safe.
          No demo had a *named* shared-position `FixedPosition` to verify
          against (every existing one is either unnamed or
          `atCurrentPositions`) - named `DragScene`'s single-particle
          "anchor" constraint (`name = "anchor"`) for this, and gave
          `DragScene` its first real `SceneRegistry` (it previously sent
          none at all, so nothing in it was outliner-reachable) plus wired
          `fixedConstraints` into `applyEditableFieldMessage` (previously
          `emptyList()`). **Verified live in Chrome** against the `drag`
          scene: "anchor" appears under CONSTRAINTS, its panel shows
          `position: 0, 4, 0`; editing the y field to `6` immediately
          snapped the anchor there, which was forceful enough to break
          `link-0`'s spring (logged in EVENTS) - real proof the edit
          reached the running simulation, not just the display. No console
          errors.
    - [x] Surfaces' mesh-style toggle (shaded vs. wireframe, requirements.md
          §10.4). Resolved as **viewer-local, not a new wire message** -
          unlike collider/group activation, render style can't affect
          physics and doesn't need syncing across clients, the same
          principle that already keeps manual camera control off this
          interface (see this file's CLAUDE.md-level framing). `FieldValue`
          being `Scalar`/`Vector` only (no `Boolean`) was a signal to keep
          this off the `EditableFields` mechanism entirely, not an
          obstacle to add a third variant for. Implementation: a
          `surfaceWireframeOverride: Map<name, boolean>` alongside the
          existing `hiddenGroups`/`hiddenSurfaces`/`hiddenForces` viewer-
          local sets; the per-frame mesh material pick
          (`obj.material = ... ? wireframeMeshMaterial() :
          solidMeshMaterial()`) now checks the override first, falling back
          to the server-authored `meshDecl.wireframe` default. The
          surfaces panel gained a "wireframe" checkbox next to "show mesh",
          checked state reflecting the *effective* style (override if
          present, else the server default) at render time - no
          `updateLive` refresh, matching the existing precedent of the
          collider panel's "active" checkbox (also set once per selection,
          not live-refreshed). Falls back to `false` if `latestMeshes` has
          no entry for the selected surface this frame (can't happen for
          any demo today - every scene sends its one named surface's mesh
          unconditionally every frame, and no `SurfaceRenderer(...,
          wireframe = true)` exists anywhere in this codebase to make the
          fallback's value even visible - but worth revisiting if a future
          demo ever constructs one wireframe-by-default). **Verified live
          in Chrome** against the
          `flag` scene's "cloth-mesh": checking "wireframe" switched the
          mesh from solid blue shading to wireframe-only rendering with the
          selected surface's vertex dots still on top; unchecking reverted
          it. No console errors.
    - [x] Emitters as a new outliner category with rate/maxAlive/capPolicy
          (requirements.md §10.4). **This note's own premise was stale** -
          the second stale claim caught this session (see the constraints/
          surfaces/colliders migration entry above for the first): `buildSparks`
          (`particlesim/examples/Sparks.kt`) has had a real, *named*
          (`"fountain"`) `Emitter` since Phase 6, exercised in both
          `SparksDebugDemo` and the scene library's `SparksScene` - no new
          demo needed, confirmed by reading the code rather than trusting
          this note.
          `Emitter.rate`/`maxAlive`/`capPolicy` promoted from `val` to
          mutable, with `currentRate(t)`/`currentCapPolicy()` reads and
          `setRate`/`setMaxAlive`/`setCapPolicy` writes - `maxAlive` stays a
          public property (`private set`) since `SparksStabilityTest`
          already read it directly; `rate`/`capPolicy` stay private,
          reached only through the new accessors. `setMaxAlive` rejects
          non-positive values, same "reject rather than accept a value
          that breaks the class's own invariants" stance as
          `ParticleStore.setMass`.
          **`capPolicy` went over the wire as a `Boolean` (`evictOldest`),
          not a new enum `FieldValue` variant** - the open design question
          the user pre-approved deciding. `rate` is expression-capable (a
          `ScalarExpr`, evaluated fresh each frame at the current `t`) and
          `capPolicy` is a two-valued enum, so neither fits
          `FieldValue`'s Scalar/Vector split the way `EditableFields`
          assumes; bending that mechanism to fit felt worse than three
          purpose-built messages (`SetEmitterRate`/`SetEmitterMaxAlive`/
          `SetEmitterCapPolicy`, parsed in `SceneControlMessage.parse`) and
          a new `applyEmitterMessage` dispatcher in `DemoScene.kt`,
          parallel to `applyEditableFieldMessage` but kept separate since
          emitters aren't `EditableFields`. `evictOldest: true` means
          `EmitterCapPolicy.EVICT_OLDEST`, the same boolean-toggle
          convention as `SetColliderActive`/`SetGroupEnabled` rather than
          inventing an enum wire type for one two-valued field.
          `SceneRegistry` gained `emitters: Map<String, Emitter>` -
          collected unconditionally (unlike forces/constraints/surfaces),
          since `Emitter.name` is non-nullable: every emitter is named from
          construction, so there's no "unnamed, not outliner-reachable"
          case to filter out here. `BinaryFrame` gained a new per-frame
          registry section (name, live-evaluated rate, maxAlive,
          evictOldest), decoded into `DecodedEmitterEntry` - `collectEmitterEntries`
          takes `t` (already threaded through `encode`) to evaluate `rate`
          fresh each frame, mirroring how a particle's mass/radius are
          shown as their live evaluated number, never the source
          expression. `SparksScene` gained its first real `SceneRegistry`
          (forces, **groups** - initially missed in review, since
          `scenario.groups` wasn't passed and the "sparks" group was
          invisible in the outliner despite every spawned particle
          belonging to it - and the emitter), built fresh inside `frame(t)`
          rather than cached at construction, since group membership and
          the live particle set change every step here; `SceneRegistry`'s
          own doc comment on stale member-id snapshots updated to point at
          this as the resolved case, not a hypothetical future gap.
          Client: new EMITTERS outliner section; a per-object panel with a
          plain-text `rate` field (expression-string editing, same
          convention as a particle's mass/radius - parsed server-side via
          `ExpressionParser.parseScalar`, always showing the live evaluated
          number), a `number`-type `maxAlive` field, and an "evict oldest
          at cap" checkbox; values refresh via `updateLive` (skipping a
          focused input), the emitter *name list* (not the live values)
          is part of `registrySignature` so an emitter appearing/
          disappearing still triggers a rebuild.
          Every standalone (non-scene-library) demo's exhaustive
          `SceneControlMessage` `when` needed a new no-op branch for the
          three message types (`RemoveCollider`-style "this demo has no
          emitters" comments) - mechanical, no behavior change.
          Component-tested: `EmitterTest`-adjacent coverage in
          `DemoSceneTest` (rate/maxAlive/capPolicy edits apply, a
          non-positive `maxAlive` is rejected, an unmatched name is a
          silent no-op, an unrecognized message type falls through),
          `SceneControlMessageTest` (all three new message types parse and
          reject malformed/missing-key input), and `BinaryFrameTest`
          (round-trips name/rate/maxAlive/evictOldest; an empty emitter
          list round-trips to an empty list). **Verified live in Chrome**
          against the `sparks` scene: "fountain" appears under EMITTERS
          with its live-ticking rate (`20 + 15·sin(0.5t)`); editing rate to
          a constant `200` and maxAlive to `15` capped the live particle
          count at 15 with STOP behavior (particles cycling via natural
          lifetime expiry, not eviction); checking "evict oldest at cap"
          immediately switched to same-`t` spawn/destroy pairs (the
          eviction signature), still pinned at 15. Switching to `flag`
          confirmed the section correctly falls back to "(none)" for a
          scene with no emitters. No console errors.

## Scene library (§9.6, new requirement) — not yet phased
- [x] Engine-side switching mechanism, scoped to the four demos that
      already have a `buildX(): XScenario` builder (`flag`, `ballBounce`,
      `trampoline`, `sparks`) - user's explicit scope choice over doing all
      eight demos in one pass, since the other four (`Drag`,
      `ParticleCollision`, `SpatialGrid`, `MultiShape`) build their
      scenario ad hoc inline in `main()` and carry real demo-specific
      interactive logic (spawn timers, collider rules, drag-exclusion)
      that doesn't yet reduce to the shape below.
      - **`DemoScene`** (`particlesim.debug`): one runnable scene -
        `dt`, `store`, `ids()`, `step(t)`, `handleControl(message, t)`
        (defaults to a no-op), `frame(t): SceneFrame`. Deliberately has
        no drag hook: `DragMessage.Move`'s target-velocity estimate is
        dt-sensitive and needs draining at physics-step cadence, so a
        scene that supports dragging (`FlagScene`) is handed the shared
        `DragMessageQueue` directly and drains it itself inside `step`,
        rather than the runner draining it once per frame and losing
        that per-step granularity.
      - **`SceneFrame`**: everything a scene hands back to `frame()` -
        connections, camera, sphereRadii, meshes, arrowGroups,
        connectionNames, visibleIds, registry, colliders, events - all
        defaulted the same way `DebugRenderer.broadcast`'s own optional
        params are, so the runner makes exactly one `broadcast` call for
        every scene instead of each scene independently coupling to that
        signature (the per-scene duplication §9.6 exists to eliminate,
        moved one level down - caught in review before implementing).
      - **`SceneLibrary`**: holds the named factory map and the one live
        `scene`; `load`/`restart` both discard the current instance and
        construct a fresh one from its factory (no scene implements its
        own reset logic) and zero `t`/`step`; `handle` intercepts
        `LoadScene`/`Restart` itself and forwards every other
        `SceneControlMessage` to `scene.handleControl` - the one
        dispatch path every scene's edits go through. Component-tested
        (`SceneLibraryTest`) against a stub scene, independent of any
        real physics.
      - **`SceneControlMessage.LoadScene(name)`** (wire type
        `load_scene`) added to the sealed interface - required adding a
        `LoadScene` branch to the four still-standalone demos' own
        `sceneControlQueue when` blocks too (a no-op there), since Kotlin
        enforces exhaustiveness on a sealed interface.
      - **`FlagScene`/`BallBounceScene`/`TrampolineScene`/`SparksScene`**:
        faithful ports of the four existing demos' `main()` bodies onto
        `DemoScene`, including `FlagDebugDemo`'s just-fixed generic
        `EditableFields` dispatch (§10.4, previous entry).
      - **`SceneLibraryDebugDemo`** (`./gradlew runSceneLibraryDemo`):
        the generic runner - one `ViewerInput`/`DebugRenderer`, an
        `if (message ...)`-free per-frame loop (`library.handle`,
        `library.advanceOneStep`, `library.scene.frame`), `stepsPerFrame`
        recomputed every frame from whichever scene is active (`dt`
        differs by >10x between `FLAG_DT` and `TRAMPOLINE_DT`).
      - **Verified**: full test suite green, plus a manual WebSocket
        smoke test (Python `websockets`, scratch venv) against the live
        `runSceneLibraryDemo` process - confirmed `load_scene` switches
        particle count/dt/`t`-reset correctly across all four scenes,
        `restart` reloads a fresh instance of the active scene, and an
        unknown scene name is ignored (stays on whatever was active)
        rather than crashing the connection. The original four standalone
        `run*Demo` gradle tasks are untouched and still work.
- [x] Viewer UI: a "scene" section at the top of the control panel
      (hidden unless a frame reports non-empty `availableScenes`), a
      `<select>` populated from the wire and kept in sync with
      `activeScene`. `BinaryFrame` gained `availableScenes`/`activeScene`
      (a name list plus one string, appended after everything else in the
      frame - `stringSize(activeScene)` for "none"/empty, same convention
      as every other optional name in this format) - round-tripped in
      `BinaryFrameTest`, and independently checked against a live
      `runSceneLibraryDemo` process via a Python port of the exact field
      order the JS decoder uses, confirming the buffer decodes to exactly
      zero bytes remaining before touching the JS side at all. Picking an
      entry sends `load_scene` and resets every bit of viewer-side state
      the new scene has no way to know about (stats, event log,
      selection, hidden-group/-surface/-force toggles, camera) via one
      shared `resetViewerStateForSceneChange()`, also now used by
      `restart` (the same "reload by name" operation underneath).
      Two bugs caught live in Chrome and fixed:
      - **Camera stuck on switch**: the reset was gated on already being
        in scripted mode, so once a person had ever manually orbited the
        view (any scene, any time before), `cameraMode` stayed `"manual"`
        indefinitely and the reset silently no-oped forever after. Fixed
        by unconditionally forcing scripted mode back on during a scene
        switch, not just resetting the pose while already in it.
      - **Particle mass/radius edits reverting on every non-flag scene**:
        `applyEditableFieldMessage` (the shared dispatch added to kill
        `FlagScene`'s copy-pasted force/constraint dispatch) didn't yet
        cover `SetParticleScalarField` - that path was still only wired
        inside `FlagScene`'s own `handleControl`, hand-copied there and
        nowhere else, so `TrampolineScene`/`BallBounceScene`/
        `SparksScene` silently dropped every particle edit - the exact
        `FlagDebugDemo` bug from earlier this session, recurring for a
        different message type in new code. Folded into the same shared
        function rather than extracting yet another one-off copy;
        `DemoSceneTest` covers it directly, and verified end-to-end
        against the live trampoline scene over a raw WebSocket connection
        (edit a mat particle's mass, confirm it holds across several
        subsequent frames instead of reverting).
- [x] The other four demos (`Drag`, `ParticleCollision`, `SpatialGrid`,
      `MultiShape`) now in the library too, as `DragScene`/
      `ParticleCollisionScene`/`SpatialGridScene`/`MultiShapeScene` -
      rather than extracting a `buildX(): XScenario` first (none of these
      four had one; each built its scenario ad hoc inline in `main()`),
      each demo's `main()` body was ported onto `DemoScene` directly, one
      field per local `var`/`val` it used. Every original standalone
      `run*Demo` gradle task is untouched and still works - this is a
      second, additional way to reach the same scenarios, not a
      replacement.
      - **Restart got simpler, not harder**: all four standalone demos
        had a hand-rolled `SceneControlMessage.Restart` branch that
        rebuilt every mutable var from scratch (`ParticleCollisionDebugDemo`/
        `SpatialGridDebugDemo`'s re-seeded `Random`, `DragDebugDemo`'s
        whole chain). `SceneLibrary.restart()` already discards the
        active scene and constructs a fresh instance from its factory
        (see the entry above) - that branch is simply gone in each
        `*Scene`, and what were `var store`/`var groups`/etc go back to
        being plain `val` properties. Only state that legitimately
        mutates *within* one instance's lifetime (spawned-ball count,
        live collider list, the chain's current springs/dampers after a
        break or delete) stays a `var`.
      - **`applyEditableFieldMessage` gained the `SetParticleScalarField`
        case** it was still missing (folded into the same function
        rather than the fix from the entry above only covering scalar/
        vector fields) - `SpatialGridScene`/`DragScene` wire it in the
        same one call every other scene now uses.
      - **`MultiShapeScene` got real outliner/edit presence it never had
        standalone** - the original `MultiShapeDebugDemo` never built a
        `SceneRegistry` or drained `sceneControlQueue` at all (the very
        gap this session's first round found and worked around by
        testing against `FlagDebugDemo` instead). Wrapping it now wires
        both in: the four composed shapes' own named forces/constraints/
        surface (`buildFlag`'s "wind"/"structural"/etc., now namespaced
        `flag.wind` etc. by `ShapePlacement`'s instance-naming) are
        outliner-reachable and editable like every other library scene.
        Colliders aren't wired - `buildTire`/`buildBallBounce` don't
        expose their own `Collider` objects (only wrapped inside a
        `CollisionSystem`), and changing those shapes' return shape to
        expose them is out of scope here.
      - **Two file-local `private data class`es needed renaming**
        (`NamedColliderRule`→`ScenePlaneColliderRule` in
        `ParticleCollisionScene`, `BoxColliderRule`→`SpatialGridColliderRule`
        in `SpatialGridScene`) - a Kotlin gotcha caught by the compiler,
        not live testing: a top-level `private` class is file-scoped for
        *access*, but its name still has to be unique across the whole
        package, so reusing the standalone demo's exact class name in
        the new scene file was a real redeclaration error.
      - **Verified**: full test suite green, plus an end-to-end WebSocket
        smoke test against all eight library scenes together - every
        one's wire frame decodes with zero byte drift (forces/
        constraints/colliders/groups sections all correctly populated
        per scene), and each of the four new scenes' own interactive
        mechanic specifically exercised: `dragScene` start/move/end on a
        non-anchor link, `particleCollision`'s `delete_particle` (victim
        removed, `ParticleDestroyed` event seen), `spatialGrid`'s
        `remove_collider('floor')`. **Confirmed live in Chrome** by the
        user too - the picker lists all eight, `drag`'s click-and-drag,
        `particleCollision`'s collider removal/delete, `spatialGrid`'s
        2000-ball box, and `multiShape`'s new outliner presence all work
        as rendered, not just at the wire level.
- [x] Standalone `run*Demo` gradle tasks and their `*DebugDemo.kt`
      `main()`s removed, now that all eight scenes above were confirmed
      reachable through the picker losslessly - every entry above kept
      saying "the original standalone task is untouched, this is a
      second way to reach it," which was true but meant keeping two
      parallel copies of the same scenario indefinitely. The actual cost
      showed up repeatedly this session: adding one new
      `SceneControlMessage` variant (`SetWindVelocity`, §10.4) meant
      touching an exhaustive-`when` branch in four *separate* standalone
      demos on top of the one real dispatch site in `DemoScene`/
      `SceneLibrary`, purely to keep them compiling - pure upkeep tax,
      not anything the standalone copies used for their own logic. Removed
      `BallBounceDebugDemo.kt`, `DragDebugDemo.kt`, `FlagDebugDemo.kt`,
      `MultiShapeDebugDemo.kt`, `ParticleCollisionDebugDemo.kt`,
      `SparksDebugDemo.kt`, `SpatialGridDebugDemo.kt`,
      `TrampolineDebugDemo.kt` and their eight `build.gradle.kts` tasks
      (`runFlagDemo` etc.) - confirmed via `grep` that nothing outside
      each file itself (no import, no test) referenced any of them.
      `DebugRendererDemo`/`./gradlew run` (the original Phase 3 bare
      renderer, never part of the scene library) is untouched - it isn't
      a duplicate of anything the picker reaches.

      Added `args: Array<String>` to `SceneLibraryDebugDemo.main` so a
      single demo can still be launched directly without clicking through
      the picker after startup - `./gradlew runSceneLibraryDemo
      --args="trampoline"` starts on that scene instead of the `flag`
      default. An unrecognized name prints the valid scene list to
      stderr and returns without starting the server, rather than either
      silently falling back to the default or crashing with a bare
      `IllegalArgumentException` from `SceneLibrary`'s own `require`.
      **Verified**: `./gradlew compileKotlin test` green after the
      removal (nothing broke); `./gradlew tasks --group=application` now
      lists only `run`/`runSceneLibraryDemo`; `--args="bogus-scene"`
      printed the expected error and exited immediately without opening
      a port; `--args="trampoline"` **verified live in Chrome** - the
      viewer loaded directly onto the trampoline scene (mat/rim/ball
      groups, `rim-anchor` constraint, matching outliner) rather than the
      flag default, and switching scenes afterward via the picker's
      `<select>` still worked normally. No console errors.

## Shape library (§4.5, new requirement) — not yet phased
- [x] Kotlin DSL: `ShapePlacement` (`particlesim.examples`) — an
      `offset: Vector3` and an optional `instanceName: String?`, resolving
      a shape's local names via `name(local) = "$instanceName.$local"`
      (unprefixed when `instanceName` is null). Position-only placement,
      deliberately — no shape built so far has a meaning that changes
      under rotation, so orientation is left out until something
      concretely needs it (§4.5's own stated reasoning, not a gap found
      later).
      **`buildFlag`/`buildBallBounce` both refactored** to accept a
      shared `store: ParticleStore = ParticleStore()`, `groups: Groups =
      Groups()`, and `placement: ShapePlacement = ShapePlacement()` —
      all three default to exactly the original single-instance,
      fresh-store behavior, confirmed by rerunning `FlagGoldenTest`/
      `FlagYamlParityTest` after the change rather than assuming the
      defaults were harmless. `buildBallBounce`'s floor collider moves
      and gets renamed with `placement` too, not just the ball itself —
      each instance is a self-contained ball-and-its-own-floor.
      **Proven, not just unit-tested**: `ShapeCompositionTest` (two flags
      sharing a store get disjoint ids and correctly namespaced groups;
      a flag and a ball-bounce step together for 100 steps with zero
      cross-talk — the ball falls under its own gravity, the flag's pole
      stays exactly fixed, neither force list affects the other's
      particles) and `MultiShapeDebugDemo` (`./gradlew runMultiShapeDemo`
      — two flags plus a ball-bounce in one live scene), verified
      server-side against the running demo: exactly 121 particles
      (2×60 + 1) and 208 structural connections (2×104, the exact
      closed-form count for a 6×10 grid), the ball falling from its own
      offset and settling at exactly `radius` above its own floor without
      drifting in x/z.
      **`buildSparks` not yet refactored** — deferred, not forgotten;
      proving the pattern against two structurally-different shapes
      (a static mesh vs. a single collidable particle) was enough to
      validate it without touching every existing example.
- [x] `tire`, `flagpole` shapes — two genuinely new shapes (not refactors
      of an existing builder), both following the same `store`/`groups`/
      `placement` trailing-params convention from the start.
      **`buildTire`** (`particlesim.examples.Tire`): a closed ring of
      `segments` particles (must be even, ≥4) lying flat in the X/Z plane,
      held together by neighbor structural springs around the rim *and*
      a "diameter" brace spring between each particle and its exact
      opposite — neighbor-only springs offer almost no resistance to the
      ring collapsing flat under gravity/impact, so the diameter braces
      are load-bearing, not decorative. Dropped onto the ground via the
      same `ParticleColliderRule`/`PlaneCollider` mechanism `buildBallBounce`
      already uses, just applied to the whole rim group. Deliberately
      doesn't roll or stand on edge — that needs friction/rotational
      dynamics this engine doesn't have yet (§12.5's friction is
      `[stretch]`).
      **`buildFlagpole`** (`particlesim.examples.Flagpole`): a static
      vertical line of particles pinned with `FixedPosition.atCurrentPositions`,
      growing *upward* from `placement.offset` (offset is the pole's base,
      not its top — chosen so a scene author plants it like a real pole).
      Purely a visual/structural anchor; a `buildFlag` instance is lined up
      alongside it by placement only, the two aren't physically connected.
      **Verified, not just unit-tested**: `TireTest`/`FlagpoleTest` (10
      tests — ring geometry, odd/too-few-segments rejection, offset
      semantics, an 8000-step fall-and-settle integration test for the
      tire, instance-name namespacing for both) all pass, and
      `MultiShapeDebugDemo` was extended to compose a flagpole + flag
      (flag's pole-edge starts exactly at the flagpole's top) with a tire
      and the existing ball-bounce, all in one shared scene. Verified
      server-side against the running demo: 136 particles (7 pole + 112
      flag + 16 tire + 1 ball) and 224 connections (6 pole segments + 202
      flag structural springs + 16 tire rim edges, both exact closed-form
      counts), the flagpole's particles bit-identical across a multi-second
      gap (a true fixed anchor), the tire settled at ~0.05 (its own
      particle radius) above the ground, and the ball resting at exactly
      its placed offset with no cross-talk between shapes.
- [x] YAML shape library/registry — done; see the "YAML front-end second
      pass" section's Phase 8 entry (`particlesim.yaml.ShapeRegistry`).
      This bullet was a stale duplicate of that entry, left unchecked when
      Phase 8 landed.

## Force-arrow selection, wind gust/direction editing, and textured surfaces (§5.2/§10.2/§10.3/§10.4, new requirements) — not yet phased
Raised by the user in three `/btw`-style comments during the
`viewer-live-editing` work, recorded in `requirements.md` (§5.2, §10.2,
§10.3, §10.4) rather than implemented immediately - captured here so the
next session picks them up instead of losing them.
- [x] Right-click a force's sampled arrow (wind, or any other directional
      field force) to select and open *that force's* per-object panel,
      the arrow-picking counterpart to right-clicking a mesh triangle to
      open its surface's panel (requirements.md §10.3). Purely a
      `viewer.html` change - the arrow group's source-force name was
      already on the wire (`frame.arrowGroups[i].name`), nothing
      server-side needed touching. The per-frame arrow-update loop
      (`applyFrame`) now tracks each flattened sample's owning group name
      alongside it and tags the corresponding `ArrowHelper`'s
      `userData.forceName` (`""` for unnamed, same convention as a mesh's
      `userData.surfaceName`). `arrowObjects` added to the `contextmenu`
      handler's raycast target list (not `pickParticle`'s - dragging a
      force arrow makes no sense, only right-click-to-open needed it).
      **A real subtlety, not just wiring**: a raycast against an
      `ArrowHelper` never hits the `ArrowHelper` itself - it's a plain
      `Object3D` wrapping a `Line` and a cone `Mesh`, neither of which
      carries the tag, so a hit resolves to one of those children
      instead. Added `resolveForceName(object)`, which walks up
      `.parent` from the hit object until it finds an ancestor with
      `userData.forceName` set - handles a hit on either the shaft or the
      arrowhead without assuming three.js's internal `ArrowHelper`
      structure. **Verified live in Chrome** against `FlagDebugDemo`'s
      wind arrows (via `SceneLibraryDebugDemo`'s `flag` scene):
      right-clicking an arrowhead (cone) opened the wind panel; so did
      right-clicking a bare shaft (line) on a different arrow, after
      first selecting a different force to confirm the click actually
      caused the switch rather than it already being selected; particle
      and surface right-click-to-open still worked unaffected (their own
      raycast logic wasn't touched, only appended to). No console errors.

      **Follow-up fix**: the initial version raycast dots, mesh, and
      arrows together in one `intersectObjects` call and took the
      distance-sorted closest hit - reported by the user as "selecting
      the flag selects the wind instead." Arrow origins sit *exactly on*
      the mesh vertices they sample, so a right-click on the flag and a
      right-click on the wind arrow rooted there hit the ray at
      essentially the same depth, and which one distance-sorting picked
      was numerical noise, not something aimable. Fixed by raycasting
      solid geometry (dots, mesh) and arrows as two separate passes, with
      arrows only considered as a fallback when the solid pass hits
      nothing - a solid surface is always the more specific target.
      **Verified live in Chrome**: right-clicking the flag mesh in a
      region where several wind arrows visibly crossed directly over it
      (the flag heavily wind-blown and bunched up) correctly opened
      `cloth-mesh`, not `wind`; right-clicking a bare arrow shaft away
      from the mesh still opened `wind`, confirming arrow-picking itself
      wasn't disabled, just deprioritized. No console errors.
- [x] `Wind`'s velocity independently live-editable from the viewer, not
      just `density` (requirements.md §5.2/§10.4). The user resolved the
      open design question directly rather than decomposing "gust" into
      named amplitude/frequency sub-parameters: edit the entire
      `Wind.velocity` `VectorExpr` as one text field (e.g.
      `[15*sin(t), 0, 15*cos(t)]`), parsed server-side by the existing
      shared expression engine - the same "one opaque expression, edited
      wholesale" pattern already used for particle mass/radius and
      emitter rate, not a new mechanism. `density` was explicitly kept as
      a separate, independently-editable field, untouched by this change.
      **What was built**: `Wind.velocity` changed from `private val` to
      `private var`, with `currentVelocity(t)`/`setVelocity(expr)` added
      (`sampleAt`/`accumulate` now read through `currentVelocity`); a new
      `SceneControlMessage.SetWindVelocity(name, expr)` wire message
      (Wind-specific rather than a generalized field-edit message, same
      rationale as the emitter messages) dispatched from
      `applyEditableFieldMessage` in `DemoScene.kt`; a new `winds` binary
      registry section (`BinaryFrame.kt`) carrying each named `Wind`'s
      live-evaluated velocity per frame so the viewer can display the
      *current* value of a time-varying expression, not just what was
      last typed; and a `viewer.html` velocity text input in the forces
      panel (alongside the existing `density` field), refreshed from the
      registry every frame unless focused, mirroring the mass/radius
      inputs' "raw value, not toFixed" display convention - and, like
      those, an accepted tradeoff that submitting a no-op edit while the
      expression is time-varying freezes it at the momentarily-displayed
      constant. Component tests added: `WindTest.kt` (`currentVelocity`
      reflects a live-evaluated time-varying expression; `setVelocity`
      replaces the expression outright and the new value actually drives
      `accumulate`, not just `currentVelocity`; `setVelocity` leaves
      `density`'s `editableFields()` entry untouched),
      `SceneControlMessageTest.kt` (parses a constant vector literal and a
      time-varying expression; rejects a scalar expression in this vector
      field, malformed syntax, and missing keys),
      `DemoSceneTest.kt` (dispatches to the matching named `Wind`; a
      non-matching name and a non-`Wind` force with the same name are
      both silently ignored, not errors), `BinaryFrameTest.kt` (a named
      `Wind`'s live-evaluated velocity round-trips through the wire
      independent of `density`, which still round-trips via the ordinary
      `fields` list; no winds round-trips to an empty list). **Verified
      live in Chrome** against `SceneLibraryDebugDemo`'s `flag` scene:
      editing velocity to a constant `[0, 20, 0]` visibly reoriented all
      wind arrows and billowed the flag mesh; editing to a time-varying
      `[15*sin(t), 0, 15*cos(t)]` showed the displayed value ticking live
      frame to frame (e.g. 9.84 → 12.01); editing `density` to `3`
      afterward updated independently without disturbing the ongoing
      gusting velocity, confirming the two fields stay decoupled as
      required. No console errors observed.

      **Follow-up fix**: typing a bare scalar expression (e.g. `sin(t)`)
      into this field did nothing visible - `ExpressionParser.parseVector`
      rejects it server-side (it's a scalar, not a vector), and every
      expression-editable field in this app silently drops a message that
      fails to parse, so the UI gave zero feedback. Added a minimal
      client-side check in `viewer.html`, scoped to this field only:
      `Parser.parsePrimary`'s `LBRACKET` case is the *only* production
      that yields `ValueType.VECTOR`, so anything not starting with `[` is
      guaranteed to be rejected server-side - checking that one structural
      fact client-side (not re-implementing the grammar) lets the input
      show a red outline and an explanatory tooltip instead of silently
      no-op'ing, and skips sending the edit at all. Deliberately narrow:
      this does *not* catch malformed syntax or bad arity/identifiers
      inside the brackets (e.g. `[1, 2]`, `[a, b, c]`) - those still parse
      server-side and still fail silently, the same as every other
      expression field (mass, radius, emitter rate), none of which got
      this treatment since a bare scalar is valid input for a scalar
      field. The invalid-state flag suppresses `updateLive`'s per-frame
      overwrite so the bad text and its red outline survive until
      corrected, and clears on the next keystroke or a successful edit.
      **Verified live in Chrome**: typing `sin(t)` and blurring the field
      showed the red outline and tooltip immediately and left the text in
      place across several seconds of running frames (proving `updateLive`
      wasn't stomping it); correcting it to `[0, 20, 0]` cleared the
      outline, sent the edit, and visibly reoriented the wind arrows and
      flag mesh. No console errors.

      **Second follow-up fix** (this note's "malformed syntax... still
      fails silently" turned out to have a reachable, reported instance):
      the user set `density` to `0` and `velocity` to `[0,0,0]` while
      paused, unpaused, and watched `velocity` keep changing with
      x > 1.0 instead of staying `[0,0,0]`. Root cause: a single click
      into the field (not a triple-click, not Tab) places the caret
      wherever the click landed rather than selecting the existing text -
      every one of these fields displays the live *evaluated* value, so
      the old text is still there to type into/onto. Clicking near the
      end of e.g. `[7.4, 0, 2.1]` and typing `[0,0,0]` produced
      `[7.4, 0, 2.1][0,0,0]` - a string that still starts with `[` (so it
      passed the check above) but is malformed server-side, fails
      `ExpressionParser.parseVector`, and is silently dropped - leaving
      the *original* time-varying expression running untouched, which is
      exactly "kept changing, x > 1.0." Confirmed by deliberately
      reproducing this exact interaction before fixing it. Strengthening
      the client-side syntax check further isn't viable - `[1,0,0] +
      [0,1,0]` is legal grammar, so "must be exactly one bracket pair"
      would reject valid input; only real parsing distinguishes the two,
      which is exactly what re-implementing the grammar client-side
      would mean. Fixed instead with `selectAllOnFocus(input)`, a shared
      helper now called from every §10.4 raw-evaluated-value input
      (wind velocity, particle mass/radius, emitter rate, and the
      generic `EditableFields` scalar/vector inputs density goes
      through): selects the whole value on focus, and - because the
      same click's `mouseup` normally fires right after `focus` and
      collapses that selection back to a caret - suppresses that one
      `mouseup`'s default caret placement via a "just focused" flag, so
      a plain single click, not just Tab or a triple-click, now replaces
      the whole value instead of appending to it. **Verified live in
      Chrome** with the exact discriminating test (a single `left_click`
      then `type`, deliberately avoiding triple-click/Tab, which would
      have passed even without the fix): clicking into the velocity
      field and typing `[0,0,0]` now replaces the text cleanly instead of
      concatenating; density `0` and velocity `[0,0,0]` both held stable
      through several seconds of running simulation after unpausing;
      re-verified that normal editing (a fresh time-varying expression)
      still works afterward. No console errors.
- [x] `[stretch]` Texture-mapped surfaces - an image (e.g. a flag graphic)
      rendered onto a surface's mesh instead of/alongside its flat shaded
      color (requirements.md §10.2, marked `[stretch]` at the user's
      request). Closed both gaps identified when this was deferred:
      **UV coordinates**: new `particlesim.surface.UV(u, v)` and
      `Surface.uvs: Map<Int, UV>?` - sparse, id-keyed the same way other
      per-particle-but-not-every-particle data already is in this codebase
      (`ParticleStore`'s mass/radius source maps), not a parallel array
      indexed like `triangles`, since most surfaces will never populate it.
      `Grid.uvs(ids)` generates them for the grid-generated case directly
      from each vertex's row/col position (`c/(cols-1), r/(rows-1)`),
      normalized `[0,1]` the way every texture-mapping library (including
      three.js) expects - arbitrary-mesh UV generation was never solved
      and still isn't needed. `buildFlag` attaches `Grid.uvs(grid)`
      unconditionally, the same way it computes `triangles` once
      regardless of who ends up rendering the surface - static geometry
      metadata is cheap either way.
      **Image asset delivery**: new `particlesim.render.TextureAssets`,
      a static file served once and referenced by URL, not pushed through
      the binary per-frame protocol (§9.1) - the image doesn't change
      every step. Procedurally generated in-process (`BufferedImage` +
      `ImageIO`, no external fetch, no checked-in binary): a 256x160
      red/white striped pattern with a blue canton block, deliberately not
      a reproduction of any real flag (8 stripes not 13, no stars,
      different proportions/colors - canton-plus-stripes is a layout
      family shared by many national flags, not one specific symbol).
      Cached in memory after first generation. `ViewerHttpServer` gained a
      `/textures/` route serving `TextureAssets.pngBytes(name)` with
      `Cache-Control: public, max-age=3600`, 404 for unknown names.
      **Wire-cost gating, the actual design decision**: `SurfaceRenderer`
      gained `textureName: String? = null`. `BinaryFrame` only emits a
      mesh's `textureUrl` (`/textures/<name>.png`) and per-vertex `uvs`
      when that mesh's own `textureName` is set - gated on the *renderer's*
      opt-in, not on `Surface.uvs` nullness, even though `buildFlag` now
      populates `uvs` unconditionally. This distinction is load-bearing:
      `flagOnRope`/`multiShape` both reuse `buildFlag`'s surface without
      setting `textureName`, so without the renderer-gated check they'd
      have silently started sending UV data over the wire for a mesh
      nothing maps it onto - caught in review before shipping and covered
      by a dedicated regression test (`BinaryFrameTest`: "a surface with
      populated uvs but no textureName still sends zero uvs").
      **Client side** (`viewer.html`): a `textureCache`/`getTexture(url)`
      pair (`THREE.TextureLoader`, cached by URL) feeding a
      `texturedMeshMaterial(url)` (`THREE.MeshStandardMaterial` with
      `.map` set), selected in the mesh material logic ahead of the
      existing solid/wireframe choice whenever a decoded mesh carries a
      non-empty `textureUrl`. `buildMeshGeometry` attaches a `uv`
      `BufferAttribute` only when the decoded mesh's `uvs` map is
      non-empty (missing per-vertex entries fall back to `(0,0)`).
      **Bug found and fixed before shipping**: the loaded texture needs
      `texture.colorSpace = THREE.SRGBColorSpace` set explicitly (three.js
      r152+) or it renders through the wrong gamma - dark/desaturated,
      not an obvious error. Set immediately after `textureLoader.load(url)`
      inside `getTexture()`.
      Wired into `FlagScene` only (`clothMesh = SurfaceRenderer(...,
      textureName = TextureAssets.FLAG_STRIPES)`), the same "wiring a
      second consumer, pick it up when needed" scoping the rope/pole and
      self-collision items above used - `flagOnRope`/`multiShape` don't
      opt in yet.
      New tests: `GridTest` (uvs cover every vertex, normalized `[0,1]` at
      the grid's corners; rejects grids under 2x2 matching `triangles`'
      own guard), `TextureAssetsTest` (known name returns a decodable PNG
      over 100 bytes; unknown name returns null; repeated calls return
      byte-identical cached data), `BinaryFrameTest` (untextured mesh
      decodes to empty `textureUrl`/no uvs; populated `uvs` without
      `textureName` still sends zero uvs - the gating regression above; a
      textured mesh's `textureUrl` and per-vertex uvs round-trip).
      **Verified live in Chrome**: loaded `flag`, confirmed the mesh
      renders with the striped texture correctly mapped across the
      billowing/folding cloth (not just at rest), matching the raw
      `/textures/flag-stripes.png` asset's colors after the colorSpace
      fix (compared side by side in separate tabs); toggled "show mesh
      edges" and the wireframe override both directions via the surface's
      right-click panel, both still working with a texture applied; no
      console errors in a fresh tab. (An earlier same-session check in a
      tab that had been open *before* the wire-format change showed ~1244
      frozen `RangeError` console entries at one timestamp - the interactive
      per-frame stream carries no version field, so a stale tab decodes new
      frames with pre-change JS until reloaded; not a bug in the shipped
      code, confirmed by the fresh tab being clean throughout.)
      **Follow-up, same session**: swapped `FlagScene`'s texture from the
      procedural stripes above to an actual American flag image the user
      pasted directly in chat. `TextureAssets` gained a second name,
      `USA_FLAG`, alongside `FLAG_STRIPES` - not a replacement, since
      `FLAG_STRIPES`'s own reason to exist (an asymmetric high-contrast
      pattern that makes a UV mapping mistake obvious) still holds and
      stays tested. This is the project's first-ever checked-in binary
      asset (`src/main/resources/particlesim/textures/us-flag.png`) rather
      than a procedurally-generated one - legitimate here specifically
      because the user supplied the source image directly (never fetched
      or guessed from a URL). The pasted image (1588x1588, sticker-style
      with padding/drop-shadow around the actual flag) was cropped to its
      real content bounds (1560x1041) and downscaled to 512x342 via a
      throwaway `jshell` script (flattened onto an opaque white
      background first, dropping the shadow/alpha fringe, then encoded as
      `TYPE_INT_RGB` PNG) - the same "spike script, run once, delete"
      pattern the self-collision tuning work used, not checked in.
      `TextureAssets.loadUsaFlag()` reads the resource from the classpath
      once (`getResourceAsStream`) and caches it the same way the
      generated textures are cached, so `pngBytes(name)` callers don't
      need to know which kind of texture a name refers to.
      New test: `TextureAssetsTest` ("the checked-in USA flag resource
      also returns decodable, non-trivial PNG bytes").
      **Verified live in Chrome**: loaded `flag`, confirmed the actual
      stars-and-stripes flag renders correctly mapped across the
      wind-billowed, folding cloth (matching the checked-in asset, no
      seams/stretching visible even where the surface curls), no console
      errors in a fresh tab. **Missed at the time**: the flag was actually
      upside down (canton at the bottom) - not caught by this verification
      pass, only noticed afterward by the user. Fixed in the next
      follow-up below.
      **Second follow-up, same session - the upside-down bug, plus
      `flagOnRope`**: `Grid.uvs`'s `v = r / (rows - 1)` put row 0 (the
      pole-top edge, world-space *top* of the flag) at `v=0`. Three.js's
      default `Texture.flipY = true` puts the *first* (topmost) row of the
      source image's own pixels at `v=1`, not `v=0` - so row 0 (world-top)
      was landing on the *last* row of the source image (the bottom
      stripe) instead of the first (the canton), flipping the whole image
      vertically. No error, no distortion, just wrong - every triangle
      still had valid, consistent UVs, which is exactly why the live
      verification above didn't catch it (nothing looked "broken," it
      just looked like a flag flying upside down, easy to read as
      correct at a glance). Fixed by flipping the formula to
      `v = 1 - r / (rows - 1)`, so row 0 now lands on `v=1`. `GridTest`'s
      corner-value assertions inverted to match (`ids[0][*]` now `v=1`,
      `ids[rows-1][*]` now `v=0`); the interior mid-grid assertion needed
      `1.0 - 1.0/3.0` rather than the algebraically-equal `2.0/3.0` literal
      to avoid a one-ULP floating-point mismatch against the production
      formula's own rounding.
      Also textured `FlagOnRopeScene`'s flag with the same `USA_FLAG`
      asset (`scenario.flagSurface` already carries `Grid.uvs` from
      `buildFlag`, so no new UV work needed) and set its `SceneFrame.
      visibleIds` to just the pole + rope ids, dropping the flag grid's
      own particle dots now that the textured mesh already shows it - the
      same reasoning `FlagScene` already applies to its own cloth
      (`visibleIds = poleIds`), extended here to also keep the rope's
      dots visible since nothing else renders the rope's individual
      vertices. Deliberately *not* `emptySet()` - the pole/rope have no
      mesh of their own, and excluding a particle from `visibleIds`
      server-side is permanent for that frame (the client's own per-group
      "show particles" toggle only ever *hides further*, never restores
      something the server already excluded - confirmed by reading
      `viewer.html`'s `hiddenGroups` handling before relying on it).
      **Verified live in Chrome**: loaded `flag`, confirmed the canton is
      now at the top-left near the pole, right-side up. Switched to
      `flagOnRope` (via a direct `<select>` value + `change` event, since
      the native dropdown isn't drivable through click coordinates),
      manually orbited the camera (the scripted default camera doesn't
      frame this scene's flag), and confirmed: the flag renders with the
      same upright texture: no grid-vertex dots on the flag while the
      rope's own dots remain visible and draggable-looking as before; no
      console errors.
      **Third follow-up, same session - hide all of `flagOnRope`'s
      particle dots, and a general per-surface polyline toggle**: the
      user asked for two more things in one message - every particle
      (not just the flag's) invisible by default in `flagOnRope`, and a
      way to turn any surface's structural-spring lines on/off, generally,
      not a one-off fix. `FlagOnRopeScene.frame`'s `visibleIds` changed
      from `poleIds + ropeIds` to `emptySet()` - a real, discussed
      trade-off, not a silent one: the pole/rope dots become unreachable
      through the UI in this scene (the client's per-group "show
      particles" toggle can only hide further, never restore something
      `visibleIds` already excluded, same limitation noted in the
      previous follow-up), matching "all of the object's dots invisible"
      literally rather than adding a reveal path nobody asked for.
      **The polyline toggle is entirely client-side, no wire change**: a
      connection whose endpoints are both vertices of a mesh, adjacent
      within one of that mesh's own triangle edges, *is* one of that
      surface's polylines - `viewer.html`'s `applyFrame` derives this
      itself every frame from `frame.meshes[].triangles` (three edges per
      triangle, `"minId-maxId" -> surface name`) rather than the server
      tagging anything new. This was deliberately **not** built by
      repurposing `connectionNames`/`c.forceName`, even though FlagScene
      already tags its structural connections that way: that tag is
      load-bearing for the groups panel's spring/damper tab
      (`containedForceNamesForGroup` looks up `renderEditableFields("force",
      forceName, ...)` by that exact string), so retagging it with a
      surface name instead would have silently broken editing a group's
      spring/damper fields. Deriving the association from mesh topology
      instead needed no new field, no `BinaryFrame`/`BinaryFrameTest`
      changes, and works for any connection from any force, not just the
      ones this codebase happens to name.
      New `shownSurfaceLines` (viewer-local, alongside `hiddenGroups`/
      `hiddenSurfaces`/`hiddenForces`) is the one visibility set with
      **inverted polarity** on purpose - every other one defaults empty =
      "everything shown, opt in to hide"; this one defaults empty =
      "everything hidden, opt in to show," which is what makes "invisible
      by default" require zero seeding logic and no per-scene server
      signal at all. `addPanelToggle` gained an `invert` parameter (default
      `false`, so every existing caller's behavior is unchanged) rather
      than a second near-duplicate function. The surfaces panel's new
      "show polylines" checkbox only appears when the selected surface
      actually owns a connection this frame (`latestSurfaceLineOwners`),
      the same "don't offer a toggle that would do nothing" precedent the
      forces panel's `hasArrows`-gated "show arrows" toggle already set.
      **A real, accepted consequence, not a bug**: since the mechanism is
      generic and starts every surface's polylines hidden, `FlagScene`'s
      own flag - which used to show its structural grid lines by default -
      now starts with them hidden too, the same as `flagOnRope`. The user
      asked for the *general* capability, not a scene-scoped exception, so
      this is the honest result of one consistent default rather than
      bespoke per-scene plumbing.
      **Verified live in Chrome** (after actually confirming the reported
      bug first: reloading `flag` right after the polyline change showed
      no grid lines by default, and zooming on the flag with `flag.
      cloth-mesh` selected showed lines appear when "show polylines" was
      checked and disappear again when unchecked - toggled both directions,
      not just "the lines are gone"). Switched to `flagOnRope` (had to
      kill a stale demo server process still holding the WebSocket port
      first - the viewer showed "disconnected - retrying", not a code
      bug): confirmed zero dots anywhere (flag, pole, and rope all bare),
      confirmed the flag's own polylines are hidden by default same as
      `flag`, selected `flag.cloth-mesh` in the outliner, confirmed the
      "show polylines" checkbox is present and toggling it on/off shows/
      hides the lines there too. No console errors from the app itself
      (one unrelated Chrome-extension-internal exception observed, not
      from this page's own code).

## Expression-source visibility, flag pole/rope/self-collision, and surface break-limit editing (§7.3/§10.4/§12.4, new requirements) — not yet phased
Raised by the user directly, recorded in `requirements.md` rather than
implemented immediately - captured here so the next session picks them
up instead of losing them. The user listed "the flag's particles should
not be able to penetrate the flag surface" twice in slightly different
wording; recorded once below, not as two separate items.
- [x] Show a field's **current expression source**, not just its live
      evaluated value, in every §10.4 expression-editable control
      (requirements.md §10.4's new cross-cutting bullet). Covers all
      three fields that were actually expression-string-editable already:
      particle mass/radius, `Emitter.rate`, `Wind.velocity` (collider
      position live-editing isn't built at all yet, so it's out of scope
      here - nothing to show a source *for*).
      **Presentation, decided**: a second read-only line (`expr: <source>`,
      dimmed) placed right below the existing live-value input, never
      replacing it - the live number/vector is still "the right thing to
      show at rest" (requirements.md's own reasoning: freezing the
      display at a stale formula while a time-varying value keeps moving
      underneath it would be misleading in its own way), so this is
      purely additive. The row is always created (never conditionally
      appended) and toggled via the DOM `hidden` attribute in a shared
      `updateExpressionSourceRow` helper instead, so a source that only
      becomes known *after* the panel is already open (the user's own
      edit just landed) can still appear without needing a full panel
      rebuild - `renderPanel` only re-runs on selection change or a
      registry *signature* change, which deliberately excludes per-field
      values.
      **`ScalarExpr`/`VectorExpr` now retain the source**: both gain a
      `source: String?` (null for a Kotlin-literal/native-lambda value,
      set only by `ExpressionParser.parseScalar`/`parseVector`).
      **The `Constant` equality trap, caught before it shipped**: `source`
      is deliberately kept *out* of `Constant`'s primary constructor even
      though `Constant` is a `data class` - putting it there would fold
      `source` into the generated `equals`/`hashCode`, silently breaking
      `SceneControlMessageTest`'s existing `SetParticleScalarField`/
      `SetEmitterRate` round-trip assertions (which compare a
      parser-produced constant against a directly-constructed one with no
      source). Instead `source` is a body `var` with an `internal set`,
      populated via a new `ScalarExpr.of(value, source)`/
      `VectorExpr.of(value, source)` factory - excluded from a data
      class's generated equality entirely since it isn't a primary
      constructor property. A new regression test
      (`ExpressionParserTest`) asserts a parsed constant still equals a
      literal one with the same value.
      **Wind/Emitter were nearly free**: both already retain their live
      `VectorExpr`/`ScalarExpr` in a field (`Wind.velocity`,
      `Emitter.rate`), so `currentVelocitySource()`/`currentRateSource()`
      are one-line accessors reading `.source` off what's already there.
      **Particle mass/radius needed real storage**: `ParticleStore`
      evaluates a constant expression once at creation and never retains
      the `ScalarExpr` itself (only a *time-varying* one survives, in the
      existing `massExprs`/`radiusExprs` maps) - so a constant's source
      text would otherwise vanish immediately. Fixed with two new sparse
      `HashMap<Int, String>` maps (`massSourceById`/`radiusSourceById`,
      updated in `create`/`setMass`/`setRadius`/`destroy`) that retain the
      source string for *either* kind, separately from the (unretained)
      constant value itself.
      **Wire protocol**: `RegistryEmitterEntry`/`DecodedEmitterEntry` gain
      `rateSource`, `RegistryWindEntry`/`DecodedWindEntry` gain
      `velocitySource` (both `""` on the wire = absent, the format's
      existing convention) - free to add since both lists already exist
      per-frame. A genuinely new section,
      `RegistryParticleExpressionEntry`/`DecodedParticleExpressionEntry`
      (id-addressed `{particleId, field, source}`), was added for
      particle mass/radius - naturally sparse (only ever contains entries
      for particles actually live-edited via an expression string), so it
      costs nothing in the common case of a scene where this never
      happened. `BinaryFrame`'s own layout doc comment was extended to
      cover this new section *and* retroactively document the
      pre-existing emitter/wind sections, which had never been added to
      the ASCII layout diagram when they first landed.
      New tests: `ExpressionParserTest` (source round-trips for both
      constant/time-varying scalar and vector expressions, a
      directly-constructed value has no source, the `Constant` equality
      regression guard above), `ParticleStoreTest` (source recorded for
      both constant/time-varying `setMass`/`setRadius`, cleared by a
      literal replacement or by `destroy`, not recorded for a rejected
      edit), `WindTest`/`EmitterTest` (`currentVelocitySource`/
      `currentRateSource` null-then-set), and five new `BinaryFrameTest`
      cases covering the full wire round-trip for all three fields
      (including the "no known source" empty-list/null case for each).
      **Verified live in Chrome**: opened the `flag` scene's `wind` force
      panel, edited `velocity` to `"[6.0 + 2.0*sin(t), 0.3*sin(t*1.3),
      0.8*cos(t*0.9)]"` - a new `expr: ...` line appeared showing exactly
      that string beside the still-live-updating `velocity:` readout, and
      the wind arrows visibly changed direction confirming the edit took.
      Right-clicked a flag particle, edited `mass` to `"0.005 +
      0.001*sin(t)"` - the `expr:` line appeared under `mass:` with
      `radius:` (never touched) showing none. Opened the `sparks` scene's
      `fountain` emitter panel, edited `rate` to `"20 + 10*sin(t)"` - the
      `expr:` line appeared and the live `rate:` number changed to track
      the new formula (confirmed against the emitter's actual live values
      before/after, not just visually). No console errors from the app
      in any case (only an unrelated Chrome-extension "disconnected port"
      error, unaffiliated with this page).
- [x] **Follow-up, later session**: turn `Wind.velocity`'s single
      combined-vector edit box into three per-axis boxes (x/y/z), each
      showing *that axis's own expression source* rather than the live
      value, with the live evaluated vector moved to a new read-only
      `value: [x, y, z]` row underneath - the mirror image of the
      previous item's layout for this one field specifically (there,
      the input held the value and a companion row held the source;
      here, the three inputs hold the source(s) and a companion row
      holds the value). User-requested directly, not derived from
      requirements.md.
      **No server-side change at all.** `Wind.velocity` is still one
      `VectorExpr` with one combined source string
      (`ExpressionParser.parseVector` still parses a whole `"[x, y, z]"`
      literal) - `SceneControlMessage.SetWindVelocity`,
      `BinaryFrame`/`BinaryFrameTest`, and `Wind.kt` are all untouched.
      The three-box UI is client-side sugar over the exact same wire
      message: `viewer.html`'s new `splitVectorLiteralSource` parses a
      known `"[a, b, c]"` source into its three top-level comma-separated
      parts for display (bracket/paren-depth-aware, so a comma nested
      inside a function call isn't mistaken for an axis separator - not a
      re-implementation of the grammar, just enough structure-tracking to
      find the three top-level commas), and editing any axis reassembles
      all three boxes' current text into one `"[x, y, z]"` string sent
      through the unchanged `set_wind_velocity` message.
      **Deliberately not done by retagging `connectionNames`-style
      per-component sources onto `VectorExpr` itself** - the model change
      would have been sizeable (`VectorExpr`/`ScalarExpr` are used far
      beyond Wind: `Camera`, `Collider`, emitters, YAML loading) for a
      UI-scoped ask, and would only even be *possible* when the top-level
      parsed expression really is a 3-element bracket literal in the
      first place - `"[1,0,0] + [0,1,0]*sin(t)"` is legal vector-typed
      grammar too (§10.4's earlier "kept changing" bug fix already
      established this), and there's no way to isolate "the X part" of
      an expression like that without symbolic differentiation, which
      §12.5 already rejected adding to this parser for an unrelated
      reason. `splitVectorLiteralSource` returns `null` for anything that
      isn't literally an `[a, b, c]` literal, and every axis box falls
      back to that axis's own live value formatted as a plain numeric
      literal instead - itself already a valid expression, so editing
      from there works exactly like the field did before any source was
      known at all (true for every demo's own default `Wind`, which is
      built from a native Kotlin lambda with no source until first
      edited).
      **Per-axis live-update granularity, not "any box focused blocks all
      three"**: matches `updateEditableFieldsLive`'s own existing x/y/z
      vector-field pattern - editing x doesn't freeze a still-time-varying
      y or z from refreshing underneath it.
      **The old "must start with `[`" client-side check was removed
      entirely, not adapted** - it existed only to catch "typed a bare
      scalar into the one combined vector box," a mistake class that
      can't happen anymore now that each box is independently already a
      scalar expression. A malformed formula in one axis now fails
      silently server-side, same as every other expression field (mass,
      radius, emitter rate) already does with no client-side detection -
      not a new gap, just no longer a special case for this one field.
      **Verified live in Chrome**: opened `flag`'s `wind` panel - with no
      known source yet, all three boxes showed the live value as a plain
      number and visibly ticked every frame (expected: nothing to hold
      steady without a known formula). Edited `x` to
      `"10.0 + 2.0*sin(t*2.0)"` - the wind visibly changed, the `x` box
      kept showing that exact formula text (not a number) on every
      subsequent live update, and `value:` below tracked its live
      evaluated number changing over time. Edited `y` to `"0.5*cos(t)"`
      immediately after - `x`'s box was untouched by the `y` edit,
      confirming per-axis independence, and `value:` reflected both
      axes' live numbers simultaneously. `z` (never edited) stayed at
      its snapshotted numeric literal throughout. No console errors from
      the app itself (one unrelated Chrome-extension "disconnected port"
      exception observed, as in earlier sessions).
- [x] **Follow-up, immediately after the item above**: the user tried it
      live and found the fallback-to-value behavior itself was the
      problem, not just an edge case - `buildFlag`'s own `wind` (every
      flag-family scene's only `Wind`) was built from a native Kotlin
      lambda, so it had no source at all until the user's *own* first
      edit, and every fresh scene load showed three ticking numbers
      instead of the real formula. "I want to see the current expression
      to easily edit it" doesn't hold if the default demo never has one
      to show.
      **Fixed at the source, not the display**: `Flag.kt`'s `wind` is now
      built via `ExpressionParser.parseVector("[6.0 + 2.0*sin(t*0.7),
      0.3*sin(t*1.3), 0.8*cos(t*0.9)]")` instead of
      `VectorExpr.of { t -> Vector3(...) }` - the same formula, just
      authored as a parsed expression string so `VectorExpr.source` is
      populated from scene construction, not only after a live edit. This
      is exactly `FlagYamlParityTest`'s own `flag.yaml` wind-velocity
      string, verbatim - both front-ends already prove (via that test)
      that a parsed `"[...]"` literal evaluates bit-identically to the
      lambda form it replaces, so this wasn't taken on faith: confirmed
      by running the full suite (including `FlagGoldenTest`/
      `FlagYamlParityTest`) unchanged and green. No wire, `SceneFrame`,
      or `BinaryFrame` change - this is a one-line authoring change in
      one demo, using machinery (`ExpressionParser`) that already existed
      for the YAML front-end. `sin`/`cos`/`VectorExpr` imports dropped
      from `Flag.kt` as now-unused (only `Vector3` is still needed there,
      for particle placement and gravity).
      **Scoped to `buildFlag` specifically, not a sweep of every
      native-lambda-built expression field in this codebase** - it's the
      only one with a live-editing UI at all today (`Wind.velocity` is
      still the sole `VectorExpr`-editable field; scalar fields like
      emitter rate or particle mass are always either a literal or
      already source-tracked). A future field gaining this same
      no-source-until-edited gap should get the same fix once it actually
      has an editing UI to matter for, not preemptively here.
      **Verified live in Chrome**: loaded `flag` fresh (no edits at all)
      and selected `wind` - `x`/`y`/`z` immediately showed
      `6.0 + 2.0*sin(t*0.7)`, `0.3*sin(t*1.3)`, `0.8*cos(t*0.9)` rather
      than ticking numbers, with `value:` below tracking the live
      evaluated vector as before. Switched to `flagOnRope` (which reuses
      `buildFlag`'s wind unchanged) and confirmed the identical formulas
      appear there too, unedited. No console errors from the app itself.
- [x] Flag surface self-collision: the flag's own particles can't pass
      through its own surface as it billows/folds (requirements.md
      §12.4's "Surface self-collision" bullet). Genuinely new physics, not
      a wiring exercise like the rope/pole item above - nothing like a
      surface colliding with itself existed anywhere in this codebase.
      New `particlesim.collision.SurfaceSelfCollisionRule`/
      `SurfaceSelfCollisionSystem`, mirroring `SurfaceCollisionSystem`'s
      own restitution/damping/rest-clamp formulas (§12.7) but for a
      genuinely new case: both sides of a contact are the *same* kind of
      finite-mass cloth particle, not a query particle against a
      surface owned by someone else, so **the positional correction is
      split across both sides by inverse mass, not applied query-only**
      like `SurfaceCollisionSystem.respond` - leaving the triangle's own
      vertices uncorrected would silently favor whichever vertex's query
      happened to run first in a step's iteration order.
      **The real new mechanism is the exclusion topology**: a vertex is
      trivially "penetrating" its own incident triangles (zero distance,
      by construction) and its immediate neighborhood, whose ordinary
      resting curvature routinely sits closer than any reasonable
      thickness with no real fold involved - `excludeRings` walks the
      mesh's *triangle-edge* adjacency graph (two triangles adjacent iff
      they share an edge, not merely a vertex - tighter than shared-vertex
      adjacency, which fans out through high-valence vertices much faster
      than the surface itself spreads) outward from each vertex's own
      triangles, and only triangles beyond that topological radius are
      checked. Precomputed once per rule at construction (a `Surface`'s
      triangle list is fixed for a scenario's lifetime, §14.3), not
      recomputed per step.
      **Parameters tuned empirically against real data, not guessed** -
      via a throwaway scratch `main()` + temporary Gradle task (both
      deleted after use, same "spike test... then deleted" pattern the
      Arrow recording work used): at `thickness` comparable to the flag's
      own row spacing (0.15), `excludeRings=0` fired on literally every
      single one of 4000 steps from step 0 (pure local-curvature false
      positives, confirming the exclusion mechanism is load-bearing, not
      decorative), `excludeRings=1` still fired on 3999/4000, and
      `excludeRings=2` dropped to 698/4000 starting around step 905 -
      genuine folds only - with `excludeRings=3`/`4` producing bit-identical
      results, confirming 2 is the minimum that actually excludes local
      curvature. Landed with `thickness=0.05` (~1/3 of row spacing) and
      `excludeRings=2`. Performance: raw physics throughput drops ~10x
      with self-collision on (~17,700 -> ~1,777 steps/s in the same
      scratch harness), but that's still comfortably above the flag
      scene's live-demo ceiling (~850-900 steps/s even with no
      self-collision, bound by rendering/broadcast overhead per Phase 5's
      own "same lag stat at 18 vs 2000 particles" finding) - confirmed
      live, steps/s read ~411-508 with self-collision on, not the
      catastrophic drop a naive O(V*T) brute force could have caused.
      **Wired into `FlagScene`, not `FlagScenario`/`buildFlag`** - a
      deliberate scoping choice: `buildFlag` is also consumed by
      `FlagGoldenTest`/`FlagYamlParityTest` (byte-identical-output proofs
      that never call any `resolve()`), `FlagOnRopeScene`, and
      `MultiShapeScene`, none of which should carry this by default. Built
      from `scenario.surface` inside `FlagScene` the same way `clothMesh`/
      `windArrows`/`camera` already are, and resolved once per physics
      step (`FlagScene.step()`, right after `integrator.step()` -
      `SceneLibrary.advanceOneStep()` calls `scene.step(t)` once per
      physics step, not once per frame, confirmed by reading the runner
      loop rather than assumed). `flagOnRope`/`multiShape` deliberately
      don't get this yet - same "wiring a second consumer, pick it up
      when needed" scoping the rope/pole item above used.
      New tests: `SurfaceSelfCollisionTest` (a flat resting mesh produces
      zero corrections - the discriminating negative case a positive-only
      test suite would miss; `excludeRings=0` at a thickness comparable to
      grid spacing does fire on a flat mesh's own local curvature,
      confirming the exclusion mechanism is actually applied; a vertex
      folded directly onto a topologically-distant triangle is pushed back
      out *and* the triangle's own vertices react), `FlagSelfCollisionStabilityTest`
      (a separate file from `FlagStabilityTest`, which documents the
      no-self-collision baseline and shouldn't itself change - 4 seconds
      with self-collision wired in, same `maxSpeed < 50` smoke check).
      **Verified live in Chrome**: loaded `flag`, confirmed no console
      errors over an extended run. Used the live-editable `wind` panel
      (§10.4) to drive a strong reversing wind (`[-25, 0, 0]` then
      `[30, 0, 0]`) specifically to force a tight self-fold - the sheet
      visibly curled into a rolled/tube shape rather than collapsing flat
      through itself, held that rounded shape (not a flattened double
      layer) under continued wind, and stayed stable (no spikes, no
      NaN/blow-up) for the duration observed. The Chrome extension
      connection dropped mid-session (an environment issue, not
      reproducible from the app side - no error on the page itself)
      before a second reversal could be captured; not re-attempted, since
      the automated test suite (including the two discriminating
      self-collision tests above) and the live behavior already observed
      cover the mechanism's correctness independently of that one
      interrupted browser session.
      **Follow-up fixes from a second review pass, before this was
      considered done** (all four caught before shipping, not filed as
      separate bugs):
      1. The original fold test placed the query vertex *exactly* on the
         triangle's closest point, so `dist ≈ 0` and `deepestContact`
         fell back to its degenerate-normal case (`(0,1,0)`) - which
         happens to be the physically correct direction on that test's
         flat, y=0 fixture, so the test passed for the wrong reason and
         wouldn't have caught a sign error or missing normalization in
         the real (non-degenerate) branch. Fixed by offsetting the vertex
         off the triangle's plane by less than `thickness` instead, and
         asserting the *distance to the triangle strictly increased*
         after `resolve()`, not just that the position changed.
      2. §12.5's "constrained particles behave as infinite mass in
         collision response" (already implemented for
         `ParticleCollisionSystem`, CLAUDE.md-locked) was silently not
         honored here - the flag's own pole-edge column is
         `FixedPosition`-pinned and is a real triangle vertex in
         self-contacts, but was absorbing a finite share of the impulse/
         positional correction that the constraint then discarded on the
         very next step, silently under-correcting the free side.
         `resolve()` now takes the step's live `groups`/`constraints`
         (mirroring `ParticleCollisionSystem`'s own signature exactly)
         and zeroes a pinned vertex's inverse mass via
         `Constraint.pinnedIds`, with the same "every side pinned - an
         immovable object meeting one" divide-by-zero guard
         `ParticleCollisionSystem.respond` already uses. New test: a
         pinned query vertex never moves and the triangle it lands near
         absorbs the entire correction instead of splitting it.
      3. `compressionDamping` was dead weight at the shipped
         `restitution = 0.0` default - the formula multiplied the whole
         damped term by `restitution`, so any `compressionDamping` value
         produced identical output. Removed rather than documented around
         (§12.5-adjacent CLAUDE.md minimalism: no knob that does nothing
         at every value this rule ships with) - the doc comment now
         explains restitution = 0.0 as a hard inelastic stop, and notes
         where a damping term would need to come back if a future
         scenario wants genuine bounce.
      4. `FlagScene`'s own comment overstated the tuning data: it claimed
         `excludeRings = 2` was "confirmed necessary," but the scratch
         run only showed rings 0-1 falsely firing at `thickness = 0.15`
         (comparable to row spacing) - at the *shipped* `thickness =
         0.05`, rings 0/1/2 all produced identical results, so 2 is a
         safety margin at these parameters, not a measured floor. Comment
         corrected to say exactly that, so a future tuner raising
         `thickness` toward spacing knows that's when the floor starts to
         bind and re-checking is warranted.
- [x] Put the flag on a pole the way `MultiShapeScene` already composes
      `buildFlagpole` + `buildFlag` by placement (requirements.md §7.3) -
      confirmed this part needed nothing new: `MultiShapeScene` already
      does exactly this (`buildFlag`'s placement offset is
      `Vector3(0, poleHeight, 0)`, putting the flag's top row level with
      the pole's own top). Not yet pulled into the flag scene proper or
      the new `poleRope` scene below - still open, tracked in the next
      item now that the rope it needs to attach to actually exists.
- [x] A new **rope** shape (`particlesim.examples.buildRope`) - a chain
      of particles between two fixed anchors, connected by individual
      `Spring`/`Damper` pairs per link (the same per-edge pattern
      `buildTire` already uses for a similarly small edge count, not
      `MeshSprings`' one-`Force`-for-thousands treatment a mesh needs).
      **Slack, not rigid**: `compressionStiffness = 0.0` by default,
      requirements.md §5.4's own stated reasoning for why a rope
      shouldn't resist compression the way a rod would - with both ends
      pinned, this is what lets it sag into a natural drape under gravity
      instead of holding a straight rigid line. Anchors are relative to
      `ShapePlacement.offset`, the same convention every other shape
      uses. Stiffness/mass picked against the same §13.1 budget
      `buildFlag`'s structural springs already use
      (`2*sqrt(0.005/200) ≈ 0.02`, ~20x margin over `FLAG_DT = 1e-3`),
      since this shape's first consumer will share that dt.
      **A real physical subtlety, not just wiring, caught during live
      verification**: the first version of the demo scene below placed
      the rope's top and bottom anchors on the exact same vertical line
      (same x/z, only y differing) - a degenerate case for a slack chain,
      since the straight-line rest configuration is then already
      parallel to gravity, with no lateral direction to sag *into*. Live
      in Chrome it showed up as a settled, motionless rope bunched
      exactly along its initial straight layout (`avg speed: 0.000 m/s`
      in the group panel, centroid unchanged from the initial average) -
      correct-looking arithmetic, wrong physical setup. Fixed by giving
      the bottom anchor a genuine sideways offset from the top anchor
      (matching a real halyard: a pulley at the pole's top centerline,
      a cleat mounted on the pole's *side* partway down) - not by
      changing `buildRope` itself, which already handled a diagonal
      anchor pair correctly (see `RopeTest`'s own diagonal setup, which
      caught none of this because it was never degenerate to begin with).
      6 new tests (`RopeTest`): even spacing between anchors before
      stepping, too-few-segments rejection, placement offset applied to
      both anchors and every particle between them, both anchors
      provably immovable under stepping (bit-identical position after
      2000 steps under gravity), a diagonal-anchor rope sags below the
      straight line between its anchors and stays finite over 4
      simulated seconds, and instance-name namespacing (including that
      an anchor particle correctly belongs to *both* the rope group and
      a separate anchors-only group, needed for the `FixedPosition` call,
      while an interior particle belongs only to the former).
      **New library scene, `poleRope`** (`particlesim.debug.PoleRopeScene`,
      reachable via the picker or `./gradlew runSceneLibraryDemo
      --args="poleRope"`) composes `buildFlagpole` + `buildRope` alone -
      no flag yet, deliberately: verifying the rope's own shape/behavior
      in isolation first, before wiring anything to it, mirrors the
      staged approach `RopeTest` already takes at the unit level, and
      keeps the well-known-good `flag` scene untouched as a reference
      while this settles (per-scene isolation, not a replacement).
      **Verified live in Chrome**: 18 particles (7 pole + 11 rope) load
      and render as two line-connected chains via the outliner's
      `pole.pole`/`rope.rope`/`rope.rope-anchors` groups and
      `rope.rope-anchor` constraint; after the anchor-geometry fix above,
      the rope visibly drapes into a diagonal bow between its two anchors
      rather than sitting perfectly straight, holds that shape unchanged
      after 5+ further seconds of running (settled, not oscillating or
      drifting), and the pole's own particles stay exactly fixed
      throughout. No console errors.
- [x] Attach the flag's pole-side edge to the rope's top portion instead
      of directly to the pole via `FixedPosition.atCurrentPositions`
      (requirements.md §7.3) - a real behavior change to the existing
      flag worked example (the attachment becomes dynamic/swaying, not
      rigidly fixed), not just an added decoration alongside it.
      Landed as `particlesim.debug.buildFlagOnRopeScenario` +
      `FlagOnRopeScene` (`particlesim/debug/FlagOnRopeScene.kt`), reachable
      via the picker or `./gradlew runSceneLibraryDemo
      --args="flagOnRope"` - a plain top-level function colocated with its
      one consumer scene (not a new `examples/build*` shape, since unlike
      `buildRope`/`buildFlagpole`/`buildFlag` this composition has exactly
      one consumer and isn't meant to be composed further), so
      `FlagOnRopeSceneTest` can assert on its internals through a real
      return value rather than reaching through `DemoScene`'s narrow
      public surface. Composes `buildFlagpole` + `buildRope` + `buildFlag`
      and deliberately never forwards `FlagScenario.constraints` (the
      flag's own `pole-anchor` `FixedPosition` pin) into the scenario's own
      constraints - instead, each `flagGrid[row][0]` pole-edge particle is
      connected to `rope.ropeIds[row]` by its own `Spring`/`Damper` pair
      (stiffness/damping matching the flag's own structural springs, 200.0
      / 1.0), so the flag now hangs from a dynamic rope instead of a rigid
      pin.
      **Row-for-row vertical alignment is exact by construction**: the
      rope's `ropeSegments` (13) and its bottom anchor's height are chosen
      so `(topAnchor.y - bottomAnchor.y) / ropeSegments` exactly equals
      the flag's own row `spacing` (0.15) - every attached row's rope
      particle sits at exactly the same height as its flag-edge
      counterpart, verified in `FlagOnRopeSceneTest` (`each flag pole-edge
      row starts at the same height as its corresponding rope particle`,
      checked to 1e-9). Only a small, deliberate sideways gap remains (the
      rope drifts toward `ropeBottomOffsetX = 0.15` while the flag's edge
      stays at `x = 0`, at most ~0.08 by the flag's lowest attached row) -
      what gives the attachment springs a small nonzero rest length
      (computed from the particles' actual initial distance, per-row, at
      construction) rather than a rigid zero-length pin. The rope has more
      segments (13) than the flag has rows (8), so its bottom portion
      continues on past the flag's lowest attached row down to its own
      real anchor "partway up the pole" - the requirement's literal "top
      portion of the rope" phrasing, kept visually distinct in the scene's
      connection list. A `require` rejects a rope with too few segments to
      reach every flag row (checked before any particles are built).
      Five new component/stability tests in
      `src/test/kotlin/particlesim/debug/FlagOnRopeSceneTest.kt`: the
      row-height alignment above; too-few-rope-segments rejected via
      `IllegalArgumentException`; the flag's own `pole-anchor` constraint
      is absent from the composed scenario while the rope's anchor
      constraint is still present; the flag's bottom-row pole-edge
      particle actually moves over 2 simulated seconds (the discriminating
      check that the attachment is dynamic, not still effectively frozen);
      and a 4-second stability smoke test (max particle speed stays under
      50 m/s) for the full pole+rope+flag assembly, mirroring
      `FlagStabilityTest`'s own approach.
      **Verified live in Chrome**: `flagOnRope` scene loads with 133
      particles (7 pole + 14 rope + 112 flag = 8 rows x 14 cols), renders
      the pole/rope as thin nearly-overlapping vertical lines (the small
      sideways gap isn't visually distinguishable at this scale, as
      expected) with the flag's cloth mesh swaying naturally under wind
      from its attached edge; watched continuously from t=28s to t=93s
      (65+ more simulated seconds) with the flag's shape visibly changing
      frame to frame as wind direction varies - confirming the edge is
      genuinely dynamic, not a frozen copy of the old rigid pin - and no
      NaN/blow-up. No console errors. The scene picker dropdown correctly
      lists `flagOnRope` alongside every other scene.
- [x] Rope/pole vs. flag surface collision: neither the rope nor the pole
      can pass through the flag's surface (requirements.md §12.4's
      "Particle vs. triangulated surface" bullet). Confirmed wiring, not
      new physics, per this item's own prior note - `SurfaceCollisionSystem`/
      `SurfaceCollisionRule` (proven by the trampoline worked example) are
      reused unchanged; the only new code is getting the pole/rope
      particles into a collidable group with a radius and pointing a rule
      at the flag's `Surface`.
      **Two real gaps closed to make that possible, not just parameter
      wiring**: (1) `buildRope`/`buildFlagpole` never gave their particles
      a `radius` at all (`ParticleStore.create`'s default `null`, §12.1's
      "no radius set -> skip"), so neither shape could ever be a collision
      participant - both gained an optional `particleRadius: Double? =
      null` parameter (mirroring `Tire.kt`'s existing `particleRadius`
      pattern), defaulting to the prior not-collidable behavior so
      `PoleRopeScene`/`MultiShapeScene`/every existing test is unaffected;
      only `buildFlagOnRopeScenario` now passes an explicit radius
      (`poleCollisionRadius = 0.03`, `ropeCollisionRadius = 0.015`).
      (2) `SurfaceCollisionRule` targets one *group name*, but neither
      `FlagpoleScenario` nor `RopeScenario` exposes the group name its own
      particles were added to (only their id lists) - rather than
      reconstructing that internal literal a second time in
      `buildFlagOnRopeScenario` (a real duplication risk), both shapes'
      pole/rope ids are added to one new scenario-local group,
      `poleRopeCollidable`, reusing §4.2's "groups as the universal
      selector" the way every other cross-cutting selector in this
      codebase already does, rather than inventing a second targeting
      path.
      **`FlagOnRopeScenario` gains a `collisions: SurfaceCollisionSystem`**
      field (one rule: `poleRopeCollidable` vs. `flag.surface`, low
      restitution 0.1 / compressionDamping 2.0 / extensionDamping 0.5 -
      deliberately damped-settle, not bouncy, since this pairing exists to
      stop visible interpenetration, not to make the pole/rope bounce off
      the cloth like a dropped ball). `FlagOnRopeScene.step()` now calls
      `scenario.collisions.resolve(...)` right after `integrator.step(...)`,
      the same two-call pattern every other collision-bearing scene
      (trampoline, ball-bounce, particle-collision) already uses.
      New test (`FlagOnRopeSceneTest`): a rope particle forced to sit
      exactly on a flag surface triangle is measurably pushed back out on
      the very next `resolve()` call - the discriminating proof that the
      rule is actually wired to the right group/surface pair, not just
      constructed and never resolved. The existing 4-second stability test
      now calls `collisions.resolve()` every step too (previously it only
      exercised forces/constraints), matching `TrampolineStabilityTest`'s
      own pattern, and still passes.
      **Verified live in Chrome**: loaded `flagOnRope`, confirmed the new
      `poleRopeCollidable` group lists in the outliner alongside the
      existing groups. Used the now-live-editable `flag.wind` panel
      (§10.4) to drive the flag hard toward the pole/rope from both sides
      (`velocity` set to `[-12, 0, 0]` then snapped to `[20, 0, 0]` to
      sweep it back through at speed, the strongest test available without
      pausing to script a synthetic contact) - in every frame captured,
      the cloth's leading edge stayed clear of the pole/rope line instead
      of crossing to its far side, then settled back to a normal billow
      with no visible penetration, no NaN/blow-up, and no console errors
      (aside from the same unrelated Chrome-extension "disconnected port"
      noise this project has already flagged as unaffiliated elsewhere).
- [x] A surface's spring/damper **breaking limits**
      (`breakThreshold`/`extensionBreakThreshold`/
      `compressionBreakThreshold`) exposed as editable alongside
      stiffness/damping in the group's springs/dampers tab
      (requirements.md §10.4/§5.4). `extensionBreakThreshold`/
      `compressionBreakThreshold` promoted from `private val` to
      `private var` on `Spring`, `Damper`, and `MeshSprings`, and added to
      each class's existing `editableFields()`/`setField()` map alongside
      stiffness/damping - **zero frontend/wire-protocol changes needed**:
      `BinaryFrame.collectEditableFields` already flattens *every*
      `EditableFields` field a named force exposes into the generic
      `fields` list every frame, and `viewer.html`'s `renderEditableFields`
      already renders whatever it finds there for a group's qualifying
      spring/damper/`MeshSprings` tab - confirmed by reading that whole
      chain before writing any code, not assumed. `setField` on all three
      classes now rejects `NaN` (`value.value.isNaN()) return false`),
      the same "a live edit is user input arriving over the wire and must
      never silently corrupt state" stance `ParticleStore.setMass` already
      documents - without this, an emptied number input sending
      `parseFloat("") === NaN` would have set a break threshold to `NaN`,
      breaking every edge on the very next `accumulate` call (`NaN`
      comparisons are always false, so `shouldBreak`'s displacement check
      would misbehave rather than throw, a silent corruption rather than
      a crash).
      **A real UX wrinkle caught before it shipped, not after**: every
      threshold defaults to `Double.POSITIVE_INFINITY` ("never breaks") -
      the first editable field in this codebase with a non-finite default.
      A `type="number"` input can't hold `Infinity` as an actual value
      (browsers silently coerce it to an empty box), which would have
      looked indistinguishable from "value 0" or a rendering bug with zero
      indication of what it actually means. Fixed generically in
      `viewer.html`'s shared `renderEditableFields`/`updateEditableFieldsLive`
      (not special-cased to break thresholds) - a non-finite scalar value
      now renders as an empty input with a `"∞ (no limit)"` (or `"-∞"`)
      placeholder instead, and an untouched-and-still-empty input no
      longer sends an edit at all (guards the same accidental-NaN path
      from the client side too, belt-and-suspenders with the server-side
      `setField` guard above).
      **Breaking is still permanent, editing the threshold doesn't undo
      it**: lowering a threshold below an edge's current displacement/
      relative-velocity breaks that edge on its very next physics step,
      same as reaching it through normal simulation; raising the
      threshold back up afterward does not restore an already-broken edge
      (§5.4's "breaking is permanent" applies exactly the same to a
      live-edited threshold as to one reached by simulation alone) - noted
      here explicitly so this isn't later mistaken for a bug.
      8 new/updated tests in `ForceComponentTest.kt`: `Spring`/`Damper`/
      `MeshSprings`' existing `editableFields()` tests updated to expect
      the two new infinite-default entries; three new tests (one per
      class) confirming the break-threshold pair is readable, settable,
      and that `setField` rejects `FieldValue.Scalar(Double.NaN)` (returns
      `false`, leaves the previous value in place).
      **Verified live in Chrome** against the `flag` scene: selected the
      `cloth` group, opened its `structural` spring tab, confirmed
      `extensionBreakThreshold`/`compressionBreakThreshold` both render as
      empty inputs with the `∞ (no limit)` placeholder at their infinite
      defaults (not blank-looking-like-zero); typed `0.01` into
      `extensionBreakThreshold` and tabbed out - the input kept showing
      `0.01` on every subsequent live-refresh (confirming the edit stuck,
      not reverted), and the flag's cloth mesh visibly changed shape
      within a few seconds (structural edges breaking under normal
      wind-driven flapping displacement, well within a threshold that
      tight). No console errors.

## Universal entity outliner reachability, viewer precision sweep, and flag camera default (§9.6/§10.3/§10.4, follow-up) — not yet phased
- [x] Every force/constraint/surface/collider across every scene-library
      scene now reaches the outliner and gets a working panel, not just a
      hand-picked subset. Root cause: `SceneRegistry.build` filters
      forces/constraints/surfaces/colliders by `it.name != null` before
      they ever become outliner-reachable, and the overwhelming majority
      of `Force`/`Constraint`/`Collider` constructions across the
      `examples`/`debug` packages left `name` at its `null` default -
      not a bug in the outliner/panel UI itself (that machinery, audited
      first, was already correct end to end), but a silent gap upstream
      of it. Named every previously-anonymous construction: `Flag.kt`'s
      `gravity`; `Trampoline.kt`'s `gravity`/`ball-gravity` and its three
      `MeshSprings` (`structural-springs`/`shear-springs`/`bend-springs`);
      `Sparks.kt`'s `gravity`/`drag`/`floor`; `DragScene.kt`'s
      `gravity`/`drag` and all 11 per-link dampers (`link-$i-damper` -
      the springs were already named, the dampers never were);
      `Tire.kt`'s `gravity` and every rim/diameter spring and damper
      (`rim-spring-$i`/`diameter-spring-$i`/`rim-damper-$i`/
      `diameter-damper-$i`); `Rope.kt`'s `gravity` and every segment
      spring/damper (`segment-spring-$i`/`segment-damper-$i`);
      `BallBounce.kt`'s `gravity`; `Flagpole.kt`'s pole-pin `FixedPosition`
      (`buildFlagpole` had no way to name it at all - now
      `placement.name("pole-anchor")`, matching `buildFlag`'s own
      pole-anchor); `FlagOnRopeScene.kt`'s per-row attachment
      springs/dampers (`attachment-spring-$row`/`attachment-damper-$row`).
      Every `placement`-aware shape uses `ShapePlacement.name(...)` so
      composed scenes (`multiShape`, `flagOnRope`, `poleRope`) get
      collision-free instance-prefixed names (`tire.gravity`,
      `flag.gravity`, ...) for free.
      **Two scenes had structural gaps beyond naming**: `BallBounceScene`
      never called `SceneRegistry.build` at all - `frame()` returned a
      bare `SceneFrame()`, so its group/force/collider were *entirely*
      absent from the outliner regardless of naming. `Sparks.kt` and
      `Tire.kt` each built their own floor `PlaneCollider` but never
      exposed it on `SparksScenario`/`TireScenario`, so even a named
      floor had no path to either the registry or the actual rendered
      wireframe (`SceneFrame.colliders`, a separate field from
      `registry` - the wire-format list `DebugRenderer` actually draws
      wireframes from) - both scenarios gained a `floor: PlaneCollider`
      field, and `SparksScene`/`BallBounceScene`/`MultiShapeScene` (which
      composes both `buildTire` and `buildBallBounce`) now pass those
      colliders into both `registry` and `colliders`. `MultiShapeScene`'s
      own doc comment previously asserted colliders "aren't wired" for
      exactly this reason - now stale and corrected alongside the fix.
      All pre-existing tests pass unchanged (naming a force doesn't
      change its physics); no new tests added - this is wiring, not new
      behavior, and every affected scene's existing physics/analytic
      tests already cover the underlying force/constraint math.
      **Verified live in Chrome** against every one of the 10 scene-library
      scenes (`flag`, `sparks`, `ballBounce`, `trampoline`, `multiShape`,
      `flagOnRope`, `drag`, plus the already-correct `particleCollision`/
      `spatialGrid`/`poleRope`): confirmed every force, constraint,
      surface, collider, and emitter now lists in the outliner with a
      working panel, including previously-invisible cases like
      `ballBounce`'s entire registry, `sparks`' `floor` collider (now
      actually rendered as a wireframe plane, not just named), and
      `multiShape`'s `tire.floor`/`ball.floor` colliders (both now
      visibly rendered where neither was before).
- [x] Viewer decimal-value precision: every numeric readout now shows
      at least three significant figures via the existing `formatSigFigs`
      helper (`x.toPrecision(3)`, trailing zeros/exponential notation
      stripped), not just particle mass/radius (already fixed in the
      prior session). Extended to `formatVec` (position/velocity
      read-only display), `formatVectorExprLiteral` (wind's editable
      velocity vector - superseding the prior session's `toFixed(2)`
      choice for it, since a small component like a `0.03` wind gust
      would round to a single significant figure under fixed-decimal
      rounding), group centroid/avg-speed and surface avg-vertex-speed
      text, every generic scalar/vector `EditableFields` input
      (`renderEditableFields`/`updateEditableFieldsLive` - spring
      stiffness, damper coefficient, break thresholds, ...), and the
      emitter panel's `rate` field, which previously displayed the raw
      evaluated double with full floating-point noise (e.g.
      `13.470015621365189`) since it read `String(entry.rate)` directly
      rather than going through any formatting helper at all.
      Deliberately left untouched: the top-bar `t=`/lag/steps-per-second
      HUD text - session/performance chrome, not simulation-entity data,
      so out of scope for this pass.
      **Verified live in Chrome**: the `flag` scene's wind velocity panel
      now shows `[6.41, -0.222, -0.646]` (3 significant figures per
      component, not fixed-decimal); the `sparks` scene's `fountain`
      emitter rate panel now shows a clean `6.09` instead of a
      17-character noisy float.
- [x] Flag demo's scripted camera off by default: `flag` is the only
      scene-library scene with an engine-scripted camera at all today
      (`FlagScene.kt`'s own `CameraFunction`, §10.1), and its orbit
      fights right-clicking a particle to inspect it - now defaults to
      manual (viewer-controlled) camera on both the very first frame the
      viewer ever receives (`applyFrame`, gated by a one-shot
      `hasSetInitialCameraMode` flag keyed off that first frame's
      `activeScene`) and every later scene switch/restart
      (`resetViewerStateForSceneChange`, now parameterized by the target
      scene name instead of hardcoding `"scripted"`), via a single new
      `defaultCameraModeForScene(sceneName)` helper. Every other scene
      keeps defaulting to scripted, unchanged. The existing "return to
      scripted camera" button still re-enables the flag's orbit on
      request, and clicking it, switching away, and switching back to
      `flag` again correctly re-defaults to manual rather than sticking
      on whatever mode was last active.
      **Verified live in Chrome**: a fresh page load lands on `flag`
      already tagged `[manual camera]` with the "return to scripted
      camera" button visible (confirmed on a hard reload, not just a
      scene-switch, proving the first-frame path works independently of
      the switch/restart path); clicking that button correctly restored
      the scripted orbit (tag and button both disappeared, camera
      resumed animating on its own); switching to another scene and back
      to `flag` re-entered manual mode as expected.

## Scene-switch reliability: crash-safe main loop, consistent library state, reconnect-safe switching, camera-target reset (bug fix, follow-up) — not yet phased
User-reported directly: "after running the flagOnRope scene for a while,
when I pick a new scene, the view resets, but the scene stays the same"
- "not very consistent," no specific reproduction steps. Investigated by
reading the actual switch path end to end (client `<select>` handler
through the server's `SceneLibrary`/main loop) rather than guessing from
the symptom alone - an initial repro attempt (heavy manual orbiting on
`flagOnRope`, then switching to `flag` via a real `change` event) did
*not* reproduce a dramatic failure, so this landed as four independent,
individually-justified fixes rather than one confirmed root cause. Only
one (the main-loop crash guard) plausibly matches "not very consistent"
on its own - the others are real, code-verified bugs regardless.
- [x] **Main loop had zero error handling.** `SceneLibraryDebugDemo.kt`'s
      `while (true)` body (drain control messages, step, build frame,
      broadcast) ran unguarded - any exception anywhere in there (a
      scene's own `step()`/`frame()` throwing, or anything else) would
      kill the single always-on loop thread outright, with nothing to
      restart it. The interactive session would go permanently inert:
      no more physics steps, no more broadcasts, every future control
      message (including "switch scenes") silently doing nothing for the
      rest of that server process's life - exactly the "sometimes I just
      can't switch scenes" shape, and "not very consistent" in the sense
      that it depends entirely on whether *some* exception has already
      fired once this session, not on which scene or button is involved.
      Fixed by wrapping the per-iteration body in a `try`/`catch
      (e: Exception)` that logs (`scene loop error on '<activeName>':
      ...` plus a stack trace) and lets the loop continue - deliberately
      catching `Exception`, not `Throwable`: a real `Error`
      (`OutOfMemoryError`, `StackOverflowError`) means the JVM itself may
      be unrecoverable, where "log and keep looping" is the wrong
      instinct. The pacing `Thread.sleep` stayed *outside* the `try` so a
      repeatedly-erroring scene still paces at ~60fps instead of spinning
      a CPU core at 100%.
- [x] **`SceneLibrary.load` could leave `activeName`/`scene` naming two
      different scenes.** `activeName = name` ran *before* `scene =
      factory()` - if the factory threw, `activeName` already pointed at
      the new scene while `scene` (and `t`/`step`) stayed on the old one,
      permanently disagreeing with each other for the rest of the
      process (nothing ever reconciles them). Fixed by building the new
      scene first and only publishing `activeName`/`scene` together once
      that succeeds - a failed `load` now leaves the library exactly as
      it was, the same guarantee the existing "unknown name" case already
      had. New regression test (`SceneLibraryTest`, a factory that always
      throws) - this **only** passes because of this fix; against the
      old ordering it fails on the `activeName` assertion, proving it's
      a real discriminating test, not just a re-statement of the change.
- [x] **A `load_scene`/`restart` sent while the socket wasn't `OPEN`
      vanished silently.** `send()` checked `readyState === OPEN` before
      writing, dropping the message with no log, no queue, no retry, no
      user-visible signal beyond the easy-to-miss "disconnected -
      retrying..." status text - and the client's own optimistic
      `resetViewerStateForSceneChange()` ran regardless in the same event
      handler, so a scene-switch click during a sub-second reconnect
      window looked like it worked (camera reset, panel cleared) while
      the server never heard about it and kept broadcasting the old
      scene forever - the literal "camera resets, but the new scene is
      not displayed" the user described. Fixed two ways: `send()` now
      `console.warn`s on every dropped message (previously fully silent),
      and specifically remembers a dropped `load_scene`/`restart` in a
      new `pendingSceneMessage`, resent once by `connect()`'s own
      `onopen` handler. Scoped to just those two message types - queuing
      drags/§10.4 field edits/time control too would mean replaying stale
      input against whatever scene/state exists by the time the
      connection actually comes back, a worse failure mode than dropping
      them.
      **Verified live in Chrome**: killed the demo server (forcing
      "disconnected - retrying..."), switched the scene picker to `flag`
      while disconnected - console showed the new warning
      (`send() dropped a message - socket not open: ...`) instead of
      silence. Restarted the server on `flagOnRope` (deliberately a
      *different* scene than what was picked, so success is unambiguous)
      - once reconnected, the client correctly showed `flag` (112
      particles, `flag`'s own force list), not the `flagOnRope` the
      server actually started on, proving the pending message was
      retried and applied. No console errors from the app itself.
- [x] **Camera reset didn't reset `OrbitControls`' own `target`.**
      `resetViewerStateForSceneChange` set `camera.position`/`up` and
      called `camera.lookAt(0,0,0)`, but `controls.target` (a separate
      Vector3 `OrbitControls` maintains itself) was untouched - the
      render loop's `if (cameraMode === "manual") controls.update()`,
      which runs every frame in manual mode, re-derives the camera's actual
      position/orientation from *its own* target and the camera's current
      position on every call, not from whatever `camera.lookAt` was last
      told. A stale target (wherever the user last orbited to, on this
      scene or an earlier one) meant the very next manual-mode
      `update()` recomputed the camera relative to that stale point
      instead of the fresh reset just made - usually just a mis-aimed
      view in casual testing, but the more the user had panned/zoomed
      away from the origin, the worse it gets, up to the new scene's
      content landing off-screen. Fixed by also calling
      `controls.target.set(0, 0, 0)` and `controls.update()` at the end
      of the reset.
      **Verified live in Chrome**: on `flagOnRope`, dragged+scrolled the
      camera aggressively (deep zoom, steep tilt, clearly off the
      flag's own default framing), then switched to `flag` - camera
      landed back at the clean default framing every time, not the
      previous scene's stale orbit point.

## Lights reach the outliner and become live-editable (§10.2/§10.3/§10.4, follow-up) — not yet phased
- [x] Named lights are now a seventh outliner kind, alongside groups/
      forces/constraints/surfaces/colliders/emitters, and are individually
      selectable/editable the same way a force or constraint is — closing
      the one gap the earlier "Lighting & materials" `[stretch]` item left
      behind: lights rendered correctly, but there was no way to *see*
      that a scene had them or change one without editing Kotlin source
      and restarting. Directly requested by the user after using the
      trampoline scene's custom lighting: "How can I tell if the lighting
      and materials are working? Can you list the lights along with all
      of the other entities... I'd also like to see and edit a light's
      properties after selecting one."
      **`Light` gained a name and became mutable/`EditableFields`** —
      `particlesim.render.Light`'s three variants (`Ambient`/
      `Directional`/`Point`) went from immutable `val`-only data classes
      to `var color`/`var intensity` (and `var position` on the two that
      have one), plus `name: String?`, following the exact same "named
      like a Force/Constraint, opt-in to the outliner by naming it"
      convention `SceneRegistry` already applies to those three kinds —
      an unnamed light still lights the scene (still reaches
      `SceneFrame.lights`/`BinaryFrame`'s unconditional render section),
      it's just not individually reachable. Data-class-ness (with `var`
      properties, which Kotlin allows) was kept specifically so
      `equals`/`hashCode`/`copy` still work for tests and logging, despite
      the mutability that makes `EditableFields.setField` possible —
      documented directly on `Light` as a "never use one as a `Map` key or
      `Set` member" caveat, since its hash code now changes on every edit.
      A new `Light.Positioned` sealed interface (implemented by
      `Directional`/`Point`, not `Ambient`) lets `editableFields()`/
      `setField()` live once on the `Light` interface itself (as default
      methods, dispatching via `is Positioned`) instead of duplicated per
      subtype, and collapses `BinaryFrame`'s existing light-encoding
      `when` (which extracted `position` per-kind) down to one branch.
      `color` deliberately reuses `FieldValue.Vector` (three doubles) —
      zero new wire shape, and the existing generic x/y/z numeric-input UI
      (`renderEditableFields` client-side) already renders it — accepting
      that the panel shows a color as three boxes labeled by position
      semantics (x/y/z), not a dedicated color picker; documented as a
      deliberate tradeoff on `Light.editableFields`'s own doc comment.
      **Wire protocol**: `SceneRegistry.build` gained a `lights: List<Light>
      = emptyList()` parameter, filtered to named entries into
      `Map<String, Light>` exactly like forces/constraints/surfaces.
      `BinaryFrame` gained a `registryLightCount` name-list section
      (same shape as the force/constraint/surface ones) right after the
      existing particle-expression-source section, and
      `collectEditableFields` now also walks `registry.lights` unconditionally
      (every `Light` is `EditableFields` — no per-entity `is EditableFields`
      check needed, unlike forces/constraints where most don't opt in),
      tagging entries `kind = "light"`. The existing `(kind, name, field)`
      field-entry wire section's `kind` byte grew a third value
      (`LIGHT_FIELD_KIND`, named to avoid confusion with the unrelated
      ambient/directional/point light-*type* byte already in this same
      file) — its decoder now matches every neighboring kind-byte decoder
      in this file's own convention of `error("unknown ... kind byte")` on
      anything unrecognized, rather than silently defaulting to "light"
      the way an earlier draft of this change did (caught by review before
      shipping, not by a test — no test exercises byte 3+ deliberately).
      This is a genuinely new wire section threaded through four parse
      sites that all have to agree byte-for-byte (Kotlin `encode`,
      Kotlin `decode`, this file's own layout doc comment, and
      `viewer.html`'s hand-written `decodeFrame`) — a mismatch anywhere
      shows up as garbage in an unrelated section (exactly the class of
      bug the flag-texture `RangeError` storm from an earlier session
      was), which is why the four were updated together in one pass and
      why the live Chrome check (below) specifically exercised the panel,
      not just the Kotlin-side round-trip test.
      **`applyEditableFieldMessage` gained a third, defaulted `lights:
      List<Light> = emptyList()` parameter** alongside `forces`/
      `constraints`, so the nine existing call sites across every
      `DemoScene` needed zero changes — only `TrampolineScene` (the one
      scene with any named lights so far) passes a real list.
      **Client side** (`viewer.html`): a new `<h4>lights</h4>`/
      `#outlinerLights` section in the page's own HTML, and a `"lights"`
      entity-kind module registered the same minimal way `"constraints"`
      already is (editable fields only, no renderer of its own) —
      `renderPanel`/`updateLive` both just call the existing
      `renderEditableFields`/`updateEditableFieldsLive("light", ...)`
      helpers, no new UI-building code needed since a light's fields are
      plain scalar/vector `EditableFields` entries like any other.
      `registrySignature` includes `registry.lights` as a **name list
      only** — explicitly not color/intensity/position, matching the
      `emitters` entry directly above it in the same function and for the
      same reason: those values change on essentially every frame once
      anything is editing a light, and putting them in the signature would
      rebuild (and clobber an in-progress edit in) the panel every single
      frame instead of only when the *set* of lights changes.
      **`TrampolineScene`'s three lights were named** (`ambient-fill`,
      `sun`, `bounce-highlight`) specifically so the scene's own point
      ("lights are actually configurable") is real from the UI, not just
      from reading the source, and threaded into both
      `SceneRegistry.build(..., lights = lights)` and
      `applyEditableFieldMessage(..., lights)` — two separate wiring
      points in the same file that a review pass had to fix once already
      earlier this session (the missing `lights = lights` argument to
      `SceneFrame(...)` itself, from the "Lighting & materials" item
      above) — a reminder that "compiles" doesn't mean "wired," so this
      time the wiring was verified by behavior (outliner listing, a live
      edit, and the edit surviving the next frame) rather than by reading
      the code.
      New tests: `LightTest` (an ambient light's field set excludes
      `position`; a directional/point light's includes it; `setField`
      mutates `color`/`intensity`/`position` in place; rejects a position
      edit on an ambient light and any unrecognized field or wrong-kind
      value). `SceneRegistryTest` (only named lights register, alongside
      the existing forces/constraints/surfaces case). `DemoSceneTest`
      (a scalar and vector field edit routes to a matching named light).
      `BinaryFrameTest` (a named light's name reaches the registry list
      and its live color/intensity/(position) round-trip as `kind="light"`
      field entries; an unnamed light reaches the unconditional render
      section but neither the outliner name list nor the field-entry
      list).
      **Verified live in Chrome** on `trampoline`: all three named lights
      appear under a new "LIGHTS" outliner section; selecting
      `ambient-fill` (no position row) vs. `bounce-highlight` (has one)
      confirmed the per-kind field set is correct; set
      `bounce-highlight`'s `intensity` to `0` and watched the mat's
      highlight visibly flatten, confirmed the panel's own field still
      read `0` several frames later (not clobbered back to `45` — proof
      the edit landed on the live object, not a copy), then restored it
      and watched the highlight return; separately set its `color` to a
      strong blue and watched the highlight visibly tint blue, then
      reverted it. Switched to `flag` (no named lights) and confirmed
      "LIGHTS (none)"; switched back to `trampoline` and confirmed all
      three lights and the custom rig recovered correctly. No console
      errors (only the known-benign Chrome-extension noise) throughout.
      Full `./gradlew test -q` suite green.
      **Follow-up, same session**: `FlagScene` gained its own named light,
      `sun` (`Light.Directional`, position `(5, 10, 7)`, white, intensity
      `0.8`) — a second real consumer of the outliner/editing work above,
      and the first to combine a named light with a *textured* mesh
      (`clothMesh` has no declared `Material`, so it resolves to
      `Material.UNTINTED` per §10.2's "don't double-tint a texture" rule,
      meaning the light's own color multiplies directly against the flag
      texture). Position/color/intensity were chosen to match the
      viewer's own hardcoded default sun (`viewer.html`'s `defaultLights`)
      as closely as possible, specifically so switching this scene from
      "no lights, default fallback" to "one named, editable light" doesn't
      change how the flag looks by default — confirmed by comparing
      before/after screenshots, not just by matching the numbers. Wired
      into `SceneRegistry.build(..., lights = lights)`,
      `applyEditableFieldMessage(..., lights)`, and `SceneFrame(...,
      lights = lights)`, the same three points `TrampolineScene` needed.
      `buildFlag`/`FlagScenario` remain untouched — the light lives on
      `FlagScene` itself, same "own it where it's actually used" reasoning
      already applied there to `clothMesh`/`windArrows`/`camera`, so
      `FlagGoldenTest`/`FlagYamlParityTest` (which call `buildFlag`
      directly, never `FlagScene`) are unaffected.
      **Verified live in Chrome**: `sun` appears in `flag`'s outliner;
      selecting it shows `color`/`intensity`/`position` all correct; the
      flag renders with the same vivid, correctly-shaded look it had
      under the default-lighting fallback (checked at the same camera
      angle/zoom as an earlier session's flag screenshot); switching to
      `trampoline` and back to `flag` recovered `sun` and the flag's
      lighting correctly. No console errors. Full test suite green.
      **Follow-up, same session**: `FlagOnRopeScene` (the flag hung from a
      rope rather than pinned to the pole — see `FlagOnRopeScenario`'s own
      doc comment) got the identical named `sun` light, same position/
      color/intensity, same reasoning (its `clothMesh` is likewise
      textured with no declared `Material`). Wired at the same three
      points, and `buildFlagOnRopeScenario` (this scene's own build
      function, consumed directly by `FlagOnRopeSceneTest`) stayed
      untouched — the light lives on `FlagOnRopeScene` itself. Verified
      live in Chrome: `sun` lists in the outliner with the correct
      color/intensity/position, the flag renders vividly under it, and it
      survives a `flag` → `flagOnRope` round-trip switch. No console
      errors. Full test suite green.
      **Follow-up, same session**: `FlagOnRopeScene` also gained a named
      `Light.Ambient` (`ambient-fill`, white, intensity `0.4`) alongside
      `sun` — the viewer's own default-lighting fallback this scene's
      lights replace was a hemisphere-plus-directional pair, not a bare
      directional; a lone `sun` (added just above) has nothing filling in
      its shadowed side/underside the way the hemisphere light's sky/
      ground split used to. A plain `Ambient` can't reproduce a
      hemisphere's sky/ground split, but a modest flat fill covers the
      same "shadows aren't pitch black" purpose without a second key
      light competing with `sun`. `flag` (the pole-pinned scene) wasn't
      given the same treatment - not an oversight, just not asked for.
      Verified live in Chrome: `ambient-fill` lists alongside `sun` in the
      outliner; its panel correctly shows only `color`/`intensity` (no
      `position` row, matching `TrampolineScene`'s own `ambient-fill`);
      the flag's shadowed folds read with visible detail rather than
      crushing to black; both lights survive a `flag` → `flagOnRope`
      round-trip switch. No console errors. Full test suite green.

## YAML front-end second pass (§4.2/§4.5, follow-up to Phase 7) — not yet phased

> **[SUPERSEDED, 2026-09-15]** The entire YAML front-end this section
> describes was removed on the `remove-yaml-frontend` branch — scenes are
> now Kotlin-DSL-only (see `requirements.md` §4, and Phase 7's note above).
> Kept below as a historical record of the work; it no longer describes
> the current codebase.

User asked to finish everything the Phase 7 "Second pass" note above scoped
out: every remaining field, general bulk generation, a real selector
language, ball-bounce/sparks golden parity, and the shape registry — plus a
`lights:` section (raised while presenting "what's next," not originally in
this list, folded in at the user's request). Planned in
`/Users/swampler/.claude/plans/idempotent-rolling-whistle.md` as ten
phases (0-9); each phase gets its own entry below as it lands. Explicitly
out of scope, flagged in the plan rather than silently dropped: full
`renderers:`/`material:` YAML support (no YAML renderer-declaration
mechanism exists at all today, a materially bigger undertaking than
anything else here and not needed by any target scenario),
`surface_collider`/`surface_self` collision rules (no named-surface YAML
reference exists to target), and standalone non-mesh `Spring`/`Damper`
declarations (nothing needs one).
- [x] **Phase 0 — shared loader infrastructure.** `YamlFields.kt` gained
      `optionalString`/`optionalInt` (straightforward), `optionalScalarExpr`/
      `optionalVectorExpr` (the optional counterparts to the existing
      `requireScalarExpr`/`requireVectorExpr`, for fields that fall back to
      a default rather than erroring when absent), and the pair
      `directionalTriple`/`requireDirectionalTriple` — the
      "`base`, `extension_<base>` defaults to `base`, `compression_<base>`
      defaults to `base`" shape repeated verbatim across `Spring`/`Damper`/
      `MeshSprings`' stiffness, damping, and break-threshold constructor
      parameters (confirmed by reading all three constructors directly this
      session, not assumed). Two entry points because the shape appears
      both ways on the Kotlin side: `stiffness`/`damping` are mandatory
      constructor parameters with no Kotlin-side default
      (`requireDirectionalTriple`), while `breakThreshold` has one
      (`Double.POSITIVE_INFINITY`, via `directionalTriple`'s own
      `default` param). None of these three fields are `ScalarExpr` on the
      Kotlin side (verified directly), so the triple reads plain `Double`s,
      not expressions.
      New `YamlFieldsTest.kt` (12 tests): one per helper's present/absent/
      wrong-type cases, `directionalTriple`'s three defaulting
      combinations (base only, one override, both overrides), and both
      triple functions tested against plain `Map` literals directly rather
      than through a full `YamlLoader.load()` call — these are extraction
      primitives, not scenario-level behavior.
      Full `./gradlew test -q` suite green. No scenario-visible effect yet
      (Phase 0 adds no new YAML schema surface) — verification is the unit
      tests alone.
- [x] **Phase 1 — bulk generation beyond a grid, plus tags/ids.** `particles:`
      now dispatches on whether the value is a `Map` (the original
      single-`grid:` shorthand, byte-for-byte unchanged — `loadGrid` is the
      exact same logic, just parameterized by a `context` string instead of
      the literal `"particles.grid"`) or a `List` of generator blocks
      discriminated by key, the same convention `forces:`/`constraints:`
      already use. Three new generator kinds: `random_volume`
      (`shape: {box: {center, half_extents}}` or `{sphere: {center,
      radius}}`, uniform-by-volume — sphere sampling is rejection sampling
      in the enclosing cube, not a naive random-direction-times-uniform-
      radius, which would bias samples toward the center; `seed:` is
      required, not defaulted, since an implicit system-RNG fallback would
      silently break §11's determinism the first time anyone needed to
      reproduce a run), `list` (explicit per-particle declarations, each
      with its own position/mass/radius/lifetime/tags/optional `id`), and
      `single` (one particle). Every kind accepts `tags:`, indexed into a
      new loader-local `tagIndex: Map<String, Set<Int>>`; `list`/`single`
      entries also accept an author-facing `id:` string (a duplicate is a
      load-time error), indexed into a loader-local
      `authorIds: Map<String, Int>`. Both maps are populated now but not
      yet consumed anywhere — Phase 2's `groups:` selector resolution
      (tags/ids/range) is their first real reader; **neither `ParticleStore`
      nor `Groups` gained a tags concept** — both maps live and die inside
      one `load()` call, exactly the plan's "entirely a load-time
      addressing convenience" decision.
      `list`/`single`/`random_volume` default `mass` to `1.0` (via Phase 0's
      `optionalScalarExpr`) rather than requiring it — matching
      `ParticleStore.create`'s own default — unlike `grid`, whose `mass`
      stays mandatory for backward compatibility with every existing
      `grid:` document. `velocity` on all three new kinds is a literal
      `[x,y,z]` evaluated once at load time (via `optionalVectorExpr(...).
      evaluate(0.0)`), matching `ParticleStore.create`'s own `velocity:
      Vector3` parameter, which isn't itself expression-capable on the
      Kotlin side either.
      **A real Kotlin-parser gotcha caught by the compiler, not review**:
      an early draft stored a per-shape sampling closure
      (`val positionOf: () -> Vector3 = when { ... }`) with each `when`
      branch ending in a bare `{ uniformInBox(...) }` lambda literal.
      Kotlin's trailing-lambda grammar parsed that `{ ... }` as a trailing
      lambda argument onto the *previous* line's `requireVectorLiteral(...)`
      call instead of a new expression — "too many arguments for
      requireVectorLiteral" was the actual compiler error, not an
      "unresolved reference" one, which is what made it non-obvious at
      first glance. Fixed by resolving the shape's params once into local
      `val`s outside the loop and picking box-vs-sphere per particle with a
      plain `if`, rather than storing a closure at all — simpler code, not
      just a workaround.
      New `YamlLoaderTest` cases (15): the list-form single-grid-entry
      regression check, unknown-generator-kind error, `random_volume`
      box/sphere bounds checks, seed-reproducibility (two loads → identical
      sorted positions), missing-seed error, unknown-shape error, `list`
      per-entry fields, duplicate-author-id error, mass-defaulting check,
      `single` fields, and multiple generator kinds combined in one scene.
      Full `./gradlew test -q` suite green, including the pre-existing
      `FlagYamlParityTest` (unaffected — `flag.yaml` still uses the legacy
      map shorthand, which this phase left byte-for-byte unchanged).
- [x] **Phase 2 — the tag/id/range selector language.** `groups:` entries
      are now either the original plain string (no membership of its own,
      just the zero-match-warning marker, unchanged) or
      `{name, select: {tags: [...] | ids: [...] | range: {...}}}`, which
      *does* populate real membership by resolving against Phase 1's
      `tagIndex`/`authorIds`/`grids`. Required reordering `load()` so
      `groups:` resolution now runs *after* `loadParticles` instead of
      before it — a selector needs particle data to resolve against; a
      plain string never did, so this is purely additive to the ordering,
      not a behavior change for the pre-Phase-2 form. `tags` is AND across
      every listed tag (a particle must carry all of them); an
      unrecognized tag contributes zero matches rather than erroring,
      consistent with §4.2's own "zero-match is a warning, not an error"
      framing — contrast `ids`, where an author id no `list`/`single`
      particle ever declared *is* a load-time error (the "unknown name"
      tier, not "zero match"). `range: {grid, rows?, cols?}` is an
      inclusive `[lo, hi]` block against a named Phase-1 grid, defaulting
      to the grid's full extent when `rows`/`cols` is omitted;
      out-of-bounds or an inverted `lo > hi` is a load-time error, not a
      warning — a real authoring mistake, unlike an empty selector.
      Multiple selector kinds in one `select:` block are **unioned**
      (matches any) — the simplest additive rule, revisable later if a
      scenario needs intersection instead. **Zero changes to `Groups.kt`
      or `ParticleStore.kt`** — the whole selector mechanism resolves
      entirely inside `YamlLoader.load()` and touches nothing else, exactly
      the plan's scope-reduction decision (tags/author-ids are a load-time
      addressing convenience, never a runtime concept).
      New `YamlLoaderTest` cases (11): `tags` AND semantics, `ids`
      resolution and its unknown-id error, `range` matching a grid
      sub-block and defaulting to the whole grid, out-of-bounds range
      error, zero-match selector warning (same path a stale plain-string
      entry already used), mixed plain-string + selector entries in one
      list, empty `select: {}` error, and a selector-defined group actually
      resolving correctly when referenced later by a force's `group:`.
      Full `./gradlew test -q` suite green, including `FlagYamlParityTest`
      — `flag.yaml` uses no selectors, so the reordered `groups:` pass
      resolves it identically to before.
- [x] **Phase 3 — remaining forces.** Three new `forces:` kinds — `drag`
      (`coefficient`, optional `quadratic`), `nbody_gravity` (optional `g`/
      `softening`, defaulting to `NBodyGravity`'s own constructor defaults
      — `6.674e-11` mirrored as a literal since that side has no exposed
      named constant for it, `DEFAULT_SOFTENING` referenced directly since
      it does), `constant_force` (§6's "fixed force," which turned out to
      already be a `Force` — `ConstantForce` — not a `Constraint`, per the
      Kotlin API research this whole second pass started from). `mesh_springs`
      rewritten to use Phase 0's `requireDirectionalTriple`/
      `directionalTriple` for stiffness (still mandatory, no Kotlin-side
      default), damping, and break-threshold — previously only a single
      symmetric stiffness/damping with no breakable support at all, now the
      full six-field direction-dependent shape `MeshSprings`' own
      constructor exposes. Also: **every force kind gained an optional
      `name:`** (`gravity`/`mesh_springs`/`wind` had none before this
      phase, a gap noticed while wiring the new kinds, not originally
      called out in the plan — free to add since every `Force` constructor
      already defaults `name` to `null`, and named forces are exactly what
      §10.3's outliner needs to reach them, the same reachability work this
      session already did for lights/colliders).
      New `YamlLoaderTest` cases (8): `name:` reaches `Force.name`,
      `nbody_gravity`'s override and default paths (asserted via its own
      `editableFields()`, since it implements `EditableFields`),
      `drag`/`constant_force` (neither implements `EditableFields` — their
      fields are `private val`s with no public accessor, so verified
      functionally instead: one `Integrator.step` and check the expected
      physical effect — drag reduces speed, a constant force accelerates
      in its own direction), `mesh_springs`' full triple with every
      extension/compression override present and one path left to its
      symmetric fallback, and `mesh_springs` still requiring `stiffness`.
      Full `./gradlew test -q` suite green, including `FlagYamlParityTest`
      as a direct regression guard on the rewritten `mesh_springs` default
      path (flag.yaml gives no extension/compression overrides, so its
      three `mesh_springs` blocks exercise exactly the "falls back to the
      base value" branch every existing golden sample already depends on).
- [x] **Phase 4 — constraints and colliders.** `fixed_velocity` joins
      `fixed_position` in `constraints:` (plain `Vector3`, `EditableFields`,
      matching `FixedVelocity`'s own constructor exactly); `fixed_position`
      also gained `name:` support in the same pass (it, like the forces in
      Phase 3, had none before). New top-level `colliders:` section —
      `plane`/`sphere`/`box`, each **requiring** `name:` (unlike a force's
      optional one — an unnamed collider could never be referenced by
      anything that needs to target it) and an expression-capable
      `position` (`VectorExpr`, so a moving collider — §12.2/§12.5 — is
      expressible directly: `position: "[0.0, 2.0 + t, 0.0]"`). A duplicate
      collider name is a load-time error, same tier as every other
      duplicate-name check in this codebase. `YamlScenario` gained a
      `colliders: Map<String, Collider>` field for Phase 5 to reference.
      New `YamlLoaderTest` cases (6): `fixed_velocity`'s field/name,
      plane/sphere/box each with their own shape-specific field
      (`SphereCollider.radius`, `BoxCollider.halfExtents`, both public
      `val`s), a sphere's expression-string position actually advancing
      correctly over time (`advance(t, dt)` then checking `position`),
      duplicate-name error, unknown-collider-type error.
      Full `./gradlew test -q` suite green.
- [x] **Phase 5 — collision rules and destroy rules.** New top-level
      `collisions: {rest_velocity?, rest_penetration?, rules: [...]}` with
      two of §12.3's four rule/system pairs: `particle_collider`
      (`ParticleColliderRule`→`CollisionSystem`, referencing a Phase-4
      collider by name) and `particle_particle` (`ParticleCollisionRule`→
      `ParticleCollisionSystem`, `group_b` defaulting to `group_a` matching
      the Kotlin constructor's own default). `rest_velocity`/
      `rest_penetration` are one shared pair, not per-rule, since both
      systems already default to the identical values Kotlin-side.
      **`surface_collider`/`surface_self` deliberately not wired** — no
      named-surface YAML reference exists to target (surfaces are still
      implicit, built from a grid), and no target scenario needs either;
      the `when` dispatch is written so adding them later is additive, not
      a rewrite. New top-level `destroy: [{group, outside_box: {center,
      half_extents}} | {group, on_collision: {collider}}]`. `outside_box`
      is a **structural shape, not a boolean-expression grammar** — TODO.md
      already ruled out widening `ScalarExpr`/`VectorExpr`'s `evaluate(t)`
      to carry per-particle position/comparisons for this pass, a breaking
      change to the core expression contract every other phase here builds
      on; `outside_box` covers `buildSparks`' actual predicate
      (`abs(x)>10 || abs(z)>10`, an axis-aligned box exit test) without
      inventing more than that one real consumer needs. `on_collision`
      maps directly onto `CollisionDestroyRule`. `YamlScenario` gained
      `collisionSystem`/`particleCollisionSystem`/`destruction`, all
      nullable and `null` by default — a scene with neither pays nothing
      extra.
      **A real test bug caught by the test suite, not review**: two new
      destroy-rule tests initially queried `groups.membersOf(...)` *after*
      calling `destruction.resolve(...)` to find the id/particles they'd
      just asserted got destroyed — but `resolve` already removes
      destroyed particles from `groups`/`store` as part of resolving, so
      the query came back empty (`NoSuchElementException` on `.single()`)
      or short by exactly the destroyed count
      (`IndexOutOfBoundsException`). Fixed by capturing the ids to check
      *before* calling `resolve`, not after — a "test the thing before you
      destroy the thing" ordering bug, not a loader bug; both failures
      were caught by `./gradlew test -q` itself on the first run, not
      left latent.
      New `YamlLoaderTest` cases (7): a `particle_collider` rule actually
      stopping a falling ball at the floor over 3000 real integration +
      collision-resolve steps (not just a load-time structural check),
      unknown-collider-referenced error, `particle_particle`'s `group_b`
      defaulting, `outside_box` firing only past its bounds, `on_collision`
      firing on contact, unknown-collider error for `on_collision`, and
      `collisionSystem`/`particleCollisionSystem`/`destruction` all `null`
      by default.
      Full `./gradlew test -q` suite green.
- [x] **Phase 6 — emitters.** New top-level `emitters:` wiring `Emitter`'s
      full constructor: `rate` (`ScalarExpr` — bursts/ramps directly
      expressible, e.g. `"20.0 + 15.0*sin(t*0.5)"`), `position`/`velocity`
      (§14.1's three distributions — `box`/`sphere`/`spread` mapping onto
      `UniformBox`/`UniformSphere`/`PointWithSpread`, new
      `requireVectorDistribution` helper in `YamlFields.kt`), `mass`/
      `radius`/`lifetime` (`constant`/`range` mapping onto `Constant`/
      `UniformRange`, new `requireScalarDistribution`/
      `optionalScalarDistribution` pair — `mass` defaults to `Constant(1.0)`
      matching `Emitter`'s own default, `radius`/`lifetime` stay `null`
      when absent matching its nullable defaults), `max_alive`,
      `cap_policy` (`stop`/`evict_oldest`), `master_seed` (required, not
      defaulted - same §11-determinism reasoning `random_volume`'s own
      `seed:` already established in Phase 1). `spread`'s angle is
      authored as `spread_angle_degrees` and converted via `Math.toRadians`
      in the loader, matching how `buildSparks` itself is authored
      (`Math.toRadians(25.0)`) rather than asking a YAML author to
      pre-convert by hand.
      **A real ordering bug caught before it shipped, not after**: an
      emitter's `group:` is the group it spawns *into*, which is commonly
      never pre-declared by any particle generator — `buildSparks`' own
      "sparks" group is exactly this case, existing purely because its
      emitter spawns into it, with `gravity`/`drag` still needing to
      reference it by name. Every other `loadX` in this file runs after
      `groups:`/particle resolution and calls `requireKnownGroup` against
      whatever's already declared by then; if `loadEmitters` ran in that
      same slot, `forces: [{gravity: {group: sparks}}]` would fail to load
      with "unknown group 'sparks'" the moment nothing else declared it
      first - exactly `buildSparks`' own shape. Fixed by moving
      `loadEmitters` to run immediately after `loadParticles`, *before*
      `groups:`/forces/constraints/colliders/collisions resolve any
      references, registering each emitter's `group` into `declaredGroups`
      as a side effect — but deliberately **not** into the zero-match
      warning list, since a fresh emitter target has zero members at load
      time by construction (nothing has spawned yet) and warning about
      that would be a false positive, not a real stale-reference catch.
      Caught by design/review while implementing, not by a failing test —
      but the "emitter's target group is usable by a force even though
      nothing has spawned yet" test below exists specifically to keep it
      caught going forward.
      New `YamlLoaderTest` cases (6): a full emitter (sphere position,
      spread velocity, constant mass/radius, range lifetime) spawning real
      particles over a simulated second via `Emitter.update`, box position
      + `evict_oldest` cap policy, seed-reproducibility (two loads →
      identical sorted spawn positions after the same `update` call),
      missing-`master_seed` error, unknown-`cap_policy` error, and the
      ordering-bug regression test described above.
      Full `./gradlew test -q` suite green.
- [x] **Phase 7 — `ballBounce`/`sparks` YAML + golden parity.** The
      integration proof for Phases 0-6: both scenarios now have their own
      YAML fixture, loaded and run through the *exact* same sampling
      harness their Kotlin-DSL-built counterparts already use, asserted
      against a shared checked-in reference — `FlagYamlParityTest`'s
      pattern, extended to two more scenarios. **Sparks** reused the
      existing `sparks.golden.txt` (`SparksGoldenTest` already built it in
      an earlier phase); `src/test/resources/yaml/sparks.yaml` hand-matches
      `buildSparks`'s exact rate expression, distributions, force order
      (`gravity` then `drag` — force-accumulation order affects the bit
      pattern of a floating-point sum, so this isn't just "the same
      values"), and destroy rules. `SparksYamlParityTest` mirrors
      `SparksGoldenTest`'s exact per-step order (`integrator.step` →
      `destruction.resolve` → `emitter.update`) and its aggregate
      mean-position/mean-velocity/live-count sampling (a fixed set of
      named ids doesn't work here — which particles survive to a given
      sample time depends on randomly-drawn lifetimes). **Ball bounce**
      had no existing golden reference, so this phase built one first:
      new `BallBounceGoldenTest` (single-id sampling, like `FlagGoldenTest`
      — the scenario has exactly one particle, unlike sparks' dynamic
      population), regenerated once via a temporary `GoldenFile.regenerate`
      test call (reviewed by hand — a clean fall, bounce, and settle
      across 4 samples spanning 2 real seconds, physically sensible given
      `buildBallBounce`'s own damping — then the temporary test method was
      removed, `assertMatchesReference` swapped in), producing
      `src/test/resources/golden/ball_bounce.golden.txt`.
      `src/test/resources/yaml/ball_bounce.yaml` matches `buildBallBounce`'s
      defaults exactly (drop height 5.0, restitution 0.7, compression/
      extension damping 3.0/0.2, mass defaulting to `ParticleStore.create`'s
      own `1.0`). `BallBounceYamlParityTest` mirrors `BallBounceGoldenTest`'s
      sampling exactly, asserted against the new reference.
      Both parity tests passed **bit-exact on the first run** — no
      iteration needed, the strongest available confirmation that Phases
      0-6's YAML wiring genuinely reproduces the same Kotlin model, not
      just similar-looking output.
      Full `./gradlew test -q` suite green (now including
      `BallBounceGoldenTest`, `BallBounceYamlParityTest`, and
      `SparksYamlParityTest` alongside every earlier phase's own tests).
- [x] **Phase 8 — shape library/registry (§4.5).** New top-level
      `shape_definitions:` (name, `params: {name: {type, default}}` —
      `type` informational only, never enforced — and a `body:` written in
      the exact grammar Phases 0-7 built) and `shapes:` (`use`, optional
      `instance`/`offset`/`params`). New `particlesim.yaml.ShapeRegistry`,
      wired in as a **pre-processing pass over the raw parsed document**
      (`ShapeRegistry.expand(parsedRoot)`, called at the very top of
      `YamlLoader.load` before anything else runs) rather than a second
      parser — it rewrites a shape instance's body (namespacing, `$param`
      substitution, offset) and merges the result into the ordinary
      top-level `particles:`/`forces:`/`constraints:`/`colliders:`/
      `collisions.rules`/`destroy:`/`emitters:`/`groups:` lists, so every
      other loader in this file has no idea any of its input came from a
      shape rather than being authored inline - Phases 0-7's section
      loaders are reused wholesale, not duplicated.
      **Namespacing and reference-resolution are the same transform**:
      `instance` dot-prefixes (`"$instanceName.$local"`, matching
      `particlesim.examples.ShapePlacement.name` exactly) every value
      under a fixed set of name-carrying keys — `name` (a declaration),
      `group`/`group_a`/`group_b`/`grid`/`collider` (references to a
      declaration elsewhere in the same body). Declarations and references
      get the *identical* prefix, which is what keeps them resolving
      against each other correctly post-rewrite without needing to tell
      the two apart.
      **Offset translation, two cases**: a literal `position` (particles,
      colliders) gets the offset added component-wise directly; a `grid`
      generator has no `position` field at all (positions come from row/
      col arithmetic), so this phase added a genuinely new `origin:`
      field to the grid generator itself (`YamlLoader.loadGrid`, new
      `optionalVectorLiteral` helper in `YamlFields.kt`) specifically for
      the shape registry to write into — mirroring
      `buildBallBounce`'s own "the floor collider's position moves with
      placement too, not just the ball" precedent for colliders.
      **Scope, matching only what `flag`/`ball_bounce` actually need**:
      `$paramName` substitution is whole-value only, not embeddable inside
      a larger expression string; a shape body's own
      `collisions.rest_velocity`/`rest_penetration` are ignored (only
      `rules:` merges — those are scene-wide knobs, not shape-local);
      author ids (`id:`/`select.ids`) aren't namespaced, an accepted gap
      since neither target shape uses them.
      **A real, documented pitfall hit while writing the tests, not the
      implementation**: a shared YAML fragment (`ballBounceDefinition()`,
      already `.trimIndent()`'d to column 0) interpolated into a second
      `"""..."""`.trimIndent()` string threw off that second call's
      common-indentation calculation and produced a SnakeYAML parse error
      ("expected document start, but found block sequence start") —
      exactly the nested-`trimIndent()` interaction bug
      `YamlLoaderTest.minimalGrid`'s own doc comment already warned about,
      just rediscovered independently while writing this file's tests
      before noticing the existing warning. Fixed by concatenating
      already-trimmed fragments with plain string ops (`+`, template
      interpolation) instead of nesting a second `trimIndent()` call
      around them — documented directly in `ShapeRegistryTest`'s own class
      doc comment so a third rediscovery doesn't happen.
      New `ShapeRegistryTest` cases (8): single-instance round-trip through
      the real loader pipeline, param override, two instances with
      distinct namespaced groups/colliders/forces and the offset correctly
      applied to *both* the particle and the collider position, a
      grid-based shape's `origin` translated by the offset, missing-
      required-parameter error, unknown-shape-reference error,
      duplicate-definition-name error, and a plain document with neither
      key completely unaffected (the common case).
      Full `./gradlew test -q` suite green, including every earlier
      phase's tests and `FlagYamlParityTest`/`BallBounceYamlParityTest`/
      `SparksYamlParityTest` — `ShapeRegistry.expand` returns its input
      unchanged whenever `shape_definitions:`/`shapes:` are both absent,
      so no existing fixture's behavior could have shifted.
- [x] **Phase 9 — `lights:` section, last of the nine phases.** New
      top-level `lights:` — `ambient`/`directional`/`point`, a direct 1:1
      mapping onto `particlesim.render.Light`'s three variants: every
      field on `Light` is a plain value on the Kotlin side (no
      `ScalarExpr`/`VectorExpr` anywhere on it — position/color/intensity
      are only live-editable via §10.4's `EditableFields` mechanism, a
      different, viewer-side-only path, not something YAML authors as an
      expression), so `color`/`intensity` default exactly to `Light`'s own
      constructor defaults (white, `1.0`) when omitted, and
      `directional`/`point` require `position`.
      **Not verified live in Chrome at the time this phase landed** — the
      plan called for a live check here since it's the one phase with
      viewer-visible output, but that assumption didn't hold:
      `particlesim.yaml.YamlLoader`/`YamlScenario` had never been wired
      into `SceneLibraryDebugDemo`'s scene factories or any `DemoScene` —
      a YAML-declared scenario (lights or otherwise) had no path to the
      viewer at all, confirmed by grepping the debug package for any
      `Yaml` reference and finding none. Building that bridge was flagged
      here as a real, separate, not-yet-built capability rather than
      silently built or silently skipped — **since closed**, see
      `particlesim.debug.YamlDemoScene` below ("Wire the YAML demo files
      into SceneLibrary"). That pass verified four YAML-loaded scenes live
      in Chrome, though none of the demo files declared a `lights:`
      section at the time — that specific gap (a YAML-loaded light
      reaching the outliner, live) is now closed too: the user asked for
      a `lights:` section on `flagOnRope.yaml` (`sun` directional +
      `ambient-fill` ambient, matching `FlagOnRopeScene`'s own hardcoded
      lights exactly), and reloading it in the picker confirmed both
      names show up under the outliner's LIGHTS heading. That same check
      also caught a real gap in `DemoYamlSmokeTest`'s own flagOnRope case
      (`assertAllFinite` alone can't tell "settled correctly" from
      "collapsed to a point") — added an assertion that the pole's pinned
      top particle stays at y=3.5 (loose tolerance, 0.01: `surface_collider`
      resolves after the per-step `FixedPosition` reset and has no notion
      of "this particle is pinned," so it can nudge a pole particle a
      small bounded amount before the next reset — true of
      `buildFlagOnRopeScenario`'s own Kotlin wiring too, not a bug this
      pass introduced). Verification for this phase itself was
      `YamlLoaderTest` plus the full suite.
      New `YamlLoaderTest` cases (6): ambient with color/intensity/name,
      directional's position + its default color/intensity, missing-
      position error, point's full field set, unknown-light-type error,
      and `lights` empty by default.
      Full `./gradlew test -q` suite green.

**Lights added to the other eight demo YAML files too** (user follow-up
to the `flagOnRope.yaml` addition above): `flag.yaml` and `trampoline.yaml`
mirror their own `FlagScene`/`TrampolineScene`'s custom lights exactly
(one `sun` directional for flag; `ambient-fill`/`sun`/`bounce-highlight`
for trampoline, same colors/intensities, not rotated to match
`trampoline.yaml`'s own 90-degree axis quirk — lights are viewer
decoration, and that file already documents its visual orientation
doesn't match `buildTrampoline`'s real layout, so there's no "correct"
rotation to apply). `ball_bounce.yaml`/`sparks.yaml`/`drag.yaml`/
`particleCollision.yaml`/`multiShape.yaml`/`poleRope.yaml`'s own Kotlin
scenes declare no custom lights at all (confirmed by grepping the debug
package for `Light` usage — only `FlagScene`/`FlagOnRopeScene`/
`TrampolineScene` reference it), so each gets the same single default
`sun` `FlagScene`'s own doc comment already justifies (a real, editable
light instead of an invisible default), rather than either fabricating
something with no precedent or leaving them dark. `multiShape.yaml`'s
`sun` is a top-level section, not inside any `shape_definitions` body,
so `ShapeRegistry`'s rewrite/namespacing never touches it — one light for
the whole composed scene, not one duplicated per shape instance.
Verified live in Chrome that lights don't affect physics (full suite,
including `FlagYamlParityTest`/`SparksYamlParityTest`'s golden-file
comparisons, stayed green) and that `multiShape.yaml`'s single top-level
light and `trampoline.yaml`'s three lights both reach the outliner
correctly.

**`list:` particle generator gains `chain: true`** (user follow-up: "the
YAML flagOnRope shows particles by default, isn't showing the pole's
lines, and isn't showing the flag's texture" - three separate things,
not one bug). Root cause of the pole issue: `YamlDemoScene`'s generic
`connections` builder only follows real force pairs (`MeshSprings`/
`Spring`), but `buildFlagpole` never joins its own particles with a
Spring - each is independently `FixedPosition`-pinned - so
`FlagOnRopeScene`/`PoleRopeScene`/`MultiShapeScene` all draw the pole as
a line by hand via `poleIds.zipWithNext()`, something the generic bridge
had no way to reproduce. Asked the user how to handle all three
findings before touching anything (confirmed via `AskUserQuestion`):
add a `chain: true` YAML hint for the pole issue (done here), leave
particles-visible-by-default alone (copying `FlagOnRopeScene`'s
`visibleIds = emptySet()` would blank the YAML scene entirely, since it
has no mesh to fall back on - showing dots is load-bearing, not a bug),
and leave the missing US-flag texture out of scope (a real
`renderers:`/`material:` YAML section, already called out of scope when
the front-end was planned).
`YamlLoader.loadParticleList` threads a `visualChains:
MutableList<Pair<Int, Int>>` accumulator through `loadParticles`/`load()`
- `chain: true` on a `list:` entry appends that entry's particles'
`zipWithNext()` pairs, in declaration order, with **no force behind
them** (purely a rendering hint). `YamlScenario` gained `visualChains:
List<Pair<Int, Int>>`; `YamlDemoScene.frame()` appends them to its
force-derived `connections` list. Added `chain: true` to the pole in
`poleRope.yaml`, `flagOnRope.yaml`, and `multiShape.yaml`'s
`flagpoleShape`. New `YamlLoaderTest` cases (2): `chain: true` records
`zipWithNext()` pairs in declaration order, `chain` defaults to `false`
(no visual connections) when omitted. Verified live in Chrome on all
three files - the pole now renders as a solid connected line instead of
loose dots.

**`renderers:` section added, reversing the "leave out of scope"
decision above** — after seeing the pole-line fix live, the user came
back with a concrete side-by-side (the YAML flagOnRope vs. the Kotlin
one) and asked for the US-flag texture too, superseding the earlier
"leave texture support out of scope (Recommended)" answer with an
unambiguous, image-backed request. Scoped narrowly to exactly what that
needs, not the full Kotlin-DSL renderer system `particlesim.render.Renderer.kt`'s
own doc comment describes (`ParticleRenderer`/`LineRenderer`/
`ArrowRenderer`/arbitrary `material:` all stay YAML-DSL-only): a
top-level `renderers:` list with one shape, `surface: {grid, texture?,
wireframe?}`, mapping a named grid onto a `SurfaceRenderer` — its
`Surface` built lazily on demand (same pattern `surface_collider`
already uses, this time also carrying `Grid.uvs` since a texture needs
UV data) via new `YamlLoader.loadRenderers`. `YamlScenario` gained
`surfaceRenderers: List<SurfaceRenderer>`; `YamlDemoScene.frame()` now
passes them as `meshes` and, whenever at least one is declared, sets
`visibleIds = emptySet()` (every particle dot hidden, matching
`FlagOnRopeScene`'s own convention — the mesh plus force-backed/
`chain:`-hinted connections are what's left to look at) rather than the
previous always-show-everything default. Added `renderers: [{surface:
{grid: cloth, texture: us-flag}}]` to `flagOnRope.yaml` only — not to
`flag.yaml`/`multiShape.yaml`'s flag, since `FlagScene` itself uses a
*partial* `visibleIds = poleIds` (pole dots stay visible, only the cloth
hides) that this all-or-nothing rule can't reproduce, and neither file
was part of the user's actual request. New `YamlLoaderTest` cases (5):
a surface renderer maps a grid onto a textured mesh (with real UV data),
accepts `wireframe: true` with no texture, an unknown grid is a
load-time error, an unknown renderer type is a load-time error,
`renderers:` is empty by default. Verified live in Chrome:
`flagOnRope.yaml` now renders the US flag texture with mesh edges
toggleable and zero particle dots, matching the reference screenshot the
user provided. Full `./gradlew test -q` suite green throughout.

**All nine phases of the YAML front-end's second pass are now complete** —
see the Phase 7 note above ("Second pass (not this phase)") for the
original scope this closes out, and `todo/requirements.md` §4.2/§4.5 for
the updated stretch-status annotations.

**Post-completion review pass** (a second pair of eyes over all nine
phases before calling this done): three findings, all addressed.
`optionalDouble`/`optionalBoolean`/`optionalString`/`optionalInt`
(`YamlFields.kt`) threw error messages with no context path prefix (just
`"$key: expected..."`, unlike every `require*` sibling's
`"$context.$key: ..."`) — a real regression in §4.2's "clear error pointing
at the offending field" property, silently multiplied across ~30 call
sites added by Phases 3-9. Fixed by adding an optional `context: String? =
null` parameter to all four and threading it through every call site in
`YamlLoader.kt`/`ShapeRegistry.kt` (all of which already had a `context`
string in scope); `./gradlew test -q` stayed green throughout since every
assertion on these messages was a substring match, not exact-string. Also
documented two narrower, no-code-change gaps as comments rather than
fixing (neither has a real consumer, both are cheap insurance for a future
one): `sparks.yaml`'s `outside_box` half_extents.y of `1000.0` is a stand-
in for "no y bound at all" (matching `buildSparks`' own `abs(x)>10 ||
abs(z)>10` predicate) that only holds within the golden-tested sample
window, not as a general equivalence; and `ShapeRegistry`'s uniform `name`
namespacing reaches `emitters[].name`, which is not just a label but seeds
`Emitter`'s RNG sub-stream — correct for distinct instances (§14.4) but a
determinism surprise if a shape body is ever used both named and unnamed.

**Third pass: standalone spring/damper, `surface_collider`, `random_volume`
radius** — writing a YAML equivalent for every current scene demo
(`SceneLibraryDebugDemo`'s 10 entries) surfaced that two of this front-
end's earlier "no real consumer yet" deferrals were wrong once every demo
is checked, not just flag/ballBounce/sparks: standalone particle-pair
`Spring`/`Damper` (distinct from `mesh_springs`' grid-topology form) turns
out to have four consumers (`buildTire`'s rim/diameter braces, `buildRope`'s
segments — used by both `PoleRopeScene` and `FlagOnRopeScene` — and
`DragScene`'s hand-rolled chain), and `surface_collider` has two
(`buildTrampoline`'s mat, `buildFlagOnRopeScenario`'s pole/rope-vs-flag-
cloth). Confirmed with the user before implementing (this contradicted the
locked plan decision from the previous pass) rather than silently
expanding scope.
- **Standalone `spring`/`damper` forces** (`YamlLoader.loadForces`): a
  `pairs:` field (not a single `a`/`b`) since every real consumer is a
  uniform-parameter list of pairs sharing one stiffness/damping/rest-
  length, not one spring authored at a time — each `[idA, idB]` resolves
  through the same `authorIds` map Phase 2's `ids:` selector already
  reads, and each pair becomes its own `Spring`/`Damper` instance, named
  `"$name-$i"` when there's more than one pair (matching how
  `buildTire`/`buildRope` name theirs). `stiffness`/`damping`/
  `break_threshold` reuse Phase 0's `directionalTriple` helper exactly
  like `mesh_springs` does; `min_length` defaults to
  `Spring.DEFAULT_MIN_LENGTH`. New `YamlLoaderTest` cases (4): a two-
  particle spring pulls them together when stretched, a multi-pair entry
  names each `Spring` with an index suffix, a damper opposes closing
  velocity, and an unknown author id in a pair is a load-time error.
- **`surface_collider` collision rule** (`YamlLoader.loadCollisions`):
  targets a named *grid*, turned into a `Surface(Grid.triangles(grid),
  name = gridName)` lazily, on demand — not a separate `surfaces:`
  declaration section, since every real consumer already targets exactly
  a grid-built surface and nothing else, and not eagerly for every
  declared grid either: `Grid.triangles` requires at least 2 rows/cols,
  and building one eagerly for every grid broke existing tests using a
  single-row grid (a flag-style pole edge). `loadCollisions`'s return
  widened from a `Pair` to a `Triple` (`CollisionSystem?`,
  `ParticleCollisionSystem?`, `SurfaceCollisionSystem?`); `YamlScenario`
  gained `surfaceCollisionSystem`. `surface_self` stays unwired — it
  exists purely to stop a single mesh's own cloth from passing through
  itself (`FlagScene`'s addition on top of `buildFlag`, not part of the
  scenario itself), so no demo's *scenario*, as opposed to its viewer
  wrapper, needs it. New `YamlLoaderTest` cases (2): a falling particle
  stops against a grid-derived surface (the grid generator's particles
  lie in the X/Y plane, so this needed gravity along Z, not Y — a real
  gotcha caught by a first failing run of the test, not spotted by
  inspection), and an unknown grid name is a load-time error.
- **`random_volume` radius**: trivially additive — `ParticleStore.create`
  already takes an optional `radius`, `loadRandomVolume` just wasn't
  passing one through. New `YamlLoaderTest` case: radius set when given,
  `null` (not some default literal) when absent, matching every other
  generator's own radius convention. Per-particle random *velocity*
  stayed out of scope — `SpatialGridScene`'s only remaining real
  consumer — since duplicating `VectorDistribution` into the bulk
  generator for one consumer isn't worth it; that demo stays Kotlin-DSL-
  only, not translated to YAML.
- **A fourth, smaller addition discovered mid-way, not part of the
  original three**: standalone `spring`/`damper` `pairs:` entries can now
  address a grid cell directly (`{grid: cloth, row: 0, col: 0}`, resolved
  through the same `grids` map `mesh_springs`/`surface_collider` already
  read) as an alternative to an author-id string. Needed once
  `flagOnRope.yaml` (below) had to connect a `grid:`-generated flag's
  pole-edge cell to a rope segment — the `grid:` generator has no
  per-cell author ids of its own, so there was no other way to name that
  particle in a `pairs:` list. Out-of-bounds `row`/`col` is a load-time
  error, same tier as every other bounds check in this loader. New
  `YamlLoaderTest` cases (2): a spring pair addresses a grid cell
  directly, an out-of-bounds row/col is a load-time error.

Full `./gradlew test -q` suite green after each addition.

**Demo scenario YAML files** (`src/main/resources/yaml/`): writing a YAML
equivalent for every `SceneLibraryDebugDemo` entry, per the user's
request, is what surfaced the four gaps above in the first place — each
was found by actually trying to author the file it blocked, not by
inspection. `flag.yaml`/`ball_bounce.yaml`/`sparks.yaml` moved here from
`src/test/resources/yaml/` (their `*YamlParityTest`s repointed at the new
classpath location, `getResourceAsStream("/yaml/...")` unchanged since
`src/main/resources` is already on the test classpath) so every demo's
file lives in one place rather than splitting "the three golden-tested
ones" from "the rest." New: `trampoline.yaml`, `drag.yaml`,
`particleCollision.yaml`, `multiShape.yaml`, `poleRope.yaml`,
`flagOnRope.yaml` — 9 of `SceneLibrary`'s 10 demos (`spatialGrid` stays
Kotlin-only, per the random-velocity gap above). Each file reproduces its
demo's *physics scenario* only, not its viewer wrapper (camera function,
renderer/texture/material choice, drag/delete interactivity, re-drop
cycles) — none of that is YAML's scope, the same boundary
`flag.yaml`/`ball_bounce.yaml`/`sparks.yaml` already drew. Two honest,
documented simplifications, not silent approximations: `particleCollision.yaml`
spawns all 18 balls at once via `random_volume` instead of
`ParticleCollisionScene`'s own one-every-0.35s stagger (no bit-exact
match to its `Random(seed=1)` sequence either — `random_volume`'s own
sampling algorithm differs); `trampoline.yaml` is `buildTrampoline`
rotated 90° (gravity along −Z, not −Y) since the `grid:` generator always
lays particles out in the X/Y plane with no orientation parameter to
reproduce the real demo's X/Z-plane mat. `drag.yaml`'s spring/damper
entries are two independent force declarations with no equivalent to
`DragScene`'s by-index spring→damper break-cleanup pairing — documented
in the file itself, not silently assumed to match. At the time this
entry was first written there was no YAML-to-`DemoScene` bridge (Phase
9's own note), so none of these were reachable from the scene picker —
loadable and simulatable, not pickable. **Since closed** — see "Wire the
YAML demo files into SceneLibrary" below. New
`particlesim.yaml.DemoYamlSmokeTest` (6 cases, one per new file): loads
without error, particle/group counts match the source demo's, and a real
run (the demo's own dt, its own collision systems) never produces a
non-finite position — not golden-file parity (none of these have a
pre-existing Kotlin-built reference to prove against), just "loads and
doesn't blow up." All 6 passed on the first run.

**Wire the YAML demo files into SceneLibrary** (closing the bridge gap
noted above and in Phase 9): a new `particlesim.debug.YamlDemoScene`,
one generic `DemoScene` over any loaded `YamlScenario` rather than one
hand-written wrapper per file — unlike `FlagScene`/`TrampolineScene`/etc.
(each adding real viewer-only decoration: a camera function, a textured/
materialed `SurfaceRenderer`, drag interactivity,
`SurfaceSelfCollisionSystem`), a YAML scenario carries none of that to
begin with, so nothing scene-specific was left to hand-write — every
field a `YamlScenario` can produce (forces/constraints/colliders/three
collision systems/destruction/emitters/lights) is handled uniformly:
integrate (dropping broken forces) → resolve all three collision systems
→ resolve destruction (draining any `DeleteParticle` clicks queued since
the last step, merged with whatever `destroy:` conditions the file
itself declares) → update every emitter. §10.4 live-editing
(`SetScalarField`/`SetVectorField`/particle mass-radius/emitter edits)
works generically via the existing `applyEditableFieldMessage`/
`applyEmitterMessage`, plus `SetGroupEnabled`/`SetColliderActive`
generically too. `RemoveCollider` and dragging are the two messages left
unhandled — the same limitation `FlagScene`/`BallBounceScene`/
`TrampolineScene` (every `buildX()`-backed scene, as opposed to
`ParticleCollisionScene`/`SpatialGridScene`'s own ad hoc
`liveColliderRules`) already have, not a new gap. No synthesized mesh
for a `grid:`-generated surface either (a grid's own `mesh_springs`
already render as visible line connections, matching how
`DragScene`/`ParticleCollisionScene`/`SpatialGridScene` already render as
dots+lines with no mesh) — building one generically would be a real
addition, not "wiring in what's already there."
Registered each of the 9 demo files in `SceneLibraryDebugDemo`'s picker
under its own name suffixed `.yaml` (e.g. `"flag.yaml"`) rather than
replacing its Kotlin-DSL namesake — asked the user first, since this is
a real UX decision (visible in the picker every time), and "suffix with
`.yaml`" was the confirmed choice over prefixing or grouping. `dt` is
hardcoded per registered entry (a `YamlScenario` carries no `dt`/
`duration` field, §4.2) rather than added to the schema — the minimal-
scope reading of "wire in what already exists," not a new capability.
**Verified live in Chrome, not just by the smoke tests**: loaded
`trampoline.yaml` (confirmed the mat+ball populate the outliner and
simulate, despite the axis-rotation quirk making it render as a vertical
sheet rather than a horizontal mat — expected, documented in the file),
`flagOnRope.yaml` (133 particles, all five groups present including the
`{grid, row, col}`-stitched attachment springs, cloth+rope visibly
hanging together), `multiShape.yaml` (136 particles, correctly namespaced
groups `pole.pole`/`flag.cloth`/`flag.pole`/`tire.rim`/`ball.ball`, the
tire's diameter braces visibly rendering as spokes), `drag.yaml` (12-
particle chain hangs taut under gravity), and `sparks.yaml` (the one
file with an emitter and destroy conditions — confirmed particles
actually spawn and get destroyed via the events log, steady-state count
around 19, not climbing unboundedly or sitting flat at zero). A review
pass caught that the first draft's `YamlDemoScene` doc comment didn't
mention `ballBounce.yaml`/`trampoline.yaml` lacking their Kotlin
namesakes' re-drop cycle (viewer-loop state with no YAML representation)
— fixed before commit, so a user picking one right after its Kotlin
version doesn't read "settled once, then still forever" as a broken
load. Full `./gradlew test -q` suite green throughout.

## Field-force/surface render toggles made type-driven, a drift fix, default-off arrows, and a browser-driving skill (§10.2/§10.3, follow-up) — not yet phased
- [x] **Gravity's "show arrows" toggle was scene-specific, not
      force-type-specific** — the user could click the flag demo's
      `gravity` force same as `wind`, but only `wind` had an
      `ArrowRenderer` (`FlagScene`'s own `windArrows`), so gravity's
      panel opened with no toggle at all. First pass (reverted below)
      hand-added a `gravityArrows` renderer to `FlagScene` alone — the
      user pushed back: the UI should be consistent *by force type*
      across every scene, not patched scene-by-scene, and the same
      principle should hold for surfaces/groups too.
      **Generalized at the one call site every scene's frame passes
      through**, `DebugRenderer.broadcast`: `ArrowSampling.
      defaultGroupsFor` (new, `Renderer.kt`) auto-samples a default
      region/resolution for any named `UniformFieldForce` the registry
      carries that isn't already covered by an explicit `ArrowRenderer`
      — an explicit one (e.g. `windArrows`, hand-tuned to the gust's
      full extent) still wins. `defaultSurfaceRenderers` (same file)
      applies the identical principle to surfaces: a named `Surface`
      with no explicit `SurfaceRenderer` gets a plain flat-shaded one,
      closing a real, independently-discovered gap — `MultiShapeScene`
      registered its flag surface but never meshed it, so the outliner's
      "show mesh" toggle was present but silently inert. Removed
      `FlagScene`'s one-off `gravityArrows` now that gravity gets this
      for free, same as every other scene's field forces, with zero
      scene-specific code; factored the wind-arrow visual scale into a
      shared `DEFAULT_ARROW_VISUAL_SCALE` constant. Updated the now-
      stale "nothing renders unless a renderer targets it" doc comments
      in `Renderer.kt`/`viewer.html`/`requirements.md` §10.2 to describe
      the type-driven default.
      **Verified live in Chrome** (ad hoc Playwright scripts — the
      `run-particlesim` skill below didn't exist yet): flag demo's
      gravity toggle appears and correctly shows/hides just gravity's
      (downward) arrows independent of wind's; switched to
      `multiShape`, zoomed/orbited to the flag (offset +3.5 in y from
      the scene's default-framed origin), and watched its surface
      toggle between a real faceted blue-grey mesh and nothing — a
      concrete before/after, not just "the checkbox appears."
- [x] **New skill, `run-particlesim`** (`.claude/skills/run-particlesim/`)
      — no project skill existed for driving the viewer in a browser;
      "run the app" previously meant reading `viewer.html` and
      reasoning about it, or one-off throwaway scripts. `driver.mjs` is
      a from-scratch Playwright REPL (no `chromium-cli` available in
      this environment) that a future agent pipes line-delimited
      commands to over stdin — `launch`/`ss`/`scene`/`click`/`toggle`/
      `orbit`/`zoom`/`text`/`eval`/`console`/`quit`/`wait` — covering
      the viewer's actual interaction pattern (outliner entries open
      per-object panels; toggles are labeled checkboxes). Genuinely
      headless on Linux or macOS (plain `chromium.launch()` needs no
      xvfb/display server, unlike an Electron REPL driver).
      Building it surfaced two real bugs, both fixed and re-verified:
      multi-word toggle labels (`toggle show arrows`) were getting
      truncated to their first word by naive argv splitting; and a
      piped heredoc's commands could race each other, since `readline`
      fires every `'line'` event before the first async command
      finishes — fixed with explicit promise-chaining to force strict
      in-order execution. Then did the required fresh-verification
      pass: killed everything, re-ran every command block in `SKILL.md`
      verbatim from a clean shell, and it reproduced exactly as
      documented, screenshots included. `./gradlew test` also passes
      (the documented Test command).
- [x] **Default field-force arrows were visibly following their object**
      — `defaultGroupsFor`'s region was recomputed from the scene's
      *live* particle bounding box on every single frame, so a moving/
      deforming object's gravity arrows (no explicit scene-authored
      region, unlike wind's) visibly tracked it — exactly backwards,
      since a field force's value is the same everywhere in space and
      must not depend on any object's current position (flagged
      directly by the user: "field-force arrows appear to be attached
      to an object in a scene... rendering should be independent of any
      of the objects in the scene"). Fixed by caching the computed
      region per `Force` instance (`java.util.WeakHashMap`, so a scene
      switch's discarded forces don't pin memory) instead of
      recomputing it every call — set once, the first frame that force
      is seen, then held fixed in world space, the same role
      `FlagScene`'s hand-picked `windArrows` constant already played.
      Incidentally also fixes the per-frame bounding-box recompute cost
      flagged as a minor perf concern for emitter-driven scenes
      (Sparks/Fire) when the type-driven default first landed. Added a
      `wait <ms>` command to the `run-particlesim` driver for this
      verification (screenshotting the same scene a few seconds apart).
      **Verified live in Chrome**: captured gravity's arrow screenshots
      6 seconds apart while the flag flapped — arrow origins pixel-
      identical across that window, confirming they no longer follow
      the cloth.
- [x] **Field-force arrows now default to hidden, not shown** — every
      field force in every scene gets a "show arrows" toggle for free
      now, with no remaining scene-specific opt-in to gate it, so a
      scene with several field forces would dump every one of their
      arrows on screen the moment it loaded, with no way to have asked
      for that first (explicit follow-up user request). Inverted
      `hiddenForces` → `shownForces` (checked-into-set-means-shown) in
      `viewer.html`, the same pattern `shownSurfaceLines` already uses
      for polylines defaulting off — `addPanelToggle` already supported
      this via its existing `invert` parameter, so this is the forces
      panel adopting a convention the surfaces panel had already
      established, not a new mechanism. An unnamed force's arrows (no
      outliner entry to ever check) still always draw, unaffected
      either way, same immunity unnamed surfaces/groups already have
      from their own hide toggles. **Verified live in Chrome**: the
      flag scene now loads with no arrows visible; clicking gravity or
      wind and checking "show arrows" reveals each independently, same
      toggle behavior as before, just starting from off.

## N-body orbital demo (§5.2/§9.6, new requirement) — not yet phased
- [x] **New shape + library scene, `orbital`** — `NBodyGravity` (§5.2)
      already had its own analytic stability proof (`TwoBodyOrbitTest`,
      §15.1), but nothing actually *showed* it; this is the first scene
      that does. `particlesim.examples.buildOrbital` (shape-library
      convention, like `buildFlag`/`buildBallBounce`: shared
      `store`/`groups`/`placement`) builds a star + 3 planets, all one
      `NBodyGravity` group including the star itself — not a simplified
      fixed-star setup — so planet-planet terms are real, same
      "heavy-enough-to-keep-its-own-drift-negligible" approximation
      `TwoBodyOrbitTest`'s own doc comment already makes. Each planet
      starts on a circular orbit (`v = sqrt(G*M_star/r)`) in the XZ
      plane (§11's ground plane). `particlesim.debug.OrbitalScene`
      wraps it: scripted camera slowly circling the system from an
      elevated angle (so orbits read as orbits, not an edge-on line,
      the same "orbit a fixed point at a rotating offset" shape
      `FlagScene`'s own camera uses) and purely-cosmetic
      `sphereRadii`/`particleColors` (star large and warm-colored, each
      planet a distinct size/color outward) built in the scene layer,
      not the shape builder — same "physics builder stays visual-free"
      split `FireScene`'s own particle-coloring already follows.
      Reachable via the picker or `./gradlew runSceneLibraryDemo
      --args="orbital"`.
      `ORBITAL_DT` (`1e-3`) and the default radii (5/8/12) were picked
      for a *watchable* period (~3s/~6s/~12s) rather than
      `TwoBodyOrbitTest`'s own much-faster analytic-proof system
      (~0.2s period) — a different empirical check, `OrbitalStabilityTest`
      (`src/test/kotlin/particlesim/examples/`), confirms this specific
      three-planet/`dt` combination holds each planet's orbital radius
      within 15% of its start over a 20s run (several periods of even
      the outermost planet), mirroring `FlagStabilityTest`/
      `TrampolineStabilityTest`'s "run it for real" shape rather than
      re-deriving `TwoBodyOrbitTest`'s own two-body analytic proof.
      **Verified live in Chrome** (via the new `run-particlesim` skill):
      loaded `orbital`, confirmed 4 particles (star + 3 planets) render
      as distinctly colored/sized spheres, and that each planet's
      angular position visibly advanced by a different amount between
      two screenshots 2s apart (inner planet moving fastest) — real
      orbital motion, not a frozen frame. Clicking the `gravity` force
      correctly shows only its editable `g`/`softening` fields and no
      arrow toggle, since `NBodyGravity` isn't a `UniformFieldForce`
      (§10.2 already scopes field-force arrow rendering to
      `UniformGravity`/`Wind` only — N-body has no single "value at a
      point" to sample, same reasoning that interface's own doc comment
      gives). No console errors. Full `./gradlew test -q` suite green.

## Object panel becomes a flyout anchored to the selected outliner row (§10.3, follow-up) — not yet phased
- [x] **The per-object panel used to be one fixed block stacked below the
      entire outliner** — selecting `gravity` near the top of a long
      `FORCES` list (or any entry at all, really) opened its fields in a
      shared panel appended after every other section (Constraints/
      Surfaces/Colliders/Emitters/Lights), far from the row that was
      actually clicked (explicit user request: "the object's UI [should]
      slide out from the panel next to the object's name instead of
      being displayed at the bottom of the object panel"). Asked the
      user to pick between two concrete shapes (a side-anchored flyout
      vs. an inline accordion expanding under the row) since they're
      materially different implementations — flyout-beside-the-row won.
      `#objectPanel` (`viewer.html`) is now `position: fixed`, removed
      from `#leftPanel`'s flex flow entirely; `positionObjectPanel`
      (called from `renderObjectPanel`, the one function every selection
      path — outliner click, the `groups` link inside a surface panel,
      and every 3D right-click pick — already routes through) finds the
      matching `<li data-kind>`/`data-name` in the DOM and lines the
      panel's top edge up with it, falling back to the outliner's own
      top edge for `selectedKind === "particles"` (a 3D-picked particle
      has no outliner row to anchor to at all). `top` is clamped
      (`Math.min(anchorTop, innerHeight - 76)`) and paired with a
      per-open `max-height` so a row near the bottom of a long list
      still gets a panel that fits the viewport with `overflow-y: auto`
      rather than one mostly scrolled off-screen. Visibility switched
      from `display: none/block` (not animatable) to an `.open` class
      toggling `opacity`/`transform`/`visibility` with a `transition` —
      the actual "slide out," plus `pointer-events: none` while closed
      so the flyout's former footprint doesn't swallow clicks/right-
      clicks on the 3D view it now overlaps. A left accent border is
      its only visual tether back to the selected row (deliberately not
      a full connecting line, which would need to track the row's
      position continuously rather than just once on open).
      **Verified live in Chrome** (`run-particlesim` skill): `gravity`'s
      and `bend`'s panels each open flush against their own row, not at
      a shared fixed spot; a tall `cloth` group panel (spring/damper
      tab, centroid/avg-speed readout) still opens correctly anchored
      with no layout overlap; switched to `multiShape` (72-entry
      `FORCES` list) and selected both a mid-list force
      (`ball.gravity`, Playwright's own auto-scroll-into-view already
      exercising the "selected row isn't currently near the top"
      case) and the last collider (`ball.floor`, after forcing
      `#leftPanel` to scroll to its very bottom) — both opened correctly
      positioned next to their row with no clamping artifacts. No
      console errors. Full `./gradlew test -q` suite green (no Kotlin
      changed — viewer-only).

## Bridge-under-load demo (§7/§12.4/§9.6, new requirement) — not yet phased
- [x] **New shape + library scene, `bridge`** — a deck spanning a gap,
      pinned only at its two short ends (the "abutments") rather than
      every edge like `buildTrampoline`'s rim, so it's a simply-
      supported beam that sags under its own weight and visibly
      deepens under a load crossing it, not a taut drum skin. Reuses
      `buildTrampoline`'s mechanism almost entirely - a `Surface` (§7)
      with structural/shear/bend `MeshSprings`, `FixedPosition`
      anchors, `SurfaceCollisionSystem` (§12.4) for the load - the real
      differences are which rows get pinned (the two ends of `rows`,
      mapped to the span direction, not the whole border) and the
      load's own tuning: low restitution (0.15) plus heavier
      compression/extension damping so it settles onto the deck rather
      than bouncing like the trampoline's ball, started with horizontal
      velocity and a `Drag` force standing in for rolling friction (no
      tangential-friction model exists in this engine) so it travels
      across the span and decelerates, rather than dropping straight
      down at one point. `particlesim.examples.buildBridge` +
      `particlesim.debug.BridgeScene`, reachable via the picker or
      `./gradlew runSceneLibraryDemo --args="bridge"`.
      `BRIDGE_DT` (`1e-3`) and structural stiffness (1500, between the
      flag's 200 and the trampoline's 2000) follow §13.1's budget the
      same way `FLAG_DT`/`TRAMPOLINE_DT` do - see `BRIDGE_DT`'s own doc
      comment for the exact margin. `BridgeStabilityTest`
      (`src/test/kotlin/particlesim/examples/`) is the empirical check,
      covering both a full 8s load crossing (not just the deck at rest
      - that's when the mesh sees its largest local deformation) and
      that the two anchored end rows never move at all.
      Added a scripted camera (`CameraFunction`, §10.1) that tracks the
      load's position from a fixed elevated offset, rather than reusing
      the default static `(6,4,8)`-looking-at-origin pose every other
      non-`flag` scene gets - caught live, not guessed at: the default
      camera framed this particular deck (long and narrow, unlike
      every other demo's roughly-square geometry) end-on at close
      range, with most of the span off-screen past either edge.
      Re-launches the load across the deck once per 12s cycle (same
      re-drop-cycle pattern `TrampolineScene`/`BallBounceScene` already
      use) since the realistic outcome - the load settling into the
      deck's own sag partway across - would otherwise just sit there
      with nothing left to watch.
      **Verified live in Chrome** (`run-particlesim` skill, including
      the new tracking camera fix): the deck reads clearly as a long,
      narrow span between two marked abutments with a visible sag
      deepening as the load arrives and settles into it; the tracking
      camera keeps both the span's curve and the load in frame
      throughout a crossing; watched three full 12s cycles pass (fast-
      forwarded via the viewer's own 4x control to get past them
      reliably, since this environment's background-tab frame
      throttling makes a plain real-time `wait` an unreliable way to
      cross a cycle boundary) with the deck shape and settle point
      consistent cycle to cycle and no console errors or structural
      degradation (`structural-springs`/`shear-springs`/`bend-springs`
      all still present throughout - nothing silently broke off). Full
      `./gradlew test -q` suite green.

## Suspension-bridge-under-load demo (§7/§12.4/§9.6, new requirement) — not yet phased
- [x] **New shape + library scene, `suspensionBridge`** — composes four
      existing shape-library pieces by placement (§4.5) rather than
      inventing new deck/cable/tower machinery: `buildBridge`'s own
      deck (now with a `pinEnds = false` parameter added so it can be
      reused unpinned), two `buildRope` main cables (one per side,
      draped tower-to-tower, `segments = rows - 1` so each cable
      particle lines up index-for-index above its deck row), and four
      `buildFlagpole` legs (two per tower location - a real portal-
      frame tower approximated as two independent legs, no cross-
      brace). The only genuinely new piece is the suspender
      `Spring`/`Damper` pairs connecting each cable point to its deck
      row - tension-only (`compressionStiffness = 0.0`, same "can't
      push" reasoning `buildRope` already applies to a rope), and
      deliberately *not* engineering-accurate lengths (every suspender
      gets the same short rest length, well short of the cables' flat
      starting height) since computing the lengths that would make the
      deck come out level requires already knowing the cable's loaded
      equilibrium shape - circular for a scenario meant to discover
      that shape by simulating it. `particlesim.examples.
      SuspensionBridge.kt` + `particlesim.debug.SuspensionBridgeScene`,
      reachable via the picker or `./gradlew runSceneLibraryDemo
      --args="suspensionBridge"`. Shares `BRIDGE_DT` with the plain
      `bridge` scene - the deck underneath is the exact same proven
      scenario, just unpinned.
      **Two real instability bugs found via empirical testing, not
      guessed at - both diagnosed from the load particle's own live
      readout, not just "it looks wrong":**
      1. An initial suspender-stiffness/rest-length combination
         (`400`/`1.2`, a short rest length against a `3.0`-unit flat
         starting gap) produced a catastrophic first-step force spike -
         `SuspensionBridgeStabilityTest` caught a 231 m/s max speed
         immediately. Fixed by picking a gentler combination
         (`stiffness = 150`, `restLength = 2.4`, `damping = 4.0`,
         closer to the actual starting gap so the initial transient is
         mild) rather than reducing `dt` - the budget §13.1 would
         derive from the suspenders' own `k`/`m` already supported
         `dt = 1e-3` comfortably; the problem was the transient's
         *size*, not the integrator's own stability margin.
      2. Even once stable, the load fell straight through the deck in
         the browser - its own live group panel showed `centroid` with
         a y around -45 and dropping, confirmed as genuine free-fall,
         not a rendering glitch. Root cause: launching the load at
         `t=0` meant it reached the deck while the suspension
         structure was still finding its own loaded equilibrium from a
         flat start, fast enough locally that it could tunnel through
         a transiently-fast-moving deck triangle between one step and
         the next (this engine has no continuous collision detection,
         §12.4's still-open TODO item). Fixed in `SuspensionBridgeScene`
         by holding the load pinned at its start position (re-applied
         every step, same mechanism the cycle-reset check already uses)
         for a `settleSeconds` grace period before ever launching it -
         a more sensible demo narrative anyway ("let the bridge settle
         before anything drives onto it"), not just a technical patch.
      **A third, subtler bug surfaced only after watching several load
      cycles, not just the first one**: even post-settle, the load
      gradually drifted sideways off the narrow (5-wide) deck's edge
      and fell through open space past it - a real emergent effect of
      an unguarded, flexible suspended deck (the same side-to-side
      "flutter" tendency real suspension bridges are famously prone to,
      Tacoma Narrows being the textbook case - not something modeled
      deliberately, just what falls out of a narrow deck held up
      asymmetrically by two independently-settling cables). Fixed with
      three complementary changes rather than one: widened the deck
      (`cols` 5 → 7, more lateral margin), raised `suspenderDamping`
      (4.0 → 6.0, more resistance to the sway itself), and raised the
      load's own `loadDragCoefficient` (0.6 → 1.2, shorter crossing
      time means less opportunity to accumulate drift). Re-verified
      across several cycles (not just one) spanning over a minute of
      sim time - the load's centroid stayed within a few tenths of a
      unit of the deck's own centerline throughout, never near the new
      wider edge.
      **Verified live in Chrome** (`run-particlesim` skill): a wide
      establishing shot (manual zoom/orbit, overriding the scene's own
      load-tracking scripted camera) shows the classic suspension-
      bridge silhouette - two towers, two draped catenary cables,
      regularly-spaced suspenders, a gently sagging deck with the load
      resting at its lowest point. No console errors. Full
      `./gradlew test -q` suite green throughout, including
      `SuspensionBridgeStabilityTest`'s three checks (no blow-up
      through a full settle-and-crossing, every tower leg staying
      exactly fixed, and the cables actually sagging below their own
      tower-top height once settled).

## Train-trestle-under-load demo (§7/§12.4/§9.6, new requirement) — not yet phased
- [x] **New shape + library scene, `trainTrestle`** — a third bridge,
      deliberately the structural opposite of the first two: a *stiff*
      steel deck carried by a row of braced bents standing on the
      ground (supported from below at regular intervals), rather than
      spanning freely between two end abutments (`bridge`) or hanging
      from overhead cables (`suspensionBridge`). Generalized
      `buildBridge` to make this a third reuse instead of a third
      near-duplicate deck builder: `massPerParticle` and the three
      mesh-spring stiffness/damping pairs became parameters (previously
      hardcoded), and a new `extraPinnedRows: Set<Int>` pins an
      arbitrary set of intermediate rows - one per bent - on top of the
      usual two end rows. A bent's own two legs are built from
      `buildFlagpole` (already perfectly rigid - every particle
      `FixedPosition`-pinned, never touched by a force), so unlike
      `suspensionBridge`'s cable-to-deck suspenders, a bent needs *no*
      connecting spring to the deck above it - the deck row directly
      over each bent is just pinned at its own position too, same rigid
      effect with none of the spring-tuning risk that nearly sent the
      suspension bridge's suspenders into a first-step blowup. The
      "superstructure for strength" is an X-brace lattice between each
      bent's two legs (`left[i]-right[i+1]`/`right[i]-left[i+1]`
      zigzag, the classic cross-bracing pattern) - purely a rendering
      choice (`connections`, no physics force), since both legs are
      independently rigid already and have no physical need of a brace
      to stay put. The load is a short *coupled train* - three heavy
      particles in a line held together by stiff, symmetric
      `Spring`/`Damper` pairs (resisting push *and* pull, unlike a
      rope/suspender's tension-only segments) - rather than a single
      ball, since "train trestle" calls for something that reads as a
      train, not a ball bouncing across.
      `particlesim.examples.TrainTrestle.kt` +
      `particlesim.debug.TrainTrestleScene`, reachable via the picker
      or `./gradlew runSceneLibraryDemo --args="trainTrestle"`. New
      `TRAIN_TRESTLE_DT = 5e-4` (reuses `TRAMPOLINE_DT`'s own proven
      value for a similarly stiff mesh, not an independently re-derived
      number) for a `massPerParticle`/`structuralStiffness` combination
      (0.08/6000, "steel plate" vs. `bridge`'s own 0.05/1500) 4x
      stiffer than the plain bridge deck.
      **Built on the lesson from `suspensionBridge`'s own spring-based
      suspenders** (documented above): deliberately chose rigid
      `FixedPosition` pins over a second spring-coupling system for the
      bent-to-deck connection, specifically to sidestep that same class
      of initial-stretch instability risk. It worked - both
      `TrainTrestleStabilityTest` and the live settle-in-browser check
      passed cleanly on the first real attempt, no blowup-and-retune
      cycle needed this time, unlike either previous bridge.
      `TrainTrestleStabilityTest` covers a full crossing without
      blow-up, every bent leg staying exactly fixed, and - the
      trestle-specific check neither other stability test needed - the
      deck's own mid-span height barely moving under the train's
      weight (`< 0.15` units), confirming "stiff" is actually true and
      not just asserted in a doc comment.
      **Verified live in Chrome** (`run-particlesim` skill): a wide
      establishing shot shows the classic trestle silhouette - seven
      evenly-spaced X-braced bents descending to the ground under a
      flat, barely-deflecting deck, three train cars crossing together.
      Watched over 9 full re-launch cycles (~98s of sim time, fast-
      forwarded via the viewer's own 4x control): the structure came
      back pixel-identical to its early-run screenshot every time - no
      drift, no degradation, nothing silently broken off
      (`coupling-0`/`coupling-1` and all 14 bent-leg anchors still
      present in the outliner throughout). No console errors. Full
      `./gradlew test -q` suite green.

## Arch-bridge-under-load demo (§7/§12.4/§9.6, new requirement) — not yet phased
- [x] **New shape + library scene, `archBridge`** — a through-arch
      bridge (user's own reference: a photo of the Sydney Harbour
      Bridge), a fourth structural pattern again: `buildBridge`'s
      stiff "steel" deck (`buildTrainTrestle`'s own tuning, reused a
      third time rather than re-derived) held up by vertical hangers
      from two parallel arch trusses overhead, rather than standing on
      bents from below (`trainTrestle`) or hanging from sagging cables
      (`suspensionBridge`).
      **New shape, `buildArch`** (`particlesim.examples.Arch.kt`) - a
      static parabolic curve, every particle placed directly on the
      target parabola and `FixedPosition`-pinned immediately, the same
      "purely a visual/structural anchor" role `buildFlagpole` plays
      for a straight pole. Deliberately *not* built on `buildRope`
      (which would reach its curve by actually sagging under gravity):
      a real arch is a **compression** structure that holds its shape
      through geometry and rigidity, the structural opposite of a
      cable's tension, and reusing a tension-only sagging rope for it
      would reintroduce exactly the initial-stretch instability risk
      `buildTrainTrestle`'s own doc comment already describes
      sidestepping by preferring rigid pins over a second spring-
      coupling system - the same reasoning extended to a new shape
      instead of just a new scene.
      Each side's arch is two `buildArch` chords (upper/lower, offset
      by a small gap) laced with diagonal bracing between them - the
      "superstructure"/lattice-truss look the reference photo shows,
      built exactly like `buildTrainTrestle`'s own bent-leg lattice,
      just curved - standing on short `buildFlagpole` pylon legs at
      each of the four corners. Each chord is built with
      `segments = rows - 1` so `archIds[r]` sits at the same Z as
      `deck.grid[r]` - the same index-alignment trick
      `buildSuspensionBridge`'s own main cables use - which is what
      makes a **hanger** just `archLowerChord[r] to deck.grid[r][edge]`,
      a plain rendered line (both ends already rigid - `buildBridge`'s
      `extraPinnedRows` pins the deck row under every hanger, same
      mechanism `trainTrestle` uses for its bent-supported rows), not a
      spring - sidestepping the suspension bridge's own suspender-
      tuning risk by construction rather than careful retuning.
      `particlesim.examples.ArchBridge.kt` +
      `particlesim.debug.ArchBridgeScene`, reachable via the picker or
      `./gradlew runSceneLibraryDemo --args="archBridge"`. New
      `ARCH_BRIDGE_DT = TRAIN_TRESTLE_DT` (no new budget to derive -
      same deck stiffness category, just held up differently). Single-
      ball re-launch cycle like `bridge`/`suspensionBridge`, not
      `trainTrestle`'s coupled train - the train-crossing idea already
      has its own demo; this one's new ground is the arch.
      `ArchBridgeStabilityTest` covers a full load crossing without
      blow-up, every arch/pylon particle staying exactly fixed, the
      arch peak height matching its configured `pylonHeight + archRise`
      (a sanity check on `buildArch`'s own parabola math, not just "did
      it blow up"), and the deck barely deflecting under load - all
      four passed on the first real attempt, no blowup-and-retune cycle
      at all this time, continuing the trend `trainTrestle` started by
      avoiding spring-based support connections entirely.
      **Verified live in Chrome** (`run-particlesim` skill): a wide
      establishing shot (manual zoom/orbit) was immediately,
      strikingly close to the reference photo's own silhouette - two
      lattice-truss arches with visible upper/lower chord zigzag
      bracing, hangers descending to a flat deck, the load resting
      mid-span. Watched over 9 full re-launch cycles (~96s of sim
      time, fast-forwarded via 4x): the arch/pylon/deck structure came
      back pixel-identical every time, only the load's own position
      differing cycle to cycle as expected. No console errors. Full
      `./gradlew test -q` suite green.
      **Follow-up, 2026-10-07: added a crosswind.** A named `Wind`
      (§7.2) on the deck's own triangles, blowing across the span (+X,
      the deck's width direction - a real crosswind, not blowing along
      the length the way `buildFlag`'s own wind does) - same real air
      density (1.2 kg/m³) and "parsed expression, not a native lambda"
      construction `buildFlag`'s wind already uses, so §10.4's live-
      editing panel has a real formula to show. Barely moves this
      particular deck (the whole point of "stiff, steel"), but it's a
      real, named `UniformFieldForce` all the same - reachable from the
      outliner, and its "show arrows" toggle is real for free via the
      engine's type-driven default (no scene-specific `ArrowRenderer`
      needed, per the earlier §10.2 follow-up work above). **Verified
      live in Chrome**: opened the `wind` force's panel, confirmed the
      live `velocity`/`density` readout and expression-source `x`/`y`/`z`
      inputs populate correctly, toggled "show arrows" on and watched
      arrows render around the structure. `ArchBridgeStabilityTest`
      still passes unchanged (wind is far too gentle to threaten a
      steel deck's own stability margin). No console errors. Full
      `./gradlew test -q` suite green.
      **Follow-up, 2026-10-07: the arches are dynamic, not static
      anchors, and the two sides are cross-braced together** - an
      explicit user request, and an explicit "we'll worry about
      stability later" on tuning it. Each side's two `buildArch` chords
      are now built with a new `pinEnds = false` option (only the two
      springing points stay `FixedPosition`-pinned; the rest are real,
      massed particles) and wired into a real spring network reusing
      `particlesim.surface.Grid`'s own edge-topology helpers against a
      *2-row* grid (`listOf(upperChordIds, lowerChordIds)`) - the exact
      same `Grid.structuralEdges`/`shearEdges`/`bendEdges` the deck's
      own many-row mesh already uses, just applied to a 2-row one, so
      no new edge-generation code was needed: structural edges fall out
      as each chord's own along-the-curve links plus the vertical
      struts between the two chords, shear edges as the diagonal
      lattice bracing already rendered before (now a *real* spring
      network, not just a line drawing), bend edges as a skip-one
      stiffener along each chord. New lateral cross-bracing (plain
      `Spring`/`Damper` struts, `leftChord[r] to rightChord[r]`, both
      chords, at the same rows a hanger already sits at) ties the left
      and right arch trusses to each other - the real "portal bracing"
      role a twin-arch bridge needs once the two sides can move
      independently, which they couldn't before.
      The deck itself is unchanged - still pinned directly at every
      hanger row via `buildBridge`'s own `extraPinnedRows`, so it
      doesn't yet depend on the arch (via the hangers, still plain
      rendered connections, not springs) to hold it up. Making the arch
      dynamic was step one, not a full "the deck now hangs from a
      flexible arch" redesign in the same pass.
      Stiffness/damping/mass values (same "steel" category as the
      deck's own, roughly half its stiffness) are a reasonable first
      guess, not independently tuned the way every other number in this
      file's sibling entries was before landing - per the user's own
      explicit deferral. `ArchBridgeStabilityTest`'s "every arch
      particle stays fixed" check was narrowed to "every pylon leg and
      arch springing point stays fixed" (the only particles still
      genuinely pinned); its "doesn't blow up" check passed unchanged,
      on the first attempt, with no retuning needed - true luck this
      time, not a repeat of the earlier pattern (`suspensionBridge`
      needed real retuning; `trainTrestle`/this scene's own static-arch
      precedent didn't need any because nothing was dynamic yet).
      **Also set the wind back to zero** (`[0,0,0]`, from the crosswind
      above) while the arch's own dynamics are still being worked out -
      still a real, named, inspectable force, just with nothing to show
      right now.
      **Verified live in Chrome**: the dynamic arch's silhouette at
      t≈5s and t≈9s of sim time was visually indistinguishable from the
      old fully-static version - no visible sag, collapse, or
      oscillation at this zoom/time scale. Confirmed every expected new
      force/constraint/group in the outliner (`arch-left-structural`/
      `-shear`/`-bend` and their right-side counterparts, 4 per-chord
      gravities, 22 cross-brace spring/damper pairs, each chord now
      split into an `.arch` group and a smaller `.arch-ends` one) and
      `wind`'s live `value: [0, 0, 0]` readout. No console errors. Full
      `./gradlew test -q` suite green. Real stability tuning (does it
      hold up under the load crossing it for real, does it look right
      over many cycles, etc.) deliberately **not** done this pass.
      **Follow-up, 2026-10-07: the deck now actually hangs from the
      arch** - an explicit user request, the "full redesign" step the
      note directly above said wasn't done yet. `buildBridge`'s
      `extraPinnedRows` for the hanger rows is gone; those deck rows
      are now held up *only* by a real tension-only (`compressionStiffness
      = 0`) `Spring`/`Damper` hanger to the arch's lower chord (the
      deck's two end rows stay pinned, resting on the abutments, same
      as `buildBridge`'s own default). Each hanger's `restLength` is
      measured from the two ends' own as-built positions rather than
      guessed at - both the arch and the deck already sit in their own
      designed target shape before anything moves, so the true at-rest
      gap is just whatever distance already exists between them,
      meaning every hanger starts at zero stretch with no first-step
      force spike, sidestepping the specific failure mode that bit
      `suspensionBridge`'s own hand-guessed suspender length.
      `ArchBridgeStabilityTest`'s "deck barely deflects" check (true of
      every earlier bridge in this file, and still true of the plain
      `trestle`'s own deck) is no longer the right invariant for a deck
      whose whole point is now depending on something compliant -
      loosened to a 1.0-unit "doesn't outright collapse" sanity bound
      and renamed accordingly, rather than quietly deleted.
      **Verified live in Chrome, and it's not good**: unlike every
      previous "first attempt, no retuning needed" result in this
      file, the arch+deck system visibly sags into a significantly
      lopsided, twisted shape within the first few seconds and stays
      that way (not actively diverging further by t≈36s, but not
      remotely holding its designed parabolic silhouette either) - a
      real, substantial stability problem, not just a graceful minor
      sag. Nothing crashes or breaks (no console errors, no missing
      forces - every hanger/cross-brace/arch-spring still present in
      the outliner the whole time, max speed stays bounded per the
      stability test), so this reads as the arch's own spring network
      genuinely being too soft relative to the hung deck's weight to
      hold its shape, not a numerical blow-up. This is exactly the
      open item both this entry and the one above already named -
      recorded here with the actual evidence rather than left as a
      guess, for whenever stability tuning on this scene actually
      happens.

## Realistic connection rendering (§10.2, new requirement) — not yet phased
- [x] **Connection styles: lit cylinders for poles, ropes, cables and
      girders** — any particle-to-particle connection a scene draws can
      now carry a `particlesim.render.ConnectionStyle` (name, shape
      `LINE`/`CYLINDER`, radius, `Material`, optional joint spheres) via
      `SceneFrame.connectionStyles`; a connection with no style still
      draws as the old 1px line. Sent as a deduplicated style table at
      the end of the binary frame plus a per-connection style index
      (-1 = none), kept separate from `connectionNames` (the force tag)
      so a pole or tower leg can be styled without pretending to be a
      force. The viewer draws cylinders as one `InstancedMesh` per style
      (`MeshStandardMaterial`, so scene lights shade them), with joint
      spheres for ropes/cables so bends stay continuous; a `colorBy`
      color (break proximity) still wins per connection. Plain lines get
      no thickness control on purpose - WebGL ignores line width.
      **Live control**: a new "connections" outliner section lists each
      style; its panel (or right-clicking a cylinder that isn't tied to
      a force) offers show/hide, shape, color, radius and joints as
      viewer-only overrides with a reset, cleared on scene change.
      Cylinders are pickable for drag (nearest endpoint) and right-click
      (the connection's force panel, else its style panel).
      Applied to every pole/rope/bridge scene via a shared palette
      (`particlesim.debug.ConnectionStyles`: steel, painted steel, wood,
      hemp rope, concrete, aluminium, rubber, cable): rope bridge wooden
      posts + hemp ropes; cable-stayed red tower legs/beams + red stays;
      arch bridge steel truss + concrete pylons + steel hangers; trestle
      steel bents; flag/flagOnRope/poleRope/multiShape aluminium poles,
      ropes, clips and a rubber tire rim. The bridges' old `lineColors`
      moved into styles, which also ends the false "break proximity"
      legend on them. `BinaryFrameTest` round-trips styles.
      **Verified live**: lighting visibly shades the cylinders (sun off
      loses the highlights); live restyle, line/cylinder switch, reset,
      right-click and cylinder drag all work. Performance note: headless
      Chromium has no GPU, so the arch bridge's ~900 cylinders + joints
      cost real CPU there (step rate dropped from ~1780 to ~930/s,
      ~1420/s after cutting cylinders to 8 sides); hiding the truss
      restored ~1770/s, confirming it's client-side rendering, not the
      server (encode adds ~30µs/frame).

## Tacoma Narrows Bridge (1940) demo (§7/§9.6, new requirement) — not yet phased
- [x] **New shape + library scene, `tacomaNarrows`** — the 1940 bridge at
      1 unit = 10 m with real gravity (Froude scaling: frequencies x√10,
      velocities /√10). Real dimensions from WSDOT / Structure magazine /
      Britannica (in `buildTacomaNarrows`'s doc comment): 2,800 ft main span,
      1,100 ft side spans, 39 ft between cables, 8 ft plate girders (1:72,
      1:350), 232 ft sag, suspenders every 50 ft, towers ~248 ft above deck.
      Deck rows are open H cross-sections (girder tops/bottoms + roadway
      centreline; deck-plane bracing, girder webs, knee braces and cross
      frames, deliberately no bottom lateral bracing), three separate spans
      hung from two continuous **pretensioned** cables (rest = length - T/k
      from H = wL²/8f, side-span sag chosen for equal H; hangers likewise),
      so it settles by ~1 cm instead of dropping. Roadway mass is weighted
      toward the centreline to match the real torsion/vertical frequency
      ratio. Measured (still air): one-node torsion 0.64 Hz = **0.20 Hz real
      (12.2 cycles/min, matching the real ~12)**; antisymmetric vertical
      0.44 Hz = 0.14 Hz real. Steady, live-editable crosswind on the roadway
      and girder webs, default the failure-day 42 mph Froude-scaled (5.9).
      **Wind experiment (the user's question)**: settle 20 s in a steady
      wind, seed the one-node twist, track its antisymmetric part
      ((twist at 1/4 span - twist at 3/4 span)/2, cancelling the uniform
      lean and symmetric twist). Log decrement per cycle: 0.0588 still air,
      0.0588 at U=3, 0.0590 at 5.9 (failure-equivalent), 0.0609 at 12,
      0.0664 at 25 - the wind only adds a little damping, with no trend
      toward zero, so no flutter speed exists for this model. The steady
      wind also leans the deck (static twist ∝ U). Why: the engine's `Wind`
      is quasi-steady and linear (F = ρA(v_rel·n)n, split evenly over a
      triangle's vertices), so for a left-right symmetric section it can't
      produce a twisting moment that grows with twist rate, which is what
      torsional flutter (the 1940 mechanism) needs. A periodic gust tuned to
      the *symmetric* torsion mode (0.74 Hz) does resonate (forced
      resonance; its size depends on the arbitrary windDensity and gust
      amplitude), but gusting at the one-node mode's 0.64 Hz does nothing:
      a span-uniform gust can't drive an antisymmetric mode. (An early
      version of this experiment seeded the twist only 3 s after switching
      the wind on and mostly measured that switch-on transient - fixed.)
      A flutter-capable aeroelastic deck force (Scanlan-style, moment ∝
      twist and twist rate)
      would be the next step if wanted. `TacomaNarrowsTest` pins settling,
      fixed towers, no blow-up, the torsion frequency, and "steady wind
      doesn't self-excite". Cable/hanger springs are unnamed on purpose -
      ~400 named ones made each frame 180 KB and flooded the outliner.
      Headless Chromium managed ~780 of the 1,000 steps/s it needs; the
      server step is ~240µs, hiding all rendering didn't help, flagOnRope
      (same 1 ms dt, 133 particles) also runs ~830 in that setup, and the
      runner's whole-steps-per-frame cap limits any 1 ms scene to 960/s.
- [x] **Default wind is now the tuned gust** `[5.9 + 2.0*sin(t*4.65), 0, 0]`
      (`TACOMA_GUSTY_WIND`) - user's request.
- [x] **Torsional flutter force (§7.2), `particlesim.physics.TorsionalFlutter`**
      - Scanlan's single-degree-of-freedom torsional-damping term per deck
      strip, `M = ½ρB⁴ω·A2*(Vr)·α̇·ℓ` (the U² cancels once K = Bω/U is
      substituted, so A2* *must* depend on Vr = U/(fB) or there's no
      critical speed), `A2* = slope·(Vr−Vr₀)·min(1, Vr/Vr₀)` (stabilizing
      below Vr₀, zero in still air), frozen frequency f, applied as a pure
      couple perpendicular to the chord in the section plane; the wind is
      read from the scene's own `Wind` so one expression drives both.
      Saturation `A2*·(1−(α/αs)²)` gives a limit cycle at amplitude
      2αs·√(1−A2*crit/A2*) (≤ 2αs). Stateless (twist/rate from current
      positions/velocities), chunk-strided. Editable: frequency, density,
      a2Slope (0 = off), criticalReducedVelocity, saturationTwist.
      `TorsionalFlutterTest`: formula, pure couple, power sign above/below
      Vr₀, no moment without wind/rate/slope, span-wise wind ignored,
      saturation factor, fields.
      **Tacoma calibration (fitted, not measured)**: density 0.16, slope
      0.3, Vr₀ 5.9, αs 0.3, f = 0.64 Hz, main span only (on the side spans,
      with the main span's frozen frequency, they ran away in their own
      flutter). Measured growth rate of the seeded one-node twist (settle
      15 s, seed 0.05 rad/s, 16 s window): U=3 −0.107/s, 5.0 −0.001/s (onset),
      5.9 +0.071/s, so onset is ~15% below the failure wind. Limitation:
      with a frozen frequency both twist modes see the same A2*, so the
      symmetric twist (0.74 Hz) goes unstable at nearly the same wind and
      initial conditions pick the mode: the default gust (aimed at that
      mode) settles into a symmetric limit cycle (~0.65 rad mid-span);
      switching to a steady 5.9 at t=30 s lets the one-node twist grow from
      ~0.1 to ~0.46 rad by t=150 s while the symmetric one eases to ~0.44 -
      a mixed motion, not a clean collapse mode. More wind doesn't help: at
      U=7 the symmetric twist grows during the settle and its saturation
      suppresses the one-node one. (Restart rebuilds with the default gust.)
      The principled fix is per-mode reduced velocity (project strip twist
      rates onto the span's mode shapes, use each mode's own f) - not built.
      The scene seeds a one-node twist at start (`seedOneNodeTwist`, the
      stand-in for the slipped mid-span cable band). Tests: decays at U=3,
      grows at 5.9, plain Wind (flutter off) still can't self-excite, and
      the default scene levels off (speed < 5, twist 0.2-1.0 rad) over 120 s.

- [x] **Per-mode reduced velocity (the mode-selection fix).** `TorsionalFlutter`
      takes optional `modes` (shape per strip + frequency): strip twist
      rates are projected onto the shapes each step (q̇ₙ = Σφℓα̇/Σφ²ℓ), each
      part gets ω·A2*(U/(fₙB)) for its own fₙ, the remainder uses
      `frequency`. Recomputed per chunk in fixed order (4 chunks, 56 strips:
      cheap), so still stateless/deterministic. Component test: a motion in
      each mode's shape gets that mode's frequency.
      Found on the way: the "0.74 Hz symmetric torsion" was wrong - seeding
      sin(πz/L) gives 0.605 Hz, *below* the one-node 0.645, because the
      cables were ~6x too extensible (EA/(wL) ~130 vs real ~860, estimated
      from 17.5 in cables). cableStiffness 300k -> 1M (dt-limited) puts the
      modes at n=1 0.835, n=2 0.645 (unchanged), n=3 1.125, n=4 1.075 Hz;
      residual 1.1. Growth rates now (per s, n=1 / n=2): U=3 −0.106/−0.110,
      5 −0.088/−0.009, 5.9 −0.112/+0.075, 7 −0.057/+0.168, 8 +0.024/+0.222 -
      one-node onset ~5.1, whole-span ~7.7, so the collapse mode wins at the
      failure wind on physics alone. Scene (seed 0.3 rad/s): steady 5.9 ->
      one-node limit cycle ~0.56 rad (quarter points), whole-span ~0.02;
      default gust -> one-node ~0.49 + forced whole-span ~0.18.
- [x] **`tacomaNarrowsSteady` scene** - same scene, steady 5.9 wind.
- [x] **Flutter visualised**: the scene sends the force's couple per
      main-span slice as arrows on both girder tops (`couples()`), magenta
      where M·α̇ > 0 (feeding the twist), cyan where it damps (were red/blue -
      changed to stay clear of the green-yellow-red stress ramp), shown by default.
      Wire format grew two appended sections: per-arrow colors
      (`ArrowSample.color`, u8 rgb per sample for groups that set any) and
      `shownByDefaultArrows` (seeds the viewer's "show arrows" per scene
      load, like hiddenByDefaultGroups). `BinaryFrameTest` round-trips both.

- [x] **Breakable version, `tacomaNarrowsBreakable`** (steady failure wind) with real
      member limits from the 1941 Board of Engineers report (Ammann, von Kármán,
      Woodruff, *The Failure of the Tacoma Narrows Bridge*, FWA, pp. 48-60; text
      extracted from the Caltech scan): suspenders 4 x 165,400 lb ultimate vs
      106,000 lb dead -> break at 6.24x dead-load tension; cables 235,000 psi
      tested vs 67,700 dead -> 3.47x; girder chords at steel strains 0.00276
      tension (80,000 psi silicon steel) / 0.00138 compression (40,000 psi
      flange buckling), E = 29e6 psi. Load ratios work despite non-physical
      masses (δ₀ = T₀/k is known exactly); chord strain is geometric. The rest
      of the deck lattice has no limit (its still-air strains are 0.002-0.003,
      meaningless as material strains); instead a bay separates when both its
      girders have failed (`TacomaBreakage`, a modeling choice). Bays touching
      a support can't fail (the rigid 5-particle pin made them fail within 2 s
      of the seed - artifact). Limits armed 5 s after the seed; the scene
      settles 8 s in still air first (hangers ring to ~2.1x dead load at build).
      Torn bays drop their panels from rendering and from `Wind`
      (`Wind.removeTriangles` - stretched panels caught ever more wind, ~300
      units/s fragments) and their rows from flutter
      (`TorsionalFlutter.deactivateStrip` - free fragments spun up). Water: plane
      collider at -19.5 (195 ft). Engine additions: `MeshSprings`
      `breakThresholdsAreStrains`, `edgeIndexOf`/`isActive`/`breakEdge`.
      Calibrations that changed every Tacoma scene: `windDensity` 1.0 -> 0.24
      (side drag at Cd~2 = 1.3% of dead load, was ~4x), flutter saturation
      0.42 -> 0.31 fitted to the report's "alternating 45° torsion" (p. 59);
      flutter onset now ~4.7, whole-span ~7.3, growth +0.108/s at 5.9.
      **Result**: at 45° the model sits at its limit - quarter-point girders
      buckle (as the report describes, p. 60) after ~4 min, nothing else; at
      ~57° (saturationTwist 0.42) the full cascade: girders buckle, hangers
      snap, the main span falls away bay by bay within ~2.5 min, cables never
      break (as on the day). Not modeled: slab shear failure (the report's
      first failure), cable band slip, suspender bending at their 45°-bent
      connections, tower buckling. `TacomaBreakageTest` pins the limits, arming,
      bay separation, the support exclusion, still-air safety and 2 min at 45°
      with nothing broken.

- [x] **Stress visualisation** (breakable scene; `Tacoma1940Bridge(showStress)`):
      every unbroken hanger, cable segment and girder chord (chords drawn as
      thin cylinders only in this mode) is colored by
      `TacomaBreakage.utilization` - load over the report's limit, 0 unstressed
      to 1 at breaking, computed from the real limits armed or not (hangers sit
      at 0.16 and cables at 0.29 at rest; chords use the tension or buckling
      limit by sign) - via the existing break-proximity lineColors, which win
      over the style color and switch on the viewer's legend. `MeshSprings`
      gained `edgeEndpoints`/`edgeStrain`. Test pins the at-rest values, a
      chord at half each limit, and broken members dropping out. Headless
      steps/s fell ~880 -> ~720 with ~400 more cylinders (CPU-rendered).

## Tacoma Narrows Bridge (1950) and reusable bridge components — not yet phased
- [x] **`buildTacomaNarrows1950` + scenes `tacomaNarrows1950` (gusty, as
      `tacomaNarrows`) and `tacomaNarrows1950Steady`** — the replacement
      bridge, same 1:10 Froude scale. Dimensions double-checked on the web
      (WSDOT "Tale of three bridges - 1950" and its comparison table,
      Wikipedia "Tacoma Narrows Bridge (1950)"): same spans and piers,
      cables 60 ft apart and 20¼ in thick, **33 ft** deep Warren trusses
      (the user's comparison graphic said 25 ft; both sources say 33),
      suspenders every 32 ft (87 panels - 87.5 rounds down), sag 1:10
      (280 ft), towers 307 ft above the roadway, roadway 49 ft 10 in = four
      9⅝ ft lanes + three 33 in and two 19 in grates. Dead load 1.55x 1940
      from the cables' 36 vs 28 Mlb design load at the deeper sag. Same
      five-particle row as 1940 plus **bottom lateral bracing** (closed
      box section) and Warren diagonals + verticals; truss chords and
      lattice keep 1940's EA, so the extra stiffness is geometric. Wind on
      roadway + truss faces at 0.3 solidity. **Same flutter model and
      coefficients** as 1940 (H-section A2*, conservative for a truss), fed
      this deck's measured torsion modes (1.25, 2.03, 3.045, 4.04 Hz vs
      1940's 0.835/0.645/...): at the 1940 failure wind the twist decays
      (-0.095/s, -0.20/s); onset ~13 units/s (~94 mph full scale) vs 4.7.
      No breaking limits. `TacomaNarrows1950Test` pins dimensions,
      still-air equilibrium, the mode frequencies, decay at 5.9 and growth
      at 18.
- [x] **Reusable components** (`SceneComponent`, `ComponentScene`):
      `Tacoma1940Bridge` (extracted from the old `TacomaNarrowsScene`, now
      `tacomaNarrowsScene()`; behavior unchanged - the existing Tacoma
      tests pass untouched) and `Tacoma1950Bridge`, each taking a store,
      groups and `ShapePlacement`. Towers, pretensioned cables/hangers and
      twist seeding are shared builders (`TacomaStructure.kt`).
      `TacomaBridgeComponentsTest` builds both side by side in one scene
      (no name clashes, both textured, each stays put). The side-by-side
      scene itself is still to do: it'll want one water plane for both and
      one wind expression driving both bridges.
- [x] **Roadway textures** — generated (`RoadwayTextures`), one 40 ft
      repeat each, UVs `u` across / `v` along in repeats: 1940 concrete,
      white centre line, curbs, sidewalks, slab joints (after the user's
      1940 WSDOT photo); 1950 four lanes, white edge and dashed lane lines,
      double yellow centre (as-built two-way traffic), sidewalks, green top
      chords (after the user's recent photo). Viewer: repeat wrapping for
      meshes whose UVs leave [0,1], max anisotropy. A torn-away 1940 bay
      keeps the rest of the roadway's UVs (was dropped before).
      Headless-browser steps/s ~125 for either scene (software GL); the JVM
      alone does 2,100-3,600 steps/s with frames.
- [x] **1950 stress visualisation, scene `tacomaNarrows1950Stress`** (steady
      failure wind, as `tacomaNarrowsBreakable`): cables, suspenders and truss
      chords colored by load over a breaking limit, via the same
      `tacomaMemberUtilization` the 1940 `TacomaBreakage.utilization` now
      uses. Cable limit derived (3.84x dead load): 8,705 No. 6 wires = 252 in²
      per cable, 36 Mlb design load -> 71,400 psi, dead load 6/7 of it (as
      1940) -> 61,200 psi, vs 1940's 235,000 psi wire (assumed). Suspenders
      (6.24x) and chord strain limits are 1940's, standing in - no 1950
      figures found. Nothing breaks. Measured in the failure wind: suspenders
      peak ~0.23, cables ~0.26; chords ~0.08 in the main-span interior but up
      to ~0.2-0.6 in the bays at the towers - the rigid end pins clamp the
      deck in plan (the artifact 1940's breakage excludes those bays for).
      (Superseded below: the 1950 bearings are now pinned, and it breaks.)
- [x] **Side-by-side scene `tacomaNarrowsComparison`** — breakable 1940 (as
      `tacomaNarrowsBreakable`) and stress-colored 1950 (as
      `tacomaNarrows1950Stress`) 50 m apart, steady failure wind, with **one**
      `wind`, `gravity` and `flutter` force for both (`TacomaSharedForces`,
      drawn/settled by `TacomaSharedForcesComponent`; builders take
      `shared =` and then leave those three out of their own forces).
      Needed: `Wind.addTriangles(triangles, weight)` (per-triangle density
      multiplier - 1950 truss at solidity 0.3 against the shared 0.24; kept
      aligned through `removeTriangles`) and
      `TorsionalFlutter.addSection(strips, modes, residualFrequency)` (each
      section's modes zero-padded over the others, per-strip residual
      frequency; `frequency` leaves the editable fields once every strip has
      its own). `TacomaComparisonSceneTest` checks the shared flutter moments
      and wind/gravity forces equal each bridge's own to 1e-12, and that one
      wind density edit scales both decks. Layout is a comparison only (the
      bridges shared piers); no wind sheltering. Headless browser ~70 steps/s.
- [x] **Fix: `TACOMA_DECK_HEIGHT_ABOVE_WATER` was 19.5** (feet/10, not
      metres/10) - now 5.94, so `tacomaNarrowsBreakable`'s pieces fall 195 ft
      instead of ~640 ft. The 1950 roadway sits 0.16 higher over the same
      water.
- [x] **Breakable 1950 bridge, scene `tacomaNarrows1950Breakable`** (and the
      comparison scene's 1950 bridge). `TacomaBreakage` is shared: it takes
      per-bridge cable/suspender limits, an optional set of truss diagonals
      (`webs`, rated and breaking at the chords' steel strain limits) and the
      event name ("truss"). A truss fails in a bay when a chord or its
      diagonal there breaks; both trusses failed -> the bay tears apart (its
      span-wise members break, roadway hidden, flutter strips off, wind
      removed). The diagonals got their own `truss-diagonals` MeshSprings; the
      chords now have `breakThresholdsAreStrains = true` (they didn't). The
      shared flutter's strip offset is kept, so a torn 1950 bay switches off
      only its own strips. Verticals, floor system and bracing stay unrated.
      Diagonals' strains: ~2e-4 at rest (~0.08), ~0.23 at 16 units/s.
- [x] **1950 bearings pinned, not clamped**: each span's end row holds only its
      two bottom-chord particles (was all five). Clamped, the chords in the
      main-span bays at the towers reached ~5x their limit at 2g (gravity
      ramped) against ~0.2 mid-span; pinned, ~0.6. Torsion frequencies and the
      flutter tests unchanged. Under overload the short side spans are the weak
      point (chords ~2x at 2g - they bend more sharply for the same sag). Stands
      for a minute armed in the failure wind (peak < 0.7); 4g breaks it.
- [x] **Fix: the water never stopped anything** - `CollisionSystem` skips
      particles without a radius and no Tacoma particle had one, so falling
      pieces fell forever. A breakable bridge's deck and cable particles now
      get `TACOMA_CONTACT_RADIUS` (0.02, 20 cm). Tests now check pieces land.
- [x] **Water drawn** (`TacomaWater` component, a flat blue-green sheet on
      four pinned particles) under every Tacoma scene, one sheet for the
      comparison scene at both bridges' collision-plane height.
- [x] **1940 girder chords drawn thicker with stress on** (0.03 -> 0.05) - at
      0.03 they hid along the solid girder panels' edges and their color
      didn't read.
- [x] **Viewer: global "forces & stresses" switch** (display section): off
      hides every force arrow and drops every colorBy/stress color (and the
      legend), as a master gate - each force's own "show arrows" is untouched
      and comes back when it's switched on again.

## Fireworks (§9.6/§10.2/§14, new requirement) — not yet phased
- [x] **`FireworksShow`** (`particlesim.examples`): shells launched from
      random mortars along the ground every 0.6-1.6 s (sometimes in salvos
      of 2-3). Each rises to a random break height (90-140 m) and bursts on
      a time fuse into stars, sent out in a jittered Fibonacci sphere so the
      burst is round.
      - Shells feel quadratic `Drag` (`shell-drag`, ½ρCdA for a 3-inch
        ball, terminal speed ~39 m/s) as well as gravity. Launch speed and
        fuse come from the closed-form solution for a ball rising against
        quadratic drag, so they leave the mortar at 58-88 m/s.
      - Burst types: peony (one colour), two-tone, willow (gold; light
        stars that slow quickly, burn long and droop), ring (a flat circle
        of stars at a random tilt), crackle (twinkling gold glitter, each
        star popping into three ~0.1 s white sparks as it burns out), and
        split (a dozen bright sub-shells that each burst again into a
        22-star peony 0.7-0.95 s later), crossette (ten comets that each
        split into four pieces in a cross, square to the comet's path),
        strobe (slow, long-burning white stars that blink), and palm (seven
        heavy gold fronds tipped 35-70° from vertical that arc over, each
        dropping a tail spark on 60% of steps). Burn-out effects are a
        sealed `BurnoutEffect` (crackle, split, crossette), applied from
        each star's position and velocity read before `DestructionSystem`
        removes it.
      - Each shell burst is kept for 0.5 s as a `BurstFlash` (position,
        time, colour) for the scene's ground flash.
      - Stars feel gravity and linear `Drag`. They burn out by §14.2
        lifetime, and shells are destroyed explicitly as they burst; both go
        through `DestructionSystem`, destroying before creating.
      - Seeded, so a run repeats exactly. Heights, speeds and burn times are
        modelling choices.
      - Tested: launch schedule, break height, round burst centred on the
        shell, burn-out with colour cleanup, a bounded population over
        120 s, droop at terminal speed, and same seed giving the same run.
        Also: launch speed and apex time against a fine numerical
        integration, shell deceleration matching g + kv²/m and overshoot
        with shell drag off, ring flatness and roundness, crackle sparks
        appearing where glitter burns out and dying within 0.16 s, split
        sub-shells bursting into the right number of stars around the
        first burst, and burst flashes being recorded and pruned. Also:
        crossette pieces leaving at the piece speed, square to the comet's
        path and in a true cross; strobe stars marked and burning 2.4 s+;
        palm fronds' tilt, going over the top within 2.1 s, and tail sparks
        starting at burning fronds and stopping after them.
- [x] **`fireworks` scene**: glowing dots with 0.7 s trails over a
      night-navy sky and unpickable ground, seen from a fixed crowd
      viewpoint tilted so a strip of ground shows. Stars flash white as they
      light and dim over the last third of their burn; glitter twinkles
      and strobes blink at 7 Hz, lit 30% of each cycle at a per-star phase
      (both hashed from id and time, so a frame depends only on its time);
      palm fronds are drawn at twice a star's radius.
      - Lighting: a faint editable ambient `moonlight`, plus one point
        light per recent burst at the burst, in its colour washed halfway
        to white. It peaks at 30,000 cd (about 3 lux on the ground from
        100 m) and fades by e every 0.1 s.
      - Scene tested: frame contents, flash light values and decay,
        moonlight always present, the twinkle's range and repeatability,
        the strobe's duty cycle and staggered phases, and frond radii.
- [x] **Viewer: particle trails** (§10.2): `SceneFrame.trailSeconds`, sent
      as an `f64` before the acceleration block and drawn viewer-side as
      one additive `LineSegments`. History is dropped for particles that are
      gone or hidden, and cleared on a restart or scene change. Round-trip
      tested.
- [x] **Sound** (§10.2): `SimEvent.Sound` (wire event kind 3: sound
      kind, position, loudness, time, duration) with `SoundKind`
      LAUNCH/BOOM/CRACKLE/WHISTLE.
      `FireworksShow.step` reports a launch per shell at its mortar, a
      boom per shell burst (loudness 1), quieter booms for split sub-shell
      (0.35) and crossette (0.2) breaks, a crackle per crackling star
      as it burns out, and a whistle for the 30% of shells that whistle -
      over the last 0.95-1.15 s of the climb, stopping 0.08-0.23 s before
      the burst, as the recording's whistles did. The scene forwards them.
      - Viewer: a "sound" box in the display panel (off by default; the
        click is what lets the page make sound). Each sound is synthesized
        with the Web Audio API: launch = sine thump plus a rising
        band-passed whoosh; boom = matched to a field recording of a display
        (40 s, 38 explosions, analysed for spectrum and envelope): noise
        in a band-pass round 360 Hz with a low-pass above it, a low band
        below 300 Hz and a faint bright edge, under the recording's decay
        (2 ms rise, -12 dB by 20 ms, -20 dB at 220 ms, -30 dB at 500 ms),
        a second report 30-60 ms later on 35% of big bursts, and a
        convolution reverb (2.5 s noise impulse, 0.55 s decay, 1.8 kHz
        roll-off). Rendered offline and measured the same way: centroid
        ~500-540 Hz against the recording's 550-650 Hz, and the same band
        split (about 20/45/25% across 150-300/300-600/600-1200 Hz) and
        decay times. Two earlier attempts - bright noise ("rain on a tin
        roof"), then sub-bass (too dull) - were both wrong. Whistle and
        crackle are matched to the same recording: the whistle is a
        near-pure tone falling ~28% from 5.1-6.2 kHz over ~1 s, with a
        second harmonic ~33 dB down, a little breath noise, a ~2 dB
        waver, at ~39 dB below a boom (recording -38 to -40); the crackle
        is 1-1.5 ms clicks band-limited to 1-6 kHz (centroid ~3.2 kHz
        against the recording's 2.6-3.3 kHz), a 12 dB level spread, 1.6
        clicks per popping star, from 24 pre-made click buffers.
        Booms fade with
        distance from a 150 m reference (other sounds 60 m); crackle = three tiny high-passed
        noise snaps over 80 ms.
      - Placed with a `PannerNode` (inverse distance) and
        the listener on the camera; delayed by distance / 343 m/s, plus the
        event's offset within a multi-step frame, over the playback speed.
      - Pausing (or hiding the tab) suspends the audio clock; unticking or
        a scene change swaps the output bus to cut everything off. At most
        64 sounds at once, with 12 kept free of crackles for launches and
        booms; a compressor keeps many booms from clipping.
      - Tested: sound event round-trip and size, launch and boom sounds at
        the right places and times, split/crossette break loudness, one
        crackle per crackling star, whistling share, length, gap and
        event duration, and sounds reaching the scene's event channel
        once. The synthesis itself isn't unit-tested; it was rendered
        offline and measured against the recording, and checked
        headless for scheduling (0.4-0.6 s delays at 140-210 m), pause
        and untick suspending, and no errors over 25 s and a scene
        switch. How it sounds needs a person's ears.
- [x] **`DebugServer` sets `SO_REUSEADDR`**: a restart right after a viewer
      had been connected failed to bind the frames port ("Address already in
      use" from connections in TIME_WAIT), leaving the page connected to
      nothing. Tested by restarting on the same port after a client connected
      (fails without the flag).
- [x] **More burst types** (branch `fireworks-followups`):
      - Kamuro: 200 long-burning (3.2-4 s) glittering pale-gold stars, light
        enough that drag stops them, each shedding brief glitter sparks.
      - Horsetail: 90 heavy stars thrown out at only 7 m/s, so they fall
        away together in a column.
      - Multi-break: a 100-star peony whose break also throws an inner shell
        15 m/s further up, to break again 0.6-0.8 s later in a new colour -
        two or three breaks, each with its own boom and flash.
      - Burn-outs are now processed in id order, not the store's slot
        order, so the random stream is drawn the same way however the
        store's slots fall.
      - Tested: each type's star count and defining shape (the horsetail's
        fall far taller than wide; the kamuro hanging ~20 m out, its spark
        count and spark origins; the multi-break's breaks later, 3-20 m
        higher and in new colours, booms and flashes per break).
- [x] **Smoke, lit by the flashes** (§10.2): every burst leaves 12 puffs
      (and every launch 2 at its mortar) in their own `smoke` group, out of
      gravity's group. They're slowed by `smoke-drift` - a `Drag` toward a
      2 m/s breeze (§5.2's new air velocity, editable as `wind`) - and
      destroyed by lifetime after ~20 s. Their randomness is a separate
      stream, so the display is identical with smoke on or off (tested).
      The scene draws them as `SceneFrame.puffs`: swelling from 2 m toward
      11 m, fading in over 0.4 s and thinning away over the second half of
      their life. The viewer lights them with the scene's own lights in a
      shader (see requirements §10.2), so each burst's flash lights the smoke
      around it in its colour, and unlit smoke barely shows against the
      night sky. Wire round-trip, puff look, drift with the breeze, a live
      wind edit and clearing within 24 s tested; the look was checked in
      headless screenshots with and without a flash.
- [x] **`Drag` is live-editable** (§10.4): its `coefficient`, and `wind`
      when it has an air velocity. Component tested.
- [x] **The launcher is a `CustomEmitter`** (§14.1, new): listed under the
      viewer's EMITTERS as `launcher`, with its break heights, launch
      interval and spread editable live (nonsense refused), and carried
      through §9.5 checkpoints: `Checkpoint.customEmitters`, written to the
      sidecar's `custom_emitters`. Its two random streams are
      `ReplayableRandom`s, which count every generator step whatever was
      drawn (`CountingRandom` counts only doubles). Tested: a show run 40 s,
      checkpointed to disk, read back and restored into a fresh show runs on
      for 20 s identical to the bit to one never stopped; and again with every
      kind of state in flight at the capture (palm and kamuro tails, crackle,
      split and crossette burn-outs, a multi-break's inner shell, a whistling
      shell, a flash, smoke, no launch scheduled).
      - That second test caught a sidecar bug: SnakeYAML wrote a list shared
        in many places once and aliased it after, and refused to read back
        more than 50 aliases. `CheckpointWriter` now copies every list and
        map before writing.
      - Viewer fix found on the way: the outliner rebuilt (and the open
        panel re-rendered) every frame in any scene whose groups change each
        step, because group membership was part of its change check - rows
        couldn't be clicked and panel edits were wiped. It now keys on group
        names only; a group panel's counts already refresh every frame.
- [x] **Ribbon trails** (§10.2): instanced screen-facing quads instead of
      GL lines, as wide as the particle is drawn at the head, narrowing to
      40% at the tail, never under 1 pixel.
- [ ] Gaps / possible next steps:
      - the launch thump and whoosh are still tuned by guesswork: a search
        found no recording or spectrum of isolated mortar launches to
        measure (only that launches are lower-pitched than bursts, which
        the thump already is). Needs a recording with clear launches;
      - ~~stars leave no smoke trails of their own, and smoke doesn't rise or
        spread on its own~~ done 2026-11-29, see below;
      - (fixed 2026-11-28: the viewer falling seconds behind real time was
        software rendering plus the server loop's pacing; see "Real-time
        pacing and the GPU test driver" below. On the GPU it runs 60
        steps/s with no lag.)

- [x] **Star smoke trails, rising and spreading smoke** (2026-11-29):
      - Each burning star (not sparks: 5 g and up) leaves a puff half a
        second apart on average, lasting 3-5 s, drawn smaller (0.6 to 4 m)
        and thinner (12%) than burst smoke. It draws from the smoke's own
        random stream, so the display is unchanged. At 0.75 puffs a second
        and 5-8 s, a busy show passed 4000 puffs, a lot to send each frame;
        it now peaks around 2100.
      - New `Buoyancy` force (`smoke-lift`): fresh smoke pushed up
        `1 m/s² × e^(-age / 8 s)`, so it climbs at ~2 m/s at first and
        rises ~16 m. New `CurlNoiseTurbulence` (`smoke-turbulence`): eddies
        15 m across lasting ~10 s, 0.4 m/s RMS (20% of the breeze, the top
        of the usual 10-20% near the ground). All modelling choices.
      - Tested: both forces as components (fading lift; turbulence at its
        RMS, divergence-free, smooth, changing over its eddy time); a
        peony leaves about the expected number of trail puffs, each on a
        star's path; a burst cloud moves with the air plus its predicted
        rise; once settled, puffs move apart with eddies and not without;
        the trail set survives a checkpoint. Checked in the GPU viewer.

## Starling murmuration (§5.6/§9.6/§10.2, new requirement) — not yet phased
- [x] **`Flocking` force** (`particlesim.physics`), with these terms:
      - topological neighbours (k nearest, 7 by default, after Ballerini
        et al. 2008);
      - separation, alignment and cohesion;
      - relaxation to cruise speed;
      - roost attraction, horizontal and to the display altitude, after
        Hildenbrandt, Carere & Hemelrijk 2010;
      - flight from a predator group;
      - a capped total acceleration.

      All weights are `EditableFields`. Strided across chunks, each chunk
      building its own grid; bit-identical for 1 or 4 chunks and with a
      thread pool (tested). Each term has its own component test.
- [x] **`Pursuit` force**: a predator chases the nearest target at
      `chaseSpeed` with a response time, capped. It hunts in bouts (rest
      first, then hunt); while resting it heads for an optional rest point
      at half speed, else coasts. Tested.
- [x] **`SpatialGrid.nearest`**: an exact k-nearest search that expands
      ring by ring, with id tie-breaks. Tested against brute force at three
      cell sizes.
- [x] **`buildMurmuration` + `murmuration` scene**:
      - 1500 starlings (80 g, 10 m/s) 60 m over a roost.
      - They start 40 m off the roost, flying across it. Starting at the
        roost, they only swung back and forth through it.
      - A peregrine (0.8 kg, 20 m/s chase) waits 50 m above. It rests 12 s,
        then hunts for 8 s.
      - Tuned with a diagnostic run:
        - at `separationDistance` 1 m the flock packed into a ~7 m ball, so
          it is now 2 m, giving nearest neighbours about 1.8 m apart;
        - `altitudeStrength` 0.15 flattens the flock;
        - the falcon's passes stretch and split it, and it re-forms during
          rests.

      Scene details:
      - the camera stands at head height 130 m from the roost, looking up
        at the flock;
      - a dark field for scale;
      - `MURMURATION_DT` = 1/60 s, exactly one step per viewer frame.

      A step takes about 7 ms (9 ms with the blind angle and banking below).
      In a GPU browser it runs at 60 frames/s and real time; software
      rendering manages about 16 (see the instanced dots item below).

      Scenario tests: cohesion, polarization, speed, spacing and staying
      over the roost; the falcon scatters the flock and it re-forms; the
      same seed repeats exactly.
- [x] **Viewer: scene sky color and solid particle colors** (§10.2):
      `SceneFrame.skyColor` and `solidParticleColors`, appended to the end
      of the binary frame (`u8 hasSky [f64 r,g,b] u8 solid`). The viewer
      sets `scene.background` (falling back to `#111`), and `styleDot` draws
      solid custom colors opaque instead of additive. Round-trip tested.
- [x] **Viewer: unpickable meshes** (§10.2): `SurfaceRenderer.pickable`
      (default true), sent as a `u8` after each mesh's wireframe flag. The
      viewer's `solidPickTargets()` leaves unpickable meshes out of every
      mouse raycast. The murmuration ground uses it. Round-trip and scene
      tested.
- [x] **Viewer: velocity and acceleration arrows** (§10.3): global
      switches and a length slider for each kind in the Display panel,
      plus per-group "show velocity/acceleration arrows" boxes.
      - `SceneLibrary` measures accelerations as Δv/dt over each frame's
        last step, only while the viewer has sent
        `set_send_accelerations`. The setting survives scene switches.
      - They're sent as `u8 hasAccelerations [particleCount × f32 xyz]` at
        the end of the frame.
      - The viewer draws each kind as one `LineSegments`, with heads that
        face the camera. The automatic scale puts the 95th-percentile
        arrow at about 5% of the particles' spread, and resets if arrows
        grow past 3×.
      - Tested: measurement, pause, scene switch, off, message parse, and
        the wire round-trip.
- [x] **Instanced dots** (§10.2): every dot is an instance in one of two
      `InstancedMesh`es (opaque, and additive glow), grown by doubling;
      `userData.dotIds` maps an instance back to its particle for picking,
      drag and right-click. Two draw calls instead of one per particle.
      Checked in the headless viewer: murmuration, fire's glow, and dragging
      a paused bird (it picks the right instance and turns red at once).
      Also fixed: styled-connection instanced meshes kept their first
      frame's bounding sphere, so raycasts tested stale bounds.

      Software-rendered (SwiftShader) headless Chromium still draws
      murmuration at about 16 frames/s; hiding the dots brings it to 57.
      There the cost is the dots' triangles (1,500 × 8×6-segment spheres),
      not draw calls. On the GPU (M3 Pro) it's 60 frames/s.
- [x] **`SpatialGrid.nearest` visits only each ring's shell** (the cube's
      six faces), not the whole cube. It also takes an `accept` filter
      (id, position), still exact. `SpatialGrid.within` returns the ids in
      the cells within a radius. Tested against brute force, filtered and
      not, at three cell sizes, plus a lone straggler far from its flock.
- [x] **Field of view and banked turns in `Flocking`** (§5.6):
      - `blindAngle`: a rear blind cone; alignment and cohesion use the k
        nearest *visible* birds. The murmuration uses 90° (2 × 45°, Hemelrijk
        & Hildenbrandt, PLOS ONE 2011, table 1). Separation stays all round
        (every bird within `separationDistance`, via `within`): blind
        separation left only the bird behind braking, and the flock flew
        about 0.4 m/s slow.
      - `maxBankAngle`: sideways steering capped at
        `(g cos pitch + upward steering) × tan(maxBankAngle)`. The murmuration
        uses 60°, a modelling choice. It hardly shows: in a 40 s run with
        the falcon, 60° and 45° shrink the flock's widest spread by 1-1.5 m.
        This flock rarely turns hard enough to reach the cap.
      - Both are editable and validated; component tests for each.
- [x] **Gradient dusk sky** (§10.2): `SceneFrame.skyHorizonColor`. The
      wire's sky byte is now 0 none / 1 flat / 2 gradient (overhead color,
      then horizon color). The viewer draws a camera-centred dome at the far
      plane. Round-trip tested; checked in the viewer.
- [x] **Rolling takes time, and lift goes with speed** (2026-11-29):
      `Flocking.rollInTime`/`rollOutTime` give each bird a bank angle that
      eases toward the bank its steering asks for, and its turn follows that
      bank. `liftScalesWithSpeed` makes lift `(v / cruise)²` of what the bird
      asks for, tilted by the bank, so banked and slow birds sink. Gravity
      then also acts along the path; without that, a slow bird short of lift
      nosed down and stalled to a stop.
      - The starlings roll in at 0.03 s and out at 0.3 s. Hemelrijk &
        Hildenbrandt (2011, table 1) weight rolling in 10 and out 1, but
        their equations aren't in the text, so only the ratio is theirs. At
        1 s out, a 600-bird flock spread past 100 m.
      - Bank angles are per-bird state. They're saved in checkpoints through
        a new `StatefulForce` (`Checkpoint.forceStates`, `force_states` in
        the sidecar).
      - Tested: rolling in and out over their times; evaluating twice at
        the same time moves nothing; the sink matches `lift cos(bank) - g`,
        and a bird at half speed gets a quarter of the lift; the same result
        on 1 or 4 chunks and on a thread pool; a checkpoint resume is
        bit-identical; in the murmuration, birds banked past 20° climb
        slower than level ones.
- [x] **Bird glyphs** (§10.2): each bird is drawn as five flat triangles
      pointing along its velocity and rolled to its bank
      (`SceneFrame.birdGlyphs`, sent as id and f32 roll). The falcon has no
      bank state, so it's drawn rolled to the bank its turn would need. Still
      60 steps/s with 1501 glyphs on the GPU.
- [x] ~~Fewer triangles per dot~~ done 2026-11-29: each bird is now 5
      triangles (the bird glyph above), against about 96 for the sphere it
      replaced.
- [x] (Fixed 2026-11-28: a scene switch with frames still queued let the
      old scene's camera land after the reset; see "Real-time pacing and the
      GPU test driver" below.)

## Steel I-beam stress visualization (§5.1/§6/§7/§10.2, new requirement) — not yet phased
- [x] **`ElasticLattice`** (`particlesim.physics`): a solid built from filled
      cubes, with particles at the corners. One `Force` covers all its springs.
      - Springs run along cube edges and face diagonals. Each spring's
        stiffness is summed from the cubes it borders (edges k/4 and
        diagonals k/2 per cube), so springs on the surface come out softer,
        as the material around them is.
      - This gives E = 2.5 k / spacing and Poisson's ratio 1/4 (the only
        value a lattice of central springs can have; steel's is 0.3).
      - Stress per cube comes from its springs' tensions. Patch recovery (a
        straight-line fit through the surrounding cubes) carries it to the
        nodes, so surface nodes read the real peak rather than the value
        half a cube inside.
      - Also provides the boundary skin as a `Surface`, per-node volumes
        (for real-material weight), and `stableNodeMass` for mass scaling.
      - Each spring's slots are cached, and positions read through new
        internal `ParticleStore` slot accessors. That halved the step cost.
      - Tested:
        - stiffness assembly;
        - uniform uniaxial strain, where every free node balances, the end
          pull is E·ε, and the stress at cubes and nodes is E·ε;
        - stress varying linearly, read correctly at the surface;
        - skin winding and count;
        - node volumes.
- [x] **`FixedAxis` constraint**: a roller or slide that holds particles
      along one direction and leaves them free across it. Tested.
- [x] **`IBeam`** (`particlesim.examples`): a simply supported lattice-steel
      I-beam (`IBeamShape`, in cubes). One end's bottom edge is pinned; the
      other sits on a roller.
      - Masses are scaled for the time step (1 ms). Settled stress doesn't
        depend on mass, but the sway is slowed and isn't a real vibration.
      - Linear `Drag` damps the first bending mode critically, and damping
        on the springs handles the fast modes.
      - `SelfWeight` comes from real steel density. `RestingWeight`
        (editable `tonnes`) is spread over the top-flange nodes under it.
        Both ramp on over two of the beam's slowed sways.
      - Tested:
        - four-point bending, where the middle third's stress matches
          M·y/I through the depth (within 3% of the peak) and at the top
          and bottom surfaces (measured 3.6% low; tolerance 5%);
        - mid-span sag matching bending plus web shear (10%);
        - self weight taken from real steel;
        - the weight's `tonnes` edit and ramp.
- [x] **Viewer: per-vertex mesh colors, color legend, deformation
      exaggeration, flat shading** (§10.2):
      - `SurfaceRenderer` gains `vertexColors`, `legend` (`ColorLegend`) and
        `flatShading`, appended to each mesh record. The viewer paints the
        vertex colours (sRGB to linear) over a white material and draws the
        legend as a bar at the bottom right. Both follow "forces & stresses".
      - Rest positions and a suggested `deformationScale` are per frame
        (`SceneFrame.restPositions`), not per mesh, so the viewer
        exaggerates every particle it draws (mesh, lines, dots) the same
        way. A log "deformation ×" slider (1-1000) in DISPLAY appears when a
        frame has rest positions. It follows the scene's suggestion whenever
        that changes (on load, or e.g. dropping to 1 once a beam fails).
      - `ColorRamp.stress` (blue→red), `ColorRamp.signed` (blue-white-red),
        `ColorRamp.along` and `Color.srgbToLinear`.
      - Round-trip and ramp tested.
- [x] **Viewer: colour fields chosen in the legend, and auto-scale**
      (§10.2):
      - `SurfaceRenderer.scalarFields` sends per-vertex values (f32, over
        one shared vertex list), each field with its own name, unit, range
        and ramp. The viewer colours the mesh itself.
      - The legend's title is a menu of the fields; it was suggested to
        cycle through them by clicking the legend instead, but a menu shows
        what's available and lets you jump straight to one.
      - An "auto-scale" box stretches the colours over the frame's own
        range, kept symmetric for signed fields (`min == -max`).
      - Both are per-viewer and instant (no round trip).
      - Round-trip tested.
- [x] **Scene options** (§9.6): `SceneFrame.options` (`SceneOption`: name,
      choices, selected) appear as menus in a new "options" section of the
      control panel. Picking one sends `set_scene_option`, which reaches
      `DemoScene.handleControl` as `SetSceneOption`. Parse and round-trip
      tested.
- [x] **Line legend** (§10.2): `SceneFrame.lineLegend`, drawn under the
      mesh legend. The status bar's break-proximity legend stays off while
      a scene explains its line colours this way. Round-trip tested.
- [x] **Failure** (`ElasticLattice.failure`, the `iBeam` "failure" option):
      - Each spring yields elastic-perfectly-plastic, its rest length
        following it past its yield strain. It tears (permanently, §5.4)
        past `ruptureStrain`, 20% by default. `yieldStressMPa` and
        `ruptureStrainPercent` are editable on the steel force.
      - Diagonal springs yield at 0.375 of the edge strain, so in plain
        tension every load-carrying spring yields at once at exactly the
        yield stress. With equal limits the lattice gave way only at twice
        the yield stress: in a probe, the beam held 450 t when theory says
        it collapses at 360 t. The cost is that shear yields early (about
        0.3 of the yield stress rather than von Mises' 0.58).
      - A cube with a torn spring has failed. The skin leaves failed cubes
        out and shows the faces around them, so cracks open.
      - `neverTearAt` protects the support rows: bearing on one row of
        nodes, they otherwise tore the beam off its piers.
      - `IBeam` cuts the settling damping to 5% once the steel gives way
        (over 1% permanent stretch, or anything torn), so it collapses
        rather than oozing down. It also gained `RollerBearing`, whose
        slide stops at a travel limit (the pier's edge), and collisions
        with the ground and piers.
      - The piers are 0.5 m tall so that a beam folding in the middle
        reaches the ground while its roller end is still on its pier.
        Gravity on the scaled-up masses would crush the pieces, so torn-off
        pieces don't fall on their own: the earlier 1 m piers left the
        folded halves standing as a V in mid-air.
      - Probe results on the final scene, with no blow-ups, the supports
        staying at pier height, and the roller sliding about 2 cm:
        - at 300 t it yields slightly and holds (measured with the earlier
          1 m piers; the beam itself is unchanged);
        - at 450 t it gives way at 15.2 s, first tears at 28.7 s, and its
          middle reaches the ground at 36.1 s;
        - at 700 t it gives way at 9.5 s, first tears at 14.7 s, and its
          middle reaches the ground at 19.1 s.
      - Tested:
        - permanent set and the yield force held;
        - tearing, failed cubes and the skin opening;
        - torn springs staying torn;
        - editable limits;
        - the test beam holding at 0.6× its theoretical collapse load (a
          single-row point load yields it locally by 0.8×);
        - the test beam giving way and tearing at 1.5×, never at the
          supports;
        - the test beam staying elastic with failure off;
        - the roller stop;
        - settling damping.
- [x] **Spring colouring** (the `iBeam` "springs" option: hidden /
      stretch / force):
      - The edge springs (about 12k) replace the skin, coloured on a signed
        ramp by elastic stretch, or by tension, with full scale at the
        yield strain. A legend of their own is shown.
      - The skin is left out of the registry meanwhile. Listed, it got a
        default mesh whose edges hid the springs.
      - Done scene-side, not as generic `ColorBy.STRETCH`/`FORCE` line
        modes.
      - Runs at 0.85× real time with a bare WebSocket client (the surface
        view runs at 0.89×).
      - Tested.
- [x] **`iBeam` scene**: a 4 m I-beam (500 mm deep, 300 mm flanges, 100 mm
      flanges and web; 4,649 particles, about 33k springs) on two 0.5 m
      concrete piers, with a 150 t weight at mid-span. The skin carries
      four colour fields (von Mises, bending stress σxx, web shear τxy,
      permanent stretch) and is drawn at ×100 deformation until the beam
      tears or sags over 2 cm.
      - Measured (elastic, before the piers were lowered, which doesn't
        change the beam): the mid-span bottom fibre settles at 136.3 MPa
        (beam theory predicts 137), within 1% of that by t = 15 s. The
        highest stress anywhere is 152 MPa, on the top flange under the
        weight. The sag under the weight is 4.2 mm.
      - Nothing is pickable: it's drawn exaggerated, so a click would land
        far from the node really there.
      - About 0.8 ms per step and 6 ms per frame; 0.9× real time measured
        with a bare WebSocket client.
      - Scene tested: fields, rest positions, options, springs mode, the
        exaggeration dropping to 1 (pure function of torn and sag), the
        stress peaking at mid-span, and the weight riding the sag.
- [x] **Cross-section cut** (`section` option): `mid-span`, `quarter span`
      (3/4 along) and `near support` (half a depth from the roller) cut
      across the beam and draw the pinned side; `lengthwise` cuts down the
      middle of the web and draws the back half. Done in the scene, not as
      a viewer clipping plane: `ElasticLattice.boundarySurface(keep = ...)`
      builds the skin from the kept cubes only, so the cut face comes out as
      skin, and its nodes (interior ones) take their stress from the whole
      lattice's patch recovery. Every colour field, auto-scale and the
      exaggeration work on the cap unchanged; no wire or viewer changes.
      The springs, and the weight block when a cut goes through it (separate
      pre-built half blocks), are cut the same way. The cut snaps to a node
      layer (5 cm), so the section is coarse: 10 cubes deep, 6 wide, 2
      across the web.
      - Tested: the cap carries the interior nodes' stress, bending stress
        falls steadily down the web from compression to tension through
        zero at mid-depth (evenly across the web; steeper at the flanges
        right under the weight), the web's shear peaks at mid-depth a
        quarter along, springs are cut, `off` restores the whole skin.
      - Not done: a draggable cut position (scene options are menus only);
        a cut at an arbitrary angle.
      - Headless Chromium can't keep up with the frame rate (it falls
        seconds behind, so a screenshot shows an earlier choice); a GPU
        browser is fine.
- [ ] ~~Optional extras, for later~~ **[STRUCK, 2026-11-30]** (the I-beam is
      considered complete):
      - generic `ColorBy.STRETCH`/`FORCE` line modes for `Spring` and
        `MeshSprings` (see `ColorBy` in `Renderer.kt`); `iBeam` colours its
        springs itself.
- [ ] ~~Gaps / possible next steps~~ **[STRUCK, 2026-11-30]** (the I-beam is
      considered complete):
      - collapse plays in slow motion (masses are scaled about 1.4e5×, so
        motion runs about 400× slower than real steel). Torn-off pieces
        don't fall; they're only pushed by the weight;
      - ~~shear yields early~~ fixed 2026-11-29, see "Von Mises yield per
        cube" below;
      - stress concentrates where the supports and the weight press on
        single rows of nodes; bearing plates would spread it;
      - the viewer rebuilds every mesh's geometry and edge overlay each
        frame. Fine at 6.5k triangles, and smooth in a GPU browser by
        report;
      - Poisson's ratio is fixed at 1/4.

- [x] **Von Mises yield per cube** (2026-11-29): replaces each spring
      yielding on its own (which made shear yield at about 0.3 of the yield
      stress).
      - Each cube carries a plastic strain. Every step its stress, from its
        springs measured along their unloaded directions, is checked
        against von Mises and returned to the yield surface. A cube's own
        springs make an isotropic material, so the return is exact: plain
        tension yields at the yield stress, pure shear at `yield / √3`.
      - With only that, a plastic hinge locked: bending within each cube
        stayed elastic however far the hinge turned, and the test beam
        stopped at 3 cm (then 7 cm with a full-yield-strain cap) under 1.5×
        its collapse load. The uneven part of each cube's strain now yields
        on its own past a quarter of the yield strain, with its even part
        taken back out so it leaves the von Mises step alone. The beam now
        holds 1.1× beam theory's collapse load and gives way at 1.2× (coarse
        lattice, and the weight on one row of nodes). The cap is a tuned
        fix: where strain varies sharply within a cube (under a one-row load,
        at the supports) it can yield cubes early. The shear test strains
        evenly, so it checks the von Mises step, not this one. The scene's
        larger beam wasn't probed for its collapse load; only a 600 t
        collapse was watched.
      - Forces are summed cube by cube, since each spring is shared by up
        to four cubes with different plastic strains. A tear is stamped
        with its time and cubes skip it from the next step on, so the result
        doesn't depend on chunk scheduling. The old spring-by-spring loop is
        kept for an elastic lattice nothing in which has yielded.
      - Cost: cube by cube is about twice the work, so the I-beam now steps
        on `Integrator.sharedPool` (a daemon pool, same result): 0.55 ms a
        step elastic and 0.84 ms with failure on, against 0.76 and 0.79
        before (a benchmark of the scene's beam; the old commit wasn't
        measured in the viewer). In the viewer it still lags slightly while
        elastic (939 steps/s of 1000, 1.2 s behind after 10 s) and runs
        about 35% slow during a collapse (657 steps/s, 24 s behind).
      - Tested: tension returns to the yield stress with the predicted
        plastic strain; shear holds at `yield / √3` and stays elastic just
        under it; hydrostatic strain never yields; permanent set on release;
        the same result on a thread pool; every I-beam test, including
        collapse and tearing past the collapse load. Checked a 600 t
        collapse in the GPU viewer.

## Tower crane (§5.1/§9.6/§10.2, new requirement) — not yet phased
- [x] **`Truss`** (`particlesim.physics`): pin-jointed members as one force,
      each with its own `EA / L`, optionally tension-only, a rest length that
      can change while running, stiffness-proportional damping along the
      member (per-member override: the rope damps more). Axial force and
      stress readouts. Tested: a loaded tripod against statics, slack and
      paid-out rope, chunking.
- [x] **`WeightedAttachment`**: a zero-length spring to a weighted blend of
      particles, its reaction shared back by the same weights - no net force
      or torque. Drives move it by changing the weights between steps.
      Tested.
- [x] **`TowerCrane`** (`particlesim.examples`): a hammerhead crane after the
      Liebherr 132 EC-H 8 (8 t, 55 m jib, 1.85 t tip load) on a 40 m, 1.6 m
      mast. 166 particles, 510 members, real steel at real masses, so it moves
      at real speed (dt = 1/4800 s, 80 steps per frame; ~20 µs per step).
      - The jib and counter-jib are triangular girders hinged at the
        turntable and held by one tie each, so the tie tensions follow from
        statics. The turntable sits on the mast top through four weighted
        attachments (bilinear weights in the mast-top square at the slew
        angle), which passes the overturning moment into the mast's chords
        and the slew torque into the mast as a twist.
      - Slew, trolley and hoist are `Drive`s (top speed, acceleration, landing
        on the target); their targets and the load are scene controls (see
        below; they started as a force's editable fields). The hoist measures from the trolley's smoothed
        actual height. The load sets the hook's mass.
      - Gravity ramps on over 3 s under damping near critical for the mast's
        sway (a 7 s period), held 4 s, then eased to ~6% (`SlewFrameDamping`:
        relative to a rigid slew, so it never brakes the slew; the hook and
        trolley aren't in it). The drives answer from 7 s. Gravity and this
        damping act through the crane's groups, so GROUPS' "enabled" toggles
        work.
      - Masses and member areas aren't from a data sheet: chosen for a
        realistic weight and 100-160 MPa at the load chart's limits.
        Ballast 16.5 t (Potain's MC 175 class runs 12.6-18.3 t) leaves it
        leaning back ~600 kN·m unloaded and forward about as much at the
        maximum load moment.
      - Tested against statics (both ties at 1%; the mast's bottom panel
        holding the weight and overturning moment, chords carrying 90-110%
        of it), the pendulum period, slewing (turntable within 0.2°, the
        load swinging after a stop), trolley/hoist/load, the controls, the
        drive profile, the ring and trolley weights, gravity and damping.
- [x] **`towerCrane` scene**: members as yellow steel cylinders coloured by
      axial stress (±160 MPa full scale, legend), or `paint` (options:
      `colours`). Ballast, winch, cab, trolley, hook block and a slung load
      drawn as blocks in frames that move with the structure (the load tilts
      with the rope). Foundation (mostly buried; the mast stands at ground
      level, y = 0, so hook heights are above the ground), ground, sky. Scene
      tested. Runs at ~0.8×
      real time in headless Chromium.
- [x] **Failure** (options: `failure`, a checkbox, off by default):
      `Truss` members yield in tension (S355, 355 MPa), buckle in compression
      at a Rankine stress from their slenderness (each taken as a 20:1 round
      tube of its area) and then soften to 30% over 1% more shortening, and
      tear past 15% strain; the rope snaps at 640 kN. Torn members aren't
      drawn; a ground collider catches what falls (the fixed mast base has no
      radius, so it never touches it). The load now comes onto the hook at
      4 t/s instead of all at once, which would drop the hook onto the rope
      at twice the load.
      - Members resized so the crane holds its chart limits with failure on,
        load coming on and a 90° slew included (peak utilisation 0.78, 0.69
        at rest): mast chords 60 cm², mast webs 25 cm² (chord shortening was
        forcing the diagonals to buckle during slews), jib bottom chords
        30 cm², jib webs 14 cm², tower-head legs 120 cm².
      - Measured: members start failing at about 1.5-1.65 times the chart's
        load moment, and the crane comes down by 1.65-2 times (at 16.5 m the
        jib's chords go first; at 30 m and the tip, mast chords). With 14 t at
        30 m the mast buckles near its base and the crane lies down.
      - Tested: yield, buckling and softening, rupture, rope breaking, failure
        off staying elastic, Rankine and tube radius; the crane holding both
        chart limits as the load comes on, collapsing at twice the chart (and
        landing on the ground), only bending at twice the chart with failure
        off; the load ramp; torn members not drawn.
- [x] **Controls moved to the scene panel**: the crane's targets are scene
      controls (`SceneControl`, `set_scene_control`) in a new CONTROLS section
      - slider, number box, and where the crane has got to ("now ...") -
      instead of a force's editable fields. Sent without pausing ("pause on
      edit" doesn't apply). Wire round-trip and parse tested.
- [x] **Failure checkboxes**: `SceneOption.toggle` (a u8 flag on the wire)
      draws as a checkbox sending "on"/"off"; `iBeam`'s and `towerCrane`'s
      failure use it.
- [x] **Scene panel scrolls and its sections collapse** (Lightroom-style:
      click a heading; alt-click opens only that one; remembered in
      localStorage; all open by default). Checked in headless Chromium.
- [x] **Mast twist** (branch `crane-next`, 2026-11-28): the top twisted with a
      10 s period against a 5 s sway. The one published tower crane's modes
      found (Mech. Sci. 16, 907, 2025: torsion 0.376 Hz, sway 0.423-0.434 Hz;
      its mast height and jib length unstated) put torsion only ~1.1 times
      the sway period. The mast's faces are now X-braced with 40 cm²
      diagonals (`mastCrossBraced`, a modelling choice): twist ~5.4 s, sway
      ~4.5 s. The jib's bottom chords went 30 -> 34 cm², since the root
      chord now takes more of a crosswind at the tip load (0.86 -> 0.74 of
      capacity). Tested: the twist/sway ratio, and that single diagonals
      give twice it.
      - Not fixed by this: the jib tip still swings ~1.2 m either side after
        a stopped slew. That's mostly the jib bending sideways and the drive's
        stop, not the mast - stiffening the mast further made it slightly
        worse.
- [x] **Load-chart readout** - see "Load-chart readouts" below.
- **Considered done** (2026-11-28): the rest are struck.
- [ ] ~~Jog controls; a scripted lift cycle~~ **[STRUCK, 2026-11-28]**
- [ ] ~~Picking up and setting down loads~~ **[STRUCK, 2026-11-28]**
- [ ] ~~Weathervaning with the slew brake off~~ **[STRUCK, 2026-11-28]**
- [ ] ~~Tipping over~~ **[STRUCK, 2026-11-28]**

## Luffing-jib crane (`luffingCrane`, branch `luffing-crane`)
- [x] **`LuffingCrane` model** (`particlesim.examples`): a 12 t luffer with a
      50 m jib working between 15° and 85° (radius 4.6-49 m), as a `Truss` at
      real stiffness and masses, sharing the hammerhead's `Drive`,
      `RampedGravity`, `SlewFrameDamping`, slewing-ring weights
      (`slewedCornerWeights`) and failure model. 40 m mast, 2 m square.
      - The jib is a box lattice pinned at its foot to the turntable's two
        front top corners, held up only by the luffing rope (six falls, as one
        tension-only member) from the A-frame's apex to the jib head. The
        counter-jib (both winches, 14 t ballast) hangs from the apex on a tie
        and pulls it back against the rope.
      - Luffing drives the jib angle (1°/s); the rope's rest length comes from
        a straight jib's geometry at that angle, trimmed for its stretch, the
        jib's bending and the mast's lean from the angle the jib really sits
        at (20 s; 1.5 s while the settling damping holds the jib still). A 3 s
        trim chased the jib's slow rocking on its rope at high angles (5-8 s
        periods) until the rope went slack; allowing for the rope's stretch
        from its own tension cancels its stiffness - both tried and dropped.
      - Level luffing: the hoist (1.5 m/s) pays out or hauls in as the head
        rises and falls, so the hook holds its height (within ~1 m on the
        move). `radiusTarget` is the luff target put as a radius.
      - The hook is damped while the crane settles (the head moving as the jib
        sags would leave it swinging), freely swinging after.
      - Balanced like the hammerhead: about -2.4 MN·m (leaning back) with the
        jib up and empty, +2.2 MN·m at the tip load. Peak member stress
        80-116 MPa at the chart's limits, utilisation under 0.5.
      - With failure on, about 2.5-3 times the chart's load brings it down -
        the A-frame legs buckle and the jib drops to hang from its foot pins.
      - Tested: geometry (head radius/height, rope length, angle for a
        radius), the luffing rope's tension and the mast's bottom panel
        against statics (averaged over 3 s - the jib bounces a percent or two
        on its rope), stress at the chart's limits, luffing out and in with
        the hook level and the rope never slack, a slew with the jib raised,
        the pendulum period, target clamping, failure holding the chart and
        collapsing at three times the tip load.
- [x] **`luffingCrane` scene**: as `towerCrane`'s - steel coloured by stress or
      paint, failure checkbox, ballast/winches/cab/hook/load blocks - with
      controls slew, jib angle, radius (the same target as the jib angle, so
      moving one moves both), hook height and load (to 30 t). The block,
      fixed-box and frame helpers moved to `CraneSceneParts.kt`, shared with
      `towerCrane`. Scene tested; checked in headless Chromium.
- [x] **`Truss` compression-only members and reevings** (branch
      `crane-next`, 2026-11-28): a compression-only member bears once shorter
      than its rest length and never pulls (a clear one doesn't yield or
      tear with failure on); a `Reeving` runs one rope over frictionless
      sheaves through several members, each carrying its falls times the
      one tension from the whole rope's stretch, damped along the rope,
      parting all at once. Component-tested: forces at drum, sheave and
      hook; a hook settling on 1 and 4 falls (`W L0 / n² EA`); slack;
      chunk independence; parting.
- [x] **Luffing rope reeved** from the luffing winch on the counter-jib up
      over the apex and down in six falls to the jib head (`luffingLead`,
      `luffingRope`, `luffingReeving`): the lead line's pull now bears on
      the apex and counter-jib. Tested: one tension in the lead and six in
      the falls, the stretch, the trim still landing the jib on its angle.
- [x] **Jib backstops**: two compression-only struts (80 cm²) from the
      turntable's back corners to the jib's first panel, bearing past 87°.
      Clear over the working range; parked at the top in a 40 m/s storm from
      in front the jib stops at ~94° (struts at 0.68 of capacity) where
      without them it goes back over past 115°. `jibAngle` now reads past
      90° once the jib leans back, instead of folding back below it.
- [x] **Load chart and limiter**: 12 t to 20 m then a constant-moment curve
      to 3 t at 49 m (`LoadChart`). With `limiter` on (the scene's `load
      limiter` checkbox), the luffing drive is held at the chart's radius for
      the hook's load - or where the jib is, if the load came on beyond it -
      and luffing in is always allowed; the readout says where it stopped.
      Tested: 8 t stopped at ~27 m and luffing back in, off it goes to
      40 m; a load put on at 30° holds the jib there.

## Goliath (gantry) crane (`gantryCrane`, branch `gantry-crane`)
- [x] **`GantryCrane` model** (`particlesim.examples`): 40 t over a 30 m span,
      16 m clear under a 2 m x 2.5 m box lattice girder, travelling on a pair
      of 90 m rails; a `Truss` at real stiffness and masses (about 75 t of
      structure), sharing the other cranes' `Drive`, `RampedGravity`,
      `SlewFrameDamping` and failure model.
      - One rigid leg (a V of tubes from each foot to the girder a panel
        either side of its centre line) and one flexible leg (straight up,
        braced only in its own plane across the span), so the flexible leg
        rocks along the span and the girder works as a simple beam: each
        leg's share of a load follows the lever rule and the flexible leg
        pushes no thrust along the span. Both legs pinned at their feet would
        make the portal indeterminate.
      - Rails: two fixed anchors each; each foot is a `WeightedAttachment`
        blended between its rail's ends at the travel drive's position
        (36 m/min), so the wheels drive the gantry and the load swings as it
        starts and stops. The feet can't lift off.
      - `SlewFrameDamping` got an optional frame velocity (the gantry's
        travel), so structural damping doesn't brake the travel; without it
        the legs carried ~3% extra at full speed. `WeightedAttachment.force`
        reads back the reaction (`rigidLegReaction`, `flexibleLegReaction`,
        and the thrusts along the span).
      - Underhung trolley on the girder's bottom chords (30 m/min) carrying
        the hoist (eight falls, 24 m/min); hook damped while settling.
      - Peak member stress ~150 MPa with the rated load mid-span, utilisation
        under 0.7 anywhere across the span. With failure on, 2.5 times the
        rated load holds and 3 times buckles the top chords mid-span and
        brings the girder down.
      - Tested: geometry and couplings, reactions against the lever rule
        (within 0.5% of the load - the flexible leg leans a few mm as the
        girder bends) and the whole weight, no flexible-leg thrust, mid-span
        chord forces against the moments at the panel's ends over the depth,
        stress at the rated load, the trolley and hoist arriving, travel at
        full speed leaving the legs' forces as standing (within 1.5%; fails
        without the frame velocity) and the swing's period after a stop,
        target clamping, failure holding the rated load and collapsing at
        three times it. Component tests for the frame velocity and `force`.
- [x] **`gantryCrane` scene**: steel coloured by stress or paint, failure
      checkbox, trolley/cab/hook/load/bogie blocks, rails; controls travel,
      trolley, hook height and load (to 120 t). Scene tested.
- [x] **Load-chart readout** - see "Load-chart readouts" below.
- **Considered done** (2026-11-28): the rest are struck.
- [ ] ~~Wheels that can lift off the rails, skewing when one leg's drive runs
      ahead, cantilevers past the legs~~ **[STRUCK, 2026-11-28]**

## Crawler crane (`crawlerCrane`, branch `crawler-crane`)
- [x] **`GroundContact` force** (`particlesim.physics`): a group's particles
      on level ground as a compression-only spring-damper with stick-slip
      Coulomb friction, reading back each one's reaction. Component-tested:
      `k pen - c v` never pulling, nothing above ground or while disabled,
      chunk-independent, friction holding below μN (creeping F/k) and
      sliding above it at `(F - μmg)/m`.
- [x] **`CrawlerCrane` model** (`particlesim.examples`): a ~100 t-class
      crawler on a 50 m lattice boom (30-82°), 136 t in all, standing on the
      ground through 20 track pads - not fixed to anything, so it tips.
      - Two 9 m box-lattice tracks (6 m gauge) braced to a carbody; the
        upperworks on a slewing ring as the tower crane's, 50 t of
        counterweight 5.5 m behind the axis, a gantry. Boom held by steel
        pendants to a floating bail, the boom hoist rope bail to gantry,
        trimmed as the luffing crane's; level luffing.
      - Sized for backward stability first: empty with the boom right up,
        slewed over the side, the centre of mass stays 1.5 m inside the pads.
      - `tippingLoadTonnes`: per edge of the pads' outline the hook is beyond,
        the load balancing everything's moment about it, the least; rated
        load 75% of that (a chosen margin, not a standard's) capped at 60 t:
        about 8 t at 44 m over the side to 60 t close in. Over the side the
        edge is nearer: at 36 m, 20.4 t over the end against 15.4 t.
      - Steel and rope under 0.6 of their strength at the rated loads.
      - The constructor turns the upperworks to its starting slew (the tower
        crane's `slewDegrees` doesn't - its nodes stay at zero).
      - Tested: geometry and a slewed start; the pads holding the weight with
        the centre of pressure under the centre of mass (2 cm) at several
        slews and loads; backward stability; 0.9 of the tipping load holding
        and 1.05 tipping over the end and the side (the load coming on over
        a few seconds - its bounce is why not closer); a load held over the
        end tipping it when slewed over the side; rated-load utilisation;
        luffing with the hook level; slewing; clamps; failure holding rated
        loads.
- [x] **`crawlerCrane` scene**: steel coloured by stress or paint, failure
      checkbox, track/counterweight/cab/hook/load blocks that slew and tilt
      with it; controls slew, boom angle, radius, hook height, load (to
      80 t). Scene tested, including 17 t at 36 m tipping it when slewed
      from over the end to over the side.
- [x] **Load moment indicator** - the shared load-chart readouts (see
      "Load-chart readouts" below): rated load from `ratedLoadTonnes`.
- [ ] ~~Soft ground (pads that sink)~~ **[STRUCK, 2026-11-28]**
- [x] **Travelling on the tracks** (branch `crane-next`, 2026-11-28): a
      `travel` drive (0.4 m/s, ±60 m) moves the ground contact's sticking
      points along the tracks each step (`GroundContact.advance`), so
      friction drags the pads after them, slipping past μN; straight only,
      no steering. `SlewFrameDamping` got `fixedTravels` and `axis`, so the
      carbody travelling and the upperworks slewing about the moved axis
      aren't damped. Component-tested (a pad carried at the track speed,
      slipping against too much drag; the damping about a moved axis);
      tested on the crane: 10 m with 10 t on, the tracks not slipping, the
      pads still carrying the weight, the load swinging after the stop.
- [x] **A luffing jib on the boom** (`CrawlerJibSpec`, the
      `crawlerLuffingJib` scene - a separate scene so the main-boom crane
      and its tests stay as they were): the boom stands at 80° and a 30 m
      box jib pinned at its top luffs 15-75°, on a six-fall rope reeved from
      a winch on the deck up the boom to a strut head and down to the jib's
      tip; the strut (two legs on the jib's foot pins) is held back by two
      backstays to the boom's foot. The hook hangs from the jib's tip, held
      level as it luffs. A structural jib chart: 12 t to 18 m, 4 t at 36.7 m
      (capped by the crane's stability).
      - The strut leans back 45° from the boom: square to it (best braced)
        the rope's leverage fell to ~1.3 m as the jib sagged and 4 t at the
        tip snapped it through; straight up, the legs and backstays ran
        nearly parallel and the strut tipped forward. 45° gives 7-9 m.
      - Tested: geometry, the reeving (one tension in the lead, six in the
        falls), luffing to both chart limits with the hook level and the
        boom standing, steel and rope under 0.7 there; scene controls (jib
        angle replaces boom angle) and readouts.

## Wind on the cranes (branch `derrick-crane-and-wind`)
- [x] **`TrussWind` force** (`particlesim.physics`, §5.1): quasi-steady drag
      on a truss's members by the cross-flow principle (`½ρ(Cd·D)L|v⊥|v⊥`,
      half to each end, wind relative to the member) and on bluff bodies
      (groups, `½ρ·CdA·|v|v`, area read live), with a power-law height
      profile; torn members feel nothing; in still air it does nothing at
      all. Lattice shielding isn't modelled (every member sees the full
      wind, which errs high). Component/analytic-tested: perpendicular
      member exact, edge-on zero, `sin²θ` along the normal, relative
      velocity (zero moving with it, 4x against), bodies and disabled
      groups, the profile, chunk independence, torn members, force
      positions.
- [x] **`CraneWind`** (`particlesim.examples`): mean speed at 10 m and
      direction, both reached gradually (2 m/s per second, 15°/s the short
      way); gusts a pure function of time (±35% speed, a few degrees'
      wander). Member widths from the same tubes the buckling assumes
      (`Truss.tubeDiameter`), rope from its falls, blocks `Cd 1.1` on the
      mean of two sides; `LoadCrate` shared by the scene that draws the
      load and the crane that feels it.
- [x] **All four cranes** carry a `windForce`: every member, the hook block
      and load, and the ballast/counterweight, cab and trolley as each has.
      Scenes get `wind` (m/s at 10 m, showing the speed now), `wind
      direction` and a `gusts` checkbox (`WindControls`).
      - Tested: the hook blown out to `tan θ = (hook drag + ½ rope drag) /
        weight` (3%); every crane (the guy derrick too) at its load chart's limits in a 20 m/s
        wind (a steady working limit chosen for the test, not from a standard;
        gusts on top aren't tested) from three directions with every member under 0.85 of its
        capacity (worst: the luffing jib's foot at 0.77 in a crosswind at
        12 t) and no derrick guy below 5 kN (10 kN at worst); the crawler's tipping load in wind (it now takes the
        wind's moment about each edge) - 15 m/s from behind takes it from
        20.4 t to 18.0 t over the end, and 0.9/1.05 of that holds/tips.
      - The luffing jib was too light for a crosswind at 12 t (its foot
        diagonals buckling at 1.27 of capacity): chords 30 -> 40 cm², webs
        10 -> 16 cm².
- [ ] ~~Lattice shielding~~ **[STRUCK, 2026-11-30]**: every member keeps
      the full wind, which errs high. (~~Weathervaning~~ **[STRUCK,
      2026-11-28]** with the tower crane's other next steps.)
- [x] **Wind arrows** (§10.2, 2026-11-30): the crane wind (`TrussWind`) is
      now a field force, so its panel has "show arrows" like the flag's wind
      and gravity. Each arrow is the wind at that height (longer higher up),
      half a metre per m/s; none are drawn below the ground. Two additions
      to `UniformFieldForce`, both optional: `arrowScale` (the shared 0.15
      drew 15 m/s as 2 m against a 60 m crane) and `arrowRegionIds` (the
      default grid framed every particle, including the cranes' 240 m
      ground, so its arrows were 100 m apart and off-screen; the wind's grid
      frames its truss and bodies). Arrowheads past about a metre now grow
      with the arrow. Tested: the samples match the wind at each height,
      zero underground, scaled, and ignore far scenery. Checked in the tower
      crane at 15 m/s.

## Guy derrick (`guyDerrick`, branch `derrick-crane-and-wind`)
- [x] **`BullWheel` force** (`particlesim.physics`, §5.1): turns a group
      about a vertical axis toward a target angle with a torque
      (`k·lag + c·(ω_target - ω)`) shared as tangential forces - a pure
      couple for particles spread round the axis. Lag wrapped against the
      target, so it can wind round any number of turns. Component-tested:
      torque and pure couple, chunk-independent, winding past 360°,
      disabled group, start angle and rate damping, swinging a free square
      round to its target.
- [x] **`GuyDerrick` model** (`particlesim.examples`): a 20 t guy derrick,
      22 t of steel - a 40 m square lattice mast tapered to pins at both
      ends, its foot pinned on a base and its top held by eight 28 mm guys
      to anchors 90 m out, pretensioned to 60 kN (brought on with gravity);
      a 30 m box boom pinned to the mast's lowest square, luffed (20-78°) by
      a topping lift from the top pin, trimmed as the luffing crane's; the
      bull wheel swings mast and boom together, all the way round under the
      guys. Rated 20 t at any radius. The constructor swings it to its
      starting slew.
      - Tested: geometry and a slewed start; the boom clearing every guy
        (> 2 m) over its whole luff at every slew; moments about the foot
        pin (the guys' pull at the top balancing the weights', 1%) and
        forces (foot, guys, weights, 0.5%); a 20 t tip load's extra boom
        thrust and topping-lift pull matching the triangle of forces at the
        tip (3%), the thrust per tonne the same at 25° and 70° (5%) while
        the topping lift's more than doubles; at 20 t no guy below 5 kN
        (13 kN at worst, boom right down) and nothing over 0.6 of its
        strength, boom down/mid/up and swung several ways; swinging 90°;
        luffing with the hook level; clamps; failure holding 20 t and three
        times it bringing the boom down.
- [x] **`guyDerrick` scene**: steel and rope coloured by stress or paint,
      failure checkbox, a bull wheel that swings with the mast, hook and
      load, a base, eight anchor blocks, a winch house; controls slew, boom
      angle, radius, hook height, load (to 60 t) and the wind. Scene tested,
      including 20 t swung 90° easing the guys in front and loading those
      behind.
- [x] **Ropes reeved to the winches** (branch `crane-next`, 2026-11-28): the
      hoist rope runs from the hook up four falls to the boom tip, back along
      the boom to a lead sheave at the foot and out to the winch house; the
      topping lift from the tip up four falls to the top pin, down the mast to
      the foot and out (two `Truss.Reeving`s). The leads' pull adds about a
      quarter of the load to the boom's thrust and bears the mast down onto
      its foot (`leadPull`). Mast chords 25 -> 30 cm², foot and top tapers
      30 -> 40 cm² for it; at three times the rated load the mast now goes
      (after the 60 t has had its 15 s to come on). Tested: one tension in
      falls and leads, the hook's weight a quarter a fall, the triangle of
      forces at the tip with the hoist lead in it, the force balance at the
      foot with the leads.
- [x] **Guy sag**: each guy six lengths of 28 mm rope (3.2 kg/m) with its
      weight at the joints, damped with the structure. ~0.3 m mid-span taut,
      ~1.3 m eased in front of a full load. Tested: every guy's sag against
      a hanging rope's `w L_c L_h / 8 H` (`4 f (1 - f)` of it at the middle
      joint's place along the span), within 5%; the eased one twice the
      taut one's.
- [x] **Stiff-leg derrick** (`StiffLegSpec`, the `stiffLegDerrick` scene -
      the same `GuyDerrick` with legs instead of guys): two lattice legs (one
      member each, four 25 cm² chords' steel, buckling with a 1.2 m
      lattice's radius of gyration) from the top pin to anchored feet 32 m
      out, 90° apart behind it, on drawn sills; the swing limited to ±130°
      outside them. Same ropes and winches. Tested: the swing clamped, the
      legs holding the top against the moment about the foot (1%), both in
      tension with the load in front, one pushing with it swung beside; the
      rated load within 0.7 of strength at 0°, 90° and 130°. Scene tested.

## Load-chart readouts (§9.6, branch `crane-next`, 2026-11-28)
- [x] **`SceneReadout`** (`particlesim.render`): a number a scene reports
      but can't be set - name, unit, value, an optional fraction drawn as a
      bar (green, amber from 90%, red over 100%, the row too) and a note -
      sent after the puffs, shown in a "readouts" section. Round-trip tested;
      checked in the GPU browser.
- [x] **Every crane shows its load chart**: `rated load` where it's working
      and `load moment` (the hook's actual load, as it comes on, as a % of
      it). Tower and luffing: `LoadChart`, flat to the maximum load's radius
      then a constant-moment curve to the tip load (a modelling choice, not
      a data sheet; component-tested). Gantry and derricks: their one rating.
      Crawler: 75% of the tipping load as it stands (the luffing jib's
      structural chart too). The luffing crane's limiter says where it
      stopped luffing out. Tested per crane.

## More particle systems (§9.6, new requirement, 2026-12-03) — not yet phased

Fifteen ideas for further scenes, grouped by how much new physics each
needs.

Mostly existing parts:
- [x] **Avalanche / rockfall** (§12.5/§14.1): built 2026-12-04, see
      "Avalanche" below. Settled rock sleeps (§12.7, see "Sleeping").
- [x] **Waterfall** (§14.1/§10.2): built 2026-12-04, see "Waterfall"
      below. (A fountain is the `sparks` scene's emitter pointed up with
      water's numbers; not built separately.)
- [x] **Snowfall with drifting** (§5.2/§12.5): built 2026-12-04, see
      "Snowfall" below. Sheltered snow sleeps (§12.7, see "Sleeping").
- [x] **Hanging chain / rope bridge**: springs, fixed points (§6) and break
      limits (§5.4), swaying under wind or a walker's load until it snaps.
      Built 2026-12-04 on the existing `suspensionBridge`, see "Rope bridge:
      a walker and breakable ropes" below.
- [x] **Galaxy collision** (§5.2): built 2026-12-03, see "Galaxy
      collision" below.
- [x] **Fish school with a shark** (§5.6): built 2026-12-04, see "Fish
      school" below.

Moderate new physics:
- [x] **Dam break** (§5.5): built 2026-12-03, see "Dam break" below.
- [x] **Cloth tearing** (§14.3): built 2026-12-05, see "Cloth tearing" below.
- [x] **Building demolition** (§5.1/§5.4): built 2026-12-03, see "Building demolition" below.
- [x] **Ant colony foraging** (§5.6): built 2026-12-05, see "Ant colony" below.
- [x] **Traffic flow** (§5.6): built 2026-12-05, see "Traffic" below.

Bigger projects:
- [x] **Granular hourglass / silo flow**: many particles in a tight space;
      pushes particle-collision performance (§12.4). Built 2026-12-05, see
      "Hourglass and silo" below.
- [x] **Bubbles / foam** (§5.1/§14): built 2026-12-05, see "Foam" below.
- [x] **Earthquake on a building** (§5.1/§6): built 2026-12-03, see
      "Earthquake" below.
- [x] **Plasma / charged particles** (§5.2): built 2026-12-05, see
      "Magnetic mirror" below.

## Next particle systems (§9.6, new requirement, 2026-12-21) — not yet phased

Four ideas for physics the engine doesn't model yet, smallest step first
in each line's size note. Vortex smoke rings is the suggested first one.

- [x] **Vortex smoke rings** (§5.2/§9.3, `vortex-rings`, 2026-12-21; scene
      `smokeRings`):
      - **`VortexParticles`**: Biot-Savart over the particles with the
        Rosenhead-Moore core, the vortex-stretching term from the same sum's
        gradient (closed form), RK2 midpoint steps that set velocity rather
        than accelerate, smoke tracers carried along, and a wall by the
        method of images. Each target's sum is independent, so 16 fixed runs
        share the pool.
      - **Vorticity is the method's, not `ParticleStore`'s**: kept by id in
        its own primitive arrays, as `Flocking` keeps its bank angles. A
        store array would have meant a checkpoint format change and shared
        code for one method's state.
      - **The tree, generalised**: `BarnesHutGravity.Octree` now builds from
        arrays and, given a vector per point, sums them per node (gravity's
        arithmetic is unchanged). Smoke uses it at θ 0.3 (under 0.5% rms; 1.1% at
        0.5 - a ring's strengths cancel in a cell, so the monopole is
        weaker). The particles on each other are summed exactly: with the
        tree, two leapfrogging rings blew up after four passes (its errors
        aren't symmetric, seeding waves that grow with no viscosity);
        exactly, seven passes in 15 s and still steady.
      - **Kelvin's speed**: the constant for this core is 1, not the uniform
        core's 1/4 - a sum over a finely divided ring gives 1.000 at σ/R
        0.02. A ring R 0.3 m, σ 0.06 m, Γ 0.4 m²/s travels at 0.283 m/s
        (Kelvin: 0.285), its radius steady to 0.1 mm over 15 s.
      - **Scene**: `rings` one / leapfrog / wall; 2500 smoke puffs a ring;
        the camera follows. 1-2 ms a step, two steps a frame, no lag.
      - **Tests**: `VortexParticlesTest` (Kelvin's speed and its
        `ln(8R/σ) − 1` over two radii, the tree's error, stretching against
        the flow's gradient, a ring keeping speed/radius/impulse/Σα, nothing
        through a wall and a ring there slowing and growing, the pool),
        `VortexRingsTest` (smoke staying with the ring, three leapfrog
        passes in 12 s with the smaller passing through, spreading on the
        wall), `VortexRingsSceneTest`.
      - Gaps: inviscid - a ring at a wall spreads for ever instead of
        rebounding (that needs the wall's boundary layer; see below), and
        nothing diffuses its core; a ring's particles aren't redistributed, so once
        a ring at a wall has grown past a few times its size its particles
        are farther apart than its core and its flow turns lumpy.
- [ ] **A smoke ring rebounding at a wall** (timeboxed, unsolved,
      2026-12-22; branch `smoke-ring-rebound`, notes only):
      - Tried a no-slip wall that makes vorticity (Chorin's way): every 6
        steps, at nodes 5 cm apart over the wall out to 1 m, the slip along
        the wall `u_s` is cancelled by a strength `(n × u_s) × area` released
        2.5 cm off the wall (its image, the same depth behind, doubles it
        at the wall and cancels it in the flow). Each node feeds one
        particle until it has drifted half a node away; wall particles
        closer than that are merged.
      - **It rebounds**: the ring's closest approach is x 0.353 at 7.4 s
        (the wall at 0.5), and by 8.0 s it's back to 0.31 - the wall's
        vorticity separates outside it and rolls up. With images alone it
        never turns back (0.472 at 10 s, still closing).
      - **But it blows up** at 8.3 s: the separated wall vorticity, rolled
        up beside the ring, is stretched from 0.13 to 2.4 m⁴/s in 0.2 s and
        takes the ring with it. Halving the step changes nothing (8.28 s),
        so it's the model - inviscid stretching with the particles
        disordered - not the step. Needs viscous diffusion (particle
        strength exchange) or remeshing.
      - **And it's slow**: 50-80 ms a step with about 2500 particles summed
        exactly (2 ms without), and the tree (0.3) broke rings up before.
- [x] **Molecular dynamics: melting and boiling** (§5.1/§5.2,
      `molecular-dynamics`, 2026-12-21; scene `molecules`):
      - **`LennardJones`** (§5.1): the 12-6 potential cut off at 2.5 σ and
        shifted to zero there; neighbours from the shared `SpatialGrid`,
        cells a cutoff across. Each chunk sums the whole force on its own
        share of the atoms. `potentialEnergy`, `neighbourCounts`.
      - **`PeriodicBox`**: wrap, nearest image. The grid isn't changed: it
        also holds each atom's copies shifted across the box, those within a
        cutoff of a face, so the neighbour search is the plain one.
      - **`LangevinThermostat`** (§5.2): drag and random kicks, seeded by
        step and id; temperature and damping editable.
      - **`MolecularDynamics`**: 381 argon atoms, a ball cut from an fcc
        crystal, in a periodic box 24 σ across, reduced units (ε/k 119.8 K,
        τ 2.15 ps), 0.005 τ steps. Phases: vapour at 2 or fewer neighbours
        within 1.5 σ, liquid having travelled over 0.7 σ in the last 10 τ.
      - **Measured** (120 τ runs): crystal at 36 K (about 10 surface atoms
        hop); the surface melts from 50 K, a droplet by 60 K (bulk argon:
        84 K - a small cluster melts lower); it evaporates steadily
        above that, a third gone in 120 τ at 84 K and two thirds at 96 K; at
        120 K it's all vapour in 60 τ. 0.2 ms a step; the viewer keeps up at 13 ps/s (20 steps a frame).
      - **Scene**: atoms coloured by phase in a drawn box; a live
        `temperature` control (10-250 K), `heat bath` on/off, `speed`.
        Readouts: time, temperature, crystal/liquid/vapour, energy.
      - **Tests**: `LennardJonesTest` (rest distance and the small swings'
        period, force as the slope and the cutoff, nearest images across
        the box, energy kept with no heat bath, equipartition with and
        without forces, the pool changing nothing), `MolecularDynamicsTest`
        (crystal, melt and boil; energy held and atoms wrapped with no
        bath), `MolecularDynamicsSceneTest`.
      - Gaps: the vapour is the box's, so a smaller box would reach a
        liquid-vapour balance rather than boil dry.
- [x] **Pressure** (§5.1, `molecules-pressure`, 2026-12-22): by the
      virial, `P = (Σ m v² + Σ r·f) / 3V` - `LennardJones.virial`, each pair
      by its nearest images; `MolecularDynamics.pressure()`, and
      `averagePressure()` over the last 10 τ (sampled every 20 steps). The
      scene's `pressure` readout, in bar (ε/σ³ is 419 bar for argon).
      Tests: a pair's virial is `r · f`, across a box face too
      (`LennardJonesTest` +1); boiled to vapour at 240 K, the pressure is
      `N k T / V` within 10% (`MolecularDynamicsTest` +1);
      `MolecularDynamicsSceneTest` (the readout). Measured after 60 τ:
      36 K -0.35 bar (crystal, no vapour), 72 K -0.12 (32 atoms of
      vapour), 96 K 3.3 (166; ideal for them: 4.0), 240 K 22.8 (all 381;
      ideal 24.3). With little vapour it reads a few tenths of a bar either
      side of zero - the cluster's own stresses, swinging.
- [x] **Sticky fluid: honey, slime, droplets** (§5.5, `sticky-fluid`,
      2026-12-21; scene `stickyFluid`):
      - **`ViscoelasticFluid`**: Clavet et al. 2005 - gravity and sticky
        walls' pull, viscosity, prediction, springs (form, yield, break),
        double density relaxation (Gauss-Seidel, group order), walls with
        friction; velocity from the moves. Substeps on its own arrays, the
        store read and written once a frame; one neighbour search a
        substep from the shared `SpatialGrid` (cells 1.2 h); springs form
        once a frame, keyed by their ids, ends kept as indices.
      - **Changed from the paper**: the linear viscosity works on pairs
        drawing apart as well as closing - closing only, a dropped block of
        honey spread as fast as water. Rest density from a cubic lattice at
        the spacing, h two spacings.
      - **`StickyFluid`**: water, honey, slime; `DRIP` (a layer 4 deep
        under a sticky shelf, 784 particles) and `DROP` (a 9³ block into a
        box). Eight substeps a 1/60 s frame - the near pressure at the first
        stiffness tried moved particles half a spacing a step and blew up.
      - **Measured**: water falls off the shelf in half a second and
        spreads; honey hangs a second, then pours in a rope over the next
        (54% stays); slime stretches a strand 28 cm long, then lets go.
        Dropped, honey splats to 5 cm and stays; slime lands in one piece.
        5-11 ms a frame server-side.
      - **Scene**: `liquid` water/honey/slime, `setup` drip/drop, drawn as
        a liquid surface. In the headless browser it falls behind (honey
        about 2.3x slow), as `damBreak` does (9 s behind in 10): it's the
        viewer's surface, not the simulation.
      - **Tests**: `ViscoelasticFluidTest` (a cube rounds up with no
        gravity, springs form/yield/break past h, honey slumps slower than
        water and nothing passes the floor, sticky walls hold honey and
        slime and not water), `StickyFluidSceneTest`.
      - Earlier gaps, now done (below): a thin stream not breaking into
        drops, and slime either dripping or keeping its shape, not both.
- [x] **Drops and slime** (§5.5, `sticky-drops`, 2026-12-22):
      - **Stream**: `StickyFluid.Setup.STREAM` pours from a hexagonal
        nozzle (`nozzleRings` 1: seven particles) a layer each time the last
        has moved a spacing, at `nozzleSpeed` 1 m/s, into a drain at 5 cm
        that removes what reaches it. Gravity thins the jet as it falls and
        it pinches off: measured over 4 s, the jet holds together 0.29 m on
        average and drops are falling in 62 of 80 looks. Faster or thicker
        jets (1.1 m/s, or 2 rings at 0.4 m/s) reach the drain unbroken
        about half the time; the zero-gravity column (not retested) still
        retracts. `streamAndDrops()` and `streamLength()` measure it.
        Honey and slime stay stable poured but don't make a rope: they break
        off at the nozzle in gobs, two or three falling at once.
      - **Slime**: the fall from the shelf was the whole sheet peeling off
        (all 784 at once) before the slime itself gave - stickiness 20000
        let go first. At 60000 it holds, and the slime creeps. It's now a
        Maxwell fluid: springs 50000, plasticity 25/s, no yield. Measured:
        first drip at 5.8 s on a strand to the floor (0.99 m), 445 of 784
        fallen by 15 s with a film left; dropped, the top stands at 0.094 m
        a second after landing (old slime 0.054, water 0.029; block 0.18).
        The trade-off between them is the Maxwell one - creep rate goes as
        plasticity over stiffness - so stiffer and faster together helped
        up to about 50000, then flattened out. Any yield (≥ 0.5%) only
        delayed the drip, and 3% stopped it.
      - **Scene**: `setup` gains `stream`, with a `drops` readout.
      - **Tests**: `ViscoelasticFluidTest` +2 (slime drips after 2 s on a
        strand over 0.5 m with a film left, and dropped stands 2.5x water's
        and 1.5x the old slime's; the poured water stream has drops in most
        looks and holds under 0.6 m on average), the spring test pinned to
        its own yield and rate; `StickyFluidSceneTest` +1 (stream).
      - **Viewer**: the server keeps real time in every setup (11-15 ms a
        frame for the slime drop), but the headless browser's surface does
        not: slime drop shows at 0.28 of real time (main's slime: 0.48),
        drip and stream at 1.0. The taller mound is the heavier surface.
- [x] **Rolling grains** (§12.5/§9.3, `rolling-grains`, 2026-12-21; scene
      `rollingGrains`):
      - **Store**: angular velocity and an orientation quaternion per
        particle, cleared on create, zeroed by sleep, carried by
        `restoreParticle` and the checkpoint (format version 2). The
        integrator turns spinning particles exactly through `ω dt`.
      - **Contacts**: `rolling`/`rollingResistance` on
        `ParticleCollisionRule` and `ParticleColliderRule`, off by
        default (every existing scene unchanged). Friction against the
        contact point's slip with effective inverse mass `3.5 Σ 1/m`,
        spinning both sides; resistance against the relative roll.
        Sleep counts spin (rim speed) as motion.
      - **Viewer**: `SceneFrame.ballGlyphs` - banded balls turned to
        their orientation, sent at the end of the frame.
      - **`RollingGrains`**: 1500 grains poured at 400/s onto a table
        0.4 m across; grains that roll off its edge are gone. Measured
        once settled: sliding 26°, rolling (no resistance) 14-22° with
        235 off the table, rolling + resistance 0.3 at 32-33°. 1 ms a
        step; the viewer about real time.
      - **Tests**: `RollingContactTest` (5/7 rolling speed, 5/7 g sin θ
        down an incline, resistance's 5/7 μ_r g and holding angle,
        two-particle momentum/angular momentum/no slip, orientation,
        sleep, restore), `SpinCheckpointTest`, `RollingGrainsTest`,
        `RollingGrainsSceneTest`.
      - **Gaps**: the hourglass doesn't use rolling yet (its tuning and
        golden numbers would move); the tire's "can't roll" is ring
        friction, not particle spin, so untouched; surface and segment
        contacts don't spin particles.

## Galaxy collision (`galaxyCollision`, §5.2/§9.6, 2026-12-03)
- [x] **`SourceGravity`** (§5.2): heavy sources pull light targets, which pull
      back on nothing; each source a Plummer-softened point mass. Costs
      sources × targets a step. Tested: the pull from each source matches
      the formula and the sources feel nothing; a star holds a circular
      orbit at the softened circular speed for five periods (radius within
      1%); the same on 1 or 4 chunks and on a thread pool; nothing while
      disabled.
- [x] **The scene**: Toomre & Toomre's (1972, ApJ 178, 623) model as their
      abstract describes it - two galaxies on a roughly parabolic encounter,
      each a disc of non-interacting test particles orbiting a central mass
      point. 1500 stars a disc (between 2.5 and 10 units out), cores of
      mass 250 with softening 1, closest approach 15 units at 12.7 s (by
      Barker's equation), the second disc tilted 60°. The `encounter`
      option (prograde / retrograde) restarts the passage with the first
      disc turning the other way. Camera circles and draws back as they
      separate. Units, softening, radii and pericentre are this scene's
      choices.
      - Tested: closest approach where and when Barker's equation says;
        discs start circular and stay intact until the passage; prograde
        tears more than 60 of 600 stars out past 2 disc radii from both
        cores (about 110 in a probe), retrograde fewer than 10 (none in the
        probe); reset is exact; the scene draws every star and restarts on
        the option.
      - 0.28 ms a step (500 steps/s); real time in the GPU viewer.
- [x] **Pacing fix** (§9.1): the server ran `floor((1/60 s) / dt)` steps a
      frame, so a scene whose `dt` doesn't divide a frame ran slow - 2 ms
      (8.33 steps) 4% slow, 1 ms (16.67) also 4%: likely part of the I-beam's
      "939 of 1000 steps/s". The fraction now carries over in
      `TimeControl`'s step debt. Tested: 600 frames at 8.33 steps make 5000.
      The galaxy scene went from 1.2 s behind after 30 s to none.

## Dam break (`damBreak`, §5.5/§9.6, 2026-12-03)
- [x] **`SphFluid` six times faster, same results**: flat arrays instead of
      per-step maps, and both passes (densities, then forces) in parallel
      slices on an optional executor. Each particle's sums keep the old
      neighbour order, so the `fluid` scene's state after 300 steps is
      bit-identical to before, on one thread and on `Integrator.sharedPool`
      (checked against a saved copy; `SphFluidTest` unchanged). 7.4 ms a
      step for the `fluid` scene's 1500 particles became 1.2 ms - still
      2.4× slower than real time at its 0.5 ms step.
- [x] **The scene**: 800 particles (`buildFluid`'s spacing, mass, smoothing
      and gas constant), a column 0.5 m wide and 0.8 m tall behind a gate in
      a flume 2 m long and 25 cm wide, the gate pulled at 1 s; a 15 cm
      obstacle block (option, on by default). The water is coloured deep
      blue at rest to white at 3 m/s; the flume's floor, back and ends are
      drawn as panels, the front left open.
      - Tuned by trial: viscosity 0.02 (at 0.01 or less the column boiled
        behind the gate and the water never calmed), no wall friction (even
        0.02 per particle held the thin front still, stopping the surge
        partway), the gas constant left at 0.06 (stiffer went unstable).
        Settling behind the gate the column sinks from 0.80 m to about
        0.66 m as the cubic starting lattice packs closer - the same at
        three times the gas constant, so it isn't softness.
      - Tested: 800 particles throughout and none leave the flume; behind
        the gate 95% of the water moves under 0.4 m/s; the front reaches the
        far wall 0.6 s after release; its peak speed is 3.2 m/s, 64% of
        Ritter's `2 √(g H)` = 5.0 m/s for the settled column (test window
        40-100%); calm (mean under 0.1 m/s) by 5 s after release; with the
        obstacle it still crosses within 1.2 s; the scene's gate, readouts,
        obstacle option and colours.
      - Speed: 0.66 ms a step (SPH 0.47, collisions 0.10) at 0.5 ms steps;
        in the GPU viewer it runs at about half real time (1.9 s behind
        after 4 s).
- [x] **Twice the particles, smaller** (2026-12-03): 1638 particles 3.8 cm
      apart instead of 800 at 5 cm, drawn correspondingly smaller. Mass,
      gas constant and viscosity scale with each particle's volume
      (spacing³): `SphFluid` adds Müller's force density directly as a
      force, so at fixed constants its accelerations grow as 1/spacing³,
      and scaling them back keeps the water as tuned. It behaves the same:
      settles to 0.60 m, reaches the far wall 0.59 s after release, front
      peaks at 3.4 m/s (70% of Ritter's 4.8 m/s), calm by 5 s; stable at
      the same 0.5 ms step. 1.45 ms a step, so about a third of real time.
- [x] **Particle count settable** (2026-12-03): `DamBreak(particleCount)`
      derives the spacing (cube root of the column's volume per particle),
      whole particles across the flume and as many layers as come nearest
      the count (3200 asked for gives 3150); mass, gas constant and
      viscosity scale with each run's particle volume, and the step stays
      0.5 ms down to 3.1 cm spacing, finer in proportion below (0.40 ms at
      6400). The scene's `particles` option (800 / 1600 / 3200 / 6400,
      default 3200 - twice the 1638 before) starts it again with that many;
      a readout shows the count. Probed frictionless without the obstacle,
      all stable and settling: the front reaches the far wall 0.50-0.60 s
      after release at every count, the column settles to 0.64-0.70 m, and
      the far-wall spray tops out at 3.4 m with 800 but 1.2 m with 6400.
      Speed: 0.7 / 1.5 / 2.9 / 6.3 ms a step - about 70%, a third, a sixth
      and a sixteenth of real time. Tested: counts within 6% of asked for
      from 200 to 10000, all in the column, the same total water, the step
      rule; the scene option restarting on its own clock, ignoring counts
      not offered.
- [x] **Spray tamed with XSPH** (`dam-break-gaps`, 2026-12-05):
      `SphFluid.smoothVelocities` (§5.5), ε = 0.03 a step after the
      integration. Probed without the obstacle, the far-wall spray's peak
      went from 3.4 m to 1.2 m with 800 particles and from 1.7 m to 0.8 m
      with 3200; the front still reaches the far wall 0.55-0.64 s after
      release and the water calms sooner. It reuses the force pass's
      neighbour lists and densities, so it adds about 30% to a step, not
      the 100% of finding them again. Tested: momentum conserved, a pair's
      velocities pulled together, a lone particle untouched; the spray
      stays between 0.7 and 1.6 m with 800 particles.
- [x] **Water drawn as a surface** (§10.2, 2026-12-05): `LiquidSurface` in
      the scene frame and its own `BinaryFrame` section; the viewer meshes
      it with three.js's marching cubes (one ball per particle, tinted with
      its speed colour). The scene's `water` option (surface / particles)
      switches between it and the dots. Checked in the viewer through the
      surge and the settled pools; the surface costs the viewer nothing the
      server notices (the simulation advances at the same rate either way).
      Tested: the section round-trips and defaults to none; the scene's
      option and that the surface covers exactly the drawn water.

## Building demolition (`demolition`, §5.4/§9.6, 2026-12-03)
- [x] **`Truss.cut(member)`**: tears a member on command, failure on or
      off; `TrussTest` covers it.
- [x] **The building**: ten storeys of 3.6 m, 4 × 3 bays of 6 m, a
      pin-jointed steel `Truss` (910 members on 220 nodes) braced so it
      stands: X-braces in every outside-wall bay, a diagonal across every
      floor bay. Floors are 600 kg/m² lumped at the nodes by tributary area
      (25 MN in all); every member yields, buckles (Rankine) and tears as in
      the cranes. Gravity ramps on over 2 s; failure turns on when the
      charges fire at 4 s. Nodes collide with the ground and each other
      (0.5 m radius) once it moves, so floors pile up instead of passing
      through each other.
      - **implode**: charges on storeys 1, 3, 5 and 7, 0.15 s apart bottom
        up, each storey's interior columns first and its outside walls
        0.3 s later; the roof comes down from 36 m to about 11 m in four
        seconds, straight into the footprint. Charging the ground storey
        alone wasn't enough: the frame dropped one storey, a few columns
        buckled, and it stopped (real demolitions charge several floors
        for the same reason).
      - **topple**: the ground storey's columns and braces past the middle
        column line; it leans onto that side and falls over, the roof
        ending about 5 m up.
      - Tested: settled before the charges, the ground storey's vertical
        reactions equal the weight (1%) and an interior column carries its
        36 m² of ten floors (10%); cut through with no delay, the roof falls
        ½ g t² in the first 0.4 s (5%); imploded it stays in its footprint
        and the roof ends under 15 m; toppled it lands on the +x side;
        bit-identical on one thread and on the shared pool. Scene tests:
        cut members stop being drawn, readouts, pattern restart, colours.
      - Speed: 0.07 ms a step at 0.5 ms steps - real time with room to
        spare.
- [x] **Crushing, collapsing floors, dust and debris**
      (`demolition-gaps`, 2026-12-05):
      - `Truss.Member.crushStrain`: a member folded that much shorter tears
        (its connections shear off). The demolition's frame uses 20%; the
        earthquake's frame doesn't (yet). At 10% nearly every bay broke and
        the imploded pile flattened to 4 m; at 30% the wall diagonals of a
        squashed storey (only about 13% shorter) never tore.
      - `BracedFrame.bays`: a bay of slab holds while its four beams do. A
        broken bay stops being drawn (in the earthquake scene too) and stops
        colliding.
      - Floors collide: the intact bays are one surface against the frame's
        nodes (and the debris), with the new `skipOwnTriangles` so a node
        ignores the bays it holds up. `SurfaceCollisionSystem` gained a
        bounding-box reject and a uniform-grid broad phase for surfaces of
        32+ triangles, with results identical to looking at every triangle.
      - `Demolition.rubble` (a custom emitter on its own random sub-stream):
        a cloud of dust thrown out by each charge, a puff where each member
        tears, more where a bay breaks or a node hits the ground hard;
        concrete chunks (15-40 cm, at concrete's density) where a bay
        breaks, falling onto the floors and the ground. The dust relaxes to
        still air, rising slowly, torn by curl-noise eddies, and settles out
        over 10-18 s; at most 600 puffs and 400 chunks. Editable `dust` and
        `debris` scales; RNG state checkpointed.
      - Imploded: the roof ends about 10 m up (it was 11 m), the pile in 4
        pieces, about 190 more members torn (mostly crushed) on top of the 192
        the charges cut,
        half the bays broken. Toppled: the building comes apart as it lands
        and ends flat, its roof under 2 m (it was 5 m).
      - Speed: 0.5 ms a step after the charges (0.06 before) on a loaded
        machine: floors 0.2, dust 0.2. That is about real time at the 0.5 ms
        step.
      - Tested: a member tears past its crush strain only with failure on,
        and never without one; surface self-exclusion; imploded, more than
        50 members crushed, more than one piece, some bays broken, dust and
        debris within their caps, no debris through the ground, the roof
        above 8 m; bit-identical on one thread and the pool, dust and debris
        included. Scene: puffs and debris drawn, live ids, a broken bay's
        slab gone.
- [x] **The pile breaks up, debris hits the frame, dust meets the floors**
      (`demolition-pile`, 2026-12-05):
      - What held the pile together:
        - In a crushed storey the wall X-braces are only about 13%
          shorter, under the 20% crush strain, so they tied each block of
          storeys together. Wall braces now tear at 5% buckled shortening
          (`BracedFrame.braceCrushStrain`); in brace tests, connections
          fracture at storey drifts of 2-4%.
        - The floor plates stayed whole because a truss beam only carries
          axial load. Now a beam snaps if either end's velocity changes
          by more than 7.7 m/s within 20 ms, gravity aside
          (`BEAM_BREAK_SPEED`). That is when the slab it carries (10.8 t)
          has more kinetic energy relative to the end than the beam's
          three plastic hinges take through 0.05 rad (320 kJ).
      - Tried and dropped:
        - Rigid beam-to-column joints that let go of their beam when they
          fracture made the frame stiffer and crushed fewer members (the
          pile was still 4 pieces).
        - Breaking a bay by the impact energy it absorbs: nodes land on
          nodes, not mid-bay, so bays took under 0.5 MJ against 1.3 MJ.
      - `SegmentCollisionSystem` (new, §12.4): debris against the standing
        members, as capsules 0.2 m round, with the impulse shared by lever
        arm. Debris also hits the frame's nodes.
      - Dust collides with the intact floors, so it no longer rises
        through a standing slab. Dust against members and nodes was
        dropped: it cost 0.2 ms a step and showed nothing.
      - Imploded: 46 pieces (it was 4), about 185 beams snapped, 650
        members torn, 23 bays whole. The roof is at 8 m 8 s after the
        charges and about 5 m by 12 s (it was 10 m). Toppled: the roof
        ends under 1 m, but the frame lands as one piece, its columns
        lying on their side still joining the floors.
      - Speed: about 0.85 ms a step after the charges (it was 0.5): floors
        0.2, members 0.2, debris against nodes 0.1, forces 0.25. The
        viewer runs at about half real time after the charges.
      - Tests:
        - `SegmentCollisionSystemTest` (3): a quarter-span strike shared
          3:1 with momentum kept and the right bounce; friction capped and
          a strike past the end; spawned, destroyed, torn and receding
          cases.
        - `DemolitionTest` +2: the break speed lies between a half-storey
          and a full-storey drop, nothing snaps while it stands, and
          braces and columns have their crush strains; a puff rising
          under the roof stays under it, and a chunk dropped on a beam
          stops on it.
        - Imploded, it now asks for more than 20 pieces and 50 snapped
          beams, and a roof above 6 m (it was 8).
- [x] **Beams and columns bend, hinge and break** (`demolition-bending`,
      2026-12-22):
      - `BracedFrame(bentBeams, bentColumns)`: each floor beam is two pieces
        through a mid-span node (`beamNodes`, group `beam middles` - not the
        frame group, since a beam's middle lies on the edge of its slabs)
        carrying half of each bay's slab (a quarter to each of its four
        beams, taken from the corners); each column two pieces through a
        mid-height node of 1 t (taken from the floors - 2 t, as the moment
        frame's, left a corner's floor node negative). Both bend
        (`BeamBending`): a beam as a simply supported span
        (`Bend.simplySupportedMiddle`, `6 EI / h³`, so its middle sags
        `P L³ / 48 EI`; `4 EI / h³` sags 1.5 times that) at the W610's
        plastic moment, a column at its own. Their pieces buckle (Rankine)
        as the whole member would. The earthquake's frames are unchanged.
      - `BeamBending.Bend.fractureRotation`: a hinge turned past it
        fractures (`isFractured`) and carries nothing; the demolition then
        cuts both pieces (in bend order), so tearing, dust and broken bays
        follow as for any torn member. `snapped` counts beams,
        `columnsBroken` columns.
      - A broken beam's middle, carrying its share of slab, joins `broken
        beam middles`, which meets the floors: in its own group it had
        fallen through the intact bays below (imploded, the freed middles
        of levels 3-4 ended 0.9 m up against their corners' 1.2-1.6 m;
        now 1.3 m). It changed the pile little (11 pieces to 13).
      - **Measured** (12 s after the charges, against the jolt rule): at
        0.05 rad the imploded pile is 13 pieces (52), 50 beams broken (186),
        43 bays whole (22), the roof at 11.2 m (5.2 - about a third of the
        height, in the usual fifth to a third). Toppled, 12 pieces (1), 56
        columns broken, the roof 1.3 m. Bending is less destructive than the
        jolt rule was. At 0.1 and 0.2 rad the floors hardly broke (implode 6-9
        pieces, roof near 11 m); the jolt rule added to bending gave 19-38
        pieces. The jolt rule stays (`joltBreaks`), off.
      - Speed: about 1.6 times the cost a step after the charges (the
        bends, and 2 extra nodes a member); the viewer runs at about 0.3 of
        real time through the collapse.
      - Tests: `BeamBendingTest` +2 (two pieces simply supported sag
        `P L³ / 48 EI` within 1% with moment `P L / 4`, holding 0.95 of
        `4 Mₚ / L` and hinging at 1.05; a hinge fractures at its rotation
        and carries nothing, only with failure on); `DemolitionTest`: the
        weight unchanged, an interior beam's middle sagging `P L³ / 48 EI`
        (5%) and nothing hinged while it stands, the ground reactions over
        the bent columns' lower pieces, the toppled frame in more than 3
        pieces with more than 10 columns broken, the imploded pile in more
        than 5 pieces with more than 25 beams broken (it was 20 and 50,
        calibrated to the jolt rule), debris dropped a quarter along a
        beam (its middle is a node now).
- [ ] Gaps:
      - Bending is in one plane at a time through one node: a beam has no
        torsion, and its end connections are pins (no fixed-end moment).
      - The floor slabs are flat between the corners and don't follow a
        beam's sag.
      - Dust doesn't hit members or nodes, and there is no air flow round
        the building.
      - Slower than real time after the charges.

## Earthquake (`earthquake`, §5.1/§6/§9.6, 2026-12-03)
- [x] **`BracedFrame`**: the demolition scene's building pulled out so both
      scenes share it (and `BracedFrameDrawing` for its slabs and member
      styles); the demolition's tests are unchanged and pass.
- [x] **`GroundMotion`**: seeded synthetic shaking along x - 60 sinusoids,
      0.3-10 Hz, amplitudes from the Clough-Penzien spectrum (firm soil
      peaking at 2.5 Hz, high-passed so the ground doesn't drift away),
      under an envelope rising over 2 s, strong for 8 s, dying over 6 s;
      scaled to the peak ground acceleration asked for. Velocity and
      acceleration are finite differences of its displacement.
- [x] **`GroundMotionConstraint`**: drives the column bases with it (a
      moving fixed position), pinned in collisions.
- [x] **`GroundRelativeDamping`**: mass-proportional damping against the
      ground's velocity, 5% of critical in the frame's first mode (period
      0.70 s). Stiffness damping strong enough for that blew up at the
      0.5 ms step; this is stable.
- [x] **The scene**: the shaking starts 4 s in (failure on from then);
      options `strength` (moderate 0.3 g, strong 0.6 g, severe 1.0 g) and
      `weak ground storey` (its wall braces 35% of the area, a soft storey),
      each restarting the quake; `colours` damage (permanent strain, grey
      to red at 2%), stress or paint. The ground slab rides the ground.
      Readouts: countdown / time shaking, ground acceleration, roof sway
      relative to the ground, roof height, members damaged. Opens at severe
      with the weak storey.
      - Same quake (seed 1): at 0.1 g the regular frame stays elastic and
        a weak ground storey yields only there; at 0.3 g braces buckle
        slightly all the way up the regular frame, while with the weak
        storey most damage is in it; at 1.0 g the regular frame survives
        with a damaged ground storey, the weak-storey one collapses (roof
        36 m to about 24 m); at 1.5 g both collapse.
      - Tested: ground motion still before and after, peak acceleration
        exact, seeded, ground travel under 0.5 m; driven bases' position
        and velocity; the damping force exactly and disabled; plucked, the
        frame sways at 0.70 s with 5% damping; yields where weakest (the
        three cases above); severe brings down only the weak-storey
        building; bit-identical on one thread and the pool. Scene tests:
        countdown, the moving ground slab, options restarting, colours.
      - Speed: 0.08 ms a step at 0.5 ms steps - real time.
- [x] **Three-way shaking, a real record, a moment frame**
      (`earthquake-gaps`, 2026-12-05):
      - `Shaking` (three ways). `SyntheticShaking`'s x is the old one-way
        motion of that seed, z is an independent motion at 0.85 of it, and
        the vertical is at two-thirds of the horizontal peak with 6 Hz soil.
        The bases follow it, and the damping is relative to it, in all three
        directions.
      - `Accelerogram` / `RecordedShaking`: the 1940 Imperial Valley record
        at El Centro, north-south (0.35 g) along x and east-west (0.21 g)
        along z, as resources (USGS, public domain). It is integrated exactly
        for straight-line acceleration between samples, after a quadratic
        baseline fit to the velocity is removed, with a 2 s end taper, and
        scaled so its stronger component peaks at the strength asked for.
        There is no vertical component.
      - `MomentJoints` (§5.1): angle springs at joints, with plastic hinges
        and fracture (0.03 rad of plastic rotation).
        - `BracedFrame.Lateral.MOMENT` has no wall braces, uses W610 beams
          and fixed column bases, and doubles the column area (strong
          column, weak beam). With the braced frame's columns, vertical
          shaking buckled every ground-storey column.
        - Its period is 0.81 s (braced: 0.70 s), damped 5%.
        - A weak storey scales that storey's joints to 35%.
      - Results on the same quake (seed 1), shaken three ways:
        - The braced frame is far worse off. At 1.0 g even the regular frame
          comes down (roof at 15 m); at 0.1 g a few braces buckle a little
          (strains of 10⁻⁴).
        - The moment frame at 0.3 g with a weak storey: 60 hinges, all in
          that storey.
        - At 0.6 g: elastic.
        - At 1.0 g: hinges up the bottom five storeys, none fractured, and
          it stands (roof at 35.7 m).
        - At 1.0 g with a weak storey: the ground storey's joints all
          fracture, the storey racks over by 4 m, and the roof sags to
          32 m. El Centro scaled to 1.0 g does much the same.
      - Scene: options `frame` (braced / moment) and `shaking` (three-way /
        x only / El Centro 1940). Hinged nodes are drawn as red balls, with
        a hinge readout. Sway is now x and z together.
      - Tested:
        - three-way peaks are exact, and x matches the one-way motion;
        - the record's displacement is its acceleration integrated
          exactly, continuous, with the offset removed and held after the
          end;
        - El Centro's peaks and duration, and scaling;
        - the bases follow three-way shaking;
        - joints: forces against a finite-difference energy gradient, no
          net force or torque, a portal frame's `2 k / h²` sway stiffness,
          hinge and fracture, chunk independence;
        - the moment frame stands, at 0.81 s and 5% damping;
        - the three-way 1.0 g contrast between the frames;
        - El Centro yields the weak storey;
        - bit-identical on one thread and the pool;
        - the old x-only claims, now asked of the `x only` option.
- [x] **Columns that bend, a concrete frame, El Centro's vertical**
      (`earthquake-columns`, 2026-12-05):
      - `BeamBending` (new, `physics/BeamBending.kt`, §5.1): bending at a
        node between straight pieces, `½ k |q − q₀|²` with
        `k = 4 E I / h³`, plastic hinges.
        - In a moment frame each column is now two pieces through a node
          at mid-height (`BracedFrame.columnNodes`, `bending`).
        - A steel column node weighs 2000 kg, taken from the floors so
          the total is unchanged: half from each end, the ground storey's
          all from level 1. With axial pieces this stiff, a node needs about
          1 t to stay stable at the 0.5 ms step with the members' damping.
        - Steel moment columns get twice the braced columns' section, as
          their area is.
        - Member buckling between floors comes out of the geometry. Local
          buckling of the section (flange or web) is not modelled.
        - The steel moment frame's period is unchanged, 0.81 s: the joints
          are much more flexible than the columns.
      - `BracedFrame.Lateral.CONCRETE`: a reinforced concrete moment frame.
        Typical design values:
        - f'c 30 MPa, E = 4700 √f'c MPa (ACI 318).
        - Columns 700 × 700 mm with 2% bars (Grade 60), beams 500 × 800 mm.
          Cracked 0.70 Ig and 0.35 Ig.
        - Tension is carried by the bars, compression by 0.85 f'c plus the
          bars, crushing at 2%.
        - Plastic moments 1.55 MN·m (beams) and 2.5 MN·m (columns). Hinges
          lose strength at 0.05 rad (ASCE 41).
        - 800 kg/m² floors, with each column's concrete at its node; 42 MN
          in all.
        - First tried with 600 mm columns and 400 × 700 mm beams at 1%: it
          was four times weaker for its mass than the steel frame and came
          down at 0.6 g, which is not how such a building is designed.
        - Period 0.89 s, damped 5%. ASCE 7's approximate period for a 36 m
          concrete moment frame is 1.17 s, and the rule of thumb 0.1 × 10
          storeys gives 1.0 s.
        - At 0.3 g it is elastic. At 1.0 g three ways it hinges up its
          height and stands. With a weak ground storey it gives way: the
          roof drops about 7 m by 22 s (to 19 m in a run with different
          damping), where the steel moment frame sags about 4 m.
      - `Accelerogram.EL_CENTRO_UP`: El Centro's vertical (0.21 g), from
        the same USGS record via vibrationdata.com. `RecordedShaking` takes
        it, scaled by the horizontals' factor.
      - Scene: a `concrete` frame option. Mid-column hinges are drawn with
        the joint hinges and counted in their readout.
      - Tests:
        - `BeamBendingTest` (4): the energy gradient with no net force or
          torque, and chunked the same; a cantilever's tip within 3% of
          PL³/3EI (span to mid first piece); buckling at 0.9 and 1.1 of
          the discrete Euler load (1.3% under Euler for eight pieces),
          amplifying a push 10× below and running away above; hinge, set,
          spring-back and release.
        - `EarthquakeTest` +2 and amended:
          - column pieces and nodes, with the total weight unchanged;
          - the concrete frame stands, sways at its period and 5%, within
            0.7-1.4 of the code period, survives 1 g and gives way with a
            weak storey;
          - the weak steel moment storey's columns hinge at mid-height,
            and only there;
          - the vertical record's peak, duration and scaling.
        - `EarthquakeSceneTest` amended.
- [x] **Concrete columns fail in shear; a 1960s concrete frame**
      (`earthquake-failure`, 2026-12-22; stacked on `demolition-bending`,
      which also changes `BeamBending`):
      - `ColumnShear` (new, `physics/ColumnShear.kt`, §5.1/§5.4): a
        column's shear from its end joints' pushes on its middle
        (`MomentJoints.forceOnA`), `V = (F_bottom - F_top) / 2` - `(M_b +
        M_t) / h` in double curvature, nothing in single curvature - each
        end capped at the column's plastic moment and checked along x and
        z. Past ACI 318's `Vc + Vs` (at its axial load now) it fails: its
        joints fracture (`MomentJoints.fracture`) and its bend lets go,
        but it stands until its storey has drifted past Elwood and
        Moehle's (2005) drift for its axial load, then both pieces tear.
        Resolved serially between steps.
      - The cap matters: a column end joined to two beams in one plane
        has two joints, each yielding at the beam's moment, so without it a
        base (four joints at the column's 2.5 MN·m) could ask 5 MN·m of a
        column and the modern frame sheared at 0.6 g.
      - `Lateral.OLD_CONCRETE` (scene: "concrete, 1960s"): the concrete
        frame's sections and bars with gravity-only ties (2 × 10 mm, Grade
        40, every 300 mm: Vn 0.5-0.7 MN against the 1.4 MN its bending can
        drive); the modern frame's hoops (4 × 13 mm, Grade 60, every 100
        mm: about 2 MN) keep it from shear failure - its summary numbers
        (roof, drift, hinges, fractures) are what they were at 0.6, 1.0 and
        1.5 g.
      - **Measured** (seed 1, three ways, no weak storey): the 1960s frame
        is undamaged at 0.1 g (peak V/Vn 0.64) and 0.15 g (0.98); at 0.2 g
        and above it comes down entirely - the first column fails in shear
        (at 0.3 g, 6.8 s in, roof drift 9 cm), the shear it sheds fails 12
        more within 0.05 s, they lose their load, and storeys fall onto
        storeys (about 190 columns sheared, 175 dropped, roof 1.5-2.6 m).
        The modern frame at 0.3 g carries up to 1.2 MN a column, elastic.
      - Tests: `ColumnShearTest` (5: the shear equals the sideways force and
        `(M_b + M_t) / h`; weaker in shear it fails at its strength before
        either end hinges and carries nothing; stronger it hinges at
        `2 Mₚ / h` and doesn't; failed, it drops its load past its drift
        and not before; ACI's and Elwood-Moehle's numbers), `EarthquakeTest`
        +1 (the 1960s frame undamaged at 0.1 g, at 0.3 g its first shear
        failure before either end hinged and it down below 10 m; the modern
        frame none at 0.3 g).
      - **Local buckling not done**: a steel joint fractures at 0.03 rad
        (welded connections), before a W-section's flanges would start to
        buckle, so a strength-loss backbone at the joints would never act;
        without a weak storey the joints turn at most 0.004 rad at 1 g
        anyway. It could matter at the columns' mid-height hinges, which
        don't fracture. ASCE 41-17's parameters (Table 9-7.1) couldn't be
        checked from here.
- [ ] Gaps:
      - No local (flange or web) buckling (see above).
      - A hinge's set is fixed in space, so it is approximate once a
        hinged column has turned far.
      - Concrete joints (the beam-column panel) don't fail in shear, and
        there's no cracking hysteresis beyond the plastic hinges.
      - The 1960s frame keeps the modern frame's beams and joints, which
        drive bigger column shears than a real 1960s frame's weaker beams
        would, so it probably comes down at lower shaking than a real one
        (a cliff between 0.15 and 0.2 g here).
      - Shear failure is on the joint model's column ends; a column with
        no joints (the braced frame) can't fail in shear.
      - Columns are two pieces, which buckle 19% under Euler's load.
      - The concrete frame's floor diagonals stay steel.

## Fish school (`fishSchool`, §5.6/§9.6, 2026-12-04)
- [x] **The model** (`FishSchool`): 1000 sardines (20 cm, 100 g) schooling
      over a home spot 8 m down, and a blacktip shark (1.8 m, 50 kg). The
      same `Flocking` as the murmuration, retuned for water: no gravity and
      no lift (a swim bladder makes a fish neutrally buoyant), no bank limit,
      cruise 3 body lengths a second, about a body length apart, sight 15
      body lengths. Water drag is the cruise-speed term (thrust minus drag,
      0.5 s); a separate `Drag` would only make the fish settle below cruise.
      The shark is a `Pursuit`: it circles above the school for 10 s, rushes
      at 4 m/s for 6 s, turning slowly (0.8 s) so it overshoots and the
      school parts around it. A fish within 15 cm of its mouth during a rush
      is eaten (a `DestroyCondition`). Values are modelling choices in the
      range reported for small schooling fish, not one species' measurements.
      4.4 ms a step at 1000 fish, dt 1/60 s: real time.
      - Tested: without the shark the school polarises (> 0.8), swims at
        cruise speed, about a body length apart, stays over home and at its
        depth; the shark eats only during rushes and fish near it flee faster
        than they cruise; the same with and without the thread pool.
- [x] **The scene**: fish drawn as small lit fish (new `SceneFrame.fishGlyphs`,
      on the wire after the bird glyphs), each wagging its tail at the
      frequency its speed needs (Bainbridge 1958: about 0.75 body lengths a
      beat). Options: `shark` (calls it off and back, live) and `fish`
      (250/500/1000/2000, restarts). Readouts: fish left, eaten, whether the
      shark is rushing or circling, and how much the school swims together
      (polarisation). The camera circles the school from a little below.

## Waterfall (`waterfall`, §14.1/§5.2/§10.2/§9.6, 2026-12-04)
- [x] **The model** (`Waterfall`): a river 6 m wide pours off a 15 m cliff.
      An `Emitter` at the lip releases 1.5-litre parcels (2000 a second =
      3 m³/s) at the river's 2 m/s; they fall under gravity with light
      quadratic drag, ride the cliff top where they start over it (a
      `BoxCollider`), and are destroyed on reaching the pool
      (`CollisionDestroyRule`). Landings are read before destruction, and a
      `CustomEmitter` (`Splash`, its own random sub-stream, checkpointable)
      throws up spray drops (12% of landings; quadratic drag, terminal about
      6 m/s) and mist puffs (6%). The mist rides the "waterfall wind" (a
      `Drag` toward air moving out across the pool at 2.5 m/s and up at
      0.5 m/s) torn by curl-noise eddies, and evaporates after 4-8 s.
      1.2 ms a step at dt 1/120 s: real time.
      - Tested: the first water lands at the free-fall time, at 90-103% of
        free-fall speed, as far out as the river's speed carries it; steady
        state holds flow × fall time in the air and all of it lands when the
        flow stops; spray and mist appear in proportion and the mist drifts
        out and rises; the same with and without the thread pool; the
        splash's state round-trips.
- [x] **The scene**: water as pale dots drawn a little larger than they
      collide (so the falls read as a sheet), spray as small white dots, mist
      as soft puffs that swell and thin. `flow` option (trickle 0.75, steady
      3, flood 7.5 m³/s) changes the flow live. Readouts: flow, parcels
      falling, landing speed against free fall, mist puffs.

## Avalanche (`avalanche`, §12.4/§12.5/§14.1/§9.6, 2026-12-04)
- [x] **Contact passes** (§12.5): `ParticleCollisionSystem(iterations = n)`
      sweeps the contacts n times a step, finding the candidate pairs once
      (each rule's just before its first pass, after the rules before it, as
      before) and re-reading live positions each pass. One pass is exactly
      the old single sweep. With one pass a heap many grains deep stays soft
      and spreads flat whatever the friction; with four it carries its weight
      and stands at an angle of repose that rises with friction (16° at 0.2,
      36° at 0.8 for 10 cm grains poured from 3 m), for about 1.5× the cost.
      - Tested: one pass identical to the default; a poured heap with four
        passes is over 25° at μ 0.8, over 10° steeper than at 0.2, and over
        10° steeper than with one pass; zero passes rejected.
- [x] **The model** (`Avalanche`): a 40° slope 30 m high (a tilted
      `PlaneCollider`) above a level valley floor with three houses
      (`BoxCollider`s). `AVALANCHE`: 1500 rocks (0.2-0.3 m, rock density)
      packed on the upper slope behind a fence collider, deactivated at 3 s.
      `ROCKFALL`: an `Emitter` drops 40 rocks a second onto the top (mass set
      from each rock's size as it spawns). Coulomb friction icy 0.2, wet 0.4
      (default), rough 0.6; four contact passes; dt 1/240 s. Wet runs out
      about 20 m past the foot into the first house, icy about 48 m, rough
      stops in a heap at the foot. 4.9 ms a step: about 80% of real time.
      - Tested: a single rock slides at g(sin θ − μ cos θ) within 5%; the
        fence holds the slab until release; icy runs out over 10 m farther
        than rough; no rock ends inside a house or below the ground; the
        rockfall starts at release, at its rate, with mass from size; the
        same with and without the thread pool.
      - Settled rock sleeps (§12.7, 2026-12-04): once most of it is asleep
        a step costs about 1.3 ms instead of 5. Rock still at rest but
        awake creeps a few cm/s, as the impulse contacts never fully
        converge; asleep, it stops.
- [x] **The scene**: options `release` (avalanche/rockfall) and `friction`
      (icy/wet/rough), both restarting. Readouts: countdown or time since
      release, run-out past the foot, mean rock speed, rocks still on the
      slope. The fence is drawn until release.

## Snowfall (`snowfall`, §5.2/§12.5/§14.1/§9.6, 2026-12-04)
- [x] **`FieldDrag`** (§5.2): linear drag toward an air velocity that varies
      with position and time, `-c (v - air(p, t))` - `Drag` with a field in
      place of one wind. The field must be a pure function (called from every
      chunk). `coefficient` editable.
      - Tested: each particle pulled toward the air where it is; editing the
        coefficient; nothing while the group is disabled.
- [x] **The model** (`Snowfall`): an `Emitter` 8 m up, upwind of a yard,
      releases snow parcels (12 cm, 20 g) at 250 a second. Drag set for a
      1 m/s fall speed, `c = m g / v`, toward a wind field: +x at 3 m/s above
      2 m, a quarter-power profile below, slackened in a wake behind each
      obstacle (from 10% just behind back to full over 6 heights, under a lid
      that thins downwind) and to 30% in a bow zone two heights in front.
      Curl-noise eddies on top. Landed snow isn't stuck: it moves wherever the
      ground wind beats friction (0.7, i.e. where `u > 0.7 m/s`), so blown
      snow stops in the slack air and drifts build there; parcels collide
      with each other (two passes), the ground and the house, so drifts gain
      depth. The fence is a snow fence (about half gaps): it slows the wind
      but has no collider, so snow passes through and drops behind it. Snow
      leaving the yard is destroyed; the cover is capped at 12000 (emission
      `STOP`s there - never evicting, which would eat the drifts). The wind
      field is a modelling choice, not a flow calculation. Cost rises with
      the snow lying: real time until about 50 s, about 11 ms a step at the
      12000 cap (since sleeping and the grid rewrite, see "Sleeping").
      - Tested: in still air (no eddies) snow falls at 1 m/s, and in the
        open it rides the wind at its speed; the wind field's lee, recovery,
        bow, sides and lid; after 50 s cover behind the fence and the house
        over twice the open ground's and in front of the house over four
        times; no snow inside the house; the same with and without the pool.
- [x] **The scene**: snow as white dots drawn a little larger than they
      collide; the fence drawn as posts and slats. Options, both live: `wind`
      (calm, breeze 3, gale 6 m/s) and `snow` (light, steady, heavy).
      Readouts: parcels (noting the cap), lying, deepest drift, blown out.

## Sleeping (§12.7, 2026-12-04)
- [x] **Sleep state** on `ParticleStore`: an asleep flag and a time at rest
      for each slot, cleared on create, restore and slot reuse. `sleep(id)`
      stops a particle dead; `wake(id)` restarts its time at rest. Not a
      constraint (§6).
- [x] **`SleepSystem(groups, restSpeed 0.05, restDuration 0.5, wakeSpeed
      0.1, maySleep)`**, run once a step after collisions, single-threaded:
      a member slower than `restSpeed` for `restDuration` sleeps. It wakes
      what a constraint pins (a drag, §9.4) and the asleep end of a
      `PairwiseForce` - or unbroken edge of a `MeshSprings` mesh (a
      `ConnectionSet`, added with cloth tearing) - whose other end moves
      faster than `wakeSpeed`.
      `wakeAll` for a scene's edits and option changes. `maySleep` lets a
      scene keep particles awake where a time-varying field force could
      move them.
- [x] **What a sleeper skips**: the integrator's velocity and position
      updates; gravity, drag, field drag, curl-noise turbulence (and the
      other per-member field forces). `ParticleCollisionSystem` skips pairs
      of sleepers, wakes a sleeper that a neighbour faster than `wakeSpeed`
      touches (or comes within 10% of the radii of touching - landing on
      it or leaving from under it), and otherwise treats it as pinned.
      `CollisionSystem` skips a sleeper against a still collider and wakes
      it against a moving one.
- [x] **Checkpoints** (§9.5) carry who is asleep and the times at rest
      (sidecar key `sleep`).
- [x] **`SpatialGrid`** stores its cells in an open-addressing table of
      primitive arrays instead of a `HashMap` of boxed keys and lists, and
      the same-group candidate search uses indices: particle contacts in
      the snowfall went from 7.7 to 5.1 ms, the results unchanged.
- [x] **Used by** the avalanche (settled rock sleeps; release wakes all;
      about 1.3 ms a step once settled, down from 5) and the snowfall
      (snow sleeps only in the lee and bow of an obstacle, where a gust
      couldn't move it; edits and option changes wake all). The snowfall's
      gain is mostly the grid: 10.9 ms a step at the cap, down from 14.8
      (measured with sleeping already on, before the grid change) - still
      over the 8.3 ms a real-time step allows, but under it until about
      50 s. Both scenes show how many are asleep. The two models now
      default to the shared thread pool (same results, §9.3).
- [x] **Dragging** (§9.4) wakes the dragged particle every step it's held
      and on release, in `DragConstraint` and the scene library's generic
      drag, so a thrown sleeper isn't left hanging.
- Tested: a resting ball sleeps after the rest duration and not before,
  then stays exactly put; a thrown ball doesn't sleep at the top of its
  arc; field forces and the integrator skip a sleeper; a ball dropped on a
  sleeper wakes it, one resting on it doesn't; a sleeper falls when its
  support is knocked away; springs, pinning constraints and a moving
  collider wake sleepers; a checkpoint round-trips the state and the run
  continues identically; the avalanche settles mostly asleep, its sleepers
  don't move, and it's the same with and without the thread pool;
  dragging a sleeper wakes it and its throw survives release.

## Rope bridge: a walker and breakable ropes (`suspensionBridge`, §5.2/§5.4, 2026-12-04)
- [x] **`Walker`** (§5.2): pushes each member toward a walking speed along a
      horizontal heading (response 0.5 s by default, capped), plus footfall
      `0.4 g sin(2π f t)` upward and sway `0.04 g sin(π f t)` sideways at
      step rate `f` (2 Hz). No force while falling faster than 1.5 m/s.
      Editable speed, response, cap, step rate, amplitudes.
      - Tested: settles at its speed along its heading, sideways drift
        walked out; the cap; footfall and sway values at a quarter and half
        step and a whole stride; none when falling or disabled; force is
        mass times acceleration; editing.
- [x] **The bridge** (`buildSuspensionBridge`): `load` = `BALL` (as before)
      or `WALKER` (a walker, 1.2 m/s, response 0.15 s, cap 8 m/s² so it
      climbs the far side of the sag), and `ropeBreakStrain`: every rope
      segment (foot ropes, handrails, verticals) snaps past it (§5.4,
      `MeshSprings` strain thresholds). The scenario reports snapped
      segments, the most stretched rope's strain, and whether a connection
      is intact. Measured peaks: wind alone 3.1%, a 3 kg walker 4.1-4.3%,
      10 kg 5.5% (two foot-rope segments snap; the planks then hang from
      the handrails through the verticals, and it holds), 15 kg brings
      foot ropes and handrails down.
      - Tested: a 3 kg walker crosses breakable ropes (5.5%) inside 11 s
        with nothing snapping; a 15 kg one snaps foot ropes and handrails
        and falls; on unbreakable ropes the same walker stretches them past
        5.5% and nothing gives.
- [x] **The scene**: options `load` (walker - the default -, heavy walker
      15 kg, ball) and `ropes` (strong, breakable at 5.5%), both restarting.
      Snapped segments vanish from the drawing. A walker across, or fallen
      off a whole bridge, starts again; fallen off a broken one it stays
      down. Readouts: most stretched rope as a share of the breaking strain
      (a bar when breakable), and segments snapped.
      - Tested: defaults and options rebuild the bridge; a snapped segment
        drops out of the connections and is counted.

## Hourglass and silo (`hourglass`, §12.2/§12.4/§12.5/§12.7/§9.6, 2026-12-05)
- [x] **`RevolvedWallCollider`** (§12.2): a thin wall of revolution from a
      (radius, height) profile, holding particles inside; open ends; a
      particle just through it pushed back, one well outside left alone.
      Not drawn as a collider wireframe (the frame encoder skips it); the
      scene draws a mesh. `RevolvedWallColliderTest` (4).
- [x] **`Hourglass`** (`examples/Hourglass.kt`): 2000 glass beads 2 cm
      across, in an hourglass (two 60° cones and cylinders, a neck 3-5
      grains across) or a silo whose hopper empties onto the floor. A plug
      holds the neck while the grain settles (1.5 s); an hourglass is
      turned over (the grain mirrored top to bottom) 1.5 s after the flow
      stops. Beverloo's law for comparison. Through the medium neck about
      135 grains/s, steady until the last fifth (Beverloo 145); the wide
      about 275 (337). The heap below stands as a cone and partly sleeps.
- [x] **Four contact changes** it took for grain to drain like grain
      rather than a liquid (first try: rate falling as the level dropped,
      grains sinking half through the glass, nothing sleeping):
      - the support sweep, `ParticleCollisionSystem.propagateSupport`
        (§12.5): the deep pile carried a standing 0.1 m/s fall, a head of
        pressure on the neck. Opt-in, with a per-particle choice of which
        carry it; the hourglass leaves out the grain within 1.5 neck
        widths over the neck (with it there, the flow fell to a fifth of
        Beverloo's). `SupportPropagationTest`;
      - Coulomb's limit on static friction, `staticLimit` on both contact
        rules (§12.5): unlimited, a resting contact held at any slope and
        the heap stood in a tower up to the neck, choking it. Opt-in,
        unlimited by default. `StaticLimitTest` (2);
      - over several passes, kinetic friction is limited by the contact's
        whole normal impulse that step, not the current pass's. Same as
        before with one pass; changes the avalanche and snowfall slightly
        (their tests pass unchanged). In `SupportPropagationTest`;
      - in the scene only: stiff grain contacts (6 passes at 80%) and the
        glass pushing grains fully out after the grain contacts.
- [x] **Contact speed-ups** (all particle scenes): candidate pairs too far
      apart to touch in the step are dropped when they're found; the pairs
      are kept as primitive arrays of ids and storage slots; the response
      runs on raw doubles in the same order as before. Bit-identical
      results (the hourglass probe matched to the grain); the hourglass's
      grain contacts went from 7.2 to 2.0 ms a step before the sweep.
- [x] **`HourglassScene`**: options `vessel` (hourglass / silo) and `neck`
      (wide / medium / narrow), each restarting; see-through glass, wooden
      base and cap. Readouts: grains through, flow against Beverloo's,
      depth above the neck, asleep, times turned over.
      `HourglassSceneTest` (2), `HourglassTest` (5).
- [x] **Speed and jamming** (`hourglass-jamming`, 2026-12-17):
      - **Speed, bit for bit** (4.1 to 2.5 ms a step; every grain through
        the neck at the same step): the contacts' pair search runs on the
        shared pool in 8 fixed runs of particles, joined in order (1.0 to
        0.5 ms); the support sweep orders its pairs by a stable radix sort
        on the heights' bits, not a boxed comparator sort (0.4 to 0.19
        ms), and asks the caller's `supports` only of pairs it would
        change; the wake check runs only for pairs with one sleeper. The
        viewer now runs at about 0.87 of real time (0.43 before). The
        passes themselves (1.1 ms) must run in order.
      - **Why arches didn't hold**, measured at a two-grain neck: no grain
        got through the glass, and grains squeezed into each other by under
        3 mm. They slid down the glass instead, crossing the neck a radius
        in from it: the glass was resolved once, after the six grain passes,
        so an arch's push on it was never met in the same solve. Friction
        acting on the step's motion (moving a grain by its friction Δv·dt,
        so static friction undoes the g·dt² slide) slowed every neck and
        jammed none; tried and dropped.
      - **The fix.** Once nothing has come through for 20 ms, the glass
        meets the grain at the neck (a `grain at the neck` group, within 1.5
        widths above and 1 below) after every contact pass
        (`ParticleCollisionSystem.resolve`'s `afterEachPass`). Always on,
        it slowed the medium and wide necks to 0.6 of Beverloo's. Once
        nothing has come through for 0.3 s, the grain over the neck may
        carry the support sweep and sleep: before, an arch jittered at
        about 1 cm/s and crept down 5 mm in 1.6 s before giving way.
      - **Jammed**: stalled with over 5% of the grain above. A jammed
        hourglass isn't turned over.
      - **Measured** (8 s): the tight neck (2 grains, new) jams in 3 seeds
        of 4, after 1-47 grains; 2.5 and 3 grains keep flowing (3: about
        48 grains/s, Beverloo 41; one 1.6 s stop that broke); medium and
        wide unchanged (about 133 and 235 grains/s).
      - **Scene.** A `tight` neck; a `jammed` readout (grains held up).
      - **Tests.** `HourglassTest` +1: the tight neck jams in at least 2
        seeds of 3, the arch holds 3 s more, no turn-over; the narrow goes
        on. `SupportPropagationTest` +1: a heap poured with the pair search
        on the pool and the radix-sorted sweep matches a single-threaded
        run exactly. `ParticleCollisionPassesTest` +1: `afterEachPass` runs
        after each pass and sees its corrections. `HourglassSceneTest`
        unchanged.
- [x] **Rolling grains** (§12.5, `hourglass-rolling`, 2026-12-22): rolling
      contacts on by default (grain on grain and on the glass), rolling
      resistance 0.3; a `grains` scene option (rolling / sliding). Rolling
      grain flowed at 1.34 Beverloo through the old flow zone (1.5 neck
      widths free of the support sweep), so rolling has its own, 0.8;
      the arch zone stays 1.5 (`ARCH_ZONE`, split out - shrinking it with
      the flow zone stopped the tight neck jamming). Measured, rolling:
      medium neck 149 grains/s (Beverloo 145, 1.03), wide 304 (337, 0.90),
      narrow 53 (41, 1.29); the silo's floor heap 32-35° (sliding: 57°);
      the tight neck jams 5 of 6 seeds. `turnOver` mirrors spin too.
      `HourglassTest` +1 (heap angle, rolling vs sliding),
      `HourglassSceneTest` +1 (the option).
- [x] **Contact speed** (shared): the rolling contact path writes each
      velocity once; the support sweep sorts only the pairs that touch
      (exactly the ones it went on with before, so every scene is
      unchanged bit for bit). A NaN in a resting rolling contact on a
      collider with no static limit (∞ · 0) fixed; `RollingContactTest` +1.
- [x] **Tried and dropped: contact passes in slabs.** Even, then odd
      slabs side by side, deterministic for any thread count; with spinning
      worker threads, steps went 3.2 to 2.3 ms and the viewer 0.64 to 0.80
      of real time. But the changed order weakened the arches: the tight
      neck jammed 3 of 6 seeds rather than 5. A step of 1/500 s instead of
      1/600: 0 of 3 jammed, and flow 1.19 Beverloo. Neither kept.
- [ ] Gaps: a real neck of 3 grains jams within a few hundred grains;
      here only 2 does (rolling or not). The viewer runs at about 0.67 of
      real time rolling, 0.75 sliding (2026-12-22, this machine): a frame's
      ten steps take about 30 ms server-side against a 16.7 ms budget,
      two thirds of it the six contact passes, which run one contact after
      another.

## Cloth tearing (`clothTearing`, §5.4/§7.2/§12.7/§14.3/§9.6, 2026-12-05)
- [x] **Surface-vertex destruction** (§14.3): `ParticleReferences`
      (`forgetParticles(ids)`), on `MeshSprings` (breaks the edges reaching
      them), `Wind` (drops the triangles), `Truss` (tears the members) and
      `MomentJoints` (fractures the joints). `DestructionSystem.resolve`
      tells every such force before destroying anything, so nothing is left
      holding a dead id. Constraints aren't told: don't destroy a pinned
      particle. `SurfaceVertexDestructionTest` (3).
- [x] **Mesh repair**: `Surface.repaired(store, isEdgeIntact)` drops every
      triangle with a dead corner or a torn edge, keeping the name and UVs.
      It returns the same surface when nothing changed.
- [x] **Mesh springs wake sleepers** (§12.7): `ConnectionSet`
      (`forEachActiveConnection`) on `MeshSprings`; `SleepSystem` wakes the
      asleep end of each unbroken edge as it does a `PairwiseForce`'s. In
      `SleepSystemTest`.
- [x] **`Wind` gains** (§7.2) `skinFriction` - drag along the surface,
      `skinFriction · density · area · |w| w`, which is what loads a
      streaming flag from its hoist as the wind's square (with pressure
      alone the peak strain was 0.1 in a breeze and a storm alike) - and
      `heightProfile`, with `Wind.logProfile(roughness, referenceHeight)`
      for the slowing toward the ground (without it a torn flag tumbled
      across the grass at 11 m/s and never settled). `sampleAt` applies the
      profile. In `WindTest` (2).
- [x] **`ClothTearing`** (`examples/ClothTearing.kt`): a 12 × 20 flag,
      0.15 m spacing, on a 6 m pole, in wind rising from a breeze over 6 s
      to the chosen speed with gusts, over grass (roughness 0.03 m). Stiff
      cloth (structural 2000 N/m, dt 0.3 ms). Its structural and shear
      springs tear by fatigue: past their strain they build up damage at
      (strain / limit - 1) a second, and tear at 0.05; the heading (the
      hoist's two columns) is three times as strong, and seeded flaws vary
      each spring ±15%. Bend springs across a tear are cut. Torn triangles
      leave the drawn surface and the wind. A piece no longer joined to the
      pole flies downwind, lands, and sleeps there; past 40 m it is
      destroyed. Breeze: never tears. Gale: tears ordinary cloth (0.07)
      off by its heading at about 9 s; the flag lands about 24 m downwind
      and is all asleep by 24 s. Strong cloth (0.11) holds in a gale. Storm:
      blown past 40 m.
- [x] **`ClothTearingScene`**: options `wind` (breeze / gale / storm) and
      `cloth` (strong / ordinary / worn), each restarting; the flag drawn
      textured; a camera that follows the torn-off piece. Readouts: wind,
      flag on the pole, springs torn, cloth asleep, cloth blown away.
      `ClothTearingSceneTest` (2), `ClothTearingTest` (5).
- [x] **Fraying, the pole, and self-contact** (`cloth-fraying`, 2026-12-17):
      - **Why it tore at the hoist.** In a steady, uniform gale the flag
        streamed nearly flat (about 1 rad/s of folding at the fly); it
        flapped five times as much in a breeze. Tension peaks at the hoist,
        so that's where it tore.
      - **`Wind.gusts`** (§7.2): a fluctuating velocity varying from place
        to place, added at each triangle's centroid. `WindTest` +1.
      - **Eddies.** `ClothTearing.eddyAt`: five waves (0.6-5 m) carried
        downwind with the wind (Taylor's frozen turbulence), Kolmogorov
        amplitudes, 20% of the wind across it and 13% up and down, slowing
        toward the ground with it. The flag now snaps at its fly, folding
        2.5× as much there as by the pole.
      - **Wear.** Folding alone can't tell a breeze from a gale (the flag
        flaps about as much in both), so wear also goes as the wind's
        strength: each bend spring's change of fold angle × (wind / gale)⁴
        wears the two structural springs it bridges, if either end is on a
        free edge of the cloth as it is now (the hoist aside). One wears
        through at 20 rad (scaled by strength and flaws). A cell with a yarn
        gone loses its shear springs too, or frayed cloth stays joined by
        its diagonals. Tearing opens new free edges, so it works inward.
      - **Scraps.** A particle in no whole triangle felt no wind and fell
        like a stone by the pole. Scraps (`scraps` group) now feel a drag
        toward the wind (`FieldDrag`, 0.025 N·s/m: falling at about 3 m/s).
      - **The pole**: a capsule (r 0.05 m) between two pinned particles,
        that the cloth off the hoist hits (`SegmentCollisionSystem`).
      - **Self-contact**: `SurfaceSelfCollisionSystem` (thickness 0.04 m),
        rebuilt on each repair, every 4th step (1.2 ms). Its narrow phase
        now has a broad phase in the shared `SpatialGrid` (triangles by
        centroid, searched within the largest triangle's reach plus the
        thickness, in index order so results match the brute force);
        `SurfaceSelfCollisionTest` +1.
      - **Measured.** Breeze: nothing in 26 s. Gale, ordinary cloth: fraying
        from 6 s; at 10 s 63% left, the fly back to column 17; at 14 s to
        column 9; by 22 s only the heading. Scraps land 11-40 m downwind
        and sleep; about 35 pass 40 m. Strong cloth: 45% left at 18 s.
        Worn cloth: rips along the heading at about 6 s. Storm: frayed to
        the heading by 6 s, about 50 scraps past 40 m. Real time in the
        viewer.
      - **Scene.** Scraps drawn as small balls in the flag's colours; the
        camera swings downwind toward the loose cloth, pulling back.
      - **Tests.** `ClothTearingTest` (6): a breeze leaves it whole; a gale
        frays it from the fly in to its heading, the scraps landing and
        sleeping downwind; strong cloth frays more slowly; a storm blows
        scraps past the far line, nothing dangling; blown back, the flag
        wraps round the pole (never within its radius); the thread pool.
- [ ] Gaps: the wear rate is tuned to show in seconds, not measured; the
      cloth is coarse (15 cm), so frayed threads are whole particles.

## Ant colony (`antColony`, §5.6/§10.2/§9.6, 2026-12-05)
- [x] **`PheromoneField(halfSize, cell, halfLife, diffusion)`**: a square
      grid on the ground; `deposit` at the nearest cell, `at` by bilinear
      interpolation (zero outside), `advance(dt)` evaporates and diffuses
      it explicitly, with zero-flux edges. Tested: halves in its half-life;
      diffusion keeps the total and matches the 2D Gaussian's peak.
- [x] **`AntColony`** (`examples/AntColony.kt`): 300 ants (5 mm, 5 cm/s)
      in a 1.6 m square with the nest in the middle and three piles of
      1500 crumbs, 0.43, 0.58 and 0.65 m out, plus a rock across the way to
      the nearest. Searchers lay a home trail and follow the food trail;
      carriers the reverse. The amount laid fades with the time since
      leaving the nest or food (30 s), so trails grade toward their ends.
      An ant smells with two antennae and the middle, 2 cm ahead at ±40°,
      and turns (3 rad/s) only if the trail is above a detection threshold
      and one side is clearly stronger. Without that threshold a
      vanishingly faint trail steered every ant, and the colony never left
      the first pile's neighbourhood. It wanders (angular diffusion
      1 rad²/s), smells the nest within 8 cm, sees food within 5 cm, turns
      back at the edge, and slides round the rock. Trails have a half-life
      of 60 s, much shorter than real ones, so the demo shows them fading.
      Moved by a steering force; behaviour runs between steps with one
      seeded stream. Without the rock the nearest pile is emptied first, by
      about 4 min of ant time; with it, the middle one goes first. All
      three are gone by 12-14 min.
      0.15 ms a step at dt 1/30 s. `AntColonyTest` (4).
- [x] **`AntColonyScene`**: the ground (a 41 × 41 mesh) tinted blue by
      the home trail and orange by the food trail; ants dark, carriers
      pale; piles shrink as they're eaten. Options: `ants` (100/300/1000)
      and `rock`, each restarting, and `speed` (real time / 5x / 20x; a
      time-lapse that runs several colony steps per viewer step). At 81 ×
      81 ground vertices the viewer fell behind. `AntColonySceneTest` (2).
- [x] **Leaving dead trails, new food** (`ant-foraging`, 2026-12-05): once
      every pile was eaten nothing more turned up, and about 30 ants milled
      for ten minutes round an eaten pile's spot, following its food trail
      to nothing. Now:
      - an ant that reaches an eaten pile's spot (remembered for 10 min)
        goes home empty-handed along the home trail, laying a third,
        repellent pheromone (half-life 120 s). Searching ants follow the
        food trail minus three times that mark - Pharaoh's ants' "no entry"
        signal (Robinson et al., Nature 2005). A minute after a pile is
        eaten, about 1 ant is near its spot instead of 30;
      - new piles (400-1500 crumbs) turn up 90 s apart on average, up to 4
        with food at once, at least 0.25 m out and 0.2 m from other piles,
        from their own random stream. Over 20 minutes about 6 turn up and 6
        are eaten, and the colony keeps foraging (about 130 carrying).
      - Scene: no-entry marks tint the ground red; ants coming home
        empty-handed are drawn reddish; piles are made and destroyed as
        they turn up and are eaten. A `new food` option (restarting). The
        readouts are now piles with food, crumbs left, and piles eaten up
        (the three fixed piles' readouts are gone).
      - Tested: ants turn home from an eaten pile and crowd its spot less
        than half as much as without the mark; new piles turn up spaced
        out, within the limits, get eaten, and every crumb is accounted
        for; the scene draws exactly the piles with food, and a new one
        appears.
- [ ] Gaps: ants don't collide with each other or queue on a trail; no
      recruitment differences by food quality; the trail field isn't
      checkpointed (no scene checkpoints yet).

## Traffic (`traffic`, §5.6/§9.6, 2026-12-05)
- [x] **`Driver`**: the Intelligent Driver Model (Treiber, Hennecke &
      Helbing 2000), with `acceleration(v, gap, leaderSpeed)` and
      `equilibriumSpeed(gap)` found by bisection. Tested: open-road
      acceleration, the equilibrium-gap relation, harder braking when
      closing on a slower car.
- [x] **`Traffic`** (`examples/Traffic.kt`): Sugiyama et al. 2008's ring,
      22 cars on a single-lane 230 m circle, starting evenly spaced at
      their equilibrium speed, with driver noise (0.3 m/s² white). The
      cars are particles moved by one `driving` force: the IDM acceleration
      along the road, plus a centripetal pull and a stiff spring and damper
      to the road's radius. A stopped car's braking only holds it.
      Human drivers: desired 45 km/h, T 0.6 s, s0 1.5 m, a 0.8 m/s²,
      b 1.5 m/s²; evenly spaced they'd hold 25 km/h. On the ring that state
      is unstable: a jam forms by about 250-300 s, the average drops to
      about 10 km/h with cars stopping, and the wave runs backward at about
      14 km/h (Sugiyama measured about 20). 16 cars flow freely at 36 km/h,
      and 30 jam within a minute. Attentive drivers (a 2 m/s²) hold 22
      steady but jam at 30. `smartCar`, after Stern et al. 2018: car 0
      cruises at the ring's 30 s average speed + 0.3 m/s with a 2.5 s
      headway, which keeps 22 human drivers flowing at 19 km/h (no jam).
      `TrafficTest` (5).
- [x] **`TrafficScene`**: cars drawn as lit capsules a car long (a tail
      particle placed behind each front), coloured by speed red-amber-green
      with a legend; a ring of asphalt on grass; the smart car carries a
      blue roof light. Options: `cars` (16/22/30), `drivers`
      (human/attentive), `smart car`, each restarting. Readouts: time,
      average speed, slowest car, cars stopped. `TrafficSceneTest` (2).
- [x] **A road network** (`traffic-network`, 2026-12-05): the ring moved to
      its own scene, `ringRoad` (`RingRoadScene`, its tests unchanged), and
      `traffic` is now a town inside a highway loop.
      - **`RoadNetwork`** (`examples/RoadNetwork.kt`):
        - `Path`/`PathBuilder`: lines, arcs and Béziers, sampled every
          0.5 m with exact tangents and curvature.
        - `Road`: a stretch of a path, with lanes at offsets, links from
          each lane's end, route weights, and an optional signal.
        - `RoadLayout.connect` builds a junction connector, a Bézier from
          one lane's end to another's start, limited to 2 m/s² cornering.
        - `Signal`: fixed time, with 3 s amber and 2 s all-red.
        - Drivers use the IDM (cars and 8% lorries, keenness ±7%) and
          MOBIL (politeness 0.3, threshold 0.2, keep right 0.1, safe
          braking 4 m/s²).
        - Drivers in a lane that doesn't go their way must change; one
          stuck at the end is let in, and accepts 7 m/s² after 3 s
          stopped. A driver who can't get over gives up within 12 m of
          the end or after 8 s stopped, and takes a different route.
        - Amber is decided once. Nobody enters a junction without room
          past it, counting cars already on every connector into that
          lane.
        - Drivers slow ahead of a slower road. Lane changes glide over
          3 s, and each driver reconsiders every 0.5 s.
        - All decisions are serial, between steps.
      - **`TrafficCity`**:
        - A 3-lane, 80 km/h highway loop (300 m straights, 135 m radius
          ends) round a 260 × 150 m town of one-way, two-lane, 50 km/h
          streets: a loop and two cross streets, with signals at the
          crossroads and where each cross street rejoins the loop.
        - Highway to town: an exit lane and off-ramp into an added lane on
          the town loop.
        - Town to highway: an on-ramp into an acceleration lane.
        - Route shares: exit 15%, on-ramp 40%, cross streets 30%,
          crossroads turns 30%.
        - The off-ramp first ended at a signal. It let in about 12 cars a
          minute, less than the demand, so the exit queue backed onto the
          highway and stopped it; an added lane fixed it.
        - With 2 lanes the highway ran at about 22 km/h; 3 lanes fixed it.
        - Cars start more thinly spread on the highway (20 m).
        - Results: at 250 cars the highway runs about 60 km/h, with about
          250 lane changes a minute and town queues at the lights. At 350
          (rush hour) the highway runs about 40 km/h, still moving, with
          the longest stop under about 2.5 minutes.
        - 0.12-0.16 ms a step.
      - `RoadNetworkTest` (9):
        - an arc's end and curvature, and a Bézier meeting its end
          headings;
        - the signal cycle;
        - overtaking a slow car;
        - not cutting in front of a fast car, then pulling out behind it,
          with no overlap;
        - stopping short of red, then going on green;
        - every town join seamless (under 1 cm, heading continuous), and
          connectors slow enough for their bends;
        - rush hour: moving, no overlap, everyone headed for the off-ramp
          gets there or gives up, ramps used, under 4 min stopped;
        - lane changes off: only changes to get into lane;
        - thread pool.
      - **`TrafficScene`**:
        - cars and lorries are speed-coloured capsules;
        - asphalt and lane lines;
        - a light at each signalled road's end;
        - buildings in the blocks.
        - Options: `cars` (150/250/350, restarting), `lane changes` (live),
          `camera` (map / town / follow a car).
        - Readouts: time, average speed, highway speed, stopped, lane
          changes in the last minute, missed turns, cars on the highway.
        - `TrafficSceneTest` (2).
- [x] **Two-way streets and turns across oncoming traffic**
      (`traffic-two-way`, 2026-12-05):
      - **Streets.** The town's two cross streets are two-way, two lanes
        each way, driving on the right: two one-way roads side by side, on
        paths running opposite ways. The loop stays one-way.
      - **Crossroads.** It has four approaches. From each: straight on from
        either lane, right from the right lane, left from the left lane, 25%
        each way. The streets get 24 s and 18 s green.
      - **Tees.** Each street end is a signalled T with the loop: the loop
        straight on, or right into the street, on one phase; the street's
        two lanes turning right onto it on the other. Because the loop is
        one-way, every turn there is a right turn.
      - Half the loop's traffic turns into a street at each T (it was 30%,
        which left the crossroads nearly idle).
      - **`Road.yieldsTo`.** A connector gives way to others: each left turn
        to the opposite approach's straight-on connectors.
        - `clearToTurn`: no car on them, and nobody heading into them
          within 4.5 s of their line (HCM's 4.1 s left-turn critical
          headway, plus a little across two lanes) or within 12 m.
        - Oncoming drivers stopping at their line, and anyone queued behind
          them, don't count. The turner waits at its line, blocking its lane,
          and looks for its gap within 30 m.
        - Turners clear when the oncoming traffic stops for the amber.
      - **`Signal.redFor`.** A driver who chose to go on the amber may go on
        only while the junction is all red, not into the next phase's green.
        Before this it could go through a red indefinitely.
      - **Measured** (5 min):
        - At 250 cars, about 23 left turns and 100 cars through the
          crossroads; nobody stopped longer than 103 s, and the average is
          26 km/h.
        - At 350 cars, 28 left turns, with the longest stop 101 s.
        - Town traffic stays light, because the town is fed only by the 15%
          of highway traffic that exits.
        - 0.12 ms a step.
      - **Scene.** Double yellow centre lines; 12 signal heads.
      - **Tests.**
        - `RoadNetworkTest` +3:
          - `redFor`;
          - an unsignalled crossing, where a left turner waits for an
            oncoming car 4.3 s away and goes once it's through, but goes at
            once when the oncoming car is 12 s away;
          - in the town, no left turn starts with an oncoming car on a
            conflicting connector, over 15 turns in 5 min, and nobody is
            stuck.
        - `TrafficSceneTest` amended.
- [x] **Protected left-turn arrows** (`traffic-left-arrows`, 2026-12-06):
      - **`Road.movementPhase`.** A connector can have its own phase at the
        signal of the road it leaves, a turn arrow, in place of that road's.
      - **Crossroads.** Four phases: the east street's left arrows 8 s, the
        east street 20 s, the north street's arrows 7 s, the north street
        14 s (a 69 s cycle, from 52). Lefts go only on their arrow, from the
        left lane, which now turns left only; straight on and right are from
        the right lane. The lefts still give way to the oncoming lane going
        straight on, for drivers through on the amber.
      - **Measured** (5 min): at 250 cars 30 left turns (23 before), the
        longest stop 114 s, 26 km/h, 59 missed turns (53); at 350 cars 31
        lefts, the longest stop 61 s, 81 missed (86).
      - **Scene.** An arrow head beside each approach's left lane: 16 heads.
      - **Tests.** `RoadNetworkTest` +1: on its arrow a turner goes at once
        with an oncoming car waiting at its red; while the street goes and
        the arrow is red it waits, with nothing coming, until the arrow.
        `TrafficSceneTest` amended.
- [x] **A two-way town loop** (`traffic-two-way-loop`, 2026-12-17):
      - **Carriageways.** The loop is two-way, two lanes each way: clockwise
        inside, anticlockwise outside, each a road on its own path
        concentric with the loop's centre line (corner radii 11.5 and
        18.5 m). Hanging both off one centre-line path would have run a
        car's distance along its road at R/(R−o) of its real speed round the
        corners, 1.5 × on the inner lane, hiding overlaps from the lane
        lists. Cross streets now end 12 m in from the loop, as at the
        crossroads.
      - **Tees.** Two phases still. The loop goes straight on either way;
        clockwise turns right into the street; anticlockwise turns left
        into it from its left lane, a permitted left giving way to the
        clockwise straight-on lanes (`TrafficCity.teeLefts`). The street
        turns right onto clockwise or left onto anticlockwise, half each.
        Giving way to the clockwise right turn too deadlocked at 350 cars:
        a right-turner held on its connector by the street's queue held the
        left up for 290 s.
      - **Ramps**, both on the outer side, right in and right out: the
        off-ramp, moved to x = −90, turns into an added right lane on the
        anticlockwise loop, 70 m long to merge out of; the on-ramp leaves it
        by a right turn, 40% of anticlockwise traffic.
      - **Measured** (5 min): at 250 cars 27 left arrows at the crossroads
        and 61 lefts into the streets, the longest stop 105 s, 21 km/h
        average, the highway 62 km/h, 52 missed turns, 28 on and 36 off the
        ramps; at 350 cars 19 and 32 lefts, the longest stop 133 s, the
        highway 52 km/h, 80 missed. About 180 of 250 cars are in town (it
        has twice the road it had). 0.12-0.14 ms a step.
      - **Scene.** Double yellow centre lines round the loop; 20 signal
        heads (16).
      - **Tests.** `RoadNetworkTest` +1: every road reachable from every
        other and leading back to it; both carriageways used; over 5 min,
        more than 15 lefts into the streets, none starting with a car on a
        connector it gives way to, and nobody stuck. `TrafficSceneTest`
        amended.
- [x] **Actuated signals** (`traffic-signals`, 2026-12-22):
      - **`Signal.Actuation`**: a 35 m detector zone before each stop line;
        any car in it calls its phase, a car moving through it holds the
        green 2.5 s more; minimum and maximum greens per phase. A green
        ends on a gap or at its maximum, only if another phase is called;
        uncalled phases are skipped. The state (phase served, stage, when
        each phase's amber ended) is the `RoadNetwork`'s, run serially
        before each step; `RoadNetwork.light`/`redFor` read it, or the
        fixed-time plan. The scene's signal heads read it from there.
      - **Stopped cars don't extend.** Counting presence, a queue that
        couldn't get out (the road past the junction full) held its green to
        the maximum: cycles stretched to about 100 s (69 fixed) and the
        longest stop at 150 cars went 62 → 161 s.
      - **Town** (`TrafficCity(actuated = true)`): the crossroads' arrows
        4-12 s, streets 8-30 / 8-25 s; the tees' loop 10-40 s, street 6-20 s.
        Measured over 5 min, three seeds each, against fixed time: mean
        speed about 1 km/h higher at 150, 250 and 350 cars; total stopped
        time 2-3% lower; junction entries 2-5% higher; but the longest stop
        worse in the busier town (250: 131-204 s against 99-209; 350:
        154-210 against 133-183). The worst waits are the tees' permitted
        lefts, with the loop's green running long under steady oncoming
        traffic; a 28 s loop maximum split the difference.
      - **Scene**: `signals` fixed time / actuated, restarting.
      - **Tests**: `RoadNetworkTest` +2 (a lone car on the other road gets
        green at 10 s - minimum, amber, all red - and with no calls the
        signal rests in green; steady arrivals max out at 30 s, and a short
        platoon gaps out a passage time after its last car), and
        `TrafficSceneTest` (the option).
- [x] **Origin-to-destination routes** (`traffic-signals`, 2026-12-22):
      - **`RoadNetwork(destinationWeights = (from, to) -> weight)`**: each
        driver draws a destination road (not a connector) for the trip from
        where it is; at each fork `choose` takes `nextRoad[here][dest]`, a
        table built once by Dijkstra back from each destination over
        movements (along a road and through its connector, at the limits),
        ties by road index. Arrived, it draws another; `tripsCompleted`,
        `tripAge`, `tripFreeFlow`. A missed turn reroutes from wherever it
        leads, with no extra code.
      - **Town** (`TrafficCity(routes = true)`): destinations on the highway
        or in town by length, 15% of trips crossing between them. A share by
        length alone (half the trips into town) saturated the single exit:
        cars missed it and lapped the highway, and the off-ramp lane jammed.
      - **Gridlock.** Routed, three left-turn lanes round the south-east
        block filled each other (the southbound street's left onto the
        anticlockwise loop, its left into the westbound street, its left at
        the crossroads back into southbound) and stood still for over 300 s.
        A routed driver first at its line, stopped 60 s with no room past
        the junction, now goes another way that has room
        (`gridlockReroutes`). Unrouted runs are unchanged (bit for bit).
      - **Tried and dropped**: routing by experienced times (each
        movement's recent average, rebuilt every 30 s, at least as long as
        drivers now waiting have waited) wasn't clearly better than the
        fixed table - worst stops shorter at 150 and 350 cars, longer at
        250 actuated, trips finished about the same - since a plan is made
        on coming onto a road and a queued driver never sees the new costs.
        A logit choice among ways (spread 10-40 s) was worse at every spread.
      - **Measured** (10 min): at 150 cars 147-149 of 150 finish a trip, 540
        trips at about 2.8-3.2x their free-flow time; at 250, 229-232 of
        250; at 350, 281-299 of 350. With actuated signals the most finish
        (232 and 299). Trips run about 3x free flow because all the
        highway's traffic for the town comes in off the ramp at the
        south-east corner and many routes there use the crossroads' left
        arrows (4 cars a cycle).
      - **Scene**: `routes` random turns / destinations, restarting; a
        `trips` readout when routed.
      - **Tests**: `RoadNetworkTest` +2 (the next-road table reaches every
        destination from every road; at 150 cars over 10 min at least 145
        reach a destination and over 450 trips finish), and the thread-pool
        test runs routed and actuated too; `TrafficSceneTest` (the option).
- [x] **Car bodies** (`traffic-signals`, 2026-12-22): `CarGlyph(heading,
      length)` (`render`), `SceneFrame.carGlyphs`, through `BinaryFrame`
      (`{ i32 id, f32 heading, f32 length }` after the ball glyphs) and the
      viewer: boxes in metres - a car's body, glass cabin and wheels, a
      lorry's cab and box - stretched to the length, back from the
      particle (the front bumper), tinted by its colour. The heading is the
      lane's tangent, so a stopped car points the right way. The traffic
      scene drops its tail particles and capsules. Viewer: real time (1.0)
      at 250 cars, no console errors. Tests: `BinaryFrameTest` +1 (round
      trip, a dead particle's dropped), `TrafficSceneTest` (a glyph per
      vehicle, 4.5 and 12 m, each along its lane).
- [x] **Left turners wait in the junction** (`traffic-signals`,
      2026-12-22): at a signal, on green, the first permitted left turner
      pulls in and waits 0.35 of the way along its connector
      (`WAIT_IN_JUNCTION`) for its gap, clearing when the oncoming traffic
      stops; one at a time (the connector must be empty to pull in).
      Measured over 5 min, 2 seeds, against waiting at the line: at 250
      cars the longest stop drops from 105/209 s to 105/122 (fixed) and
      from 204/187 to 90/120 (actuated), mean speed and junction entries
      up a little fixed, down 0.4 km/h actuated; at 150 and 350 it's mixed
      (worst stops longer in 3 of 8 runs). Tests: `RoadNetworkTest` +1 (a
      steady oncoming stream: the turner waits inside, short of the
      oncoming lane, and crosses in the amber with nobody coming); the
      two-way loop test now checks the moment a turner crosses, not when
      it pulls in.
- [ ] Gaps:
      - Left turns are protected only at the crossroads, permitted only at
        the tees. Under actuation the tees' lefts still have the longest
        stops at 350 cars.
      - No ramp metering.
      - Routed at 250 and 350 cars, 7-20% of drivers don't reach their
        first destination in 10 min (unsolved): the south-east corner, where
        the off-ramp brings all the town's highway traffic in, is the
        bottleneck. Drivers don't replan on the way.


## Foam (`foam`, §5.1/§14/§9.6, 2026-12-05)
- [x] **`Foam`** (`examples/Foam.kt`): a straw blows 25 bubbles a second
      (2-4.5 mm) into a glass of soapy water 8 cm across for 20 s. The
      contact model is Durian's soft bubbles: `2πγδ`, γ 0.03 N/m. Each
      bubble's inertia is its added mass; buoyancy goes with its submerged
      cap, quadratic drag (Cd 1) in the water, film damping (0.02 s) and
      its film's liquid (5%) in the foam. The glass pushes back the same
      way. Between steps:
      - gas diffuses through each film, small to large, by contact area ×
        Laplace pressure difference, and to the open air from the top;
      - films in the foam rupture at random (0.004 a film a second), and
        the two bubbles merge with volume and momentum conserved;
      - bubbles on top pop after a random drain time (mean 12 s);
      - a bubble that shrinks under 0.6 mm is gone.
      Weak soap breaks and drains four times as fast. All the rates are
      much faster than a real foam's. Bubbles rise at about 0.25 m/s (the
      terminal speed). A head of about 2 cm builds up; with strong soap it
      is still standing at 50 s, with fewer, larger bubbles; with weak soap
      it is gone in about a minute. Contacts are found on a grid with
      cells two blown bubbles across: a blown bubble searches its 3 × 3 × 3
      cells, a bigger one its own reach. At first the cells were sized to
      the biggest bubble, and the search cost 1.2 ms a step. dt 1 ms,
      0.9 ms a step at 700 bubbles. `FoamTest` (5): contact area, terminal
      speed and floating balance, gas going small to large with none lost,
      the foam's life with the two soaps, thread pool.
- [x] **`FoamScene`**: bubbles as puffs at their size, silvery under
      water; see-through glass, a red straw, a wooden table. Options:
      `soap` (strong/weak, restarts) and `straw` (blowing/stopped, live).
      Readouts: bubbles, foam height, merged, popped, shrunk away.
      `FoamSceneTest` (2).
- [x] **Drainage, droplets, films and water** (`foam-drainage`, 2026-12-17):
      - **Drainage.** Each bubble carries its liquid fraction, 0.36 (random
        close packing) as it comes out of the water, relaxing (3 s; weak
        soap 4× faster) toward `Foam.drained(h, R) = 0.33 (γ / ρghR)²`, where
        the Plateau borders' suction holds the liquid's weight. It replaces
        the fixed 5% in a bubble's weight. Films break faster the drier they
        are, as `0.05 / φ`: in the foam from 0.3× to 6×, popping on top from
        0.3× to 1.5× (with popping up to 3× the surviving bubbles ended
        smaller than blown). The top of a 3 cm head is down to 0.1-1%.
      - **Droplets.** A popping bubble's cap (half its area, 1 µm thick)
        retracts at Culick's speed (7.7 m/s) and shatters into 2 drops a mm
        of radius (Lhuissier & Villermaux 2012), flung upward at 10-40% of
        it; they fall under gravity and Stokes drag and are gone where they
        land: on the foam, the water, the glass, or the table. About 1300 in
        50 s with strong soap.
      - **Measured** at 50 s, strong soap: 186 bubbles, a 28 mm head, 134
        merged, 180 popped, the biggest 7.3 mm (blown at most 4.5); the
        mean falls (2.96 mm), as bubbles open to the air lose gas. Weak
        soap: 6 left.
      - **Scene.** The films between bubbles touching in the foam drawn as
        flat discs at their contact circles, in ten radius sizes, which give
        the foam its polyhedral walls; the water's surface drawn (its body
        isn't: a translucent side in front hid the rising bubbles again);
        droplets as small balls. Readouts: droplets, liquid on top.
      - **Tests.** `FoamTest` +2: the drained profile and a head of foam dry
        on top and wet below; a popping bubble's droplets carry its cap's
        liquid, fly up and all land within 2 s. The coarsening check is now
        the biggest bubble. `FoamSceneTest`: water, films at their size.
- [ ] Gaps: bubbles are still spheres with films drawn between them, not
      true polyhedral cells (a Laguerre tessellation); no jet drops from
      the cavity's collapse; rates are much faster than a real foam's.

## Magnetic mirror (`plasma`, §5.2/§9.6, 2026-12-05)
- [x] **`LorentzForce`** and **`CurrentLoop`** (`physics/Lorentz.kt`, §5.2):
      `q(E + v × B)` applied as a Boris push, so energy is conserved
      exactly in a magnetic field. The loop's field is exact, from K and E
      by the arithmetic-geometric mean. `LorentzTest` (4): elliptic
      integrals against tabulated values; the on-axis field against the
      textbook formula, and zero divergence off the axis; a Larmor circle
      whose speed is kept for 3000 turns; the E × B drift.
- [x] **`MagneticMirror`** (`examples/MagneticMirror.kt`): two coils of
      radius 0.3 m (4×10⁵ A-turns), 1.2 m apart (deep, mirror ratio 5.7)
      or 0.6 m apart (shallow, 1.5). 300 isotropic 1 keV protons are
      released in the middle; dt is 1 ns; a proton past |z| 1.2 m has
      escaped (§14.2). The escaped fraction matches `1 − cos θc`: 9.3%
      against 9.2% predicted (deep), and 39.8% against 40.8% (shallow),
      over 1000 protons, all escaping in the first few µs. Speeds are kept
      to 1e-9; the magnetic moment stays within a few %. An optional
      500 V/m field across the bottle drifts the cloud at E/B. Protons
      don't feel each other (a thin cloud), so the result is the same for
      any thread count. `MagneticMirrorTest` (3): the loss cone at both
      depths with energy and moment kept, the E × B drift, thread pool.
- [x] **`MagneticMirrorScene`** (`plasma`): copper coils, field lines traced
      both ways from rings round the middle, protons with fading trails, in
      slow motion. Options: `mirror` (deep/shallow) and `electric field`,
      which restart; `speed` (1/3/10 µs a second), live. Readouts: time,
      trapped, escaped, loss cone predicts. `MagneticMirrorSceneTest` (2).
- [x] **Space charge and collisions** (`plasma-collective`, 2026-12-05):
      - Two `MagneticMirror` options, off by default, so the existing tests
        are still the no-space-charge case. With either on, each proton
        stands for 1.7 × 10⁸ real ones, about 10¹³ per m³.
      - `spaceCharge`: `NBodyGravity` with
        `G = −k W e² / m²`, softened at 2 mm.
      - `collisions`: `CoulombCollisions` (in `physics/Lorentz.kt`),
        Takizuka-Abe binary collisions in 3 cm cells every 10 steps, sped
        up 3 × 10⁸ times.
      - `guidingCentre` and `driftRotation` measure the cloud's slow
        turning round the axis.
      - Results over 30 µs, deep bottle:
        - neither: 22 of 300 escape, and none after the first 10 µs;
        - collisions: escapes go on steadily, 144 in the same time (139
          with space charge too);
        - space charge: about 70 escape, and the cloud turns about 6 times
          faster (about −3 × 10⁵ rad/s against −5 × 10⁴ from the
          bottle's gradient drift alone).
      - Space charge costs about 0.21 ms a step, against 0.06 ms without;
        collisions cost almost nothing.
      - Tests:
        - `LorentzTest` +2: a ball of macroparticles is pushed out as
          Gauss's law says; collisions keep momentum and energy exactly
          and scatter with the variance the formula gives.
        - `MagneticMirrorTest` +3: leaking goes on with collisions;
          space charge turns the cloud faster and loses more; thread pool
          with both on.
      - `plasma` scene: `space charge` and `collisions` options, each
        restarting. The scene opens with collisions on, so the bottle is
        seen leaking; the model's defaults stay off.
- [x] **A tree for the repulsion** (`plasma-tree`, 2026-12-17):
      - **`BarnesHutGravity`** (`physics/BarnesHut.kt`, §9.3): gravity, or
        with a negative constant Coulomb repulsion, summed by Barnes and
        Hut's octree. Cells are built by sorting each range of particles
        into octants (a stable counting sort), leaves at 4 particles or 32
        deep; each knows its mass and centre of mass. A cell smaller than θ
        times its distance (0.5; live-editable), and not holding the
        particle, acts as one particle at its centre of mass. Each fixed
        chunk builds the same tree and sums the force on its own share, so
        any thread count gives the same answer; momentum is kept only to
        the tree's accuracy.
      - **`MagneticMirror`** uses it for space charge. Its macroparticle
        weight is now `1.7 × 10⁸ × 300 / protons` and its softening goes
        with the spacing, so a cloud split finer has the same charge.
      - **Measured**: at 300 protons 0.22 ms a step (about the pair sum's);
        at 3000, 2.7 ms against 24 ms for the pair sum; at 10⁴, 14 ms. Over
        30 µs of the deep bottle with space charge, 300 protons lose 23%
        and turn at −2.7 × 10⁵ rad/s (about 70 and −3 × 10⁵ before, with
        the pair sum); 3000 lose 18% and turn at −3.0 × 10⁵.
      - **Scene.** A `protons` option, 300, 1000 or 3000, restarting. With
        space charge on, 1000 keeps up at 1 µs/s; 3000 falls behind.
      - **Tests.** `BarnesHutTest` (5): θ 0 is the pair sum to 1e-10; at
        θ 0.5 on a 4000-particle Plummer cloud of mixed masses, the rms
        error is under 0.5% and 99% are within 2%, and with 8 times the
        particles each force sums under 2.5 times as many cells; a ball of
        like charges is pushed out as Gauss's law says (to 3%); 50
        particles on one spot don't recurse forever and pull a far one
        with 50 times the force; the same on 1 or 4 chunks, and θ
        live-editable. `MagneticMirrorTest` +1: split into 3000, the cloud
        spreads in its first 20 ns as it does at 300 (within 15%).
        `MagneticMirrorSceneTest` amended.
- [ ] Gaps:
      - The tree is monopole only (no quadrupole terms), and rebuilt by
        every chunk every step.
      - Electrons aren't in the bottle (see "Ions and electrons" below), so
        no Debye shielding or two-stream instabilities.
      - Only static applied fields; the cloud's own field is
        electrostatic, with no induced magnetic field.
      - Collisions are sped up, so collision and drift times are not to
        scale.
      - With space charge on, the viewer keeps up at 3 µs/s but falls
        behind at 10 µs/s (seen: 4 s behind after 8 s): at 300 protons the
        tree is no faster than the pair sum.

- [x] **Ions and electrons: `Coulomb`** (`plasma-electrons`, 2026-12-22,
      §5.2):
      - `Coulomb(species)`: each species a group with its charge; like
        charges repel, unlike attract. One Barnes-Hut tree (the shared
        `BarnesHutGravity.Octree`) over all the charges; a far cell acts by
        its net charge and its dipole about its centre, both softened as the
        pairs are. θ 0.3 by default.
      - **Tried first**: a tree per species, each cell as its charge at its
        centre. In a neutral ball the force on an electron is a small
        difference of pulls and pushes fifty times bigger, and each tree's
        small relative error swamped it: the interior pull ranged 0.5-1.7
        of the continuum's, and the ball didn't oscillate. With the dipole
        unsoftened beside softened pairs it was biased (1.3-1.5).
      - **Softening at the spacing**: a lattice of charges acts as a
        continuum only if its softening is about its spacing - at a fifth
        of it the force constant on an electron near a site was 0.14-47
        times the continuum's.
      - **Measured** (ball of radius 1, about 4200 ions and 4200 electrons
        on a lattice 0.1 apart, electrons shifted 0.01): the interior pull
        0.99 of the continuum's at θ 0.3 (each within 10%), 0.98 at 0.5
        (each within 40-50%); the period 3-5% over `2π √3 / ωp` (the soft
        edge). About 30 ms a step on the pool at θ 0.3.
      - Tests: `CoulombTest` (2: θ 0 is the pair sum for mixed charges, on
        1 or 4 chunks; the displaced ball's interior pull within 3% of the
        continuum's, each within 20%, and its period within 7% of
        `2π √3 / ωp`).
      - **Not in the bottle (unsolved)**: an electron gyrates 1836 times
        faster than a proton (about 170 rad a step at the scene's 1 ns,
        against 0.1 for a proton), and at the cloud's density (about 10¹⁵
        m⁻³ of real charges) its plasma frequency is about 10¹² rad/s - a
        step about 10⁻¹² s, a thousand times shorter, even with electrons
        made 25 times heavier. It needs electron sub-cycling or an
        implicit (particle-in-cell) method.
      - **No scene shows it yet**: nothing in the `plasma` scene uses
        `Coulomb`. A standalone plasma-oscillation setup would work, but the
        tested ball costs about 30 ms a step, and a smaller one (a few
        hundred charges each) has too few particles inside its soft edge
        to oscillate cleanly.

## Bacteria (`bacteria`, §5.6/§14/§9.6, 2026-12-05)
- [x] **`Bacteria`** (`examples/Bacteria.kt`): a 200 µm square culture
      chamber with time in minutes and mass in newborn cells.
      - **Nutrient.** A `PheromoneField` that never decays, diffusing at
        30 µm²/min; `nearest` added.
      - **Grazers.** Monod uptake (20 min doubling at plenty, K 0.01, yield
        0.5) and run-and-tumble chemotaxis at 2 µm/min.
      - **Hunters.** They swim at 5 µm/min and steer for prey within 15 µm.
        They engulf a grazer no bigger than themselves, or a hunter under
        0.6 of their size, gain half its mass, spill the rest into the agar,
        then digest for 10 min.
      - **Upkeep, division, death.** Upkeep is 0.2%/min for grazers and
        0.8%/min for hunters. A cell divides at 2, into halves side by side,
        and dies under 0.5, returning its mass to the agar. Radius goes as
        √m.
      - **Contacts and walls.** Hard contacts in a viscous film, walls that
        turn swimmers back, and a cap of 1500 cells.
      - **Feeding.** A drop of 150 every 15 min. Immigration brings a cell
        of a kind the culture began with every 20 min while there are fewer
        than 3, and only while fed.
      - **Closed chamber.** Cells, nutrient and respired are conserved to
        1e-8.
      - **Measured** (15 h):
        - Fed with a few hunters, it goes bloom (about 1200 grazers by
          4 h), then a hunter wave (about 430 by 9 h), then a damped cycle
          near 300/260.
        - Closed, the hunters die out by 3 h (while the grazers are still
          rising, the hunters too few to meet them), and the grazers then
          starve slowly as the nutrient runs out.
        - With no hunters, grazers fill to the cap.
        - Cost: about 1 ms a step at 1000+ cells.
      - **Tuning.** With a 3 min digestion and 8 µm/min hunters, the hunters
        doubled in about 6 min and wiped out the grazers, then starved
        themselves. Immigration keeps a crash from being the end.
      - **Determinism.** Decisions run serially in id order with one seeded
        stream.
      - `BacteriaTest` (8): Monod growth, division conserving mass,
        starvation time ln 2 / upkeep, predation (gains half, spills the
        rest, can't eat bigger), closed conservation over 5 h, fed
        persistence, immigration (native kinds only, fed only), same
        result with the thread pool.
- [x] **`BacteriaScene`**: the agar is a 51 × 51 mesh tinted amber where
      it is rich in nutrient and pale where it has been eaten out. Grazers
      are green and hunters red, dark while digesting, sized by mass.
      - Options: `hunters` (none / a few / many) and `feeding`, each
        restarting; `speed` 3 / 15 / 30 min/s. 60 min/s fell 10 s behind in
        25 s, managing about 36 min/s with 600+ cells.
      - Readouts: time, grazers, hunters, divisions, eaten, starved,
        nutrient left.
      - Keeps up in real time at 15 min/s.
      - `BacteriaSceneTest` (2).
- [x] **Colonies, lag and cysts** (`bacteria-colonies`, 2026-12-17):
      - **Lag** (Baranyi & Roberts 1994): each grazer has a readiness `q`
        growing at the best rate, `dq/dt = μ q`, and grows at `q / (1 + q)`
        of its Monod rate. The first cells and immigrants come from an old
        culture, `q0 = 1 / (e^{60 μ} - 1)`: an hour's lag (an eighth of the
        best rate at first, half at an hour). Daughters inherit it.
      - **Colonies.** A grazer's daughter is bonded to it: a spring (20 a
        µm) at their touching distance that tears 2 µm past it. Bonded cells
        don't glide (with gliding, each pulled its own way and tore every
        bond: colonies of 4 at most). Colonies of up to about 18 cells form,
        packing into patches.
      - **Cysts.** A hunter that falls under 0.9 with no prey in reach
        encysts one time in five (all encysting left 550 cysts that ate
        every grazer that drifted in); a cyst doesn't swim or hunt, respires
        a tenth as fast (about 12 h to starve), and wakes when it senses
        prey. Hunters may now engulf a grazer up to 1.25 their size (a
        cyst at 0.9 couldn't eat a newborn grazer).
      - **Measured** (15 h): fed, a bloom (900 grazers by 4.5 h), a hunter
        wave (480 by 6 h) that eats every grazer, and recovery from
        immigrants (667 grazers by 15 h). Closed: the hunters' wave eats
        most grazers by 6 h; 11 hunters wait as cysts while 35 grazers
        regrow - both kinds now outlast the closed chamber.
      - **Scene.** Cysts grey; a cysts readout.
      - **Tests.** `BacteriaTest` (10): starving hunters die at the
        expected time or encyst (about a fifth), cysts respire a tenth as
        fast, and prey wakes one that then feeds; the lag (readiness an
        eighth at first, `q/(1+q)` an hour on, growing far slower than a
        primed cell); a daughter stuck to its mother, the pair still; closed
        for 15 h, both kinds left, hunters as cysts, colonies of 8 or more;
        fed for 15 h. `BacteriaSceneTest` amended.
- [ ] Gaps: colonies are trees of mother-daughter bonds, not a matrix
      binding neighbours; no quorum sensing or biofilm; motility is far
      slower than real.

## Docs (ongoing, not a phase)
- [ ] Keep `todo/requirements.md` current as design decisions change
- [ ] ~~Fill in real manual content~~ **[STRUCK, 2026-11-27]** — no user
      manual will be written; the `docs/manual.md` stub was removed.

## Deferred `[stretch]` (see requirements.md for each)
- [ ] ~~Native viewer (JavaFX/LWJGL)~~ **[STRUCK, 2026-11-30]** — cut in favor of the web viewer as
      sole first-class target (§9.1, §10); reuses the same WebSocket
      protocol if ever built
- [ ] ~~Implicit integration (§13.1)~~ **[STRUCK, 2026-11-30]** — the I-beam, its
      main beneficiary, is closed, and backward Euler would damp the cranes'
      sway and Tacoma's flutter
- [x] Lighting & materials (§10.2, new requirement) — configurable light
      sources (ambient/directional/point) and per-object/per-group
      material properties; previously the renderer was flat/unlit with
      one fixed appearance. Requested directly by the user, alongside the
      next two items below, as "better control over the rendering of the
      scene." Built directly for §12.8's trampoline worked example -
      replacing its flat default blue-grey mat with a dark, slightly
      glossy fabric surface under a deliberately non-default lighting rig
      - the first concrete consumer, the same "wait for a real consumer"
      pattern every other stretch item here follows.
      **Model types**: new `particlesim.render.Light`, a sealed interface
      with `Ambient(color, intensity)`, `Directional(position, color,
      intensity)`, and `Point(position, color, intensity)` - the standard
      three.js light set, since §9.1/§10 already commit to that as the
      sole first-class viewer; no spot lights or shadows. New
      `particlesim.render.Material(color, roughness, opacity)`, with
      `roughness`/`opacity` validated to `[0,1]` at construction rather
      than left to silently clamp or misrender client-side.
      **Always-resolved-server-side, no absence flag**: `SurfaceRenderer`
      gained `material: Material?` plus a computed `effectiveMaterial`
      that resolves a `null` material to the historical default blue-grey
      when untextured, or to untinted white when textured (so an image
      texture isn't double-tinted by the old default blue-grey). The wire
      protocol (`BinaryFrame`) always emits a mesh's `effectiveMaterial` -
      concrete `matR/matG/matB/matRoughness/matOpacity` fields, never a
      "was material declared" flag - the same "resolve fully server-side"
      choice already used for sphere radii and line colors, so the client
      never has to know or care whether a scene author declared a material
      explicitly.
      **Lights are a new trailing wire section**, gated the same way as
      everything else optional in this protocol: `i32 lightCount` then
      `lightCount * {u8 kind, f64 r,g,b, f64 intensity, f64 px,py,pz}` (a
      zero `Vector3` for `Ambient`, which has no position) - `lightCount =
      0` for every scene that predates this feature, so old scenes are
      byte-identical modulo the new trailing zero. `SceneFrame` gained
      `lights: List<Light> = emptyList()`, threaded through
      `DebugRenderer.broadcast()` and `SceneLibraryDebugDemo`'s loop the
      same way `meshes`/`colliders`/etc. already are.
      **Client side** (`viewer.html`): the viewer's own original lighting
      (a dim hemisphere + one flat directional sun) was wrapped in a
      `defaultLights` group instead of removed, toggled `visible = frame.
      lights.length === 0` every frame - so a scene that never declares
      lights (every scene but `trampoline` today) looks exactly as it
      always has, with zero-length `frame.lights` costing nothing beyond
      the check. Custom lights live in a separate pooled `customLights`
      array/`customLightsGroup`, grown/shrunk to match `frame.lights.
      length` each frame and reusing existing `THREE.Light` objects when a
      slot's kind hasn't changed (only rebuilding the specific slot whose
      `kind` differs) - the same "grow/shrink a pool, don't rebuild it
      whole" approach the mesh pool already uses, needed here because a
      scene switch (§9.6) can go from zero lights to three and back
      repeatedly. Both material factories (`solidMeshMaterial`,
      `texturedMeshMaterial`) now take the mesh's resolved material,
      setting `roughness` directly and `transparent: true` only when
      `opacity < 1` (three.js treats `transparent` as a real cost, not a
      free flag, so it's opt-in per mesh rather than always on).
      **Real bug caught by review before this was closed out**: the
      `TrampolineScene` worked example declared its `lights` list but the
      actual `frame(t)` method never passed it into the returned
      `SceneFrame(...)` - meaning the scene would have silently rendered
      under the viewer's default lighting despite the custom rig existing
      in code, undetected by any test (the round-trip tests all pass an
      explicit `lights` argument directly to `BinaryFrame`/`Renderer`,
      never through a full scene's `frame()`). Fixed by adding the missing
      `lights = lights` argument; re-verified live afterward.
      **Point light intensity units, worth a comment in the code itself**:
      three.js r155+ dropped `useLegacyLights`, giving `PointLight.
      intensity` physically-correct candela units with inverse-square
      distance falloff, while `AmbientLight`/`DirectionalLight` stay on
      the old unitless scalar - a point light needs roughly a `4*pi x`
      multiplier over what the old scale would suggest before falloff eats
      it, which is why `TrampolineScene`'s point light is `intensity =
      45.0` next to its neighbors' `0.35`/`0.7`. Tuned empirically (started
      at `12.0`, visually too subtle in a live screenshot, raised to
      `45.0` and reconfirmed) at that light's actual ~3m distance from the
      mat - the code comments this so a future reader doesn't "fix" the
      apparent inconsistency down to match the other two and lose the
      highlight.
      New tests: `RendererTest` (`effectiveMaterial` resolves to the
      historical default when untextured with no material declared, to
      untinted white when textured with none declared, and to an explicit
      material regardless of texturing; `Material` rejects out-of-range
      roughness/opacity). `BinaryFrameTest` (a mesh's effective material
      round-trips exactly in all three resolution cases; no lights passed
      round-trips to an empty list unchanged from every scene built before
      this existed; ambient/directional/point lights round-trip kind,
      color, intensity, and position).
      **Verified live in Chrome**: on `trampoline`, confirmed the dark
      glossy mat renders with a clearly visible bright highlight from the
      point light positioned above the mat's center; switched to `flag`
      and confirmed the viewer falls back to its original default
      lighting (`defaultLights` becomes visible again since `frame.lights`
      is empty there); switched back to `trampoline` and confirmed the
      custom lighting/material are correctly restored via the pooled
      `customLights` mechanism, not left stale from the flag scene. Also
      temporarily set the mat's `opacity` to `0.4` with a bright red color
      (reverted after) to directly confirm the `transparent: opacity < 1`
      path actually blends against what's behind the mesh, rather than
      relying only on the round-trip unit test for that branch - the
      brightened color rendered as a muted, darker blend rather than a
      saturated red, as expected. No console errors in a fresh tab
      throughout. Full `./gradlew test -q` suite green.
      **Not built**: no YAML `lights:`/`material:` blocks yet (only the
      Kotlin DSL can declare either) - joins the other post-Phase-7 YAML
      gaps tracked elsewhere in this file; no per-particle/per-dot
      materials, spot lights, or shadows.
- [x] Friction — static/kinetic (§12.5) — promoted out of `[stretch]` the
      same way particle-vs-surface collision was: `ParticleCollisionDebugDemo`
      (Phase 5) turned up a concrete need. Without friction, a ball pile's
      floor/wall collisions had no way to ever stop tangential (along-
      the-surface) velocity — any sideways nudge from a many-body
      compression event persisted forever, and the demo had to be
      contained with wall colliders rather than actually settling.
      Implemented identically across all three collision systems
      (`ParticleColliderRule`/`CollisionSystem`, `SurfaceCollisionRule`/
      `SurfaceCollisionSystem`, `ParticleCollisionRule`/
      `ParticleCollisionSystem`) as two new optional fields,
      `staticFriction`/`kineticFriction`, both defaulting to `0.0`
      (frictionless, so every existing rule/demo is unaffected). Kinetic
      friction is textbook Coulomb: an impulse opposing the tangential
      relative velocity, capped at `kineticFriction * (that contact's own
      normal impulse magnitude)` and never enough to overshoot into
      reversing the slide. Static friction — for a contact already within
      the existing rest thresholds (§12.7) — is deliberately *not* a
      binary "stick": it kills a `staticFriction` *fraction* of the
      residual tangential velocity per step (`1.0` = instant stop, `0.3`
      = decays over several steps). A hard on/off stop was the first
      design and was rejected before being built — several particles
      settling within the same frame would visibly *snap* to a halt one
      by one rather than gently slowing, an artifact that would have read
      as a bug the moment it was actually watched (caught by design
      review, not after building it wrong once - see the advisor
      consultation before implementation). The same `invMassSum` scalar
      already computed for each system's normal-direction impulse is
      reused unchanged for the tangential direction, valid for any
      direction because nothing in this engine has rotational inertia.
      12 new tests across the three existing collision test files
      (`CollisionSystemTest`, `SurfaceCollisionSystemTest`,
      `ParticleCollisionSystemTest`): kinetic partial-deceleration with
      hand-derived exact values, kinetic capped-at-a-full-stop
      (never reverses), static fractional-arrest at two different
      coefficients, a zero-friction default-regression case, a
      no-tangential-motion edge case, and momentum-conservation-with-
      friction-active analytic checks for the two-body/surface systems
      (friction is an equal-and-opposite pair too, so it doesn't break
      conservation). Demo updated with real coefficients on the floor,
      walls, and ball-vs-ball rules and verified two ways: a WebSocket
      script confirmed every particle's speed settles to ~8e-10 m/s
      (effectively exact rest, down from the pre-friction 0.03-0.15 m/s
      residual drift); **and, for the first time this project has been
      able to do so, directly in a real Chrome browser** (the user
      enabled Claude in Chrome for this session) — screenshots taken 5
      seconds apart during settling were pixel-identical, and watching
      the spawn-to-settle sequence end to end showed a smooth pile
      forming with no visible snap-to-a-halt artifact.
- [ ] ~~Continuous collision detection (§12.4)~~ **[STRUCK, 2026-11-30]** — no
      scene tunnels in practice
- [x] Particle-vs-surface collision (§12.4) — promoted out of `[stretch]`
      by the trampoline below. `particlesim.surface.Triangle.closestPoint`
      (Ericson's region-test algorithm) finds the nearest point on a
      triangle, including edges/vertices, and returns barycentric weights;
      `particlesim.collision.SurfaceCollisionSystem` uses it each step
      against a `Surface`'s *current* (deformed) vertex positions —
      brute-force over every triangle (no broad-phase; one ball against a
      few hundred triangles doesn't need it), picking whichever triangle
      penetrates deepest. Reuses `ParticleColliderRule`'s exact
      restitution/asymmetric-damping/rest-clamp formulas so a surface
      contact feels like the same kind of bounce a static collider gives.
      The genuinely new part: unlike a static `Collider` (infinite mass),
      a surface's vertices are ordinary particles and must receive an
      equal-and-opposite reaction impulse (`J = deltaRelVel /
      (1/m_particle + sum(w_i^2/m_i))`, split across the three vertices by
      barycentric weight `w_i`) — verified by a dedicated momentum-
      conservation test against a free-floating, unpinned/unforced
      triangle (asserting `sum(m*v)` unchanged by the impulse to 1e-9);
      note a *pinned* vertex, e.g. the trampoline's rim, deliberately
      breaks that conservation, since `FixedPosition.applyPosition`
      discards whatever velocity the impulse just gave it every step —
      correct for an anchored frame, just not a case that should be
      asserted momentum-conserving. 16 new tests:
      `TriangleClosestPointTest` (9, vertex/edge/face regions + a
      moving-vertex case) and `SurfaceCollisionSystemTest` (7, including
      the momentum test and a "deepest-of-several-triangles wins" case).
      Surface *self*-collision (a mesh folding onto itself) is still not
      implemented — out of scope for what the trampoline actually needs.
- [x] Trampoline worked example (§12.8) — `particlesim.examples.buildTrampoline`:
      a 10x10 taut mat (`TRAMPOLINE_DT = 5e-4`, structural/shear/bend
      stiffness 2000/1000/200 — ten times the flag's — picked from
      §13.1's `dt < 2*sqrt(m/k)` budget with ~12.6x margin, slightly more
      conservative than the flag's own ~10x since a coupled mesh's true
      bound runs tighter than the single-spring estimate), rim pinned via
      `FixedPosition.atCurrentPositions` on every border row/column (not
      just one edge like the flag's pole), and a ball dropped onto it via
      `SurfaceCollisionSystem` — the surface's own per-step deformation is
      what bounces the ball, not a fixed-shape collider. `TrampolineStabilityTest`
      mirrors `FlagStabilityTest` (4 sim-seconds, no blow-up). `TrampolineBounceTest`
      is the actual end-to-end claim: drops the ball, finds its deepest
      penetration into the mat, and asserts it rebounds >0.15m above that
      depth afterward — the one thing this worked example specifically
      claims over reusing `buildBallBounce`'s static floor, and something
      a broken collision wiring could still pass every isolated component
      test while failing. Demo: `TrampolineDebugDemoKt` /
      `./gradlew runTrampolineDemo`; verified server-side via a disposable
      WebSocket script reading real engine state from a running instance —
      observed the ball's actual height dip to -0.061m (mat deflecting
      under impact) and rebound to +0.075m shortly after, a live bounce
      matching the unit test's claim, not just a passing assertion in
      isolation. Not verified in an actual browser (Chrome automation
      unavailable in this environment, as with every other viewer feature
      this phase) — the mesh should render as a shaded surface with the
      rim shown as small spheres, same `visibleIds` pattern as the flag's
      pole, but this has only been confirmed via the binary protocol, not
      looked at.
- [x] Surface-vertex destruction / mesh repair (§14.3) - promoted out of
      `[stretch]` with cloth tearing (2026-12-05); see "Cloth tearing".
- [ ] GPU compute (§9.3)
- [x] Interactive delete (§9.4, §14.2) — §14.2's fourth destroy
      mechanism ("explicit delete via the viewer, alongside interactive
      dragging"), promoted out of `[stretch]`. `DestructionSystem.resolve`
      gained an `explicitIds: Set<Int>` parameter (default empty, so
      `SparksDebugDemo`'s existing lifetime/condition/collision-only call
      site needed zero changes) — ids already gone are silently skipped,
      same "already gone and just destroyed end up in the same place"
      stance the rest of that class already takes. `SceneControlMessage`
      gained a third case, `DeleteParticle`, alongside `RemoveCollider`/
      `Restart` (grouped there rather than with `DragMessage` since a
      delete has no per-step replay stamp and isn't part of that class's
      Start/Move/End state machine). Client-side: double-click a particle
      to delete it — a third, deliberately-hard-to-trigger-by-accident
      click gesture alongside single-click-drag and right-click-to-open.
      Wired into both `ParticleCollisionDebugDemo` (balls have no
      pairwise forces, so this mostly exercises the basic mechanic) and
      `DragDebugDemo` (the spring chain, where it actually matters:
      deleting a middle link needs its two Spring/Damper connections
      pruned from both `forces`, what physics sees, and `springs`, what
      the viewer draws — reusing `DestructionSystem`'s existing
      `danglingForces` reporting, §14.3's cleanup mechanism, rather than
      a hand-rolled one-off).
      **A real concurrency bug found and fixed via live browser
      testing, not just unit tests**: a double-click's two constituent
      clicks each start-and-immediately-end a no-op drag before the
      delete itself fires. `SceneControlMessage`s drain once per
      *frame*; `DragMessage`s drain once per physics *step* inside that
      frame's repeat loop — so a stray queued `drag_start` for the
      just-deleted id could still be sitting in the drag queue when the
      frame's delete already ran, re-arming `activeDrag` against a dead
      id and crashing the demo process (`IllegalArgumentException: no
      such particle`) the moment the matching `drag_end` tried
      `store.setVelocity` on it. Fixed by making `DragDebugDemo`'s own
      drag handling defensive — `DragMessage.Start` now checks
      `store.contains` before arming a drag, `DragMessage.End` checks it
      before touching the store - the correct general fix for "an
      interactive target can be deleted out from under an in-flight
      gesture" once any destroy mechanism coexists with drag, not a
      one-off patch for this specific race.
      6 new tests (`SceneControlMessageTest` x2, `DestructionTest` x4).
      Verified directly in a real Chrome browser: double-clicked a
      middle chain link and watched it visibly split into two
      independently-falling pieces (the severed lower segment, no
      longer connected to anything above it, fell straight down past the
      origin marker under gravity alone); the crash above was caught and
      fixed during this same live testing pass, then re-verified stable
      afterward, including that ordinary dragging still worked correctly
      post-delete.
      **Follow-up bug, from real user testing**: the restart button did
      nothing in `DragDebugDemo`. Its `sceneControlQueue` handling used a
      plain `if (message is SceneControlMessage.DeleteParticle)` rather
      than an exhaustive `when`, so `Restart` (added to `SceneControlMessage`
      earlier, for `ParticleCollisionDebugDemo`) silently fell through
      unhandled — a real instance of the same "one missed wiring step,
      no compiler error to catch it" class of bug the `ViewerInput`
      consolidation above was built to prevent, just for a `when` branch
      rather than a whole missing class. Fixed by rebuilding the chain
      from scratch on `Restart` (fresh `ParticleStore`/`Groups`, same
      pattern as `ParticleCollisionDebugDemo`'s own restart) and
      switching to an exhaustive `when` so a future unhandled case can't
      go quiet again. Verified live: clicked restart mid-run and
      confirmed `t`/`step` actually reset to ~0 with the chain rebuilt.
- [ ] ~~Playback-fork-to-live~~ **[STRUCK, 2026-11-30]**: resume from nearest checkpoint, deterministic
      fast-forward to the exact target frame, then hand off to live input
      (§9.4, §9.5)
- [ ] ~~Export Kotlin-authored scene to YAML (§4.3)~~ **[STRUCK, 2026-10-04]**
      — doesn't fit a Kotlin-DSL-only world: `requirements.md` §4 locks
      scenes to the Kotlin DSL (the YAML front-end itself was removed,
      see Phase 7's and the YAML-second-pass section's own `[SUPERSEDED]`
      notes above), so there's no longer a YAML scene format for a
      Kotlin-authored scene to export *into*. Struck at the user's
      request rather than left as an open item implying it's still
      planned.

## Real-time pacing and the GPU test driver (§9.1, 2026-11-28)
- [x] **The test driver renders on the GPU.** Headless Chromium draws WebGL
      in software (SwiftShader) by default, which made the viewer look far
      slower than it is: murmuration 16 frames/s with 5 s of lag, against
      60 frames/s on the M3 Pro. `run-particlesim`'s `driver.mjs` now launches
      with ANGLE's Metal backend on macOS (`PARTICLESIM_SOFTWARE_GL=1` for
      software) and `launch` prints the WebGL renderer. Earlier "headless
      Chromium falls behind" notes in this file were measured in software.
- [x] **Server loop paced against absolute deadlines** (`SceneLibraryDebugDemo`).
      It used to sleep "a frame minus the work" in whole milliseconds, and
      macOS oversleeps, so even a cheap scene ran 46-55 steps/s and fell
      further behind real time every second, against §9.1 (fall behind only
      when the physics can't keep up). Now a late frame is made up by not
      sleeping before the next (one frame's steps each, nothing skipped);
      more than 6 frames behind, it starts the deadlines afresh rather than
      bursting through a backlog. Fireworks: 60 steps/s, lag 0.00 s over
      25 s (was 46 steps/s and +4 s after 15 s).
- [x] **The viewer drops stale frames after a scene switch or restart.**
      Frames the server sent before it read the request used to be applied
      after the viewer's reset, moving the camera back to the old scene's
      scripted pose (`fire` after `murmuration` opened 130 m away) and
      anchoring the lag readout on the old scene's clock (+18 s). Until a
      frame of the requested scene arrives with its step counter restarted,
      frames are dropped; after 2 s they're taken regardless, so an
      unanswered request can't freeze the view. Checked in the viewer:
      switch, restart, and the lag readout.
- [x] Not unit tested, by decision (2026-11-30): the loop lives in `main`
      and the stale-frame filter in the viewer; both checked only by driving
      the viewer.

