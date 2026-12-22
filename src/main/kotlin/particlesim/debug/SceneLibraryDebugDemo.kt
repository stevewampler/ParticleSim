package particlesim.debug

import particlesim.examples.TACOMA_FAILURE_WIND

/**
 * §9.6's scene library, live: `./gradlew runSceneLibraryDemo`, then open the URL it prints.
 * One always-on WebSocket/HTTP server hosting every debug demo this project has, switchable at
 * any time via `SceneControlMessage.LoadScene` without dropping the viewer connection (§9.6).
 * `flag`/`ballBounce`/`trampoline`/`sparks` (backed by a reusable `buildX(): XScenario`
 * function) landed first; `drag`/`particleCollision`/`spatialGrid`/`multiShape` (which build
 * their scenario ad hoc inline in the original standalone `main()`, with real demo-specific
 * interactive logic - spawn timers, collider rules, drag-exclusion) followed once each one's
 * logic had been ported onto [DemoScene] rather than left standalone indefinitely. The original
 * standalone `run*Demo` gradle tasks and their `*DebugDemo.kt` `main()`s (one per scenario) were
 * removed once this picker was confirmed to reach every one of them losslessly - keeping both
 * meant every new interactive/control-message feature (e.g. §10.4's live-editing messages) had
 * to be wired twice, once here and once in each standalone demo's own hand-rolled dispatch.
 *
 * The viewer's `#controlPanel` shows a scene picker (§10.3) whenever `availableScenes` is
 * non-empty - `DebugRendererDemo` (the one demo this doesn't replace - see its own doc comment)
 * leaves it `emptyList()`/`""` (this method's own defaults), so the picker stays hidden there.
 *
 * `args[0]`, if given, is which scene to start on instead of the `flag` default - e.g.
 * `./gradlew runSceneLibraryDemo --args="trampoline"`. An unrecognized name prints the valid
 * list and exits rather than falling back silently, the same "fail fast on a malformed request"
 * stance [SceneLibrary.load] takes at runtime for a bad `load_scene` message, except a CLI typo
 * gets a chance to be corrected before anything starts rather than an ignored no-op.
 */
