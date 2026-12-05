package particlesim.physics

import particlesim.core.Groups
import particlesim.core.ParticleStore
import particlesim.core.Vector3

/**
 * Linear drag toward air whose velocity varies from place to place (§5.2): each member of
 * [group] feels `-coefficient (v - air(p, t))`, so a light particle ends up moving with the air
 * wherever it is. [Drag] with an `air` velocity is the same with one air velocity everywhere;
 * this takes a field - e.g. [particlesim.examples.Snowfall]'s wind, which slackens in the lee
 * of a house or a fence, so snow blown along the ground stops there and drifts.
 *
 * [air] must be a pure function of position and time (§11): it's called from every chunk at
 * once. `coefficient` (N·s/m) is live-editable (§10.4). Strided across chunks.
 */
class FieldDrag(
    private val group: String,
    private var coefficient: Double,
    private val air: (Vector3, Double) -> Vector3,
    override val name: String? = null,
) : Force, EditableFields {
    override fun editableFields(): Map<String, FieldValue> = mapOf("coefficient" to FieldValue.Scalar(coefficient))

    override fun setField(field: String, value: FieldValue): Boolean {
        if (field != "coefficient" || value !is FieldValue.Scalar) return false
        coefficient = value.value
        return true
    }

    override fun accumulate(
        store: ParticleStore, groups: Groups, t: Double,
        chunk: ChunkAccumulator, chunkIndex: Int, chunkCount: Int,
    ) {
        if (!groups.isEnabled(group)) return
        val members = groups.membersOf(group).toList()
        var i = chunkIndex
        while (i < members.size) {
            val id = members[i]
            if (store.isAsleep(id)) { i += chunkCount; continue } // §12.7: frozen, no force
            val relative = store.velocity(id) - air(store.position(id), t)
            chunk.add(store.slotOf(id), relative * -coefficient)
            i += chunkCount
        }
    }
}
