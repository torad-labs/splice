// PORT-OF: splice/app/Daemon.kt (HeadBuildInputs.resolveHeadConfig/resolveProviderConfig/
// modelOptionsCache, Daemon.providerContext) @ ed5c868 — invariants unchanged: declared data ->
// the typed inputs a provider or launch spec needs, plus the per-head resolver that turns declared
// topology into an effective one. providerContext moved out of Daemon alongside the two resolvers
// it is the sole caller of, making this class the complete "declared data + effective per-head
// config -> typed ProviderBuild" resolver its own KDoc already claimed to be.
package splice.app.provider

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import splice.auth.SignInPlanner
import splice.core.config.PROVIDER_LAYER_PREFIX
import splice.core.config.SpliceConfig
import splice.core.model.DiscoveredModel
import splice.core.model.HeadDiscoveredModels
import splice.core.model.ModelCatalog
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.ServingSelection
import splice.core.topology.Topology
import splice.core.topology.gateway.GatewayProviderRoute
import splice.core.topology.gateway.HeadFallbacks
import splice.core.turn.LiveWatchdogBudget
import splice.core.turn.WatchdogBudget
import splice.core.util.EnvReader
import splice.diagnostics.probe.LocalProbeInputs
import splice.diagnostics.probe.LocalProbeRound
import splice.diagnostics.probe.LocalRosterWindows
import splice.diagnostics.probe.LocalRowsCheck
import splice.provider.codex.CodexLegacyKnobs
import splice.provider.grok.GrokLegacyKnobs
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Declared data -> the typed inputs a provider or launch spec needs. Every member is a pure
 * function of its arguments except [providerContext], which reads per-head config and local metadata
 * before publication. Catalog reads only join already-held facts; they never ask an endpoint.
 */
