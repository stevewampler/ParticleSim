package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.VectorExpr
import particlesim.core.Vector3
import particlesim.surface.Triangle
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** §7.2: wind pressure on a triangle, and the two-sided requirement specifically. */
class WindTest {

    private fun netForceOn(id: Int, store: ParticleStore, groups: Groups, wind: Wind, t: Double = 0.0): Vector3 {
        val chunk = ChunkAccumulator(store.capacity)
        wind.accumulate(store, groups, t, chunk, 0, 1)
        return chunk.at(store.slotOf(id))
    }

    private fun assertVectorEquals(expected: Vector3, actual: Vector3, epsilon: Double = 1e-9) {
        assertTrue(
            abs(expected.x - actual.x) < epsilon && abs(expected.y - actual.y) < epsilon && abs(expected.z - actual.z) < epsilon,
            "expected $expected, got $actual",
        )
    }

    @Test
    fun `wind perpendicular to a flat triangle splits force evenly across the three vertices`() {
        val store = ParticleStore()
        val groups = Groups()
        val a = store.create(position = Vector3(0.0, 0.0, 0.0))
        val b = store.create(position = Vector3(1.0, 0.0, 0.0))
        val c = store.create(position = Vector3(0.0, 1.0, 0.0))
        val wind = Wind(listOf(Triangle(a, b, c)), VectorExpr.of(Vector3(0.0, 0.0, 5.0)), density = 1.0)

        // area = 0.5, pressure magnitude = density * area * (wind . normal) = 1 * 0.5 * 5 = 2.5,
        // split three ways.
        val expected = Vector3(0.0, 0.0, 2.5 / 3.0)
        assertVectorEquals(expected, netForceOn(a, store, groups, wind))
        assertVectorEquals(expected, netForceOn(b, store, groups, wind))
        assertVectorEquals(expected, netForceOn(c, store, groups, wind))
    }

    @Test
    fun `reversing triangle winding does not change the resulting force (two-sided, sec 7 dot 2)`() {
        val store = ParticleStore()
        val groups = Groups()
        val a = store.create(position = Vector3(0.0, 0.0, 0.0))
        val b = store.create(position = Vector3(1.0, 0.0, 0.0))
        val c = store.create(position = Vector3(0.0, 1.0, 0.0))
        val windVelocity = VectorExpr.of(Vector3(1.0, -2.0, 5.0))

        val forward = Wind(listOf(Triangle(a, b, c)), windVelocity)
        val reversed = Wind(listOf(Triangle(a, c, b)), windVelocity) // b and c swapped: flips the normal

        assertVectorEquals(netForceOn(a, store, groups, forward), netForceOn(a, store, groups, reversed))
        assertVectorEquals(netForceOn(b, store, groups, forward), netForceOn(b, store, groups, reversed))
        assertVectorEquals(netForceOn(c, store, groups, forward), netForceOn(c, store, groups, reversed))
    }

    @Test
    fun `wind relative velocity accounts for the triangle's own motion`() {
        val store = ParticleStore()
        val groups = Groups()
        val a = store.create(position = Vector3(0.0, 0.0, 0.0), velocity = Vector3(0.0, 0.0, 5.0))
        val b = store.create(position = Vector3(1.0, 0.0, 0.0), velocity = Vector3(0.0, 0.0, 5.0))
        val c = store.create(position = Vector3(0.0, 1.0, 0.0), velocity = Vector3(0.0, 0.0, 5.0))
        // Surface already moving at the same velocity as the wind -> zero relative wind -> zero force.
        val wind = Wind(listOf(Triangle(a, b, c)), VectorExpr.of(Vector3(0.0, 0.0, 5.0)))

        assertEquals(Vector3.ZERO, netForceOn(a, store, groups, wind))
    }

    @Test
    fun `a degenerate zero-area triangle contributes no force`() {
        val store = ParticleStore()
        val groups = Groups()
        val a = store.create(position = Vector3(0.0, 0.0, 0.0))
        val b = store.create(position = Vector3(1.0, 0.0, 0.0))
        val c = store.create(position = Vector3(2.0, 0.0, 0.0)) // collinear with a, b
        val wind = Wind(listOf(Triangle(a, b, c)), VectorExpr.of(Vector3(0.0, 0.0, 5.0)))

        assertEquals(Vector3.ZERO, netForceOn(a, store, groups, wind))
    }

