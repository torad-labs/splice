// NEW: 2026-11-20 — the model catalog as the door serves it: one snapshot of what the signed-in providers publish
// (CatalogBuild), built at the daemon's start and again when a provider's credential changes (a sign-in, a sign-out, a key
// set), written to `model-catalog.json` in the state folder (CatalogFile) and served from memory to every list the door
// gives: gateway discovery, the terminal's picker, another machine's picker, `splice desktop`, `splice claude` and
// `/api/models` (DoorCatalog). No request builds it: until Nov 20, 2026 each of those built its own list from the
// providers at each call.
package splice.app.desktop.catalog

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import splice.app.provider.ServedProvider
import splice.client.models.AnthropicTiers
import splice.core.model.ModelCatalog
import splice.models.catalog.CatalogBuild
import splice.models.catalog.CatalogMetadata
import splice.models.catalog.CatalogSource
import splice.models.catalog.ProviderCatalog
import splice.provider.antigravity.ANTIGRAVITY_KEY
import splice.provider.antigravity.AntigravityModelMetadata

/** The catalog published last ([current]), kept in [file]. */
internal class PublishedCatalog(
    private val file: CatalogFile,
    private val io: CoroutineDispatcher,
) {
    private val build = CatalogBuild(DoorCatalogMetadata)
    private val lock = Mutex()
    private var saved = file.get()
    private var publishedIds = saved.publishedIds()
    private val bound = mutableMapOf<String, ModelCatalog>()

    /** Bind each provider's names before its first routable row, even if sign-in precedes republication. */
    @Synchronized
    fun resume(provider: ServedProvider) {
        val catalog = provider.catalog
        val previous = bound[provider.key]
        if (previous === catalog) return
        publishedIds[provider.key]?.let { ids ->
            catalog.resumeSelectors(ids, saved.selectors[provider.key].orEmpty())
        }
        bound[provider.key] = catalog
    }

    /** The catalog published last; empty before the first [publish]. */
    @Volatile
    var current: ProviderCatalog = ProviderCatalog()
        private set

    /** The providers [current] was built from: those signed in when it was published. A door that reads other
     *  providers signed in now has drifted from it (DesktopProviders.lineup). */
    @Volatile
    var builtFrom: Set<String> = emptySet()
        private set

    /** The catalog of the providers signed in to [lineup], each provider's models in splice.toml's order, written and
     *  then served. Two publications never interleave, so the file and what is served are the same catalog. */
    suspend fun publish(lineup: DesktopLineup, pendingProviders: Set<String> = emptySet()) = lock.withLock {
        val providers = lineup.providers + lineup.desktopOnly
        providers.forEach(::resume)
        val signedIn = providers.map { provider ->
            CatalogSource(provider.key, provider.catalog.live(), provider.effortVocabulary, provider.reasoningEffort)
        }
        val catalog = build.of(signedIn)
        val active = catalog.models.groupBy({ it.provider }, { it.id })
        val selectors = signedIn.associate { source ->
            source.provider to source.catalog.names.overridesFor(active[source.provider].orEmpty().toSet())
        }.filterValues { it.isNotEmpty() }
        val present = providers.mapTo(hashSetOf()) { it.key }
        val missing = (lineup.leftOut.mapTo(hashSetOf()) { it.provider } + pendingProviders) - present
        val next = snapshot(catalog, selectors, missing)
        withContext(io) { file.keep(next) }
        // Built-from first: a read between the two writes serves the catalog before once more, where the other order
        // reads this publication as a drift and publishes again.
        builtFrom = present
        current = catalog
    }

    /** Only a missing login keeps its last IDs in reserve. Removing the provider releases them. */
    @Synchronized
    private fun snapshot(
        catalog: ProviderCatalog,
        selectors: Map<String, Map<String, String>>,
        missing: Set<String>,
    ): SavedCatalog {
        val held = publishedIds.filterKeys { it in missing }
        val exceptions = saved.selectors.filterKeys { it in missing }
        saved = SavedCatalog(catalog.models, selectors + exceptions, held)
        publishedIds = saved.publishedIds()
        bound.keys.retainAll(publishedIds.keys - missing)
        return saved
    }
}

internal object DoorCatalogMetadata : CatalogMetadata {
    private val tiers = AnthropicTiers()

    override fun nativeEffort(id: String): Boolean = tiers.modelOf(id) != null

    override fun description(provider: String, contextWindow: Long, levels: List<String>): String =
        if (provider.equals(ANTIGRAVITY_KEY, ignoreCase = true)) {
            AntigravityModelMetadata.description(contextWindow, levels)
        } else {
            ""
        }
}