internal class HeadBuildInputs(
    private val config: ConfigService,
    private val signInPlanner: SignInPlanner,
    /** 2026-09-22: what each head's endpoint serves beyond its declared rows (ModelRosters). */
    private val discovered: HeadDiscoveredModels = HeadDiscoveredModels { emptyList() },
    private val localProbe: LocalProbeInputs = LocalProbeInputs(),
) {
    val statePaths: StatePaths get() = config.statePaths

    private val localModels = LocalRosterWindows(discovered)

    /** custom-provider (cp-window): each provider's served window, read once per daemon start. */
    private val servedWindows = ServedWindows()
    private val localWindowModels = object : HeadDiscoveredModels {
        override fun forHead(key: String): List<DiscoveredModel> =
            localModels.legacyRows(key).ifEmpty { discovered.forHead(key) }
        override fun metadataForHead(key: String): List<DiscoveredModel> =
            localModels.legacyRows(key).ifEmpty { discovered.metadataForHead(key) }

        override suspend fun awaitCurrent(key: String) = discovered.awaitCurrent(key)
    }

    private fun modelSource(
        key: String,
        head: ServingSelection,
        provider: ProviderConfig,
    ): HeadDiscoveredModels = when {
        !provider.isLocal || discovered.rosterFor(key).authoritative -> discovered
        provider.discovery.enabled(provider, head) -> localModels
        else -> localWindowModels
    }

    internal fun resolveHeadConfig(
        head: HeadConfig,
        provider: ProviderConfig,
        cfg: SpliceConfig,
    ): HeadConfig = when (provider.auth.kind) {
        CHATGPT_OAUTH -> CodexLegacyKnobs().remapHead(head, cfg.port, cfg.pinnedModel)
        GROK_OAUTH -> GrokLegacyKnobs().remapHead(head, cfg.grokPort, cfg.grokModel)
        else -> head
    }

    internal fun resolveProviderConfig(provider: ProviderConfig, cfg: SpliceConfig): ProviderConfig =
        when (provider.auth.kind) {
            CHATGPT_OAUTH -> CodexLegacyKnobs().remapProvider(provider, cfg.chatgptApiBase)
            GROK_OAUTH -> GrokLegacyKnobs().remapProvider(provider, cfg.xaiApiBase)
            else -> provider
        }

    /** Pure roster -> dropdown-cache projection (the /model picker option list Claude Code caches
     *  in .claude.json — every model with its label, description, and window, so all of them appear
     *  in the picker, not just the pinned one). */
    internal fun modelOptionsCache(catalog: ModelCatalog): JsonElement = buildJsonArray {
        catalog.models.forEach { model ->
            addJsonObject {
                put("value", model.id)
                put("label", model.label.ifEmpty { model.id })
                put("description", model.description.ifEmpty { model.label.ifEmpty { model.id } })
                put("context_window", model.contextWindow)
            }
        }
    }

    /** The runtime's served rows for [key]'s head, asked the way boot asks (one sequence, [LocalProbeInputs.check]). */
    private fun askRuntime(
        key: String,
        head: ServingSelection,
        provider: ProviderConfig,
        headCfg: SpliceConfig,
        round: LocalProbeRound = LocalProbeRound(),
    ): LocalRowsCheck {
        val lists = provider.discovery.enabled(provider, head)
        val roster = discovered.rosterFor(key).takeIf { lists }
        val base = provider.catalogFor(
            head,
            headCfg.contextWindowOverride,
            roster?.models.orEmpty(),
            roster?.live.orEmpty(),
        )
        val bearer = localProbe.bearer(key, provider, EnvReader(System::getenv))
        return localProbe.check(provider, bearer, base, lists || head.listsEvery(provider), round)
    }

    /** A local runtime that answers again, or serves a model it did not at boot, moves the window of what keeps its
     *  rows under [key] (#399), a head or the gateway's provider, as [selection] serves it: the rows it serves now
     *  replace the ones held, only when they differ and only when it listed them. A runtime that is down or lists
     *  nothing keeps the window in force. The published catalog follows on its drift check (DesktopProviders.check).
     *  [round] shares replies across every head and provider pointing at the same runtime within one watch tick.
     *  Blocking network: never on a request thread. */
    internal fun refreshLocalModels(
        key: String,
        selection: ServingSelection,
        provider: ProviderConfig,
        round: LocalProbeRound = LocalProbeRound(),
    ) {
        if (!provider.isLocal || provider.baseUrl.isBlank()) return
        val found = askRuntime(key, selection, provider, config.getConfig(key), round) as? LocalRowsCheck.Checked
            ?: return
        localModels.update(key, found.models)
    }

    /** Resolve one head's build inputs against ITS OWN effective config. Heads share a single
     *  ConfigService (one JVM), so every value here must come from `getConfig(key)` — reading the
     *  global view is what made a knob tuned for one upstream govern all of them.
     *
     *  [legacyKnobsGovern] (DR-80): the legacy single-head knobs overwrite declared port/model/
     *  base/auth file ONLY for the head that is the sole one of its kind (TopologyKnobLayer.
     *  soleLegacyHeadKeys). With two-plus heads of a kind nothing was seeded, so the overwrite
     *  would hand every head the knob DEFAULTS instead of its declared TOML. */
    // `internal`, not private: DaemonPerHeadConfigTest calls this directly (via Daemon.buildInputs)
    // to pin that each head resolves against getConfig(key). No production caller outside
    // Daemon.start() (2026-07-26 review; moved out of Daemon in the 2026-08-17 decomposition).
    internal fun providerContext(
        key: String,
        head: HeadConfig,
        providerCfg: ProviderConfig,
        legacyKnobsGovern: Boolean = true,
    ): ProviderBuild = build(headInputs(key, head, providerCfg, legacyKnobsGovern))

    /** A gateway route has a provider layer but no head on which legacy port or pin knobs can act. */
    internal fun gatewayContext(key: String, route: GatewayProviderRoute, layer: String): ProviderBuild =
        build(Inputs(key, route.selection, route.provider, config.getConfig(layer), layer))

    /** The catalog [gatewayContext] gives [build]'s provider when splice.toml reads [declared], as the one derivation
     *  its boot and the window re-read (TopologyWindows) both reach; null once the file no longer declares it. */
    internal fun servedCatalog(
        build: ProviderBuild,
        declared: Topology,
        applyLocalClamp: Boolean = true,
    ): ModelCatalog? {
        val name = build.head.provider
        val route = HeadFallbacks(declared).routes()[name] ?: return null
        val layer = "$PROVIDER_LAYER_PREFIX$name"
        val inputs = Inputs(build.key, route.selection, route.provider, config.getConfig(layer), layer)
        val source = if (!applyLocalClamp && inputs.provider.isLocal) {
            HeadDiscoveredModels { emptyList() }
        } else {
            modelSource(build.key, inputs.head, inputs.provider)
        }
        return inputs.served(servedWindows, source).second
    }

    private fun headInputs(
        key: String,
        head: HeadConfig,
        providerCfg: ProviderConfig,
        legacyKnobsGovern: Boolean,
    ): Inputs {
        val cfg = config.getConfig(key)
        val declared = if (legacyKnobsGovern) resolveHeadConfig(head, providerCfg, cfg) else head
        val provider = if (legacyKnobsGovern) resolveProviderConfig(providerCfg, cfg) else providerCfg
        return Inputs(key, declared.servedOn(providerCfg), provider, cfg, key)
    }

    private data class Inputs(
        val key: String,
        val head: ServingSelection,
        val provider: ProviderConfig,
        val cfg: SpliceConfig,
        val configKey: String,
    ) {
        /** The provider with the window it serves ([windows], cp-window) and the catalog it gives over [source]'s
         *  rows: one derivation for boot ([build]) and the window re-read of the gateway's provider
         *  ([servedCatalog]). */
        fun served(windows: ServedWindows, source: HeadDiscoveredModels): Pair<ProviderConfig, ModelCatalog> {
            val served = windows.applied(head.provider, key, provider)
            return served to catalog(served, source)
        }

        fun catalog(served: ProviderConfig, source: HeadDiscoveredModels): ModelCatalog {
            val roster = source.rosterFor(key)
            return served.catalogFor(
                head,
                cfg.contextWindowOverride,
                roster.models,
                roster.live,
                publishedOnly = roster.authoritative,
            )
        }
    }

    private fun build(inputs: Inputs): ProviderBuild {
        val key = inputs.key
        val resolvedHead = inputs.head
        val resolvedProvider = inputs.provider
        val headCfg = inputs.cfg
        val configKey = inputs.configKey
        val source = modelSource(key, resolvedHead, resolvedProvider)
        val staticLocal = resolvedProvider.isLocal && !source.rosterFor(key).authoritative
        val localRows = if (staticLocal && resolvedProvider.baseUrl.isNotBlank()) {
            askRuntime(key, resolvedHead, resolvedProvider, headCfg).also { found ->
                localModels.update(key, (found as? LocalRowsCheck.Checked)?.models.orEmpty())
            }
        } else {
            null
        }
        // V4-116: arm the mid-output stall-re-anchor tier only where a continuation EXISTS. This is the one place
        // the fact lives — the watchdog is handed a budget, not a provider, so arming has to happen where the two
        // meet, and that is here.
        val built = WatchdogBudget(
            firstByteTimeout = headCfg.firstByteTimeoutMs.milliseconds,
            streamIdle = headCfg.streamIdleMs.milliseconds,
            totalCap = headCfg.upstreamTimeoutMs.milliseconds,
            stallReanchor = stallReanchorFor(resolvedProvider, headCfg),
        )
        val (served, catalog) = inputs.served(servedWindows, source)
        val selection = resolvedHead.takeIf { it.selectsFirstModel || catalog.client.publishedOnly }
        return ProviderBuild(
            key = key,
            head = selection?.resolved(pinnedModel = catalog.pinnedModel) ?: resolvedHead,
            // cp-window: the provider with its served window, so every catalog built from it later
            // (LiveRosterCatalog) keeps the window it really serves
            providerCfg = served,
            catalog = catalog,
            faultPlan = UpstreamFaultPlan(
                watchdog = built,
                liveWatchdog = LiveWatchdogBudget { liveBudget(configKey, resolvedProvider, built) },
                loginCommand = signInPlanner.signInPlan(resolvedProvider, resolvedHead, key).credentialFix,
            ),
            cfg = headCfg,
            roster = PublishedRoster(source, localRows, selection),
        )
    }

    /** [built] with the three live tiers, firstByteTimeoutMs, streamIdleMs and stallReanchorMs, read from head [key]'s own
     *  config as it stands now: a turn asks this when it starts, so a PATCH governs the next turn and no restart. The
     *  no-progress limit (upstreamTimeoutMs) stays as built: it is also the connection's read timeout, restartRequired. */
    private fun liveBudget(configKey: String?, provider: ProviderConfig, built: WatchdogBudget): WatchdogBudget {
        val now = config.getConfig(configKey)
        return built.copy(
            firstByteTimeout = now.firstByteTimeoutMs.milliseconds,
            streamIdle = now.streamIdleMs.milliseconds,
            stallReanchor = stallReanchorFor(provider, now),
        )
    }

    /** V4-162: the catalog head [key] boots with, as ONE derivation that [providerContext] and the live
     *  window re-read (TopologyWindows) both call. A window edited while the daemon runs therefore
     *  resolves through exactly the legacy knob remap and the per-head contextWindowOverride that boot
     *  applied, read from the same getConfig(key). */
    internal fun catalogFor(
        key: String,
        head: HeadConfig,
        providerCfg: ProviderConfig,
        legacyKnobsGovern: Boolean = true,
        applyLocalClamp: Boolean = true,
    ): ModelCatalog {
        val inputs = headInputs(key, head, providerCfg, legacyKnobsGovern)
        val served = servedWindows.applied(head.provider, key, inputs.provider)
        val source = if (!applyLocalClamp && served.isLocal) {
            HeadDiscoveredModels { emptyList() }
        } else {
            modelSource(key, inputs.head, served)
        }
        return inputs.catalog(served, source)
    }

    /** V4-116: is the MID-OUTPUT STALL RE-ANCHOR tier armed for THIS head?
     *
     *  Only when the upstream has been MEASURED to continue from an assistant prefill
     *  ([QuirksConfig.reanchorPrefill] — deepseek and kimi, probed 2026-09-16; muse answers the shape
     *  with a 400). The asymmetry is the whole argument: for a prefilling head an early reap is
     *  INVISIBLE, because the round is resumed from its own salvage and the client reads one
     *  continuous message, while a head with no continuation would just end the turn ~280s sooner
     *  for the same error and could only ever cost a slow-but-alive generation. So a head that
     *  cannot be resumed keeps [WatchdogBudget.streamIdle] as its floor, exactly as before this tier
     *  existed — the "hard floor for providers with prefill off" half of the row.
     *
     *  The value is read from `getConfig(key)`, never the global view: heads share one ConfigService,
     *  so a tier tuned for one upstream must not govern all of them. `0` is the documented "off"
     *  spelling and is coerced to INFINITE rather than to a zero-length tier, which would reap every
     *  mid-output round on its very first poll. */
    private fun stallReanchorFor(provider: ProviderConfig, headCfg: SpliceConfig): Duration {
        if (provider.quirks.reanchorPrefill != true) return Duration.INFINITE
        val ms = headCfg.stallReanchorMs
        return if (ms <= 0) Duration.INFINITE else ms.milliseconds
    }
}
