package splice.usage.observability

import io.opentelemetry.sdk.trace.export.SpanExporter
import splice.core.GATEWAY_VERSION
import splice.core.perf.observation.PerfIdentity
import splice.core.perf.observation.PerfRecorder
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.observability.export.PerfExports
import splice.observability.export.TelemetryExportConfig
import splice.observability.runtime.PerfWorkPhase
import splice.storage.config.ConfigService
import splice.upstream.LifecycleScope
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.retry.InflightGate
import splice.usage.alerts.AlertStore
import splice.usage.perf.objectives.PerfAlertEngine
import splice.usage.perf.objectives.PerfObjectiveStore
import splice.usage.perf.query.PerfQuerySources
import splice.usage.sources.PerfSourceFiles
import java.util.UUID
import java.util.concurrent.TimeUnit

/** The daemon's single composition owner. Construction happens before head producers; no profile starts here. */
public fun interface PerfIdentityFactory {
    public operator fun invoke(revision: String): PerfIdentity
}

public class PerfTelemetry(
    private val config: ConfigService,
    heads: Set<String>,
    rows: PerfSourceFiles,
    alerts: AlertStore,
    private val log: LogSink,
    attribution: PerfAttribution = PerfAttribution(),
    createIdentity: PerfIdentityFactory = PerfIdentityFactory { revision ->
        PerfIdentity(UUID.randomUUID().toString(), "unknown", GATEWAY_VERSION, revision)
    },
) {
    private val io = ProcessDispatchers().io()
    private val paths = config.statePaths
    private val clock = WallClock(System::currentTimeMillis)
    private val bootConfig = config.getConfig()
    public val enabled: Boolean = bootConfig.perfCollectionEnabled
    public val identity: PerfIdentity =
        createIdentity(PerfConfigRevision.of(bootConfig.asMap()) ?: "unknown:unsupported_policy")
    private val collection = PerfCollection(paths, identity, heads, rows, enabled, clock)
    private val exportConfig = TelemetryExportConfig(bootConfig).read()
    public val exports: PerfExports = PerfExports(exportConfig, identity, collection, clock)
    private val nativeExportEnabled = exportConfig.enabled && "traces" in exportConfig.signals
    public val nativeTraceExporter: SpanExporter? = if (enabled && nativeExportEnabled) {
        exports.nativeSpans()
    } else {
        null
    }
    private val observer = collection.fanout(exports)
    public val recorder: PerfRecorder = PerfTelemetryRecorder(identity, enabled, observer, clock).recorder
    public val owners: PerfRuntimeOwners = PerfRuntimeOwners()
    public val runtime: PerfRuntimeSampling = PerfRuntimeSampling(identity, recorder, owners, enabled)
    public val configuration: PerfConfigHistory = PerfConfigHistory(paths.perfConfigurationFile)
    private val tracking = PerfConfigTracking(config, heads, identity.bootId, configuration)
    private val objectives = PerfObjectiveStore(paths.perfObjectivesFile)
    public val sources: PerfQuerySources =
        collection.sources(configuration, runtime, objectives, attribution.names)
    public val inspection: PerfInspection =
        PerfInspection(paths, identity, sources, attribution.projects, objectives)
    private val scope = LifecycleScope(io)
    private val alerting = PerfAlerting(inspection.query, inspection.objectives, alerts, log, scope)
    public val alertEngine: PerfAlertEngine = alerting.engine
    public val instrumentation: PerfInstrumentationStatus = PerfInstrumentationStatus(
        identity,
        enabled,
        PerfStatusRead {
            collection.diagnostics(configuration, observer, cleanup)
        },
    )
    private val cleanup = PerfCleanup(log)
    private val schedule = PerfTelemetrySchedule(scope, tracking, recorder, log, cleanup, ::tick)
    private val shutdown = PerfTelemetryShutdown(io, schedule, config)

    public fun gate(head: String, gate: InflightGate) { schedule.gate(head, gate) }

    public fun start() {
        if (schedule.started) return
        collection.start()
        schedule.start()
    }

    private fun tick(phase: PerfWorkPhase.Lease) {
        tracking.drain()
        configuration.persist(clock())
        if (enabled) {
            runtime.sample()
            schedule.sampleGates()
            collection.checkpointCoverage()
        }
        alerting.evaluate(clock())
        if (enabled) collection.checkpoint(phase)
    }

    public fun measured(metric: String, durationMs: Long, owner: String = "control_query") {
        schedule.measured(metric, durationMs, owner)
    }

    /** Called after heads/MCP stop. Flush while source data is still alive, then release dependent owners. The
     *  queued writes are awaited for [settleMs] in all: a hand-over gives little, because no daemon serves until it
     *  is over. */
    public suspend fun close(settleMs: Long = Long.MAX_VALUE) {
        val began = System.nanoTime()
        val settle = PerfSettle(settleMs)
        try {
            shutdown.close(
                { alerting.stopDelivery(cleanup) },
                PerfExportStop { timeoutMs ->
                    var completed = false
                    cleanup.run("export_flush") {
                        completed = exports.closeAndFlushWithin(timeoutMs)
                        if (!completed) cleanup.failed("export_flush_incomplete")
                    }
                    completed
                },
                settle,
                { phase -> closeOwners(phase, settle) },
            )
        } finally {
            cleanup.said(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began))
        }
    }

    private fun closeOwners(phase: PerfWorkPhase.Lease?, settle: PerfSettle) = cleanup.finish(
        { finalCheckpoints(phase, settle) },
        { collection.closePersistence(cleanup, settle) },
        ::closeReaders,
        ::closeAdapters,
        { cleanup.run("accumulator") { collection.close() } },
    )

    private fun finalCheckpoints(phase: PerfWorkPhase.Lease?, settle: PerfSettle) = cleanup.finish(
        { cleanup.run("configuration_drain") { tracking.drain() } },
        { cleanup.run("configuration_checkpoint") { configuration.persist(clock()) } },
        { if (phase == null) cleanup.failed("checkpoint_unsettled") },
        { cleanup.run("aggregate_checkpoint") { if (enabled) collection.checkpointFinal(phase, settle) } },
    )

    private fun closeReaders() = cleanup.finish({ cleanup.run("profiles") { inspection.stopProfiles() } })

    private fun closeAdapters() = cleanup.finish(
        { cleanup.run("delivery_client") { alerting.close() } },
        { cleanup.run("exports") { exports.close() } },
        { cleanup.run("objectives") { inspection.close() } },
        { cleanup.run("runtime") { runtime.close() } },
        { cleanup.run("tracking") { tracking.close() } },
    )
}