    @Test
    fun `sampleAt returns the wind velocity itself, ignoring position, for the arrow renderer`() {
        val wind = Wind(emptyList(), VectorExpr.of { t -> Vector3(t, 0.0, 0.0) })
        assertEquals(Vector3(3.0, 0.0, 0.0), wind.sampleAt(Vector3(100.0, -50.0, 7.0), t = 3.0))
        assertEquals(Vector3(3.0, 0.0, 0.0), wind.sampleAt(Vector3.ZERO, t = 3.0), "position is unused - wind is spatially uniform today")
    }

    @Test
    fun `currentVelocity reflects the live evaluated value of a time-varying expression`() {
        val wind = Wind(emptyList(), VectorExpr.of { t -> Vector3(t, 0.0, 0.0) })
        assertEquals(Vector3(3.0, 0.0, 0.0), wind.currentVelocity(t = 3.0))
        assertEquals(Vector3(7.0, 0.0, 0.0), wind.currentVelocity(t = 7.0))
    }

    @Test
    fun `setVelocity replaces the expression outright, taking effect on both currentVelocity and accumulate`() {
        val store = ParticleStore()
        val groups = Groups()
        val a = store.create(position = Vector3(0.0, 0.0, 0.0))
        val b = store.create(position = Vector3(1.0, 0.0, 0.0))
        val c = store.create(position = Vector3(0.0, 1.0, 0.0))
        val wind = Wind(listOf(Triangle(a, b, c)), VectorExpr.of(Vector3(0.0, 0.0, 5.0)), density = 1.0)

        wind.setVelocity(VectorExpr.of(Vector3(0.0, 0.0, 10.0)))

        assertEquals(Vector3(0.0, 0.0, 10.0), wind.currentVelocity(t = 0.0))
        // area = 0.5, pressure magnitude = 1 * 0.5 * 10 = 5.0, split three ways - doubled from
        // the original 5.0 velocity's 2.5, proving the replacement actually drives accumulate.
        assertVectorEquals(Vector3(0.0, 0.0, 5.0 / 3.0), netForceOn(a, store, groups, wind))
    }

    @Test
    fun `setVelocity does not disturb density's independent editable field`() {
        val wind = Wind(emptyList(), VectorExpr.of(Vector3.ZERO), density = 2.5)
        wind.setVelocity(VectorExpr.of(Vector3(1.0, 0.0, 0.0)))
        assertEquals(FieldValue.Scalar(2.5), wind.editableFields()["density"])
    }

    @Test
    fun `§10_4 new requirement - currentVelocitySource is null for a native lambda, non-null after a parsed expression edit`() {
        val wind = Wind(emptyList(), VectorExpr.of { t -> Vector3(t, 0.0, 0.0) })
        assertEquals(null, wind.currentVelocitySource())

        wind.setVelocity(particlesim.expr.ExpressionParser.parseVector("[6.0 + 2.0*sin(t), 0, 0]"))
        assertEquals("[6.0 + 2.0*sin(t), 0, 0]", wind.currentVelocitySource())
    }

    @Test
    fun `an added triangle's weight scales the density for it alone, and survives removals`() {
        val store = ParticleStore()
        val groups = Groups()
        fun triangle(x: Double) = Triangle(
            store.create(position = Vector3(x, 0.0, 0.0)), store.create(position = Vector3(x + 1.0, 0.0, 0.0)), store.create(position = Vector3(x, 1.0, 0.0)),
        )
        val first = triangle(0.0)
        val second = triangle(5.0)
        val third = triangle(10.0)
        val wind = Wind(listOf(first), VectorExpr.of(Vector3(0.0, 0.0, 5.0)), density = 1.0)
        wind.addTriangles(listOf(second), weight = 0.3)
        wind.addTriangles(listOf(third), weight = 2.0)
        val full = Vector3(0.0, 0.0, 2.5 / 3.0)
        assertVectorEquals(full, netForceOn(first.a, store, groups, wind))
        assertVectorEquals(full * 0.3, netForceOn(second.a, store, groups, wind))
        assertVectorEquals(full * 2.0, netForceOn(third.a, store, groups, wind))
        // Removing the middle one leaves the others' weights with them.
        wind.removeTriangles(setOf(second))
        assertVectorEquals(Vector3.ZERO, netForceOn(second.a, store, groups, wind))
        assertVectorEquals(full * 2.0, netForceOn(third.a, store, groups, wind))
        // The editable density still scales everything.
        wind.setField("density", FieldValue.Scalar(2.0))
        assertVectorEquals(full * 4.0, netForceOn(third.a, store, groups, wind))
        assertVectorEquals(full * 2.0, netForceOn(first.a, store, groups, wind))
    }

