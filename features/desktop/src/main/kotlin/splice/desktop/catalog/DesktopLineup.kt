// NEW: desktop-door (docs/specs/desktop-door.md, decision 3); gateway-no-heads. Which providers are in the door, read from
// splice.toml's providers at each use: a provider is in it when splice holds the credential it is called with. One that
// forwards the caller's own Claude login is in it on the Claude logins splice may use: Claude Code's own login read-only
// and/or the accounts added to it. With neither it is left out. A provider whose login is missing or has expired is left
// out until it is signed in again. Its models are
// each a selector, `claude-<provider>--<model id>`, in splice.toml's order of providers. No head is read: removing every
// `[heads.*]` block leaves the door serving the same models.
package splice.desktop.catalog

import splice.client.desktop.GatewayDiscovery
import splice.core.model.ModelCatalog
import splice.core.model.ModelTierSuffix
import splice.core.usage.QuotaFull
import splice.desktop.DoorProvider
import splice.desktop.DoorProviders
import splice.desktop.ProviderLogin
import splice.models.catalog.GatewayModelPolicy
import splice.models.catalog.ProviderCatalog

/** One model in the door: its selector, its own label, its provider and the ID the provider runs it as. */
public data class DoorModel(
    public val model: String,
    public val label: String,
    public val provider: String,
    public val upstream: String,
    /** The plan window its provider reads fully used now, if one is (V4-452): a reading, never a refusal, so the model
     *  stays in the door and a picker says it beside the name. */
    public val full: QuotaFull? = null,
    /** Whether the provider found it on its endpoint's own list rather than splice.toml declaring it. */
    public val discovered: Boolean = false,
    /** What a joined gateway's model is listed as (JoinedNames); null for a provider of this machine's. */
    public val listedAs: String? = null,
) {
    /** Whether the plain name was another provider's already, so this row is listed with `@<gateway>`. */
    public val besideAnother: Boolean get() = listedAs != null && listedAs != upstream
}

/** A provider that is not in the door, and why, in words that say what to do about it. */
public data class LeftOut(
    public val provider: String,
    public val reason: String,
    /** Whether it forwards the caller's own Claude login: it is `claude`, whose models are Claude's. */
    public val forwardsClientAuth: Boolean = false,
    /** The provider itself, holding the names it last published, so they stay its own while it is away
     *  (LineupResolver). Never routed to. */
    public val served: DoorProvider,
)

/** Providers launched only by Desktop and their models, kept out of terminal and network routes. */
public data class DesktopOnly(
    public val providers: List<DoorProvider> = emptyList(),
    public val models: List<DoorModel> = emptyList(),
)

/** The door now: the providers in it and their models, the providers left out, the table that reads an old selector as
 *  a provider's ([aliases]), and the model catalog published last ([catalog]), whose facts every list the door gives
 *  reads (DoorCatalog). */
