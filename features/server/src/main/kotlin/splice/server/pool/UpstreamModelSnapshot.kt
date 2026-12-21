package splice.server.pool

import splice.core.pool.PoolModelCoverage
import splice.core.pool.UpstreamCandidates
import splice.core.pool.UpstreamIdentity
import splice.core.pool.UpstreamProbeState
import splice.models.list.ListedModel

/** The last successful list in this member's checked-healthy period; null until that period has a successful read. */
public data class UpstreamMemberSnapshot(public val probe: UpstreamProbeState, public val models: List<ListedModel>?)

/** One reconciled view of all current members, in pool order, and the model rows they currently attest to. */
public data class UpstreamModelSnapshot(public val members: List<UpstreamMemberSnapshot>) {
    /** Known healthy rows, in member then endpoint order. The first occurrence supplies the public fields.
     *  The union can be partial; an unknown member list is not a published empty list. */
    public val models: List<ListedModel> by lazy { members.flatMap { it.models.orEmpty() }.distinctBy { it.id } }

    /** An unready or unobserved member cannot prove that it does not serve a model. */
    public val coverage: PoolModelCoverage
        get() = if (members.isNotEmpty() && members.all { it.models != null }) {
            PoolModelCoverage.COMPLETE
        } else {
            PoolModelCoverage.INCOMPLETE
        }

    /** The listener receives the snapshot, never the provider configuration, credentials or its watcher. */
    public fun forServer(provider: String): PoolObservation = PoolObservation(
        provider,
        members.map { member ->
            PoolMemberObservation(member.probe, member.models?.map { PoolModelRow(it.id) })
        },
    )

    /** Exact member generations known to serve [id] in this snapshot, in pool order. */
    public fun eligibleMembers(id: String): List<UpstreamIdentity> = serving(id).map { it.probe.identity }

    /** A lease must match both the current member generation and this uninterrupted ready period. */
    public fun candidates(id: String): UpstreamCandidates = UpstreamCandidates(
        buildMap {
            serving(id).forEach { member ->
                member.probe.readyEpoch?.let { put(member.probe.identity, it) }
            }
        },
    )

    /** For translated turns, absence is definitive only when every current member has a checked list. */
    public fun translatedCandidates(id: String): UpstreamCandidates? =
        candidates(id).takeUnless { it.isEmpty && coverage == PoolModelCoverage.INCOMPLETE }

    private fun serving(id: String): List<UpstreamMemberSnapshot> =
        members.filter { member -> member.models.orEmpty().any { it.id == id } }
}