fun main(args: Array<String>) {
    val viewerInput = ViewerInput()
    val factories = linkedMapOf<String, () -> DemoScene>(
        "flag" to { FlagScene() },
        "ballBounce" to { BallBounceScene() },
        "trampoline" to { TrampolineScene() },
        "sparks" to { SparksScene() },
        "fire" to { FireScene() },
        "fluid" to { FluidScene() },
        "drag" to { DragScene() },
        "particleCollision" to { ParticleCollisionScene() },
        "spatialGrid" to { SpatialGridScene() },
        "multiShape" to { MultiShapeScene() },
        "poleRope" to { PoleRopeScene() },
        "flagOnRope" to { FlagOnRopeScene() },
        "orbital" to { OrbitalScene() },
        "bridge" to { BridgeScene() },
        "suspensionBridge" to { SuspensionBridgeScene() },
        "trainTrestle" to { TrainTrestleScene() },
        "archBridge" to { ArchBridgeScene() },
        "cableStayedBridge" to { CableStayedBridgeScene() },
        "tacomaNarrows" to { tacomaNarrowsScene() },
        "tacomaNarrowsSteady" to { tacomaNarrowsScene(windVelocity = "[$TACOMA_FAILURE_WIND, 0.0, 0.0]") },
        "tacomaNarrowsBreakable" to { tacomaNarrowsScene(windVelocity = "[$TACOMA_FAILURE_WIND, 0.0, 0.0]", breakable = true) },
        "tacomaNarrows1950" to { tacomaNarrows1950Scene() },
        "tacomaNarrows1950Steady" to { tacomaNarrows1950Scene(windVelocity = "[$TACOMA_FAILURE_WIND, 0.0, 0.0]") },
        "tacomaNarrows1950Stress" to { tacomaNarrows1950Scene(windVelocity = "[$TACOMA_FAILURE_WIND, 0.0, 0.0]", showStress = true) },
        "tacomaNarrows1950Breakable" to { tacomaNarrows1950Scene(windVelocity = "[$TACOMA_FAILURE_WIND, 0.0, 0.0]", breakable = true) },
        "tacomaNarrowsComparison" to { tacomaComparisonScene() },
        "murmuration" to { MurmurationScene() },
        "fireworks" to { FireworksScene() },
        "iBeam" to { IBeamScene() },
        "towerCrane" to { TowerCraneScene() },
        "luffingCrane" to { LuffingCraneScene() },
        "gantryCrane" to { GantryCraneScene() },
        "crawlerCrane" to { CrawlerCraneScene() },
        "crawlerLuffingJib" to { CrawlerCraneScene(particlesim.examples.CrawlerJibSpec()) },
        "guyDerrick" to { GuyDerrickScene() },
        "stiffLegDerrick" to { GuyDerrickScene(particlesim.examples.StiffLegSpec()) },
        "galaxyCollision" to { GalaxyCollisionScene() },
        "damBreak" to { DamBreakScene() },
        "demolition" to { DemolitionScene() },
        "earthquake" to { EarthquakeScene() },
        "fishSchool" to { FishSchoolScene() },
        "waterfall" to { WaterfallScene() },
        "avalanche" to { AvalancheScene() },
        "snowfall" to { SnowfallScene() },
        "hourglass" to { HourglassScene() },
        "clothTearing" to { ClothTearingScene() },
        "antColony" to { AntColonyScene() },
        "ringRoad" to { RingRoadScene() },
        "traffic" to { TrafficScene() },
        "bacteria" to { BacteriaScene() },
        "foam" to { FoamScene() },
        "plasma" to { MagneticMirrorScene() },
        "stickyFluid" to { StickyFluidScene() },
        "rollingGrains" to { RollingGrainsScene() },
        "smokeRings" to { VortexRingsScene() },
        "molecules" to { MolecularDynamicsScene() },
    )
    val requestedScene = args.getOrNull(0)
    if (requestedScene != null && requestedScene !in factories) {
        System.err.println(
            "no such scene: '$requestedScene' - available scenes: ${factories.keys.joinToString(", ")}",
        )
        return
    }
    val library = SceneLibrary(factories = factories, defaultSceneName = requestedScene ?: "flag", dragQueue = viewerInput.dragQueue)

    val renderer = DebugRenderer(onTextMessage = viewerInput::onTextMessage)
    renderer.start()

    val framesPerSecond = 60
    val frameNanos = 1_000_000_000L / framesPerSecond
    // Paced against absolute deadlines, one frame apart, rather than sleeping "a frame minus this
    // frame's work": Thread.sleep takes whole milliseconds and oversleeps, so that version ran
    // about 46-55 frames/s even when the work took a fraction of a frame, and sim time fell
    // further behind the wall clock every second - against §9.1's pacing policy, which only lets
    // it fall behind when the physics can't keep up. A frame that runs late is made up by not
    // sleeping before the next (still one frame's worth of steps each - nothing is skipped or
    // coarsened, §11). If the loop falls more than MAX_CATCH_UP_FRAMES behind (a scene too slow
    // for real time, a long GC pause) it stops trying to make that up and starts the deadlines
    // afresh, so it never bursts through a backlog.
    var deadline = System.nanoTime()
    while (true) {
        // This whole body used to run unguarded: any exception here - a scene's own step()/
        // frame() throwing, a malformed control message somehow surviving parsing - would kill
        // this single always-on loop thread outright. Nothing else in the process would notice
        // or restart it, so the interactive session would go permanently inert: no more physics
        // steps, no more broadcasts, every future control message (including "switch scenes")
        // silently doing nothing forever, indistinguishable from a client-side bug. Catching and
        // logging here instead means one bad frame is lost, not the whole session - the loop
        // reaches the sleep below regardless (kept outside the try) so a repeatedly-erroring
        // scene still paces at ~60fps rather than spinning a CPU core at 100%. `Exception`, not
        // `Throwable` - a genuine `Error` (OutOfMemoryError, StackOverflowError) means the JVM
        // itself may be in an unrecoverable state, where "log and keep looping" is the wrong
        // instinct.
        try {
            for (message in viewerInput.sceneControlQueue.drainAll()) library.handle(message)
            // §9.1's pacing policy, per active scene: stepsPerFrame is recomputed every frame from
            // whichever scene is currently loaded, since a scene switch can change dt (FLAG_DT and
            // TRAMPOLINE_DT differ by more than 10x).
            // Fractional, the remainder carried from frame to frame (TimeControl's stepDebt) - not
            // rounded down, which ran a scene whose dt doesn't divide a frame (2 ms: 8.33 steps)
            // up to 4% slow.
            val stepsPerFrame = (1.0 / framesPerSecond) / library.scene.dt
            library.advance(viewerInput.timeControl.stepsThisFrame(stepsPerFrame))
            val frame = library.scene.frame(library.t)
            renderer.broadcast(
                library.t, library.step, library.scene.store, library.scene.ids(), frame.connections,
                camera = frame.camera,
                lineColors = frame.lineColors,
                connectionNames = frame.connectionNames,
                sphereRadii = frame.sphereRadii,
                particleColors = frame.particleColors,
                meshes = frame.meshes,
                arrowGroups = frame.arrowGroups,
                visibleIds = frame.visibleIds,
                registry = frame.registry,
                colliders = frame.colliders,
                events = frame.events,
                availableScenes = library.sceneNames,
                activeScene = library.activeName,
                lights = frame.lights,
                hiddenByDefaultGroups = frame.hiddenByDefaultGroups,
                connectionStyles = frame.connectionStyles,
                shownByDefaultArrows = frame.shownByDefaultArrows,
                skyColor = frame.skyColor,
                skyHorizonColor = frame.skyHorizonColor,
                solidParticleColors = frame.solidParticleColors,
                accelerations = library.accelerations,
                trailSeconds = frame.trailSeconds,
                options = frame.options,
                restPositions = frame.restPositions,
                deformationScale = frame.deformationScale,
                lineLegend = frame.lineLegend,
                controls = frame.controls,
                puffs = frame.puffs,
                readouts = frame.readouts,
                birdGlyphs = frame.birdGlyphs,
                fishGlyphs = frame.fishGlyphs,
                liquid = frame.liquid,
                ballGlyphs = frame.ballGlyphs,
                carGlyphs = frame.carGlyphs,
            )
        } catch (e: Exception) {
            System.err.println("scene loop error on '${library.activeName}': $e")
            e.printStackTrace()
        }
        deadline += frameNanos
        val now = System.nanoTime()
        if (now - deadline > MAX_CATCH_UP_FRAMES * frameNanos) deadline = now
        val wait = deadline - now
        if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
    }
}

/** How many frames late the scene-library loop may run before it gives up making them up. */
private const val MAX_CATCH_UP_FRAMES = 6
