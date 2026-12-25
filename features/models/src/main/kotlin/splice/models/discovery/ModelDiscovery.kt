// NEW: 2026-09-22 — the daemon's half of model discovery: ask a head's provider what it serves and
// hand its catalog the models that can run a turn.
//
// The operator wanted splice to probe the head endpoint for available models instead of having them
// hardcoded in the toml file. The question is the one `splice models` already asks
// (ModelsProbe, same URL, same credential, same parser), so there is one probe and two readers of
// its answer: the verb REPORTS it against splice.toml, and this TURNS IT INTO ROWS. What the rows
// mean next to the declared ones is the catalog's decision (ProviderConfig.catalogFor), not this
// file's: here is only "what the endpoint says it serves, minus what it says cannot serve a turn".
//
// LOCAL DISCOVERY IS OPT-IN. Some llama-server builds list the .gguf path, not an ID the operator
// wants to pick. A runtime with useful IDs can publish its list explicitly, without changing local
// probing or the provider's reasoning behavior.
//
// BLOCKING. One HTTP GET per call, bounded by ModelsHttp's timeout; the daemon runs these off every
// request path, before any head starts.
package splice.models.discovery

import splice.core.model.DiscoveredModel
import splice.core.topology.ProviderConfig
import splice.core.util.EnvReader
import splice.models.list.AskRound
import splice.models.list.ModelCredentialSource
import splice.models.list.ModelsProbe
import splice.models.list.ProbedProvider
import splice.models.list.RosterMiss
import splice.models.list.UpstreamModel
import splice.models.list.UpstreamRoster

/** What asking one head's provider for its models yielded. */
public sealed class Discovery {
    /** The endpoint at [url] answered; [models] are those it does not itself rule out. May be empty.
     *  [ruledOut] counts the rest: rows the endpoint says cannot run a turn (hidden, no text, no tools). */
    public data class Found(
        val url: String,
        val models: List<DiscoveredModel>,
        val ruledOut: Int = 0,
        val metadata: List<DiscoveredModel> = models,
        val cacheKey: String? = null,
    ) : Discovery()

    /** No list this time: [reason], in the operator's terms. [url] is where it was asked, or null
     *  when it was not asked at all. [miss] says what can bring the list: only an endpoint that did
     *  not answer ([RosterMiss.ENDPOINT]) is worth asking again before the next refresh. */
    public data class Unavailable(val url: String?, val reason: String, val miss: RosterMiss) : Discovery()
}

public class ModelDiscovery(credentials: ModelCredentialSource) {

    private val probe = ModelsProbe(credentials = credentials)

    /** Ask the endpoint behind [provider] as head [key] would authenticate to it, as one ask of [round]: a request
     *  another key of the round sent already is answered by its exchange, and read here as this key's own. */
    public fun discover(
        key: String,
        provider: ProviderConfig,
        env: EnvReader,
        round: AskRound = AskRound(),
    ): Discovery {
        // Hosted pickers can exclude every row without disabling runtime facts such as Codex service tiers.
        if (provider.isLocal && !provider.discovery.enabled(provider)) {
            return Discovery.Unavailable(null, LOCAL_NOT_ASKED, RosterMiss.NOT_ASKED)
        }
        if (provider.baseUrl.isBlank() && provider.modelsUrl.isNullOrBlank()) {
            return Discovery.Unavailable(null, NO_STATIC_BASE_URL, RosterMiss.NOT_ASKED)
        }
        return answer(probe.probe(key, provider, env, round))
    }

    /** The one-way key [discover] files [key]'s list under, so an offline start reads the single kept list shared by
     *  every key that asks one endpoint as one account; none for a provider that is not asked. */
    public fun cacheKeys(key: String, provider: ProviderConfig, env: EnvReader): List<String> {
        if (provider.isLocal && !provider.discovery.enabled(provider)) return emptyList()
        if (provider.baseUrl.isBlank() && provider.modelsUrl.isNullOrBlank()) return emptyList()
        return listOf(probe.cacheKey(key, provider, env))
    }

    /** What one probe's answer means for a catalog — the whole decision, apart from the socket. */
    internal fun answer(probed: ProbedProvider): Discovery = when (val roster = probed.roster) {
        is UpstreamRoster.Published -> roster.models.mapNotNull(DiscoveryFacts::usable).let { usable ->
            Discovery.Found(
                probed.url,
                usable,
                ruledOut = roster.models.size - usable.size,
                metadata = roster.models.filter { it.id.isNotBlank() }.map(DiscoveryFacts::metadata),
                cacheKey = probed.cacheKey,
            )
        }
        is UpstreamRoster.Unpublished -> Discovery.Unavailable(probed.url, roster.reason, roster.miss)
        is UpstreamRoster.Unreadable -> Discovery.Unavailable(probed.url, roster.detail, roster.miss)
    }
}

internal object DiscoveryFacts {
    fun usable(model: UpstreamModel): DiscoveredModel? =
        model.takeIf { it.unusable == null && it.id.isNotBlank() }
            ?.let(::metadata)

    fun metadata(model: UpstreamModel): DiscoveredModel = model.let {
        DiscoveredModel(
            it.id,
            it.label,
            it.window.context,
            it.aliases,
            it.rates,
            it.window.maxContext,
            it.runtimeMetadata,
        )
    }
}

private const val LOCAL_NOT_ASKED =
    "a local runtime lists the file it loaded, not a model to pick; its declared rows are the picker"

private const val NO_STATIC_BASE_URL =
    "provider has no static base_url; its declared rows are the picker"
