package particlesim.debug

import particlesim.collision.BoxCollider
import particlesim.collision.PlaneCollider
import particlesim.collision.SphereCollider
import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import particlesim.core.VectorExpr
import particlesim.physics.FixedPosition
import particlesim.physics.UniformGravity
import particlesim.render.ArrowSample
import particlesim.render.CameraPose
import particlesim.render.Color
import particlesim.render.ColorLegend
import particlesim.render.ScalarField
import particlesim.render.SceneControl
import particlesim.render.SceneOption
import particlesim.render.ConnectionStyle
import particlesim.render.ConnectionShape
import particlesim.render.Light
import particlesim.render.Material
import particlesim.render.NamedArrowSamples
import particlesim.render.SceneRegistry
import particlesim.render.SurfaceRenderer
import particlesim.render.TextureAssets
import particlesim.surface.Surface
import particlesim.surface.Triangle
import particlesim.surface.UV
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** §9.1's binary per-frame encoding — proved by round-trip (encode then decode) rather than
 * asserting a specific byte layout, since the layout itself isn't part of any external
 * contract yet (only this codebase's own encoder/decoder pair, and the JS client's parser,
 * need to agree on it). */
class BinaryFrameTest {

    @Test
    fun `round-trips particles and connections exactly`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3(1.0, 2.0, 3.0))
        val b = store.create(position = Vector3(-1.5, 0.25, 100.0))

        val buffer = BinaryFrame.encode(t = 1.5, step = 42L, store = store, ids = listOf(a, b), connections = listOf(a to b))
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(1.5, decoded.t)
        assertEquals(42L, decoded.step)
        assertEquals(
            listOf(
                DecodedParticle(a, Vector3(1.0, 2.0, 3.0), Vector3.ZERO, mass = 1.0, radius = null),
                DecodedParticle(b, Vector3(-1.5, 0.25, 100.0), Vector3.ZERO, mass = 1.0, radius = null),
            ),
            decoded.particles,
            "neither particle was given a velocity -> Vector3.ZERO",
        )
        assertEquals(listOf(DecodedConnection(a, b, Color.DEFAULT_LINE)), decoded.connections, "no lineColors override -> the default line color")
        assertNull(decoded.camera)
    }

    @Test
    fun `a particle's velocity round-trips alongside its position`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3.ZERO, velocity = Vector3(4.0, -5.0, 6.5))

        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a), connections = emptyList())
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(Vector3(4.0, -5.0, 6.5), decoded.particles.single().velocity)
    }

    @Test
    fun `a particle's mass and radius round-trip, radius null when unset`() {
        val store = ParticleStore()
        val withRadius = store.create(mass = ScalarExpr.of(2.5), radius = ScalarExpr.of(0.75))
        val withoutRadius = store.create(mass = ScalarExpr.of(3.0))

        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(withRadius, withoutRadius), connections = emptyList())
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(2.5, decoded.particles[0].mass)
        assertEquals(0.75, decoded.particles[0].radius)
        assertEquals(3.0, decoded.particles[1].mass)
        assertNull(decoded.particles[1].radius)
    }

    @Test
    fun `§10_4 new requirement - a particle's live-edited mass and radius expression source round-trips in the registry`() {
        val store = ParticleStore()
        val id = store.create(mass = ScalarExpr.of(1.0))
        store.setMass(id, particlesim.expr.ExpressionParser.parseScalar("2.0 + 0.1*sin(t)"), t = 0.0)
        store.setRadius(id, particlesim.expr.ExpressionParser.parseScalar("0.05"), t = 0.0)

        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(id), connections = emptyList())
        val entries = BinaryFrame.decode(buffer).registry.particleExpressions

        assertEquals(
            setOf(
                DecodedParticleExpressionEntry(id, "mass", "2.0 + 0.1*sin(t)"),
                DecodedParticleExpressionEntry(id, "radius", "0.05"),
            ),
            entries.toSet(),
        )
    }

    @Test
    fun `§10_4 new requirement - a particle created with a plain Kotlin-literal mass has no known source`() {
        val store = ParticleStore()
        val id = store.create(mass = ScalarExpr.of(1.0))

        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(id), connections = emptyList())
        assertEquals(emptyList(), BinaryFrame.decode(buffer).registry.particleExpressions)
    }

    @Test
    fun `round-trips an empty frame`() {
        val store = ParticleStore()
        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList())
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(0.0, decoded.t)
        assertEquals(0L, decoded.step)
        assertEquals(emptyList(), decoded.particles)
        assertEquals(emptyList(), decoded.connections)
        assertNull(decoded.camera)
    }

    @Test
    fun `round-trips a camera pose when present`() {
        val store = ParticleStore()
        val camera = CameraPose(position = Vector3(5.0, 6.0, 7.0), lookAt = Vector3(0.0, 1.0, 0.0), up = Vector3(0.0, 1.0, 0.0))
        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), camera = camera)
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(camera, decoded.camera)
    }

    @Test
    fun `a lineColors override resolves to that color, other connections still get the default`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3.ZERO)
        val b = store.create(position = Vector3.ZERO)
        val c = store.create(position = Vector3.ZERO)
        val red = Color(1.0, 0.0, 0.0)

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = listOf(a, b, c),
            connections = listOf(a to b, b to c),
            lineColors = mapOf((a to b) to red),
        )
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(
            listOf(DecodedConnection(a, b, red), DecodedConnection(b, c, Color.DEFAULT_LINE)),
            decoded.connections,
        )
    }

    @Test
    fun `a connectionNames entry tags that connection back to its owning force, other connections stay unnamed`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3.ZERO)
        val b = store.create(position = Vector3.ZERO)
        val c = store.create(position = Vector3.ZERO)

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = listOf(a, b, c),
            connections = listOf(a to b, b to c),
            connectionNames = mapOf((a to b) to "link-0"),
        )
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(
            listOf(
                DecodedConnection(a, b, Color.DEFAULT_LINE, forceName = "link-0"),
                DecodedConnection(b, c, Color.DEFAULT_LINE, forceName = null),
            ),
            decoded.connections,
        )
    }

    @Test
    fun `round-trips sphere radii`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3.ZERO)
        val b = store.create(position = Vector3.ZERO)

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = listOf(a, b), connections = emptyList(),
            sphereRadii = mapOf(a to 0.5),
        )
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(listOf(DecodedSphere(a, 0.5)), decoded.spheres, "only a has a declared radius")
    }

    @Test
    fun `round-trips a sparse per-particle color override`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3.ZERO)
        val b = store.create(position = Vector3.ZERO)
        // Channels chosen so u8 quantization (§BinaryFrame's own doc comment on why this
        // section is u8, not this file's usual f64) round-trips to the exact same Double.
        val color = Color(1.0, 0.0, 200.0 / 255.0)

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = listOf(a, b), connections = emptyList(),
            particleColors = mapOf(a to color),
        )
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(listOf(DecodedParticleColor(a, color)), decoded.particleColors, "only a has a declared color")
    }

    @Test
    fun `a color channel outside 0 to 1 clamps rather than wrapping`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3.ZERO)

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = listOf(a), connections = emptyList(),
            particleColors = mapOf(a to Color(1.5, -0.5, 0.0)),
        )
        val decoded = BinaryFrame.decode(buffer).particleColors.single()

        assertEquals(Color(1.0, 0.0, 0.0), decoded.color)
    }

    @Test
    fun `round-trips a mesh's vertex colours, legend and flat shading, and the frame's rest positions`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3(0.0, 0.0, 0.0))
        val b = store.create(position = Vector3(1.0, 0.0, 0.0))
        val c = store.create(position = Vector3(0.0, -0.01, 1.0))
        val legend = ColorLegend("von Mises stress", "MPa", 0.0, 250.0, listOf(Color(0.0, 0.0, 1.0), Color(1.0, 0.0, 0.0)))
        val mesh = SurfaceRenderer(
            surface = Surface(listOf(Triangle(a, b, c)), name = "beam"),
            flatShading = true,
            vertexColors = mapOf(a to Color(1.0, 0.0, 0.0), c to Color(0.0, 1.0, 0.0)),
            legend = legend,
        )
        val rest = mapOf(a to Vector3.ZERO, b to Vector3(1.0, 0.0, 0.0), c to Vector3(0.0, 0.0, 1.0))
        val decoded = BinaryFrame.decode(
            BinaryFrame.encode(
                t = 0.0, step = 0L, store = store, ids = listOf(a, b, c), connections = emptyList(),
                meshes = listOf(mesh, SurfaceRenderer(Surface(listOf(Triangle(a, b, c))))), restPositions = rest, deformationScale = 100.0,
            ),
        )
        val (colored, plain) = decoded.meshes
        assertTrue(colored.flatShading)
        assertEquals(mapOf(a to Color(1.0, 0.0, 0.0), c to Color(0.0, 1.0, 0.0)), colored.vertexColors)
        assertEquals(legend, colored.legend)
        assertEquals(rest, decoded.restPositions)
        assertEquals(100.0, decoded.deformationScale)
        // A mesh that declares none of it decodes to the defaults.
        assertEquals(DecodedMesh(wireframe = false, triangles = listOf(Triangle(a, b, c))), plain)
    }

    @Test
    fun `round-trips a mesh's scalar fields, scene options and the line legend`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3(0.0, 0.0, 0.0))
        val b = store.create(position = Vector3(1.0, 0.0, 0.0))
        val c = store.create(position = Vector3(0.0, 0.0, 1.0))
        val vonMises = ScalarField("von Mises stress", "MPa", 0.0, 250.0, listOf(Color(0.0, 0.0, 1.0), Color(1.0, 0.0, 0.0)), mapOf(a to 10.0, b to 20.5, c to 30.25))
        // A field with no value for c: it comes back without one.
        val bending = ScalarField("bending stress", "MPa", -250.0, 250.0, listOf(Color(0.0, 0.0, 1.0), Color(1.0, 1.0, 1.0), Color(1.0, 0.0, 0.0)), mapOf(a to -5.0, b to 7.5))
        val mesh = SurfaceRenderer(Surface(listOf(Triangle(a, b, c)), name = "beam"), scalarFields = listOf(vonMises, bending))
        val options = listOf(SceneOption.toggle("failure", true), SceneOption("springs", listOf("hidden", "stretch", "force"), "hidden"))
        val controls = listOf(SceneControl("slew", "°", -360.0, 360.0, 45.0, 12.5), SceneControl("load", "t", 0.0, 20.0, 8.0))
        val lineLegend = ColorLegend("spring stretch", "%", -0.125, 0.125, listOf(Color(0.0, 0.0, 1.0), Color(1.0, 0.0, 0.0)))
        val decoded = BinaryFrame.decode(
            BinaryFrame.encode(
                t = 0.0, step = 0L, store = store, ids = listOf(a, b, c), connections = emptyList(), meshes = listOf(mesh),
                options = options, lineLegend = lineLegend, controls = controls,
            ),
        )
        assertEquals(listOf(vonMises, bending), decoded.meshes.single().scalarFields)
        assertEquals(options, decoded.options)
        assertEquals(listOf(true, false), decoded.options.map { it.toggle })
        assertEquals(controls, decoded.controls, "with and without a current value")
        assertEquals(lineLegend, decoded.lineLegend)
        // None of it declared: empty, empty, null.
        val plain = BinaryFrame.decode(BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a), connections = emptyList()))
        assertEquals(emptyList(), plain.options)
        assertEquals(emptyList(), plain.controls)
        assertNull(plain.lineLegend)
    }

    @Test
    fun `round-trips meshes, including the wireframe flag`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3.ZERO)
        val b = store.create(position = Vector3.ZERO)
        val c = store.create(position = Vector3.ZERO)
        val mesh = SurfaceRenderer(surface = Surface(listOf(Triangle(a, b, c))), wireframe = true)

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = listOf(a, b, c), connections = emptyList(),
            meshes = listOf(mesh),
        )
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(
            listOf(DecodedMesh(wireframe = true, triangles = listOf(Triangle(a, b, c)), name = "")),
            decoded.meshes,
            "an unnamed Surface decodes to an empty-string mesh name, not a missing field",
        )
    }

    @Test
    fun `trail seconds round-trip, defaulting to none`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3.ZERO)
        assertEquals(0.0, BinaryFrame.decode(BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a), connections = emptyList())).trailSeconds)
        val with = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a), connections = emptyList(), trailSeconds = 0.45)
        assertEquals(0.45, BinaryFrame.decode(with).trailSeconds)
    }

    @Test
    fun `custom emitters reach the outliner by name, with their settings as kind=emitter field entries`() {
        val store = ParticleStore()
        val launcher = particlesim.render.TestCustomEmitter("launcher", level = 2.5)
        val light = Light.Ambient(color = Color(1.0, 1.0, 1.0), intensity = 0.5, name = "moon")
        val registry = SceneRegistry.build(lights = listOf(light), customEmitters = listOf(launcher))
        val decoded = BinaryFrame.decode(
            BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), registry = registry),
        ).registry
        assertEquals(listOf("launcher"), decoded.customEmitters)
        assertEquals(listOf("moon"), decoded.lights, "the name list before it still decodes")
        assertEquals(
            listOf(DecodedFieldEntry("emitter", "launcher", "level", particlesim.physics.FieldValue.Scalar(2.5))),
            decoded.fields.filter { it.kind == "emitter" },
        )
    }

    @Test
    fun `readouts round-trip after the puffs, with and without a bar and a note, defaulting to none`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3.ZERO)
        assertEquals(emptyList(), BinaryFrame.decode(BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a), connections = emptyList())).readouts)
        val puffs = mapOf(a to particlesim.render.Puff(radius = 2.0, opacity = 0.5, color = Color(0.5, 0.5, 0.5)))
        val readouts = listOf(
            particlesim.render.SceneReadout("rated load", "t", 5.25),
            particlesim.render.SceneReadout("load moment", "%", 104.0, fraction = 1.04, note = "luffing out stopped"),
        )
        val decoded = BinaryFrame.decode(
            BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a), connections = emptyList(), puffs = puffs, readouts = readouts),
        )
        assertEquals(readouts, decoded.readouts)
        assertEquals(setOf(a), decoded.puffs.keys, "the puffs before them still decode")
    }

    @Test
    fun `smoke puffs round-trip after the controls, defaulting to none`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3.ZERO)
        val b = store.create(position = Vector3(1.0, 2.0, 3.0))
        val control = particlesim.render.SceneControl("wind", "m/s", 0.0, 10.0, 2.0, current = 1.5)
        assertEquals(emptyMap(), BinaryFrame.decode(BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a, b), connections = emptyList())).puffs)
        val puffs = mapOf(
            a to particlesim.render.Puff(radius = 4.5, opacity = 0.25, color = Color(0.4, 0.4, 0.4)),
            b to particlesim.render.Puff(radius = 12.0, opacity = 0.0, color = Color(1.0, 0.0, 0.2)),
        )
        val decoded = BinaryFrame.decode(
            BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a, b), connections = emptyList(), controls = listOf(control), puffs = puffs),
        )
        assertEquals(listOf(control), decoded.controls, "the controls before them still decode")
        assertEquals(puffs.keys, decoded.puffs.keys)
        for ((id, puff) in puffs) {
            val got = decoded.puffs.getValue(id)
            assertEquals(puff.radius, got.radius, 1e-6)
            assertEquals(puff.opacity, got.opacity, 1e-6)
            // Colours travel as bytes.
            assertEquals(puff.color.r, got.color.r, 1.0 / 255)
            assertEquals(puff.color.g, got.color.g, 1.0 / 255)
            assertEquals(puff.color.b, got.color.b, 1.0 / 255)
        }
    }

    @Test
    fun `accelerations round-trip in particle order, and are absent unless sent`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3.ZERO)
        val b = store.create(position = Vector3.ZERO)

        val without = BinaryFrame.decode(BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a, b), connections = emptyList()))
        assertEquals(null, without.accelerations)

        val with = BinaryFrame.decode(
            BinaryFrame.encode(
                t = 0.0, step = 0L, store = store, ids = listOf(b, a), connections = emptyList(),
                accelerations = mapOf(a to Vector3(1.5, -9.75, 0.25)),
            ),
        )
        assertEquals(mapOf(b to Vector3.ZERO, a to Vector3(1.5, -9.75, 0.25)), with.accelerations, "b had no value, so it's sent as zero")
    }

    @Test
    fun `a mesh's pickable flag round-trips, defaulting to pickable`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3.ZERO)
        val b = store.create(position = Vector3.ZERO)
        val c = store.create(position = Vector3.ZERO)
        val surface = Surface(listOf(Triangle(a, b, c)))

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = listOf(a, b, c), connections = emptyList(),
            meshes = listOf(SurfaceRenderer(surface), SurfaceRenderer(surface, pickable = false)),
        )

        assertEquals(listOf(true, false), BinaryFrame.decode(buffer).meshes.map { it.pickable })
    }

    @Test
    fun `a mesh's surface name round-trips, so the viewer can correlate a mesh back to its registry entry`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3.ZERO)
        val b = store.create(position = Vector3.ZERO)
        val c = store.create(position = Vector3.ZERO)
        val mesh = SurfaceRenderer(surface = Surface(listOf(Triangle(a, b, c)), name = "cloth-mesh"), wireframe = false)

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = listOf(a, b, c), connections = emptyList(),
            meshes = listOf(mesh),
        )
        val decoded = BinaryFrame.decode(buffer)

        assertEquals("cloth-mesh", decoded.meshes.single().name)
    }

    @Test
    fun `a mesh with no texture decodes to an empty textureUrl and no uvs`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3.ZERO)
        val b = store.create(position = Vector3.ZERO)
        val c = store.create(position = Vector3.ZERO)
        val mesh = SurfaceRenderer(surface = Surface(listOf(Triangle(a, b, c))))

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = listOf(a, b, c), connections = emptyList(),
            meshes = listOf(mesh),
        )
        val decoded = BinaryFrame.decode(buffer)

        assertEquals("", decoded.meshes.single().textureUrl)
        assertEquals(emptyMap(), decoded.meshes.single().uvs)
    }

    @Test
    fun `a surface with populated uvs but no textureName still sends zero uvs - UV data isn't worth the wire cost for a mesh nothing maps it onto`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3.ZERO)
        val b = store.create(position = Vector3.ZERO)
        val c = store.create(position = Vector3.ZERO)
        // Surface.uvs populated (e.g. buildFlag attaches it unconditionally), but this
        // SurfaceRenderer never opts into a texture.
        val mesh = SurfaceRenderer(surface = Surface(listOf(Triangle(a, b, c)), uvs = mapOf(a to UV(0.0, 0.0))))

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = listOf(a, b, c), connections = emptyList(),
            meshes = listOf(mesh),
        )
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(emptyMap(), decoded.meshes.single().uvs, "an untextured mesh shouldn't pay the per-frame cost of UV data nothing will render with it")
    }

    @Test
    fun `a textured mesh's textureUrl and per-vertex uvs round-trip`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3.ZERO)
        val b = store.create(position = Vector3.ZERO)
        val c = store.create(position = Vector3.ZERO)
        val uvs = mapOf(a to UV(0.0, 0.0), b to UV(1.0, 0.0), c to UV(0.5, 1.0))
        val mesh = SurfaceRenderer(
            surface = Surface(listOf(Triangle(a, b, c)), uvs = uvs),
            textureName = TextureAssets.FLAG_STRIPES,
        )

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = listOf(a, b, c), connections = emptyList(),
            meshes = listOf(mesh),
        )
        val decoded = BinaryFrame.decode(buffer)

        assertEquals("/textures/${TextureAssets.FLAG_STRIPES}.png", decoded.meshes.single().textureUrl)
        assertEquals(uvs, decoded.meshes.single().uvs)
    }

    // §10.2's `[stretch]` "Lighting & materials" -----------------------------------------------

    @Test
    fun `a mesh's effective material round-trips exactly, default or explicit`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3.ZERO)
        val b = store.create(position = Vector3.ZERO)
        val c = store.create(position = Vector3.ZERO)
        val triangle = Triangle(a, b, c)
        val custom = Material(color = Color(1.0, 0.5, 0.0), roughness = 0.1, opacity = 0.75)
        val meshes = listOf(
            SurfaceRenderer(surface = Surface(listOf(triangle))), // default, untextured
            SurfaceRenderer(surface = Surface(listOf(triangle)), textureName = TextureAssets.FLAG_STRIPES), // default, textured
            SurfaceRenderer(surface = Surface(listOf(triangle)), material = custom), // explicit
        )

        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a, b, c), connections = emptyList(), meshes = meshes)
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(Material.DEFAULT_COLOR, decoded.meshes[0].material.color)
        assertEquals(Material.UNTINTED, decoded.meshes[1].material.color, "a textured mesh's default shouldn't tint the texture")
        assertEquals(custom, decoded.meshes[2].material)
    }

    @Test
    fun `no lights passed round-trips to an empty list, unchanged from every scene built before this field existed`() {
        val store = ParticleStore()
        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList())
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(emptyList(), decoded.lights)
    }

    @Test
    fun `ambient, directional, and point lights round-trip their kind, color, intensity, and position`() {
        val store = ParticleStore()
        val lights = listOf(
            Light.Ambient(color = Color(0.2, 0.2, 0.3), intensity = 0.6),
            Light.Directional(position = Vector3(5.0, 10.0, 7.0), color = Color(1.0, 1.0, 0.9), intensity = 0.8),
            Light.Point(position = Vector3(-1.0, 2.0, 0.0), color = Color(1.0, 0.6, 0.3), intensity = 1.2),
        )

        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), lights = lights)
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(lights, decoded.lights)
    }

    @Test
    fun `hidden-by-default group names round-trip, defaulting to empty`() {
        val store = ParticleStore()
        val none = BinaryFrame.decode(BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList()))
        assertEquals(emptySet(), none.hiddenByDefaultGroups)

        val hidden = setOf("deck", "tower-left.pole")
        val decoded = BinaryFrame.decode(
            BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), hiddenByDefaultGroups = hidden),
        )
        assertEquals(hidden, decoded.hiddenByDefaultGroups)
    }

    @Test
    fun `per-arrow colors and shown-by-default arrow names round-trip`() {
        val store = ParticleStore()
        val red = Color(1.0, 0.0, 0.0)
        val groups = listOf(
            particlesim.render.NamedArrowSamples("wind", listOf(particlesim.render.ArrowSample(Vector3(0.0, 0.0, 0.0), Vector3(1.0, 0.0, 0.0)))),
            particlesim.render.NamedArrowSamples(
                "flutter",
                listOf(
                    particlesim.render.ArrowSample(Vector3(1.0, 0.0, 0.0), Vector3(0.0, 1.0, 0.0), red),
                    particlesim.render.ArrowSample(Vector3(-1.0, 0.0, 0.0), Vector3(0.0, -1.0, 0.0)),
                ),
            ),
        )
        val decoded = BinaryFrame.decode(
            BinaryFrame.encode(
                t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(),
                arrowGroups = groups, shownByDefaultArrows = setOf("flutter"),
            ),
        )
        assertEquals(null, decoded.arrowGroups[0].samples[0].color, "a group with no colors stays uncolored")
        assertEquals(red, decoded.arrowGroups[1].samples[0].color)
        val other = decoded.arrowGroups[1].samples[1].color!!
        assertTrue(kotlin.math.abs(other.g - BinaryFrame.DEFAULT_ARROW_COLOR.g) < 0.01, "an uncolored arrow in a colored group gets the default color")
        assertEquals(setOf("flutter"), decoded.shownByDefaultArrows)
    }

    @Test
    fun `light names round-trip, and an unnamed light stays unnamed`() {
        val store = ParticleStore()
        val lights = listOf(
            Light.Point(position = Vector3(0.0, 3.0, 0.0), color = Color(1.0, 0.85, 0.6), intensity = 45.0, name = "bounce-highlight"),
            Light.Ambient(color = Color(0.5, 0.5, 0.5), intensity = 0.4),
        )
        val decoded = BinaryFrame.decode(
            BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), lights = lights),
        )
        assertEquals(listOf("bounce-highlight", null), decoded.lights.map { it.name })
    }

    @Test
    fun `connection styles round-trip, shared styles are sent once, and unstyled connections stay unstyled`() {
        val store = ParticleStore()
        val ids = (0 until 4).map { store.create(position = Vector3(it.toDouble(), 0.0, 0.0)) }
        val pole = ConnectionStyle("pole", ConnectionShape.CYLINDER, radius = 0.05, material = Material(Color(0.6, 0.6, 0.6), roughness = 0.4))
        val rope = ConnectionStyle("rope", ConnectionShape.LINE, radius = 0.01, material = Material(Color(0.8, 0.6, 0.4)), joints = true)
        val connections = listOf(ids[0] to ids[1], ids[1] to ids[2], ids[2] to ids[3], ids[0] to ids[3])
        val styles = mapOf(connections[0] to pole, connections[1] to pole, connections[2] to rope)

        val decoded = BinaryFrame.decode(
            BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = ids, connections = connections, connectionStyles = styles),
        )

        assertEquals(listOf(pole, rope), decoded.connectionStyles, "each distinct style sent once")
        assertEquals(listOf("pole", "pole", "rope", null), decoded.connections.map { c -> decoded.connectionStyles.getOrNull(c.styleIndex)?.name })
        assertEquals(-1, decoded.connections[3].styleIndex)

        val none = BinaryFrame.decode(BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = ids, connections = connections))
        assertEquals(emptyList(), none.connectionStyles)
        assertTrue(none.connections.all { it.styleIndex == -1 })
    }

    @Test
    fun `round-trips a named force's arrow samples`() {
        val store = ParticleStore()
        val samples = listOf(
            ArrowSample(origin = Vector3(1.0, 0.0, 0.0), vector = Vector3(0.0, 1.0, 0.0)),
            ArrowSample(origin = Vector3(2.0, 0.0, 0.0), vector = Vector3(0.0, 2.0, 0.0)),
        )

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(),
            arrowGroups = listOf(NamedArrowSamples("wind", samples)),
        )
        val decoded = BinaryFrame.decode(buffer)

        val group = decoded.arrowGroups.single()
        assertEquals("wind", group.name)
        assertEquals(samples, group.samples)
    }

    @Test
    fun `arrow groups are empty by default, and multiple groups (including an unnamed one) round-trip independently`() {
        val store = ParticleStore()
        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(),
        )
        assertEquals(emptyList(), BinaryFrame.decode(buffer).arrowGroups)

        val windSamples = listOf(ArrowSample(origin = Vector3.ZERO, vector = Vector3(1.0, 0.0, 0.0)))
        val unnamedSamples = listOf(ArrowSample(origin = Vector3(1.0, 1.0, 1.0), vector = Vector3(0.0, 0.0, 2.0)))
        val multiBuffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(),
            arrowGroups = listOf(NamedArrowSamples("wind", windSamples), NamedArrowSamples("", unnamedSamples)),
        )
        val decoded = BinaryFrame.decode(multiBuffer).arrowGroups
        assertEquals(2, decoded.size)
        assertEquals("wind", decoded[0].name)
        assertEquals(windSamples, decoded[0].samples)
        assertEquals("", decoded[1].name)
        assertEquals(unnamedSamples, decoded[1].samples)
    }

    @Test
    fun `visibleIds is null by default, meaning every demo built before this is unaffected`() {
        val store = ParticleStore()
        val id = store.create(position = Vector3.ZERO)
        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(id), connections = emptyList())

        assertEquals(null, BinaryFrame.decode(buffer).visibleIds)
    }

    @Test
    fun `an explicit visibleIds set round-trips exactly`() {
        val store = ParticleStore()
        val cloth = store.create(position = Vector3.ZERO)
        val pole = store.create(position = Vector3.ZERO)

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = listOf(cloth, pole), connections = emptyList(),
            visibleIds = setOf(pole),
        )
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(setOf(pole), decoded.visibleIds, "only the pole particle should be marked visible as a standalone dot")
    }

    @Test
    fun `an empty registry round-trips as four empty lists, unchanged from every demo built before this`() {
        val store = ParticleStore()
        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList())

        val decoded = BinaryFrame.decode(buffer).registry
        assertEquals(DecodedRegistry(), decoded)
    }

    @Test
    fun `a populated registry round-trips names for every kind, unnamed entries excluded`() {
        val store = ParticleStore()
        val groups = Groups().apply { add("cloth", 1); add("pole", 2) }
        val registry = SceneRegistry.build(
            forces = listOf(UniformGravity("cloth", Vector3.ZERO, name = "gravity"), UniformGravity("cloth", Vector3.ZERO)),
            constraints = listOf(FixedPosition("pole", Vector3.ZERO, name = "pole-anchor")),
            surfaces = listOf(Surface(emptyList(), name = "cloth-mesh")),
            groups = groups,
        )

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), registry = registry,
        )
        val decoded = BinaryFrame.decode(buffer).registry

        assertEquals(listOf("gravity"), decoded.forces)
        assertEquals(listOf("pole-anchor"), decoded.constraints)
        assertEquals(listOf("cloth-mesh"), decoded.surfaces)
        assertEquals(listOf("cloth", "pole"), decoded.groups.map { it.name })
    }

    @Test
    fun `a group's current member ids round-trip alongside its name`() {
        val store = ParticleStore()
        val groups = Groups().apply { add("cloth", 1); add("cloth", 2); add("pole", 3) }
        val registry = SceneRegistry.build(groups = groups)

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), registry = registry,
        )
        val decoded = BinaryFrame.decode(buffer).registry

        assertEquals(
            listOf(DecodedGroupEntry("cloth", setOf(1, 2)), DecodedGroupEntry("pole", setOf(3))),
            decoded.groups,
        )
    }

    @Test
    fun `registry names round-trip non-ASCII bytes exactly`() {
        val store = ParticleStore()
        val registry = SceneRegistry.build(surfaces = listOf(Surface(emptyList(), name = "flügel-mesh")))

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), registry = registry,
        )
        val decoded = BinaryFrame.decode(buffer).registry

        assertEquals(listOf("flügel-mesh"), decoded.surfaces)
    }

    @Test
    fun `a collider's name and active flag round-trip in the registry, regardless of the wireframe list`() {
        val store = ParticleStore()
        val floor = PlaneCollider(VectorExpr.of(Vector3.ZERO), normal = Vector3(0.0, 1.0, 0.0), name = "floor")
        floor.active = false
        val registry = SceneRegistry.build(colliders = listOf(floor))

        // The wireframe list is what a caller like DebugRenderer.broadcast would already have
        // filtered to active-only - the registry section must still carry "floor" regardless.
        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(),
            registry = registry, colliders = emptyList(),
        )
        val decoded = BinaryFrame.decode(buffer).registry

        assertEquals(listOf(DecodedColliderEntry("floor", active = false)), decoded.colliders)
    }

    @Test
    fun `group enabled state round-trips in the registry, defaulting to true`() {
        val store = ParticleStore()
        val groups = Groups().apply { add("a", 1); add("b", 2) }
        groups.setEnabled("b", false)
        val registry = SceneRegistry.build(groups = groups)

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), registry = registry,
        )
        val decoded = BinaryFrame.decode(buffer).registry

        assertEquals(mapOf("a" to true, "b" to false), decoded.groupEnabled)
    }

    @Test
    fun `an EditableFields force's current values round-trip as a flat field-entry list`() {
        val store = ParticleStore()
        val gravity = UniformGravity("g", Vector3(0.0, -9.8, 0.0), name = "gravity")
        val fixedVelocity = particlesim.physics.FixedVelocity("g", Vector3(1.0, 0.0, 0.0), name = "wind-hold")
        val registry = SceneRegistry.build(forces = listOf(gravity), constraints = listOf(fixedVelocity))

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), registry = registry,
        )
        val decoded = BinaryFrame.decode(buffer).registry

        assertEquals(
            setOf(
                DecodedFieldEntry("force", "gravity", "acceleration", particlesim.physics.FieldValue.Vector(Vector3(0.0, -9.8, 0.0))),
                DecodedFieldEntry("constraint", "wind-hold", "velocity", particlesim.physics.FieldValue.Vector(Vector3(1.0, 0.0, 0.0))),
            ),
            decoded.fields.toSet(),
        )
    }

    @Test
    fun `a force with no EditableFields contributes nothing to the field-entry list`() {
        val store = ParticleStore()
        val registry = SceneRegistry.build(forces = listOf(object : particlesim.physics.Force {
            override val name = "plain"
            override fun accumulate(
                store: ParticleStore, groups: particlesim.core.Groups, t: Double,
                chunk: particlesim.physics.ChunkAccumulator, chunkIndex: Int, chunkCount: Int,
            ) {}
        }))

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), registry = registry,
        )
        assertEquals(emptyList(), BinaryFrame.decode(buffer).registry.fields)
    }

    @Test
    fun `a named light's name reaches the outliner and its live values round-trip as kind=light field entries`() {
        val store = ParticleStore()
        val ambient = Light.Ambient(color = Color(0.2, 0.2, 0.3), intensity = 0.6, name = "fill")
        val point = Light.Point(position = Vector3(1.0, 2.0, 3.0), color = Color(1.0, 0.5, 0.0), intensity = 4.0, name = "highlight")
        val registry = SceneRegistry.build(lights = listOf(ambient, point))

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), registry = registry,
        )
        val decoded = BinaryFrame.decode(buffer).registry

        assertEquals(listOf("fill", "highlight"), decoded.lights)
        assertEquals(
            setOf(
                DecodedFieldEntry("light", "fill", "color", particlesim.physics.FieldValue.Vector(Vector3(0.2, 0.2, 0.3))),
                DecodedFieldEntry("light", "fill", "intensity", particlesim.physics.FieldValue.Scalar(0.6)),
                DecodedFieldEntry("light", "highlight", "color", particlesim.physics.FieldValue.Vector(Vector3(1.0, 0.5, 0.0))),
                DecodedFieldEntry("light", "highlight", "intensity", particlesim.physics.FieldValue.Scalar(4.0)),
                DecodedFieldEntry("light", "highlight", "position", particlesim.physics.FieldValue.Vector(Vector3(1.0, 2.0, 3.0))),
            ),
            decoded.fields.toSet(),
        )
    }

    @Test
    fun `an unnamed light reaches the render-only lights section but not the outliner or field-entry list`() {
        val store = ParticleStore()
        val unnamed = Light.Ambient()
        val registry = SceneRegistry.build(lights = listOf(unnamed))

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), registry = registry,
            lights = listOf(unnamed),
        )
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(emptyList(), decoded.registry.lights)
        assertEquals(emptyList(), decoded.registry.fields)
        assertEquals(listOf(unnamed), decoded.lights)
    }

    @Test
    fun `a named emitter's current rate, maxAlive, and capPolicy round-trip in the registry`() {
        val store = ParticleStore()
        val emitter = particlesim.lifecycle.Emitter(
            name = "fountain",
            group = "sparks",
            rate = ScalarExpr.of { t -> 20.0 + 15.0 * kotlin.math.sin(t) },
            position = particlesim.lifecycle.VectorDistribution.UniformBox(Vector3.ZERO, Vector3.ZERO),
            velocity = particlesim.lifecycle.VectorDistribution.UniformBox(Vector3.ZERO, Vector3.ZERO),
            maxAlive = 300,
            capPolicy = particlesim.lifecycle.EmitterCapPolicy.EVICT_OLDEST,
            masterSeed = 1L,
        )
        val registry = SceneRegistry.build(emitters = listOf(emitter))

        val buffer = BinaryFrame.encode(
            t = 1.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), registry = registry,
        )
        val decoded = BinaryFrame.decode(buffer).registry.emitters

        assertEquals(1, decoded.size)
        val entry = decoded.single()
        assertEquals("fountain", entry.name)
        assertEquals(20.0 + 15.0 * kotlin.math.sin(1.0), entry.rate, 1e-9)
        assertNull(entry.rateSource) // built from a native Kotlin lambda, no expression string
        assertEquals(300, entry.maxAlive)
        assertEquals(true, entry.evictOldest)
    }

    @Test
    fun `§10_4 new requirement - an emitter's rate set from a parsed expression round-trips its source`() {
        val store = ParticleStore()
        val emitter = particlesim.lifecycle.Emitter(
            name = "fountain",
            group = "sparks",
            rate = ScalarExpr.of(10.0),
            position = particlesim.lifecycle.VectorDistribution.UniformBox(Vector3.ZERO, Vector3.ZERO),
            velocity = particlesim.lifecycle.VectorDistribution.UniformBox(Vector3.ZERO, Vector3.ZERO),
            maxAlive = 100,
            masterSeed = 1L,
        )
        emitter.setRate(particlesim.expr.ExpressionParser.parseScalar("10.0 + 5.0*sin(t)"))
        val registry = SceneRegistry.build(emitters = listOf(emitter))

        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), registry = registry)
        val entry = BinaryFrame.decode(buffer).registry.emitters.single()

        assertEquals("10.0 + 5.0*sin(t)", entry.rateSource)
    }

    @Test
    fun `no emitters passed round-trips to an empty emitters list, not an error`() {
        val store = ParticleStore()
        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList())
        assertEquals(emptyList(), BinaryFrame.decode(buffer).registry.emitters)
    }

    @Test
    fun `a named Wind force's live evaluated velocity round-trips in the registry, independent of density`() {
        val store = ParticleStore()
        val wind = particlesim.physics.Wind(
            triangles = emptyList(),
            velocity = VectorExpr.of { t -> Vector3(0.0, 0.0, 5.0 + 2.0 * t) },
            density = 1.2,
            name = "wind",
        )
        val registry = SceneRegistry.build(forces = listOf(wind))

        val buffer = BinaryFrame.encode(
            t = 3.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), registry = registry,
        )
        val decoded = BinaryFrame.decode(buffer).registry

        assertEquals(1, decoded.winds.size)
        val entry = decoded.winds.single()
        assertEquals("wind", entry.name)
        assertEquals(Vector3(0.0, 0.0, 11.0), entry.velocity)
        assertNull(entry.velocitySource) // built from a native Kotlin lambda, no expression string
        // density is unaffected - it keeps traveling in the ordinary fields list exactly as before.
        assertEquals(
            DecodedFieldEntry("force", "wind", "density", particlesim.physics.FieldValue.Scalar(1.2)),
            decoded.fields.single(),
        )
    }

    @Test
    fun `§10_4 new requirement - a Wind velocity set from a parsed expression round-trips its source`() {
        val store = ParticleStore()
        val wind = particlesim.physics.Wind(triangles = emptyList(), velocity = VectorExpr.of(Vector3.ZERO), name = "wind")
        wind.setVelocity(particlesim.expr.ExpressionParser.parseVector("[6.0 + 2.0*sin(t), 0, 0]"))
        val registry = SceneRegistry.build(forces = listOf(wind))

        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), registry = registry)
        val entry = BinaryFrame.decode(buffer).registry.winds.single()

        assertEquals("[6.0 + 2.0*sin(t), 0, 0]", entry.velocitySource)
    }

    @Test
    fun `no winds passed round-trips to an empty winds list, not an error`() {
        val store = ParticleStore()
        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList())
        assertEquals(emptyList(), BinaryFrame.decode(buffer).registry.winds)
    }

    @Test
    fun `round-trips a plane collider with its render half-size`() {
        val store = ParticleStore()
        val floor = PlaneCollider(VectorExpr.of(Vector3(0.0, 1.0, 0.0)), normal = Vector3(0.0, 1.0, 0.0), name = "floor")

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), colliders = listOf(floor),
        )
        val decoded = BinaryFrame.decode(buffer).colliders.single() as DecodedCollider.Plane

        assertEquals("floor", decoded.name)
        assertEquals(Vector3(0.0, 1.0, 0.0), decoded.position)
        assertEquals(Vector3(0.0, 1.0, 0.0), decoded.normal)
        assertEquals(BinaryFrame.PLANE_RENDER_HALF_SIZE, decoded.renderHalfSize)
    }

    @Test
    fun `round-trips a sphere and a box collider, unnamed`() {
        val store = ParticleStore()
        val sphere = SphereCollider(VectorExpr.of(Vector3(1.0, 2.0, 3.0)), radius = 0.5)
        val box = BoxCollider(VectorExpr.of(Vector3(-1.0, 0.0, 0.0)), halfExtents = Vector3(1.0, 2.0, 3.0))

        val buffer = BinaryFrame.encode(
            t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), colliders = listOf(sphere, box),
        )
        val decoded = BinaryFrame.decode(buffer).colliders

        val decodedSphere = decoded[0] as DecodedCollider.Sphere
        assertEquals("", decodedSphere.name)
        assertEquals(Vector3(1.0, 2.0, 3.0), decodedSphere.position)
        assertEquals(0.5, decodedSphere.radius)

        val decodedBox = decoded[1] as DecodedCollider.Box
        assertEquals(Vector3(-1.0, 0.0, 0.0), decodedBox.position)
        assertEquals(Vector3(1.0, 2.0, 3.0), decodedBox.halfExtents)
    }

    @Test
    fun `no colliders passed round-trips to an empty list, not an error`() {
        val store = ParticleStore()
        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList())
        assertEquals(emptyList(), BinaryFrame.decode(buffer).colliders)
    }

    @Test
    fun `no events passed round-trips to an empty list, not an error`() {
        val store = ParticleStore()
        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList())
        assertEquals(emptyList(), BinaryFrame.decode(buffer).events)
    }

    @Test
    fun `sound events round-trip with their kind, position, loudness, time and duration`() {
        val events = listOf(
            SimEvent.Sound(SoundKind.LAUNCH, Vector3(1.0, 0.5, -2.0), 1.0, 3.25),
            SimEvent.ParticleSpawned(4),
            SimEvent.Sound(SoundKind.BOOM, Vector3(-10.0, 120.0, 4.0), 0.3, 3.5),
            SimEvent.Sound(SoundKind.CRACKLE, Vector3(0.0, 90.0, 0.0), 0.8, 3.75),
            SimEvent.Sound(SoundKind.WHISTLE, Vector3(2.0, 60.0, 1.0), 1.0, 3.6, duration = 1.05),
        )
        val buffer = BinaryFrame.encode(
            t = 3.75, step = 9L, store = ParticleStore(), ids = emptyList(), connections = emptyList(),
            events = events,
        )
        assertEquals(buffer.capacity(), buffer.limit(), "encoded size matches the computed size")
        assertEquals(events, BinaryFrame.decode(buffer).events)
    }

    @Test
    fun `all three event kinds round-trip, in order, alongside continuous frame data`() {
        val store = ParticleStore()
        val events = listOf(
            SimEvent.ParticleSpawned(7),
            SimEvent.ForceBreak("wind"),
            SimEvent.ParticleDestroyed(3),
            SimEvent.ForceBreak(""), // an unnamed force can still break - just not individually traceable
        )

        val buffer = BinaryFrame.encode(
            t = 1.5, step = 42L, store = store, ids = emptyList(), connections = emptyList(),
            events = events,
        )
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(events, decoded.events)
        // The event section doesn't clobber or get clobbered by the rest of the frame.
        assertEquals(1.5, decoded.t)
        assertEquals(42L, decoded.step)
    }

    @Test
    fun `no scene library passed round-trips to an empty scene list and an empty active name`() {
        val store = ParticleStore()
        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList())
        val decoded = BinaryFrame.decode(buffer)
        assertEquals(emptyList(), decoded.availableScenes)
        assertEquals("", decoded.activeScene)
    }

    @Test
    fun `availableScenes and activeScene round-trip alongside the rest of the frame`() {
        val store = ParticleStore()
        val buffer = BinaryFrame.encode(
            t = 1.5, step = 42L, store = store, ids = emptyList(), connections = emptyList(),
            availableScenes = listOf("flag", "ballBounce", "trampoline", "sparks"),
            activeScene = "trampoline",
        )
        val decoded = BinaryFrame.decode(buffer)

        assertEquals(listOf("flag", "ballBounce", "trampoline", "sparks"), decoded.availableScenes)
        assertEquals("trampoline", decoded.activeScene)
        // The scene-library section doesn't clobber or get clobbered by the rest of the frame.
        assertEquals(1.5, decoded.t)
        assertEquals(42L, decoded.step)
    }

    @Test
    fun `decode does not consume the original buffer's position`() {
        val store = ParticleStore()
        val id = store.create(position = Vector3.ZERO)
        val buffer = BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(id), connections = emptyList())

        val positionBefore = buffer.position()
        BinaryFrame.decode(buffer)
        assertEquals(positionBefore, buffer.position(), "decode must not mutate the buffer a caller still needs to send")
    }

    @Test
    fun `a scene's sky color and solid particle colors round-trip, and default to none`() {
        val store = ParticleStore()
        val plain = BinaryFrame.decode(BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList()))
        assertEquals(null, plain.skyColor)
        assertEquals(false, plain.solidParticleColors)
        val sky = Color(0.58, 0.28, 0.2)
        val dusk = BinaryFrame.decode(
            BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), skyColor = sky, solidParticleColors = true),
        )
        assertEquals(sky, dusk.skyColor)
        assertEquals(null, dusk.skyHorizonColor)
        assertEquals(true, dusk.solidParticleColors)
    }

    @Test
    fun `a gradient sky round-trips, and a horizon color with no sky color is dropped`() {
        val store = ParticleStore()
        val zenith = Color(0.2, 0.22, 0.4)
        val horizon = Color(0.88, 0.48, 0.26)
        val gradient = BinaryFrame.decode(
            BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), skyColor = zenith, skyHorizonColor = horizon, trailSeconds = 1.5),
        )
        assertEquals(zenith, gradient.skyColor)
        assertEquals(horizon, gradient.skyHorizonColor)
        assertEquals(1.5, gradient.trailSeconds, "the fields after the sky still line up")
        val orphan = BinaryFrame.decode(
            BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = emptyList(), connections = emptyList(), skyHorizonColor = horizon, trailSeconds = 1.5),
        )
        assertEquals(null, orphan.skyColor)
        assertEquals(null, orphan.skyHorizonColor)
        assertEquals(1.5, orphan.trailSeconds)
    }

    @Test
    fun `bird glyphs round-trip after the readouts, defaulting to none`() {
        val store = particlesim.core.ParticleStore()
        val a = store.create(position = particlesim.core.Vector3.ZERO)
        val b = store.create(position = particlesim.core.Vector3(1.0, 0.0, 0.0))
        assertEquals(emptyMap(), BinaryFrame.decode(BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a), connections = emptyList())).birdGlyphs)
        val glyphs = mapOf(a to 0.5, b to -0.25) // exact in f32
        val readouts = listOf(particlesim.render.SceneReadout("rated load", "t", 5.25))
        val decoded = BinaryFrame.decode(
            BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a, b), connections = emptyList(), readouts = readouts, birdGlyphs = glyphs),
        )
        assertEquals(readouts, decoded.readouts)
        assertEquals(glyphs, decoded.birdGlyphs)
    }

    @Test
    fun `fish glyphs round-trip after the bird glyphs, defaulting to none`() {
        val store = particlesim.core.ParticleStore()
        val a = store.create(position = particlesim.core.Vector3.ZERO)
        val b = store.create(position = particlesim.core.Vector3(1.0, 0.0, 0.0))
        assertEquals(emptyMap(), BinaryFrame.decode(BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a), connections = emptyList())).fishGlyphs)
        val birds = mapOf(a to 0.5)
        val fish = mapOf(b to -0.125) // exact in f32
        val decoded = BinaryFrame.decode(
            BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a, b), connections = emptyList(), birdGlyphs = birds, fishGlyphs = fish),
        )
        assertEquals(birds, decoded.birdGlyphs)
        assertEquals(fish, decoded.fishGlyphs)
    }

    @Test
    fun `a liquid surface round-trips after the fish glyphs, defaulting to none`() {
        val store = particlesim.core.ParticleStore()
        val a = store.create(position = particlesim.core.Vector3.ZERO)
        val b = store.create(position = particlesim.core.Vector3(1.0, 0.0, 0.0))
        assertEquals(null, BinaryFrame.decode(BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a), connections = emptyList())).liquid)
        val liquid = particlesim.render.LiquidSurface(listOf(a, b), particlesim.render.Color(0.25, 0.5, 0.75), 0.125, 0.5) // exact in f32
        val decoded = BinaryFrame.decode(
            BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a, b), connections = emptyList(), fishGlyphs = mapOf(b to 0.5), liquid = liquid),
        )
        assertEquals(mapOf(b to 0.5), decoded.fishGlyphs)
        assertEquals(liquid, decoded.liquid)
    }

    @Test
    fun `car glyphs round-trip - heading and length by particle - and a dead particle's is dropped`() {
        val store = ParticleStore()
        val a = store.create(position = Vector3(1.0, 0.0, 2.0)); val b = store.create(position = Vector3(3.0, 0.0, 4.0))
        val gone = store.create(position = Vector3.ZERO)
        val cars = mapOf(a to particlesim.render.CarGlyph(0.75, 4.5), b to particlesim.render.CarGlyph(-2.0, 12.0), gone to particlesim.render.CarGlyph(1.0, 4.5))
        store.destroy(gone)
        val decoded = BinaryFrame.decode(BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a, b), connections = emptyList(), carGlyphs = cars))
        assertEquals(setOf(a, b), decoded.carGlyphs.keys)
        assertEquals(0.75, decoded.carGlyphs.getValue(a).heading, 1e-6); assertEquals(4.5, decoded.carGlyphs.getValue(a).length, 1e-6)
        assertEquals(-2.0, decoded.carGlyphs.getValue(b).heading, 1e-6); assertEquals(12.0, decoded.carGlyphs.getValue(b).length, 1e-6)
        assertEquals(emptyMap(), BinaryFrame.decode(BinaryFrame.encode(t = 0.0, step = 0L, store = store, ids = listOf(a), connections = emptyList())).carGlyphs)
    }
}
