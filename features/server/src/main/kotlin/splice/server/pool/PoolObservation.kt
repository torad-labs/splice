package splice.server.pool

import kotlinx.serialization.json.JsonObject
import splice.core.pool.UpstreamCandidates
import splice.core.pool.UpstreamProbeState

/** Published rows and exact member probe state at one captured point, in current pool order. */
public data class PoolObservation(val provider: String, val members: List<PoolMemberObservation>) {
    private val ready get() = members.filter { it.probe.ready }

    /** An empty known list is authoritative; no model evidence at all is not. */
    internal val known: Boolean get() = ready.any { it.models != null }
    internal val partial: Boolean get() = ready.any { it.models == null }
    internal val rows: List<PoolModelRow> get() = ready.flatMap { it.models.orEmpty() }.distinctBy { it.id }

    /** Both the member and its uninterrupted ready period must match when the pool takes a place. */
    internal fun eligible(model: String): UpstreamCandidates = UpstreamCandidates(
        buildMap {
            members.forEach { member ->
                val epoch = member.probe.readyEpoch
                if (epoch != null && member.models.orEmpty().any { it.id == model }) put(member.probe.identity, epoch)
            }
        },
    )
}

/** A health-only fallback isn't the same as an authoritative pool whose model evidence is still unknown. */
internal data class PoolReadinessEvidence(val snapshot: PoolObservation, val modelAware: Boolean)

/** Null means unknown, not an upstream answer with no models. */
public data class PoolMemberObservation(val probe: UpstreamProbeState, val models: List<PoolModelRow>?)

/** The accepted ID and the original public fields the upstream listed for it. */
public data class PoolModelRow(val id: String, val fields: JsonObject)
