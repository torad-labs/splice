package splice.app.models

import splice.core.pool.UpstreamCandidates
import splice.core.pool.UpstreamIdentity
import splice.core.pool.UpstreamProbeState
import splice.models.list.ListedModel
import splice.server.pool.PoolMemberObservation
import splice.server.pool.PoolModelRow
import splice.server.pool.PoolObservation

/** The last successful list in this member's checked-healthy period; null until that period has a successful read. */
internal data class UpstreamMemberSnapshot(val probe: UpstreamProbeState, val models: List<ListedModel>?)

/** One reconciled view of all current members, in pool order, and the model rows they currently attest to. */
internal data class UpstreamModelSnapshot(val members: List<UpstreamMemberSnapshot>) {
    /** Known healthy rows, in member then endpoint order. The first occurrence supplies the public fields.
     *  The union can be partial; an unknown member list is not a published empty list. */
    val models: List<ListedModel> by lazy { members.flatMap { it.models.orEmpty() }.distinctBy { it.id } }

    /** An unready or unobserved member cannot prove that it does not serve a model. */
    val coverage: PoolModelCoverage
        get() = if (members.isNotEmpty() && members.all { it.models != null }) {
            PoolModelCoverage.COMPLETE
        } else {
            PoolModelCoverage.INCOMPLETE
        }

    /** The listener receives the snapshot, never the provider configuration, credentials or its watcher. */
    fun forServer(provider: String): PoolObservation = PoolObservation(
        provider,
        members.map { member ->
            PoolMemberObservation(member.probe, member.models?.map { PoolModelRow(it.id, it.fields) })
        },
    )

    /** Exact member generations known to serve [id] in this snapshot, in pool order. */
    fun eligibleMembers(id: String): List<UpstreamIdentity> = serving(id).map { it.probe.identity }

    /** A lease must match both the current member generation and this uninterrupted ready period. */
    fun candidates(id: String): UpstreamCandidates = UpstreamCandidates(
        buildMap {
            serving(id).forEach { member ->
                member.probe.readyEpoch?.let { put(member.probe.identity, it) }
            }
        },
    )

    /** For translated turns, absence is definitive only when every current member has a checked list. */
    fun translatedCandidates(id: String): UpstreamCandidates? =
        candidates(id).takeUnless { it.isEmpty && coverage == PoolModelCoverage.INCOMPLETE }

    private fun serving(id: String): List<UpstreamMemberSnapshot> =
        members.filter { member -> member.models.orEmpty().any { it.id == id } }
}

internal enum class PoolModelCoverage { COMPLETE, INCOMPLETE }