public data class DesktopLineup(
    public val providers: List<DoorProvider>,
    public val models: List<DoorModel>,
    public val leftOut: List<LeftOut>,
    public val aliases: SelectorAliases,
    public val catalog: ProviderCatalog = ProviderCatalog(),
    private val exclusive: DesktopOnly = DesktopOnly(),
    public val modelPolicy: GatewayModelPolicy = GatewayModelPolicy(),
) {
    public val desktopOnly: List<DoorProvider> get() = exclusive.providers
    public val desktopModels: List<DoorModel> get() = exclusive.models
    private val discovery = GatewayDiscovery()
    private val resolver = LineupResolver(this)

    /** The client timeout a session on the door must outlive, the longest of its providers' walls: a turn can run on
     *  any of them (#791). Null while none has one. */
    public fun clientWallMs(): Long? = providers.mapNotNull { it.clientWallMs }.maxOrNull()

    /** The rows of a terminal session's picker (docs/specs/door-default.md, decision 4): every model of a provider
     *  called with a login splice holds, and of a provider on an API key or a local server the models splice.toml
     *  declares for it, or every model it lists when it declares none. Until Nov 18, 2026 the picker left every key
     *  provider out, to keep OpenRouter's ~310 listed models out of it, and a custom API added with its key and model
     *  could not be picked at all; a key provider's own list still stays out where splice.toml names the models to
     *  show. */
    public val picker: List<DoorModel>
        get() {
            val declared = models.filterNot { it.discovered }.mapTo(hashSetOf()) { it.provider }
            val includeDiscovered = providers.associate { provider ->
                val allow = provider.usesLogin || provider.key !in declared ||
                    provider.catalog.live().client.publishedOnly || provider.picker == true
                provider.key to allow
            }
            return models.filter { row ->
                val include = includeDiscovered[row.provider] ?: return@filter false
                include || !row.discovered
            }
        }

    /** The providers `picker = false` keeps out of `/model`, each with why. Their selectors still run when named. */
    public val hidden: List<LeftOut>
        get() = providers.filter { it.picker == false }
            .map { LeftOut(it.key, HIDDEN_BY_PICKER, it.forwardsClientAuth, served = it) }

    /** [picker] as `/model` shows it: without the [hidden] providers' rows, which the door still routes. */
    public val listed: List<DoorModel>
        get() {
            val out = hidden.mapTo(hashSetOf()) { it.provider }
            return picker.filterNot { it.provider in out }
        }

    /** The selector a session on [provider] starts on: its pinned model, or its first model when its pin is not in the
     *  door. */
    public fun pinnedOf(provider: DoorProvider): String {
        val current = provider.catalog.live()
        val pin = pinnedId(provider, current)
        val exact = pin.takeIf(String::isNotEmpty)?.let(provider.catalog::wrap)?.takeIf { findInDesktop(it) != null }
        return exact ?: if (current.client.firstModel?.pin == true || current.client.publishedOnly) {
            ""
        } else {
            (models + desktopModels).firstOrNull { it.provider == provider.key }?.model.orEmpty()
        }
    }

    /** An unresolved explicit pin does not fall back to a declared row. */
    public fun pinnedId(provider: DoorProvider, current: ModelCatalog = provider.catalog.live()): String =
        if (current.client.firstModel?.pin == true || current.client.publishedOnly) {
            current.pinnedModel
        } else {
            provider.pinnedModel ?: current.models.firstOrNull()?.id.orEmpty()
        }

    /** The provider's model for [tier], else the caller's model or pin. A live slot with no published model
     *  stays unavailable rather than running a different model. */
    public fun modelForTier(provider: DoorProvider, tier: String, fallback: String? = null): String? {
        val current = provider.catalog.live()
        val dynamic = current.client.firstModel
        val id = if (dynamic != null) current.client.tierModels[tier] else provider.tiers[tier]
        val model = id ?: if (tier in dynamic?.tiers.orEmpty()) {
            null
        } else {
            fallback ?: pinnedId(provider, current)
        }
        return model?.takeIf(String::isNotBlank)
    }

    /** The door as it stands for a caller that may use only the providers [allowed] says: those providers, their models,
     *  and the catalog rows of those models. Every provider away or not offered to this caller is left out, so
     *  its names stay its own and every list and every route read from it serves no other. */
    public fun serving(allowed: ProviderSelection): DesktopLineup {
        val serving = providers.filter { allowed(it) }
        val desktop = desktopOnly.filter { allowed(it) }
        val kept = (serving + desktop).mapTo(HashSet()) { it.key }
        return copy(
            providers = serving,
            models = models.filter { it.provider in kept },
            // Only the resolver's ownership check reads leftOut here: a provider this caller may not use, or one that is away,
            // still owns its selectors and readable names, so none of them reaches another provider's raw id.
            leftOut = leftOut + providers.filterNot { allowed(it) }.map {
                LeftOut(it.key, NOT_OFFERED_HERE, it.forwardsClientAuth, served = it)
            },
            catalog = ProviderCatalog(catalog.models.filter { it.provider in kept }),
            exclusive = DesktopOnly(desktop, desktopModels.filter { it.provider in kept }),
        )
    }

    /** The one canonical id for [upstream] on [provider]: Claude's own id for Claude models, else the readable name. */
    public fun canonicalOf(provider: DoorProvider, upstream: String): String = resolver.canonicalOf(provider, upstream)

    /** Like [find], plus bare Claude ids (`claude-opus-5-5`), for defaults, switches, and canonical id lookup. */
    public fun findAny(selector: String): Pair<DoorProvider, DoorModel>? = resolver.findAny(selector)

    /** Like [findAny], plus the providers only Claude Desktop runs: every model Desktop lists. */
    public fun findInDesktop(selector: String): Pair<DoorProvider, DoorModel>? =
        findAny(selector) ?: findDesktopOnly(selector)

    /** The one canonical id for any spelling [selector] (exact, `[1m]`, legacy prefix, readable name, or raw backend
     *  id); returns [selector] unchanged when no provider in the door or Desktop lineup serves it. */
    public fun canonicalId(selector: String): String = resolver.canonicalId(selector)

    /** The provider and model of [selector], or null when no provider in the door lists it. An old selector (a head's
     *  prefix the gateway owns, or one the person aliased), a readable name (`claude-xai--4.7`, `claude-oai--6.2-sol`),
     *  a `[1m]`-suffixed form, or a non-Claude raw backend id (`gpt-6.2-sol`, `deepseek-flash`) all find the row they
     *  stand for. Bare Claude ids stay with [DoorRouting]'s tier path so auto-mode review and `model_slots` keep their
     *  precedence. */
    public fun find(selector: String): Pair<DoorProvider, DoorModel>? = resolver.find(selector)

    /** The declared provider and model [selector] names (its prefix, or Desktop's spelling of it), whether or not that
     *  provider is signed in or lists the model now; null when it names none of splice.toml's providers. */
    public fun offReason(selector: String?): String? =
        selector?.let(::named)?.let { aliases.off[it.provider]?.text() }

    /** Why the provider [selector] names cannot answer now, in words that say what to do: it is signed out. Null for one
     *  that can, that splice.toml does not declare, or that is not this caller's to use. */
    public fun awayReason(selector: String): String? {
        val provider = named(selector)?.provider ?: return null
        val away = leftOut.firstOrNull { it.provider == provider && it.reason != NOT_OFFERED_HERE } ?: return null
        return "$provider cannot answer: ${away.reason}"
    }

    public fun named(selector: String): AliasedSelector? =
        aliases.of(selector) ?: discovery.selectorOf(selector)?.let(aliases::of)

    /** Resolves a qualified selector without claiming that its provider currently lists the model. */
    public fun namedCandidate(selector: String): Pair<DoorProvider, String>? {
        val named = named(selector) ?: return null
        val model = ModelTierSuffix.strip(named.model).takeIf(String::isNotBlank) ?: return null
        return providers.firstOrNull { it.key == named.provider }?.let { it to model }
    }

    /** The desktop-only provider and model for [selector] (e.g. `claude-antigravity--gem-4-neon`, its `[1m]` form, or
     *  raw `gemini-4-neon`), or null when none matches. Kept separate from [find] so terminal, network and team doors
     *  never route to desktop-only providers. */
    public fun findDesktopOnly(selector: String): Pair<DoorProvider, DoorModel>? = resolver.findDesktopOnly(selector)
}

