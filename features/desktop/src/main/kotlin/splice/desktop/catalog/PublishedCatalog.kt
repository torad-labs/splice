// NEW: 2026-11-20 — the model catalog as the door serves it: one snapshot of what the signed-in providers publish
// (CatalogBuild), built at the daemon's start and again when a provider's credential changes (a sign-in, a sign-out, a key
// set) or what it was built from drifts (a login, a context window: LineupDrift), written to `model-catalog.json` in the
// state folder (CatalogFile) and served from memory to every list the door
// gives: gateway discovery, the terminal's picker, another machine's picker, `splice desktop`, `splice claude` and
// `/api/models` (DoorCatalog). No request builds it: until Nov 20, 2026 each of those built its own list from the
// providers at each call.
package splice.desktop.catalog

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import splice.client.models.AnthropicTiers
import splice.core.model.CatalogWindows
import splice.core.model.ModelCatalog
import splice.desktop.DoorProvider
import splice.models.catalog.CatalogBuild
import splice.models.catalog.CatalogMetadata
import splice.models.catalog.CatalogSource
import splice.models.catalog.ProviderCatalog
import splice.provider.antigravity.ANTIGRAVITY_KEY
import splice.provider.antigravity.AntigravityModelMetadata
import java.util.concurrent.atomic.AtomicReference

/** Told when what the catalog would be built from now is not what the published one was built from: a login that went
 *  missing or came back with no credential file changing (a refresh token refused, a pool's account dropped), or a
 *  context window that moved with no list asked again (an edit to splice.toml, a window a local runtime starts
 *  serving), which no roster recheck sees, so nothing republished and every list kept serving the catalog of before.
 *  [now] and [builtFrom] hold each provider signed in, by its key, with its windows. */
public fun interface LineupDrift {
    public operator fun invoke(now: Map<String, ProviderWindows>, builtFrom: Map<String, ProviderWindows>)
}

/** The windows one provider's catalog gives the published one (ModelServeWindows reads no others): each row's window
 *  and serve ceiling by its id, the window-only ids, the prefix rules, the head's window and the default. Read as
 *  values, so a catalog built again for a price, a label or a bound name reads the same, and one whose window moved
 *  does not. */
public data class ProviderWindows(
    public val rows: List<Triple<String, Long, Long?>>,
    public val windows: CatalogWindows,
    public val default: Long,
)

/** Monotonic snapshot of what the last publication was built from: readers capture it before reading providers and
 *  ignore the comparison if [version] moved while they read, so a stale read across a completed publication never
 *  triggers an extra identical republish. */
public data class CatalogBaseline(
    public val version: Long = 0L,
    public val builtFrom: Map<String, ProviderWindows> = emptyMap(),
)

/** The catalog published last ([current]), kept in [file]. */
public class PublishedCatalog(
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
    public fun resume(provider: DoorProvider) {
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
    public var current: ProviderCatalog = ProviderCatalog()
        private set

    private val baselineRef = AtomicReference(CatalogBaseline())

    /** Monotonic snapshot of what the last publication was built from, updated atomically before any build work. */
    public val baseline: CatalogBaseline get() = baselineRef.get()

    /** What the last publication was built from: each provider signed in when it began, by its key, with the windows
     *  its catalog had then ([windowsOf]), kept before any of its work can fail. A door that reads other providers
     *  signed in now, or other windows, has drifted from it (DesktopProviders). A publication that failed keeps them
     *  too, so the same providers ask for no other until they change: the same build fails the same way, and one that
     *  left the providers of before here was asked for again at every read. */
    public val builtFrom: Map<String, ProviderWindows> get() = baselineRef.get().builtFrom

    /** The windows [provider]'s catalog gives a publication now. */
    public fun windowsOf(provider: DoorProvider): ProviderWindows {
        val live = provider.catalog.live()
        return ProviderWindows(
            live.models.map { Triple(it.id, it.contextWindow, it.maxContextWindow) },
            live.windows.copy(liveWindows = null),
            live.defaultContextWindow,
        )
    }

    /** The catalog of the providers signed in to [lineup], each provider's models in splice.toml's order, written and
     *  then served. Two publications never interleave, so the file and what is served are the same catalog. */
    public suspend fun publish(
        lineup: DesktopLineup,
        pendingProviders: Set<String> = emptySet(),
    ): Unit = lock.withLock {
        val providers = lineup.providers + lineup.desktopOnly
        val present = providers.mapTo(hashSetOf()) { it.key }
        // Kept first: a read while this publication runs serves the catalog before once more, where a read that
        // compared it with the providers and windows of before took this publication for a drift and asked for
        // another. Advancing the baseline version alongside builtFrom lets a read that began before this publication
        // detect that its snapshot is stale instead of scheduling an extra identical republish.
        val nextBuiltFrom = providers.associate { it.key to windowsOf(it) }
        baselineRef.updateAndGet { CatalogBaseline(it.version + 1L, nextBuiltFrom) }
        providers.forEach(::resume)
        val signedIn = providers.map { provider ->
            CatalogSource(provider.key, provider.catalog.live(), provider.effortVocabulary, provider.reasoningEffort)
        }
        val catalog = build.of(signedIn)
        val active = catalog.models.groupBy({ it.provider }, { it.id })
        val selectors = signedIn.associate { source ->
            source.provider to source.catalog.names.overridesFor(active[source.provider].orEmpty().toSet())
        }.filterValues { it.isNotEmpty() }
        val missing = (lineup.leftOut.mapTo(hashSetOf()) { it.provider } + pendingProviders) - present
        val next = snapshot(catalog, selectors, missing)
        withContext(io) { file.keep(next) }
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
