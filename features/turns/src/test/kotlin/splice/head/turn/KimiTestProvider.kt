// What the turn-preparation tests share: a provider on the passthrough dialect, where every system layer is a visible
// block, and the preparation a turn's request came to.
package splice.head.turn

import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.ClientModelPolicy
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.WatchdogBudget
import splice.dialect.anthropic.PassthroughProvider
import splice.dialect.anthropic.PassthroughQuirks
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import kotlin.time.Duration.Companion.seconds

/** The one model [kimiTestProvider] serves; a request names it behind `claude-kimi--`. */
internal const val KIMI_MODEL = "kimi-k2"

/** A fresh provider of [KIMI_MODEL], whose Claude tiers map to [tiers]. */
internal fun kimiTestProvider(tiers: Map<String, String> = emptyMap()) = PassthroughProvider(
    ProviderTuning(
        name = ProviderName(key = "kimi", label = "kimix"),
        catalog = ModelCatalog(
            discoveryPrefix = "claude-kimi--",
            models = listOf(ModelEntry(KIMI_MODEL, "Kimi", contextWindow = 200_000)),
            defaultContextWindow = 200_000,
            client = ClientModelPolicy(tierModels = tiers),
        ),
        pinnedModel = KIMI_MODEL,
        auth = KimiTestAuth(),
        locations = ProviderLocations(baseUrl = "http://127.0.0.1"),
        watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
    ),
    PassthroughQuirks(providerTag = "test-passthrough"),
)

private class KimiTestAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("token", "account")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "test")
}

/** Every fixture body is within the cap, so a refusal is the failure, named with the cap that refused it. */
internal fun Materialized<Preparation>.prepared(): Preparation = when (this) {
    is Materialized.Done -> value
    is Materialized.TooLarge -> error("the fixture body cannot exceed the cap, refused at $limit bytes")
}
