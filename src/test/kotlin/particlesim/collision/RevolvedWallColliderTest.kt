package particlesim.collision

import particlesim.core.Vector3
import particlesim.core.VectorExpr
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** [RevolvedWallCollider]: a wall of revolution that holds spheres inside it, open at its ends. */
class RevolvedWallColliderTest {
    // A cylinder of radius 1 from y = 0 to 1, narrowing in a cone to radius 0.25 at y = 2.
    private val wall = RevolvedWallCollider(VectorExpr.of(Vector3(5.0, 0.0, 0.0)), listOf(1.0 to 0.0, 1.0 to 1.0, 0.25 to 2.0), thickness = 0.2)

    @Test
    fun `its radius follows the profile, and is undefined past the ends`() {
        assertEquals(1.0, wall.radiusAt(0.5)!!, 1e-12)
        assertEquals(0.625, wall.radiusAt(1.5)!!, 1e-12)
        assertNull(wall.radiusAt(-0.1))
        assertNull(wall.radiusAt(2.1))
    }

    @Test
    fun `a sphere touching the cylinder from inside is pushed toward the axis`() {
        val c = assertNotNull(wall.contact(Vector3(5.0 + 0.95, 0.5, 0.0), 0.1))
        assertEquals(0.05, c.penetration, 1e-9)
        assertEquals(-1.0, c.normal.x, 1e-9)
        assertEquals(0.0, c.normal.y, 1e-9)
        // Clear of the wall: nothing.
        assertNull(wall.contact(Vector3(5.0, 0.5, 0.5), 0.1))
    }

    @Test
    fun `on the cone the push is along the cone's inward normal`() {
        // The cone at y = 1.5 has radius 0.625; its wall leans in at slope 0.75 per unit height.
        val c = assertNotNull(wall.contact(Vector3(5.0, 1.5, 0.6), 0.1))
        val n = Vector3(0.0, -0.375, -0.5).normalized() // pointing in and down, off the overhanging cone
        assertEquals(n.y, c.normal.y, 1e-9)
        assertEquals(n.z, c.normal.z, 1e-9)
        assertEquals(0.1 - (0.625 - 0.6) * 0.8, c.penetration, 1e-9)
    }

    @Test
    fun `the ends are open, and a sphere just through the wall is pushed back in but one well outside is left alone`() {
        assertNull(wall.contact(Vector3(5.0, 2.2, 0.0), 0.1), "above the top")
        assertNull(wall.contact(Vector3(5.0, -0.2, 0.0), 0.1), "below the bottom")
        val through = assertNotNull(wall.contact(Vector3(5.0 + 1.05, 0.5, 0.0), 0.1))
        assertEquals(-1.0, through.normal.x, 1e-9)
        assertEquals(0.15, through.penetration, 1e-9)
        assertNull(wall.contact(Vector3(5.0 + 1.5, 0.5, 0.0), 0.1), "outside the vessel")
    }
}
