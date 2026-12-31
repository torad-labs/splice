// NEW: gateway-no-heads. The persisted key each provider's books are kept under, decided in one place so the stores
// that write under it and the daemon-start sweep that keeps it agree. A legacy head keeps the key it has always had; a
// provider the gateway serves keeps its books under its own name, which is the same key as a head of that name when
// that head serves that provider (the canonical `[heads.grok] provider = "grok"`), so the two are one identity and share
// their books. Only a head that carries a provider's name and serves ANOTHER provider owns that name's files, and the
// provider's books move off it: two identities never share a file by sharing a name.
//
// Moved from :app to core (usage-gateway-turns, Nov 30, 2026) because the readers need it as much as the writers: the
// usage, perf and economics readers listed only head keys, so every turn the gateway served on a provider whose books
// key no head holds was written and never read. `splice perf`, which reads the files with no daemon, lives in
// features/usage and could not reach :app.
package splice.core.topology.gateway

import splice.core.config.Knob
import splice.core.config.PROVIDER_LAYER_PREFIX
import splice.core.topology.AuthKind
import splice.core.topology.Topology

public class BooksKeys(private val topology: Topology) {
    /** The key the gateway keeps provider [provider]'s books under. */
    public fun forProvider(provider: String): String =
        if (headNamedLikeServingAnother(provider)) "$PROVIDER_LAYER_PREFIX$provider" else provider

    /** Keep an established split store even after a purge or the removal of its listener or policy.
     *  A same-key listener still shares accounting, never a different trace policy. */
    public fun traceForProvider(provider: String, retained: Set<String> = emptySet()): String {
        val direct = "$PROVIDER_LAYER_PREFIX$provider"
        if (direct in retained) return direct
        val listener = topology.heads[provider] ?: return forProvider(provider)
        val route = topology.providers.getValue(provider)
        val split = listener.provider != provider ||
            tracePolicyKeys.any { it in route.overrides || it in listener.overrides }
        return if (split) direct else provider
    }

    /** Both the accounting key's original days and a live provider's separate days have an owner. */
    public fun traceKeys(): Set<String> =
        topology.heads.keys + all() + topology.providers.keys.map { "$PROVIDER_LAYER_PREFIX$it" }

    /** Every key a reader of turns lists: [all], and each head on the caller's own Claude login. The gateway never
     *  carries that login, so such a head takes its turns on its own port and they are booked under its own key. */
    public fun read(): Set<String> =
        all() + topology.heads.filterValues { topology.providers[it.provider]?.auth?.kind == AuthKind.Client.wire }.keys

    /** Every key the gateway keeps books under, one per provider. A start that sweeps the kept files of heads no longer
     *  in splice.toml (HeadKeptFiles.ofRemovedHeads) must be told these too, or it deletes a headless provider's kept
     *  state as the state of a head that is gone. */
    public fun all(): Set<String> = topology.providers.keys.map(::forProvider).toSet()

    /** The provider whose books are kept under [key], or null when no provider's are: the way back from [forProvider],
     *  for an act that names a provider by the key the gateway serves it under (control-acts-by-provider). */
    public fun providerOf(key: String): String? = topology.providers.keys.firstOrNull { forProvider(it) == key }

    /** Each catalog key backed by a dynamic pool, mapped to the pool's provider key. */
    public fun poolCatalogKeys(): Map<String, String> = buildMap {
        val dynamic = topology.server.upstreams.keys
        dynamic.forEach { provider -> put(forProvider(provider), provider) }
        topology.heads.forEach { (head, config) ->
            if (config.provider in dynamic) put(head, config.provider)
        }
    }

    /** A head that is off still owns the files it wrote. */
    private fun headNamedLikeServingAnother(provider: String): Boolean {
        val served = topology.heads[provider]?.provider ?: topology.switchedOff("heads.$provider")?.runsOn
        return served != null && served != provider
    }
}

internal val tracePolicyKeys = setOf(Knob.TRACE.key, Knob.TRACE_RETENTION_DAYS.key, Knob.TRACE_MAX_BODY_CHARS.key)
