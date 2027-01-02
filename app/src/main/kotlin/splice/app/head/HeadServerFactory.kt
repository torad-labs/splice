// PORT-OF: splice/app/Daemon.kt (assembleHead's HeadServer + HeadDeps construction) @ ed5c868 —
// invariants unchanged: upstream, inferenceToken, forwardClientAuth, the per-head InflightGate,
// ShadowClassifier and the shared RequestMaterializationGate. `val key = ctx.key` is kept so
// kt-head-scoped-config-must-be-keyed still covers this head-scoped function.
package splice.app.head

import splice.app.AdoptedServing
import splice.app.ConsoleEventPublisher
import splice.app.HeadSentCredentials
import splice.app.head.route.RouteResources
import splice.app.head.route.RouteScope
import splice.app.provider.ProviderBuild
import splice.core.budget.NoHeadBudget
import splice.core.config.Knob
import splice.core.config.KnobSource
import splice.core.config.SettingPlace
import splice.core.prompt.SystemPromptFileRead
import splice.core.prompt.SystemPromptLayers
import splice.core.server.ServedTurnBoard
import splice.core.session.NoHeadEvents
import splice.core.util.LogSink
import splice.core.version.ClientVersionTracker
import splice.head.HeadDeps
import splice.head.HeadModels
import splice.head.HeadServer
import splice.head.OtherHeads
import splice.head.ProviderRuntime
import splice.head.admission.LeftOutFields
import splice.head.admission.RequestMaterializationGate
import splice.head.compact.CompactionRecordings
import splice.head.compact.CompactionTail
import splice.head.compact.SessionProjectLookup
import splice.head.observe.NoTurnObservers
import splice.head.observe.TurnObservers
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.TurnKey
import splice.upstream.Provider
import splice.usage.budgets.BudgetPlans
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