/** Which of the door's providers a caller may use. */
public fun interface ProviderSelection {
    public operator fun invoke(provider: DoorProvider): Boolean
}

/** Asks each joined gateway for its model list again; false when they were asked moments ago. */
public fun interface JoinedRosters {
    public suspend fun askAgain(): Boolean
}

/** The door's providers, read from the [serving] providers at each use, and the model catalog [published] for them:
 *  built from the providers signed in at the daemon's start and again when a provider's credential changes
 *  ([publish]), never at a request. [aliases] reads an old selector as a provider's. [desktopOnly] are the providers
 *  only Claude Desktop runs (desktop-antigravity). */
public class DesktopProviders(
    private val serving: DoorProviders,
    private val desktopOnly: DoorProviders,
    private val aliases: SelectorAliases,
    private val published: PublishedCatalog,
    private val modelPolicy: GatewayModelPolicySource = GatewayModelPolicySource { GatewayModelPolicy() },
    private val poolModels: DoorPoolModels? = null,
    private val drifted: LineupDrift = LineupDrift { _, _ -> },
    private val joinedRosters: JoinedRosters = JoinedRosters { false },
) {
    /** The door after the joined gateways were asked again what they list, for a model [seen] does not serve; null when
     *  none is joined or none was asked. */
    public suspend fun afterMiss(seen: DesktopLineup): DesktopLineup? {
        val joined = seen.providers.any { it.joined } || seen.leftOut.any { it.served.joined }
        return if (joined && joinedRosters.askAgain()) lineup() else null
    }

    /** Only a caller's allowed, configured provider can say that lack of model evidence is transient. */
    public fun waiting(
        lineup: DesktopLineup,
        selector: String,
        allowed: ProviderSelection = ProviderSelection { true },
    ): Pair<DoorProvider, String>? = poolModels?.waiting(lineup, selector, allowed)

    /** The door now, with the catalog published last and the live gateway model serving policy. */
    public suspend fun lineup(): DesktopLineup {
        val before = published.baseline
        val now = read()
        drift(now.providers + now.desktopOnly, before)
        return withPublished(now)
    }

    /** The catalog published last, as `model-catalog.json` holds it (`/api/models`), read past the same check as every
     *  list the door gives: read on its own, it kept serving the catalog of before. Empty before the first
     *  [publish]. */
    public suspend fun catalog(): ProviderCatalog {
        check()
        return published.current
    }

    /** The providers signed in now and their windows checked against what the published catalog was built from, by
     *  their logins and catalogs alone, with no list built. The daemon checks on the credential recheck's beat
     *  (ModelRosters) as well as at each read: on a door nothing reads, a login that drifted, or a window splice.toml
     *  or a local runtime moved (a catalog read is what re-reads splice.toml, TopologyWindows), left Desktop's model
     *  list, which it reads only at launch, on the catalog of before until a request came in. */
    public suspend fun check() {
        val before = published.baseline
        drift(serving().filter { it.login() == ProviderLogin.Ready } + desktopOnly(), before)
    }

    /** The providers signed in right now, without running a drift check: for callers already holding the publish lock. */
    public suspend fun readSnapshot(): DesktopLineup = read()

    /** The catalog of [lineup]'s (or the current) signed-in providers, built, written and served from here on. */
    public suspend fun publish(lineup: DesktopLineup? = null) {
        published.publish(lineup ?: read(), serving.unbuilt().keys + desktopOnly.pendingKeys())
    }

    /** [lineup] paired with the catalog published last and live model policy, without re-reading providers. */
    public fun withPublished(lineup: DesktopLineup): DesktopLineup =
        lineup.copy(catalog = published.current, modelPolicy = modelPolicy())

    public fun windowsOf(lineup: DesktopLineup): Map<String, ProviderWindows> =
        (lineup.providers + lineup.desktopOnly).associate { it.key to published.windowsOf(it) }

    public fun builtFrom(): Map<String, ProviderWindows> = published.builtFrom

    private suspend fun read(): DesktopLineup {
        val providers = mutableListOf<DoorProvider>()
        val models = mutableListOf<DoorModel>()
        val leftOut = mutableListOf<LeftOut>()
        serving().forEach { provider ->
            when (val login = provider.login()) {
                is ProviderLogin.Missing -> {
                    published.resume(provider)
                    leftOut += LeftOut(provider.key, login.reason, provider.forwardsClientAuth, served = provider)
                }
                ProviderLogin.Ready -> {
                    providers += provider
                    models += modelsOf(provider)
                }
            }
        }
        val desktop = desktopOnly()
        val lineup = DesktopLineup(
            providers,
            models,
            leftOut,
            aliases,
            exclusive = DesktopOnly(desktop, desktop.flatMap(::modelsOf)),
        )
        return if (providers.any { it.joined }) JoinedNames(lineup).settled() else lineup
    }

    private fun drift(signedIn: List<DoorProvider>, before: CatalogBaseline) {
        val after = published.baseline
        if (after.version != before.version) return
        val now = signedIn.associate { it.key to published.windowsOf(it) }
        if (now != after.builtFrom) drifted(now, after.builtFrom)
    }

    private fun modelsOf(provider: DoorProvider): List<DoorModel> {
        published.resume(provider)
        val full = provider.quotaFull()
        val current = provider.catalog.live()
        val names = current.names
        return current.models.map { entry ->
            DoorModel(names.selectorFor(entry.id), entry.shownName(), provider.key, entry.id, full, entry.discovered)
        }
    }
}

/** Why a provider is left out of one caller's view of the door: it serves, but not to this caller. */
private const val NOT_OFFERED_HERE = "not offered to this caller"

private const val HIDDEN_BY_PICKER = "picker = false in splice.toml keeps it out of /model; its models run when named"