    @Test
    fun `skin friction drags along the surface as the square of the wind along it`() {
        val store = ParticleStore()
        val groups = Groups()
        // A unit right triangle in the x-y plane (area 0.5), normal along z.
        val t = Triangle(
            store.create(position = Vector3(0.0, 0.0, 0.0)),
            store.create(position = Vector3(1.0, 0.0, 0.0)),
            store.create(position = Vector3(0.0, 1.0, 0.0)),
        )
        val v = Vector3(6.0, 0.0, 2.0) // 6 m/s along it, 2 m/s through it
        val plain = Wind(listOf(t), VectorExpr.of(v), density = 1.2)
        val rough = Wind(listOf(t), VectorExpr.of(v), density = 1.2, skinFriction = 0.1)
        val pressure = netForceOn(t.a, store, groups, plain)
        assertVectorEquals(Vector3(0.0, 0.0, 1.2 * 0.5 * 2.0 / 3), pressure)
        val friction = netForceOn(t.a, store, groups, rough) - pressure
        assertVectorEquals(Vector3(0.1 * 1.2 * 0.5 * 6.0 * 6.0 / 3, 0.0, 0.0), friction)
    }

    @Test
    fun `a height profile scales the wind at each triangle's height, and the log profile dies away at the ground`() {
        val profile = Wind.logProfile(roughness = 0.03, referenceHeight = 6.0)
        assertEquals(1.0, profile(6.0), 1e-12)
        assertEquals(0.0, profile(0.03))
        assertEquals(0.0, profile(-1.0))
        assertEquals(kotlin.math.ln(1.0 / 0.03) / kotlin.math.ln(6.0 / 0.03), profile(1.0), 1e-12)
        val store = ParticleStore()
        val groups = Groups()
        fun triangleAt(y: Double) = Triangle(
            store.create(position = Vector3(0.0, y, 0.0)), store.create(position = Vector3(1.0, y, 0.0)), store.create(position = Vector3(0.0, y, 1.0)),
        )
        // Horizontal triangles, normal along y: an upward wind pushes each by the profile at its height.
        val low = triangleAt(1.0); val high = triangleAt(6.0)
        val wind = Wind(listOf(low, high), VectorExpr.of(Vector3(0.0, 4.0, 0.0)), heightProfile = { y -> y / 6.0 })
        val atHigh = netForceOn(high.a, store, groups, wind)
        val atLow = netForceOn(low.a, store, groups, wind)
        assertEquals(atHigh.y / 6.0, atLow.y, 1e-12)
        assertVectorEquals(Vector3(0.0, 2.0, 0.0), wind.sampleAt(Vector3(0.0, 3.0, 0.0), 0.0))
    }

    @Test
    fun `gusts add a wind that varies from place to place, each triangle feeling it at its centroid`() {
        val store = ParticleStore()
        val groups = Groups()
        fun triangleAt(x: Double) = Triangle(
            store.create(position = Vector3(x, 0.0, 0.0)), store.create(position = Vector3(x + 1.0, 0.0, 0.0)), store.create(position = Vector3(x, 0.0, 1.0)),
        )
        // Horizontal triangles, normal along y: the steady wind blows along them, the gust up through
        // the one whose centroid is past x = 5 only.
        val near = triangleAt(0.0); val far = triangleAt(10.0)
        val gust = { p: Vector3, t: Double -> if (p.x > 5.0) Vector3(0.0, 3.0 * t, 0.0) else Vector3.ZERO }
        val wind = Wind(listOf(near, far), VectorExpr.of(Vector3(5.0, 0.0, 0.0)), gusts = gust)
        assertEquals(0.0, netForceOn(near.a, store, groups, wind, t = 1.0).y, 1e-12)
        // density 1, area 1/2, 3 m/s through it: 1.5 N, a third to each corner.
        assertEquals(0.5, abs(netForceOn(far.a, store, groups, wind, t = 1.0).y), 1e-12)
        assertVectorEquals(Vector3(5.0, 6.0, 0.0), wind.sampleAt(Vector3(8.0, 0.0, 0.0), 2.0))
    }
}
