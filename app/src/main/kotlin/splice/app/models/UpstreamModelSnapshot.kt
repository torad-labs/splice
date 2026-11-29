package splice.app.models

import splice.core.pool.UpstreamIdentity
import splice.core.pool.UpstreamProbeState
import splice.models.list.ListedModel

/** The model list is unknown (null) until read during this member's current checked-healthy period. */
internal data class UpstreamMemberSnapshot(val probe: UpstreamProbeState, val models: List<ListedModel>?)

/** One reconciled view of all current members, in pool order, and the model rows they currently attest to. */
internal data class UpstreamModelSnapshot(val members: List<UpstreamMemberSnapshot>) {
    /** Known healthy rows, in member then endpoint order. The first occurrence supplies the public fields.
     *  The union can be partial; an unknown member list is not a published empty list. */
    val models: List<ListedModel> by lazy { members.flatMap { it.models.orEmpty() }.distinctBy { it.id } }

    /** Exact member generations known to serve [id] in this snapshot, in pool order. */
    fun eligibleMembers(id: String): List<UpstreamIdentity> =
        members.filter { member -> member.models.orEmpty().any { it.id == id } }.map { it.probe.identity }
}
