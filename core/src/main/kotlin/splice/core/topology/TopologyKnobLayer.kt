// PORT-OF: splice/core/topology/Topology.kt (Topology.configOverrides,
// Topology.putLegacyProviderOverrides, DaemonConfig.putFoldOverrides) @ a941c17 — invariants
// unchanged: every knob key string, every value spelling and the LinkedHashMap insertion order that
// decides which knob wins on conflict. Only the receiver moved, from `topology.configOverrides()` to
// `TopologyKnobLayer(topology).configOverrides()`. Split out 2026-08-18 (HD-25).
//
// WHY IT IS A PASSENGER IN THE SCHEMA FILE: this is the one place :core.topology hardcodes ANOTHER
// package's vocabulary. "controlPort", "pinnedModel", "chatgptApiBase", "grokPort" and the rest are
// splice.core.config Knob key names, carried here as bare strings with no compile-time link to the
// typed keys they must match — a coupling the schema types themselves do not have, and one that a
// reader of Topology.kt has no reason to expect to find there.
//
// WHY NOT splice.core.config, where the typed Knob keys live and this coupling could be checked by
// the compiler: ConfigService already reads Topology (it takes the headOverrides layer this
// produces), so parking the projection there would make splice.core.config and splice.core.topology
// mutually dependent. Trading a package cycle for a compile-time key check is the worse deal;
// topology placement keeps the direction one-way.
package splice.core.topology

import splice.core.config.HeadOverrideLayer
import splice.core.config.Knob
import splice.core.config.PROVIDER_LAYER_PREFIX
import splice.core.topology.gateway.HeadFallbacks

/** A route override that cancels the other route's retention without pinning today's history window. */
public const val TRACE_FOLLOW_HISTORY: String = "history"

public class TopologyKnobLayer(private val topology: Topology) {
    /** The per-layer knobs ConfigService holds beside the global ones: each head's own, and each provider's under
     *  [PROVIDER_LAYER_PREFIX] (its own, apart from every head key), with what each head takes from its provider
     *  beneath its own, so a head and the gateway read one value written once on the provider. The provider's layer also
     *  holds what the heads on it agree on and it does not say (HeadFallbacks), which only the gateway reads: a head
     *  inherits the provider's own values, never a sibling head's. */
    public fun layers(): OverrideLayers = OverrideLayers(
        own = topology.heads.mapValues { (_, head) -> projected(head.overrides) } +
            HeadFallbacks(topology).providers().filterValues { it.overrides.isNotEmpty() }
                .mapKeys { (key, _) -> "$PROVIDER_LAYER_PREFIX$key" }
                .mapValues { (_, provider) -> projected(provider.overrides) },
        inherited = topology.heads.mapNotNull { (key, head) ->
            val shared = topology.providers[head.provider]?.overrides.orEmpty()
            val values = projected(shared, head.overrides)
            if (values.isEmpty()) null else key to values
        }.toMap(),
    )

    private fun projected(
        values: Map<String, String>,
        local: Map<String, String> = emptyMap(),
    ): Map<String, String> {
        val key = Knob.TRACE_RETENTION_DAYS.key
        return if (values[key] == TRACE_FOLLOW_HISTORY || local[key] == TRACE_FOLLOW_HISTORY) values - key else values
    }

    /** Republish this provider's boot projection only. A fallback belongs to the gateway, not its siblings. */
    public fun publishProvider(provider: String, target: HeadOverrideLayer) {
        val commands = topology.heads.filterValues { it.provider == provider }.keys
        val projected = layers()
        target.publish(commands + "$PROVIDER_LAYER_PREFIX$provider", projected.own, projected.inherited)
    }

    /**
     * Flat knob map from topology TOML for ConfigService's headOverrides layer.
     * Order: free-form [defaults] first, then explicit [daemon] fields (win on conflict).
     * Values are strings because ConfigService coerces by KnobKind.
     */
    public fun configOverrides(): Map<String, String> {
        val daemon = topology.daemon
        val out = LinkedHashMap(topology.defaults)
        out.remove("perf_collection_enabled")?.let { out["perfCollectionEnabled"] = it }
        out.putAll(topology.telemetry.operator.knobs())
        daemon.controlPort?.let { out["controlPort"] = it.toString() }
        daemon.showReasoning?.let { out["showReasoning"] = it }
        daemon.summary?.let { out["summary"] = it }
        daemon.effort?.let { out["effort"] = it }
        daemon.replayReasoning?.let { out["replayReasoning"] = it.toString() }
        daemon.mirrorReasoning?.let { out["mirrorReasoning"] = it.toString() }
        putLegacyProviderOverrides(out)
        return out
    }

    /** DR-80: the heads the LEGACY single-head knobs may govern — for each legacy kind, the head
     *  key ONLY when the topology declares exactly one head of that kind. The legacy knob names
     *  cannot address heads individually, so with two-plus heads the per-head TOML is the only
     *  coherent source; the resolve side gates on this same fact. */
    public fun soleLegacyHeadKeys(): Set<String> = LEGACY_KINDS.mapNotNull { soleLegacy(it)?.key }.toSet()

    /** The one head whose provider signs in with [kind], or null when there are more, or may be: a head that is off is
     *  still declared, and the one beside it must not take on a port, a model and a base address that were never its
     *  own. */
    private fun soleLegacy(kind: String): Map.Entry<String, HeadConfig>? =
        topology.heads.entries.singleOrNull { (_, head) -> topology.providers[head.provider]?.auth?.kind == kind }
            ?.takeIf { topology.offHeads.isEmpty() }

    /**
     * The management API retains the original codex/grok knob names. Seed those knobs from TOML so
     * their effective values describe the topology, then let state/env/runtime override them through
     * ConfigService's normal precedence.
     */
    private fun putLegacyProviderOverrides(out: MutableMap<String, String>) {
        // DR-80: singleOrNull, never firstOrNull — these knobs live in the SHARED layer, so
        // seeding the first of two same-kind heads handed its port/model/base to every
        // sibling at resolve time (declared-only portCollisions never fires; the collision is
        // created here). Two-plus heads: the per-head TOML governs, nothing is seeded.
        soleLegacy(AuthKind.ChatgptOAuth.wire)?.let { (_, head) ->
            val provider = topology.providers.getValue(head.provider)
            out["port"] = head.port.toString()
            // a command with no pin (claudex on its default model) seeds nothing: an empty string is no valid
            // value for the knob and was logged as ignored on every read of the config
            head.pinnedModel.takeIf { it.isNotEmpty() }?.let { out["pinnedModel"] = it }
            out["chatgptApiBase"] = provider.baseUrl
        }

        soleLegacy(AuthKind.GrokOAuth.wire)?.let { (_, head) ->
            val provider = topology.providers.getValue(head.provider)
            out["grokPort"] = head.port.toString()
            out["grokModel"] = head.pinnedModel
            out["xaiApiBase"] = provider.baseUrl
        }
    }
}

/** The auth kinds the pre-topology management API addressed by name — one head each, ever. */
private val LEGACY_KINDS = listOf(AuthKind.ChatgptOAuth.wire, AuthKind.GrokOAuth.wire)

/** The knobs held per layer: [own] by layer name, and what a head [inherited] from its provider, by head key. */
public data class OverrideLayers(
    val own: Map<String, Map<String, String>>,
    val inherited: Map<String, Map<String, String>>,
)
