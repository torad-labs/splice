// NEW: v0.4.0 FEATURES.md §10 — the doctor rows for local providers — the runtime's own answers
// (kind, version, listed models, context) against what the gateway and each HEAD on the provider
// advertise (the context_window override applied, picker suffixes stripped — the same rows boot validates),
// labelled "local" and never dressed as subscription or quota state. The probe carries the
// provider's headers and bearer, like a turn. The live probe (one tiny streamed request with one
// tool) runs only when the operator asks with --live.
package splice.diagnostics.doctor

import splice.core.config.PROVIDER_LAYER_PREFIX
import splice.core.model.UpstreamWindows
import splice.core.topology.ProviderConfig
import splice.core.topology.ServingSelection
import splice.core.topology.Topology
import splice.core.topology.gateway.HeadFallbacks
import splice.core.util.EnvReader
import splice.topology.TopologyStatePaths
import splice.upstream.local.LocalLiveProbe
import splice.upstream.local.LocalModel
import splice.upstream.local.LocalRowVerdict
import splice.upstream.local.LocalRuntime
import splice.upstream.local.LocalRuntimeKind
import splice.upstream.local.LocalRuntimeProbe
import splice.upstream.local.ServedWindowProbe

private const val FIX_START = "start it (Ollama / LM Studio / vLLM), then re-run"
private const val FIX_TOOLS = "a model without tool calls cannot drive Claude Code's tools"

/** The context_window override the daemon applies at boot (runtime config / env layer) to one config layer, a head's
 *  key or a provider's under PROVIDER_LAYER_PREFIX, so doctor validates the SAME effective rows: HeadBuildInputs reads
 *  it through ConfigService.getConfig(layer). */
internal fun interface HeadWindowOverride {
    operator fun invoke(topology: Topology, layer: String): Long?
}

/** The SAME ConfigService the daemon builds (Daemon.kt): the global [defaults]/[daemon] layer AND the
 *  per-head [heads.<key>.overrides] layer, so a window override tuned for one head reaches doctor
 *  exactly as it reaches boot. */
internal class ConfigHeadWindowOverride(private val env: EnvReader) : HeadWindowOverride {
    override fun invoke(topology: Topology, layer: String): Long? =
        TopologyStatePaths(env).settings(topology).getConfig(layer).contextWindowOverride
}

