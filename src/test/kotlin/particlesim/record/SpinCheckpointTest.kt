package particlesim.record

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.ScalarExpr
import particlesim.core.Vector3
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A checkpoint (§9.5) carries each particle's spin (§12.5) - its angular velocity and
 * orientation - through real files, bit for bit, and an unturned particle stays unturned. */
class SpinCheckpointTest {
    @Test
    fun `spin and orientation round-trip through a checkpoint`() {
        val store = ParticleStore(); val groups = Groups()
        val spinning = store.create(position = Vector3(1.0, 2.0, 3.0), radius = ScalarExpr.of(0.1)).also { groups.add("g", it) }
        val still = store.create(radius = ScalarExpr.of(0.1)).also { groups.add("g", it) }
        store.setAngularVelocity(spinning, Vector3(0.1, -2.5, 7.0))
        store.setOrientation(spinning, doubleArrayOf(0.5, -0.5, 0.5, 0.5))
        val dir = File.createTempFile("spin-checkpoint", "").also { it.delete(); it.mkdirs(); it.deleteOnExit() }
        val base = File(dir, "checkpoint-0001")
        CheckpointWriter.write(captureCheckpoint(store, groups, listOf("g"), emptyList(), emptySet(), 0.0, 0), base)
        val restored = ParticleStore(); val restoredGroups = Groups()
        applyCheckpoint(restored, restoredGroups, emptyMap(), CheckpointReader.read(base))
        assertEquals(Vector3(0.1, -2.5, 7.0), restored.angularVelocity(spinning))
        assertTrue(doubleArrayOf(0.5, -0.5, 0.5, 0.5).contentEquals(restored.orientation(spinning)))
        assertEquals(Vector3.ZERO, restored.angularVelocity(still))
        assertTrue(doubleArrayOf(1.0, 0.0, 0.0, 0.0).contentEquals(restored.orientation(still)))
    }
}
