package particlesim.debug

import particlesim.core.Vector3
import particlesim.examples.BracedFrame
import particlesim.examples.BracedFrame.Part
import particlesim.render.Color
import particlesim.render.ConnectionStyle
import particlesim.render.Light
import particlesim.render.SurfaceRenderer
import particlesim.surface.Surface
import particlesim.surface.Triangle

/** Drawing a [BracedFrame] - the demolition and earthquake scenes' building. */
internal object BracedFrameDrawing {
    val STEEL = Color(0.45, 0.47, 0.5)
    val CONCRETE = Color(0.72, 0.7, 0.66)
    val GROUND_COLOR = Color(0.42, 0.38, 0.3)
    val SKY = Color(0.6, 0.74, 0.9)
    private val COLUMN_STYLE = ConnectionStyles.paintedSteel("columns", STEEL, radius = 0.2)
    private val BEAM_STYLE = ConnectionStyles.paintedSteel("beams", STEEL, radius = 0.15, joints = false)
    private val BRACE_STYLE = ConnectionStyles.paintedSteel("braces", STEEL, radius = 0.08, joints = false)
    val LIGHTS = listOf(
        Light.Ambient(color = Color(0.85, 0.9, 1.0), intensity = 0.6, name = "sky light"),
        Light.Directional(position = Vector3(40.0, 80.0, 50.0), color = Color(1.0, 0.97, 0.92), intensity = 1.1, name = "sun"),
    )

    /** Each member as its pair of node ids, in member order. */
    fun members(frame: BracedFrame): List<Pair<Int, Int>> = frame.members.map { it.a to it.b }

    /** Columns thickest, beams, then braces thinnest. */
    fun styles(frame: BracedFrame): Map<Pair<Int, Int>, ConnectionStyle> {
        val members = members(frame)
        return members.indices.associate { i ->
            members[i] to when (frame.parts[i]) {
                Part.COLUMN -> COLUMN_STYLE
                Part.BEAM -> BEAM_STYLE
                Part.FLOOR_BRACE, Part.WALL_BRACE -> BRACE_STYLE
            }
        }
    }

    /** Each level's floor drawn as a concrete slab between its nodes, so it moves with the frame:
     * two triangles a bay, each wound both ways so it shows from below too. Only drawn - the
     * floor's weight and stiffness are the nodes' masses and the floor members. */
    fun slabs(frame: BracedFrame): List<SurfaceRenderer> = (1..BracedFrame.STOREYS).map { level ->
        val triangles = ArrayList<Triangle>()
        for (ix in 0 until BracedFrame.BAYS_X) for (iz in 0 until BracedFrame.BAYS_Z) {
            val a = frame.node(ix, iz, level); val b = frame.node(ix + 1, iz, level)
            val c = frame.node(ix + 1, iz + 1, level); val d = frame.node(ix, iz + 1, level)
            triangles += listOf(Triangle(a, b, c), Triangle(a, c, d), Triangle(a, c, b), Triangle(a, d, c))
        }
        craneMesh(Surface(triangles, name = "floor $level"), CONCRETE, 0.95)
    }
}