internal class HeadServerFactory(
    private val config: ConfigService,
    private val mgmtKey: MgmtKey,
    private val log: LogSink,
    private val compactionTail: CompactionTail = CompactionTail(),
    private val clientVersions: ClientVersionTracker = ClientVersionTracker(),
    /** What every head's system-prompt layers resolve from (V4-160, see [HeadPromptInputs]). */
    private val prompts: HeadPromptInputs = HeadPromptInputs(),
    /** V4-134: the daemon's ONE console publisher, which every head reports through. Null only for
     *  a factory built outside the daemon (tests); Daemon passes ControlPlane's, because a
     *  head built without it would serve turns the console never hears of. */
    private val console: ConsoleEventPublisher? = null,
    performance: splice.usage.observability.PerfTelemetry? = null,
    private val turnObservers: TurnObservers = NoTurnObservers,
    private val policyResolver: splice.core.turn.ToolSurfacePolicyResolver? = null,
    private val modePolicies: splice.modeshost.ModePolicyResolver? = null,
    private val lifecycleSource: splice.core.turn.TurnLifecycleSource? = null,
    private val credentialAccountNames: HeadDeps.CredentialAccountNames = HeadDeps.CredentialAccountNames { null },
    private val sentCredentials: HeadSentCredentials = HeadSentCredentials { _, _, _ -> },
    private val capabilities: HeadCapabilities = HeadCapabilities(),
    private val adopted: AdoptedServing = AdoptedServing(),
    private val others: HeadOthers = HeadOthers { OtherHeads { null } },
    private val models: HeadModelLists = HeadModelLists { _, _ -> HeadModels { null } },
) {
    /** What splice ships beside Claude Code's prompt for a head that sets none. */
    private val shippedPrompts = ShippedStandingPrompts()

    private val resources = RouteResources(config, log, console, prompts, performance)
    private val voices = HeadVoiceFacts()

    /** Server mode (F5): the one board every head tells how a turn the server listener relayed went, and the listener
     *  waits on. */
    internal val served: ServedTurnBoard = ServedTurnBoard()

    /** What each provider's turns ran without, by provider and not by route: a head and the gateway on one provider
     *  write one record, which GET /api/gateway, the console and `splice doctor` read. */
    private val leftOut = ConcurrentHashMap<String, LeftOutFields>()

    // v0.4.0: what a launched session holds, derived from the management key (see [TurnKey]).
    private val turnKey = TurnKey(mgmtKey)

    // Process-shared, so it is read off the GLOBAL layer (no head key) — and read at every admission, like the two
    // per-head knobs below: an operator who widens the budget for one big request is obeyed by the next one.
    private val requestMaterializationGate = RequestMaterializationGate(
        { config.getConfig().materializationHeapBytes },
        heap = splice.upstream.memory.JvmHeap.budget,
    )

    internal fun headServerFor(
        ctx: ProviderBuild,
        provider: Provider,
        stores: HeadStores,
        forwardClientAuth: Boolean,
        compactionRecordings: CompactionRecordings,
    ): HeadServer = HeadServer(
        provider = provider,
        listenPort = ctx.listener.port,
        others = others.forHead(ctx.key),
        inherited = adopted.head(ctx.key),
        voiceFacts = voices.of(ctx.head.provider, ctx.providerCfg),
        forwarded = ctx.providerCfg.forwarded,
        deps = depsFor(ctx, stores, compactionRecordings, RouteScope(ctx.key, forwardClientAuth)),
        models = models.forHead(ctx.head.provider, provider.catalog),
    )

    /** gateway-no-heads: the provider's runtime for the gateway, over [stores] (the provider's books), built from the
     *  same deps a head's is. [scope] says which config layer it reads. It takes the console's registries for its key
     *  (live turns and inflight gate) over a head of the same key: the gateway carries the key's turns now. */
    internal fun runtimeFor(
        ctx: ProviderBuild,
        provider: Provider,
        stores: HeadStores,
        compactionRecordings: CompactionRecordings,
        scope: RouteScope,
    ): ProviderRuntime = ProviderRuntime(
        provider,
        depsFor(ctx, stores, compactionRecordings, scope),
        voices.of(ctx.head.provider, ctx.providerCfg),
        ctx.providerCfg.forwarded,
    )

    /** What a route over a provider's books runs on, whoever stands in front of it. [scope] decides what a head and
     *  the gateway differ in: the config layer it reads, and whose login it runs on. */
    private fun depsFor(
        ctx: ProviderBuild,
        stores: HeadStores,
        compactionRecordings: CompactionRecordings,
        scope: RouteScope,
    ): HeadDeps {
        val key = ctx.key
        val cfg = ctx.cfg
        return HeadDeps(
            // read per request, so a key replaced while the head runs is the only one it accepts from then on, and
            // the keys that replacement retired are still refused as splice's on a head that forwards the caller's
            tokens = HeadDeps.HeadTokens(
                turnKey = { turnKey.get() },
                managementKey = { mgmtKey.get() },
                retiredKey = mgmtKey.retired::holds,
            ),
            // NO DEFAULTS on these two bundles (V4-105 items 1 and 2): the NULLABILITY is the
            // feature — a head may legitimately run without economics or quota, and the tests
            // that decline them say so through ONE testFixtures builder — but a DEFAULT let a
            // caller that simply forgot get the same head as one that chose.
            stores = resources.headStores(ctx, stores, compactionRecordings, scope),
            quotaBundle = HeadDeps.HeadQuota(
                quota = stores.quota,
                accountPool = stores.accounts.pool,
                accountQuotas = stores.accounts.quotas,
                // V4-133 review: this head's ledger, priced from its own catalog, from the
                // publisher's one enforcement over the daemon's budget store. Pinned by
                // BudgetWiringPinTest: without it the console's budgets are stored and ignored.
                budget = console?.budgets
                    ?.forHead(key, ctx.catalog, BudgetPlans { stores.telemetry.economics.plans(it) })
                    ?: NoHeadBudget,
                credentialAccountNames = HeadCredentialNames(key, credentialAccountNames, sentCredentials),
                sessionFallbacks = stores.accounts.fallbacks,
            ),
            seams = seams(key, ctx.head.provider),
            policy = HeadDeps.HeadPolicy(
                // Per HEAD, resolved once here: its own [heads.KEY] layer plus the V4-124
                // project layers for this head. This constructor is where a missing
                // system_prompt_file or a relative project root becomes a load-time config
                // error rather than a prompt that silently never rides.
                systemPrompt = SystemPromptLayers(
                    head = ctx.head.systemPromptFor(
                        key,
                        prompts.configDir,
                        shippedPrompts.forProvider(ctx.providerCfg),
                        readFile = SystemPromptFileRead { Files.readString(it) },
                    ),
                    projects = prompts.projects,
                    headKey = key,
                    readFile = SystemPromptFileRead { Files.readString(it) },
                    strip = ctx.head.systemPromptStripFor(
                        key,
                        prompts.configDir,
                        readFile = SystemPromptFileRead { Files.readString(it) },
                    ),
                    daemonStrip = prompts.daemonStrip,
                ),
                forwardClientAuth = scope.forwardClientAuth,
                mirrorReasoning = cfg.mirrorReasoning,
                progressLine = { config.getConfig(scope.configKey).progressLine },
                unknownFieldsOff = { unknownFieldsOff(ctx, scope) },
                // These are re-read per head at EVERY request or heartbeat, the way the inflight ceiling is: these knobs belong to
                // the operator, who may widen one for a big or slow request mid-session without a restart.
                maxRequestBytes = { config.getConfig(scope.configKey).maxRequestBytes },
                requestReadTimeoutMs = { config.getConfig(scope.configKey).requestReadTimeoutMs },
            ),
            traffic = resources.traffic(ctx, stores, scope),
            log = log,
        )
    }

    /** Where [scope]'s route has `leaveOutUnknownFields` off, null while it is on. A gateway value taken from the heads
     *  on the provider (HeadFallbacks) reads as the provider's: the provider's own table is what overrules it. */
    private fun unknownFieldsOff(ctx: ProviderBuild, scope: RouteScope): SettingPlace? {
        val now = config.getConfig(scope.configKey)
        if (now.leaveOutUnknownFields) return null
        return SettingPlace(
            when (now.source(Knob.LEAVE_OUT_UNKNOWN_FIELDS)) {
                KnobSource.HEAD -> "heads.${scope.configKey}.overrides"
                KnobSource.PROVIDER -> "providers.${ctx.head.provider}.overrides"
                KnobSource.RUNTIME, KnobSource.ENV, KnobSource.FILE, KnobSource.TOML, KnobSource.DEFAULT -> null
            },
        )
    }

    /** The head's shared and per-head seams. Its own function since V4-134 added the console reporter,
     *  which took [headServerFor] past detekt's method-length ceiling. */
    private fun seams(key: String, provider: String): HeadDeps.HeadSeams {
        val modeHead = key.removePrefix(splice.core.config.PROVIDER_LAYER_PREFIX)
        return HeadDeps.HeadSeams(
            requestMaterializationGate = requestMaterializationGate,
            clientVersions = clientVersions,
            session = HeadDeps.SessionSeams(
                sessionProject = SessionProjectLookup { prompts.sessionProject.projectFor(it) },
                slotInstructions = console?.slots,
                compactionTail = compactionTail,
                harness = capabilities.forHead(key, log),
                policyResolver = modePolicies?.forHead(modeHead) ?: policyResolver,
                lifecycleSource = lifecycleSource,
                modeHead = modeHead,
            ),
            reports = HeadDeps.HeadReports(
                events = console?.forHead(key) ?: NoHeadEvents,
                served = served,
                observers = turnObservers,
                leftOut = leftOut.computeIfAbsent(provider) { LeftOutFields() },
            ),
        )
    }
}