internal class DoctorLocalRuntime(
    private val transport: LocalRuntimeTransport,
    private val env: EnvReader = EnvReader(System::getenv),
    private val override: HeadWindowOverride = ConfigHeadWindowOverride(env),
) {

    internal fun localChecks(topology: Topology, live: Boolean): List<DoctorCheck> =
        topology.providers.filterValues { it.isLocal }.flatMap { (key, provider) ->
            checks(key, provider, effectiveRows(topology, key), live)
        }

    /** custom-provider (cp-window): each provider's `served_window`, read as the daemon reads it at start: the
     *  window it serves, or what happened and that the declared window is in force. */
    internal fun servedWindowChecks(topology: Topology): List<DoctorCheck> =
        topology.providers.mapNotNull { (key, provider) ->
            val served = provider.servedWindow ?: return@mapNotNull null
            val name = "window:$key"
            when (val read = ServedWindowProbe(transport.http(key, provider, env)).read(served)) {
                is ServedWindowProbe.Read.Window -> DoctorCheck(
                    name,
                    CheckStatus.OK,
                    "providers.$key.served_window: ${served.url} serves ${read.tokens} tokens",
                )
                is ServedWindowProbe.Read.Failed -> DoctorCheck(
                    name,
                    CheckStatus.WARN,
                    read.said(key, provider),
                    "make ${served.url} answer with the window at ${served.field}, or remove served_window",
                )
            }
        }

    /** Every head on the provider contributes its effective rows, and so does the gateway, which serves the provider
     *  with or without a head: the TOML window under the daemon's own override, exactly as boot builds the catalog;
     *  the widest window per id is checked. */
    private fun effectiveRows(topology: Topology, key: String): Map<String, Long?> {
        val ofHeads = topology.heads.filterValues { it.provider == key }.flatMap { (headKey, head) ->
            rows(topology.providers.getValue(key), head, override(topology, headKey))
        }
        return (ofHeads + gatewayRows(topology, key))
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, windows) -> windows.filterNotNull().maxOrNull() }
    }

    /** None for a pool, which serves what its servers publish and has no one runtime (LocalRuntimeWatch), or for a
     *  provider whose model settings the gateway refuses: it serves no row then, and the daemon section says why. */
    private fun gatewayRows(topology: Topology, key: String): List<Pair<String, Long?>> {
        val route = HeadFallbacks(topology).routes().getValue(key)
        val refused = route.provider.catalogRefusal(route.selection) != null
        if (refused || key in topology.server.upstreams) return emptyList()
        return rows(route.provider, route.selection, override(topology, "$PROVIDER_LAYER_PREFIX$key"))
    }

    private fun rows(provider: ProviderConfig, served: ServingSelection, setWindow: Long?): List<Pair<String, Long?>> {
        val catalog = provider.catalogFor(served, setWindow)
        return UpstreamWindows(catalog).byId().map { (id, window) ->
            id to window.takeIf { provider.declaredWindowFor(id, catalog.windows.headWindow) != null }
        }
    }

    private fun checks(
        key: String,
        provider: ProviderConfig,
        rows: Map<String, Long?>,
        live: Boolean,
    ): List<DoctorCheck> {
        val name = "local:$key"
        val probe = LocalRuntimeProbe(provider.baseUrl, transport.http(key, provider, env))
        val runtime = probe.detect()
            ?: return listOf(
                DoctorCheck(name, CheckStatus.INFO, "no runtime answering at ${provider.baseUrl}", FIX_START),
            )
        // The live probe runs only for rows the runtime LISTS, by the listed id (LM Studio answers a request for an
        // unknown id with whichever model is loaded — a green live row for a refused id would lie),
        // and BEFORE the verdicts: its one request loads the model, and a loaded model is the only
        // one whose served window the runtime reports, so the verdicts read the exact number.
        // V4-103: the kind is bound to a NAME here rather than reached through `runtime.kind` at each
        // use. These three types cross the :upstream -> :app boundary as members of
        // LocalRuntimeProbe's public API, and a boundary consumed only by INFERENCE is invisible both
        // to public-surface --ratchet (which measures names in another module's main sources) and to
        // a reader asking who depends on this surface. Naming them is the same code with the boundary
        // stated, which is the fix the ratchet asks for — not a baseline bump.
        val kind: LocalRuntimeKind = runtime.kind
        val inferred = rows.filterValues { it == null }.keys
        val listed = probe.models(runtime, null, inferred)
            ?: return listOf(
                DoctorCheck(
                    name,
                    CheckStatus.WARN,
                    "${kind.label} answers at ${provider.baseUrl} but its model list does not",
                    FIX_START,
                ),
            )
        val probes = if (live) liveChecks(name, probe, rows.keys, listed) else emptyList()
        // The probe loaded the model: read the list again so the verdicts see the window the runtime
        // actually allocated, not the pre-load snapshot (review 2026-09-14).
        val current = if (probes.isEmpty()) listed else probe.models(runtime, null, inferred) ?: listed
        // The type is bound on the SEAM, not on the mapped result: `map` yields DoctorChecks, and
        // annotating that as List<LocalRowVerdict> was a compile error I hit and read. Binding the
        // boundary type where it actually crosses is the same evidence with the types honest.
        val thinks = provider.quirks.reasoningEffort == true
        val verdicts: List<LocalRowVerdict> = probe.validate(rows, current, kind, thinks)
        val checks = verdicts.map { v ->
            val fix = if (rows[v.id] == null) {
                "check the runtime's model and context window; the configured model is not listed"
            } else {
                "fix [[providers.$key.models]] (or the context_window of the provider or a head on " +
                    "it) to a model the runtime lists, at or under its context"
            }
            DoctorCheck("$name/${v.id}", if (v.ok) CheckStatus.OK else CheckStatus.FAIL, v.reason, fix.takeIf { !v.ok })
        }
        val unsaid = if (thinks) unsaidThinking(name, rows.keys, current) else emptyList()
        return listOf(summary(name, provider, runtime, current)) + checks + unsaid + probes
    }

    /** A provider set to make its rows think, on a runtime that does not say whether a listed row's model can (LM
     *  Studio before 0.4, vLLM): no refusal, since nothing says no, but doctor says the setting goes unchecked. */
    private fun unsaidThinking(name: String, ids: Set<String>, listed: List<LocalModel>): List<DoctorCheck> =
        ids.filter { id -> listing(id, listed)?.let { it.reasoning == null } == true }.map { id ->
            DoctorCheck(
                "$name/$id/thinking",
                CheckStatus.INFO,
                "the runtime does not say whether $id can think, so reasoning_effort = true goes unchecked",
            )
        }

    /** What the runtime lists [id] as: Ollama lists `qwen3:latest` and serves it as `qwen3` too. */
    private fun listing(id: String, listed: List<LocalModel>): LocalModel? =
        listed.firstOrNull { it.id == id } ?: listed.firstOrNull { it.id == "$id:latest" }

    private fun summary(
        name: String,
        provider: ProviderConfig,
        runtime: LocalRuntime,
        listed: List<LocalModel>,
    ): DoctorCheck {
        val version = runtime.version?.let { " $it" }.orEmpty()
        val models = listed.joinToString { m -> m.id + (m.contextLength?.let { " (ctx $it)" } ?: "") }
        val detail = "${runtime.kind.label}$version at ${provider.baseUrl} lists ${listed.size} model(s): $models"
        return DoctorCheck(name, CheckStatus.OK, detail)
    }

    private fun liveChecks(
        name: String,
        probe: LocalRuntimeProbe,
        ids: Set<String>,
        listed: List<LocalModel>,
    ): List<DoctorCheck> = ids.mapNotNull { id ->
        listing(id, listed)?.let { liveCheck("$name/$id/live", probe, it.id) }
    }

    private fun liveCheck(name: String, probe: LocalRuntimeProbe, model: String): DoctorCheck {
        val result: LocalLiveProbe = probe.live(model)
        val status = if (result.streams && result.toolCalls) CheckStatus.OK else CheckStatus.WARN
        return DoctorCheck(name, status, result.detail, FIX_TOOLS.takeIf { !result.toolCalls })
    }
}
