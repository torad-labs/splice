// NEW: v0.4.0 section 10 under the fail-closed boot law. A local runtime that is up and refuses a row splice.toml
// declares (it serves less than the row's window, lists no such model, says the model cannot call tools, or says it
// cannot think where the provider sets reasoning_effort = true) is a
// boot finding, listed with every other one and offered to the fix session, where it used to fail only its own head
// (ChatArm), which the daemon then served as DEGRADED. A runtime that is down is no finding: the head boots and its
// turns fail until the runtime is up, as before. Same probe, transport and bearer as ChatArm (LocalProbeInputs).
//
// The rows asked about are each head's and the gateway's, which serves every provider with or without a head.
package splice.diagnostics.probe

import splice.core.model.ModelTierSuffix
import splice.core.topology.ProviderConfig
import splice.core.topology.ServingSelection
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import splice.core.topology.gateway.HeadFallbacks
import splice.core.util.EnvReader
import splice.topology.LocalRowFindings
import splice.upstream.local.LocalRowVerdict
import splice.upstream.local.LocalRuntimeProbe
import splice.upstream.transport.JdkLocalHttp

public class LocalRowBootFindings(
    private val env: EnvReader,
    private val inputs: LocalProbeInputs = LocalProbeInputs(),
) : LocalRowFindings {
    override fun of(topology: Topology): List<TopologyFinding> {
        val round = LocalProbeRound()
        return (ofHeads(topology) + ofGateway(topology))
            .filter { it.provider.isLocal && it.provider.models.isNotEmpty() }
            .flatMap { refusals(it, round) }
    }

    private fun ofHeads(topology: Topology): List<ServedRows> = topology.heads.mapNotNull { (key, head) ->
        topology.providers[head.provider]?.let { ServedRows(key, head, it, windowTable = "heads.$key") }
    }

    /** A pool (`[server.upstreams]`) serves what its servers publish and has no one runtime (LocalRuntimeWatch). */
    private fun ofGateway(topology: Topology): List<ServedRows> =
        HeadFallbacks(topology).routes().filterKeys { it !in topology.server.upstreams }.map { (key, route) ->
            ServedRows(key, route.selection, route.provider, gatewayWindowTable(topology, key))
        }

    /** The table that writes the context_window the gateway serves provider [key] at: the provider's own, or the head
     *  it is read from when the provider says none (HeadFallbacks). */
    private fun gatewayWindowTable(topology: Topology, key: String): String {
        val head = topology.heads.filterValues { it.provider == key && it.contextWindow != null }.keys.firstOrNull()
        val own = topology.providers.getValue(key).contextWindow != null
        return if (own || head == null) "providers.$key" else "heads.$head"
    }

    /** The served rows by the id the runtime sees (a picker suffix stripped), each with the row it came from. */
    private fun refusals(asked: ServedRows, round: LocalProbeRound): List<TopologyFinding> {
        val provider = asked.provider
        val served = asked.selection.models?.map { it.id }?.toSet()
        val rows = provider.models.filter { served == null || it.id in served }
            .groupBy { ModelTierSuffix.strip(it.id) }.mapValues { (_, same) -> same.first().id }
        val headers = inputs.headers(provider, inputs.bearer(asked.key, provider, env))
        val probe = LocalRuntimeProbe(provider.baseUrl, round.transport(headers, JdkLocalHttp(headers)))
        val runtime = probe.detect() ?: return emptyList()
        val listed = probe.models(runtime, rows.keys) ?: return emptyList()
        val declared = rows.keys.associateWith { provider.declaredWindowFor(it, asked.selection.contextWindow) }
        val thinks = provider.quirks.reasoningEffort == true
        return probe.validate(declared, listed, runtime.kind, thinks).filterNot { it.ok }.map { verdict ->
            val sentence = "the ${runtime.kind.label} runtime at this provider's base_url refuses it: ${verdict.reason}"
            TopologyFinding(pathOf(asked, rows.getValue(verdict.id), verdict), "$sentence; $FIX")
        }
    }

    /** A window the runtime refuses is fixed where it was declared: the context_window set over every row when there is
     *  one, else the row's. A model that cannot think is fixed at the provider's reasoning_effort. Any other refusal
     *  names the row. */
    private fun pathOf(asked: ServedRows, rowId: String, verdict: LocalRowVerdict): String {
        val provider = "providers.${asked.selection.provider}"
        val row = "$provider.models[$rowId]"
        return when {
            verdict.reason.contains("reasoning_effort") -> "$provider.quirks.reasoning_effort"
            !verdict.reason.contains("context_window") -> row
            (asked.selection.contextWindow ?: 0) > 0 -> "${asked.windowTable}.context_window"
            else -> "$row.context_window"
        }
    }

    /** What a head or the gateway serves of [provider]: [key] is what its credential is read under, and [windowTable]
     *  the table that writes its context_window when it has one. */
    private data class ServedRows(
        val key: String,
        val selection: ServingSelection,
        val provider: ProviderConfig,
        val windowTable: String,
    )
}

// why: one fix sentence for every runtime refusal, the words ChatArm's head refusal already used.
private const val FIX = "fix the row, or set local = false on the provider to skip this check"
