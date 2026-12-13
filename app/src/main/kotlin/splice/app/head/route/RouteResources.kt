package splice.app.head.route

import splice.app.ConsoleEventPublisher
import splice.app.auth.claude.AddedClaudeLogins
import splice.app.head.HeadPromptInputs
import splice.app.head.HeadStores
import splice.app.head.UpstreamFactory
import splice.app.provider.ProviderBuild
import splice.app.sources.CompactStatsSource
import splice.core.config.ConfigService
import splice.core.util.LogSink
import splice.head.HeadDeps
import splice.head.TurnsHead
import splice.head.compact.ShadowClassifier
import splice.head.compaction.CompactionRecordings
import splice.head.turn.LiveTurns
import splice.head.wire.WireTap
import splice.upstream.retry.GateObservation
import splice.upstream.retry.InflightGate
import splice.upstream.retry.ObservedInflightGate

/** What a route over a provider's books differs in from another: [configKey] is the config layer it reads, a head's own
 *  `[heads.<key>.overrides]` for a head and the provider's own layer for the gateway; and
 *  [forwardClientAuth] is
 *  whether it forwards its caller's own login rather than running on one splice holds. */
internal data class RouteScope(val configKey: String, val forwardClientAuth: Boolean)

/** One set of per-route resources, registered with the control plane only for the route owning this key. */
internal class RouteResources(
    private val config: ConfigService,
    private val log: LogSink,
    private val console: ConsoleEventPublisher?,
    private val prompts: HeadPromptInputs,
) {
    private val upstreamFactory = UpstreamFactory()
    internal var performance: splice.app.observability.PerfTelemetry? = null
        set(value) {
            field = value
            upstreamFactory.performance = value
        }

    /** The head's traffic: its watchdog, its upstream, its inflight gate and its live turns. Its own function since
     *  failure-handling slice 2 gave the head the facts its lines name, which took [splice.app.head.HeadServerFactory.headServerFor] past detekt's
     *  method-length ceiling. */
    fun traffic(ctx: ProviderBuild, stores: HeadStores, scope: RouteScope): HeadDeps.HeadTraffic =
        HeadDeps.HeadTraffic(
            watchdog = ctx.faultPlan.liveWatchdog,
            upstream = upstreamFactory.upstreamFor(ctx, ctx.cfg, log, stores, prompts.configDir),
            // Re-read per head on EVERY admission (still hot-resizable): the ceiling belongs to
            // the upstream ACCOUNT, not the gateway. One shared value meant a workflow fan-out
            // admitted 100 concurrent streams into a single account, 429'd, and armed the shared
            // cooldown — measured 67% turn failure at inflight=100 vs 0.3% at <=14 (perf jsonl,
            // 2026-07-24). Per-head lets a slow upstream sit low while a fast one stays high.
            gate = gateFor(ctx.key, scope),
            liveTurns = liveTurnsFor(ctx.key),
            // Fix 3 (Oct 27): a turn waits for this head's list to follow the credential it is sent with (ModelRosters).
            models = HeadDeps.CurrentModels { ctx.roster.discovered.awaitCurrent(ctx.key) },
            // a turn through the door runs on the Claude accounts added to splice, never on the person's own login
            held = AddedClaudeLogins(),
        )

    /** The head's stores. Its own function since V4-216 added the compaction recordings, which took
     *  [splice.app.head.HeadServerFactory.headServerFor] past detekt's method-length ceiling. */
    fun headStores(
        ctx: ProviderBuild,
        stores: HeadStores,
        compactionRecordings: CompactionRecordings,
        scope: RouteScope,
    ): HeadDeps.HeadStores = HeadDeps.HeadStores(
        usageStore = stores.usageStore,
        perfStats = stores.telemetry.perfStats,
        economicsStore = stores.telemetry.economics,
        compaction = HeadDeps.HeadCompaction(
            compactStats = stores.telemetry.compactStats,
            compactionRecordings = compactionRecordings,
        ),
        shadow = ShadowClassifier(log = log),
        clientWindows = stores.clientWindows,
        captures = HeadDeps.HeadCaptures(
            // V4-173: the tap exists only for a head whose operator named a count, read
            // off THIS head's cfg (keyed, never the global view) so one head's opt-in keeps
            // every other head's bodies unkept. V4-239: registered, or its old one taken out, in the
            // console's registry, which GET /api/heads/{head}/wire reads.
            wireTap = ctx.cfg.wireTap.takeIf { it > 0 }?.let { WireTap(it) }
                .also { tap -> console?.wires?.put(scope.configKey, tap) },
            trace = stores.trace?.also { trace ->
                if (trace.head != ctx.key) {
                    val compact = CompactStatsSource(stores.telemetry.compactStats)
                    val owner = TurnsHead(trace.head, compact, ctx.catalog, trace.recording)
                    console?.providerTraces?.put(trace.head, owner)
                }
            },
            // reply-stream: the console's one hub, which this head's turns tap and the live route reads.
            replies = console?.replies,
        ).let { captures -> performance?.let { captures.copy(observations = it.recorder) } ?: captures },
    )

    /** V4-319: this head's live turns, registered in the console's registry as the head is built, the
     *  way its wire tap is, so the console's live-turn routes read and stop this head's own turns. */
    private fun liveTurnsFor(key: String): LiveTurns =
        LiveTurns().also { live -> console?.liveTurns?.put(key, live) }

    private fun gateFor(key: String, scope: RouteScope): InflightGate {
        val telemetry = performance
        val gate = if (telemetry == null) {
            InflightGate(
                { config.getConfig(scope.configKey).maxInflight },
                { config.getConfig(scope.configKey).maxQueued },
            )
        } else {
            ObservedInflightGate.create(
                { config.getConfig(scope.configKey).maxInflight },
                { config.getConfig(scope.configKey).maxQueued },
                GateObservation(telemetry.recorder, key),
            )
        }
        telemetry?.gate(key, gate)
        return gate
    }
}
