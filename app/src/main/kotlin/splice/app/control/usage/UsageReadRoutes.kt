// NEW: (ledger lines 495, 519) owns startup preparation and pending-aware economics and request routes.
package splice.app.control.usage

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splice.app.control.mount.ControlGuard
import splice.app.control.mount.ControlReplies
import splice.app.control.mount.UsageReadWarmup
import splice.app.sources.mcp.McpMemory
import splice.core.util.Cancellables
import splice.core.util.DaemonLog
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.usage.USAGE_READ_PENDING_HEADER
import splice.usage.UsageHead
import splice.usage.UsageHeadLookup
import splice.usage.UsageHeads
import splice.usage.UsageReadPreparation
import splice.usage.economics.EconomicsPayloads
import splice.usage.perf.HeadAccountNames
import splice.usage.perf.NoProjectTags
import splice.usage.perf.PerfRoutes
import splice.usage.perf.RecordedAccounts
import splice.usage.perf.RequestProjects

/** Keeps cold-read preparation and the management opt-in beside the readers they govern. */
internal class UsageReadRoutes(
    private val heads: UsageHeads,
    lookup: UsageHeadLookup,
    private val io: CoroutineDispatcher,
    private val guard: ControlGuard,
    private val log: LogSink? = null,
    /** What MCP servers cost this machine now and shared (docs/specs/mcp-hub.md step 5); null answers no route. */
    private val mcp: McpMemory? = null,
    private val projects: RequestProjects = RequestProjects { NoProjectTags },
    accounts: RecordedAccounts = RecordedAccounts { HeadAccountNames { null } },
    private val performance: splice.app.control.perf.PerfMount? = null,
) {
    private val economics = EconomicsPayloads(heads, lookup = lookup)

    @Volatile
    private var warmup: UsageReadPreparation? = null

    private val preparationView = object : UsageReadPreparation {
        override fun economicsReady(head: UsageHead): Boolean = warmup?.economicsReady(head) ?: true
        override fun requestsReady(head: UsageHead, sinceMs: Long): Boolean =
            warmup?.requestsReady(head, sinceMs) ?: true
        override fun requestsPending(heads: List<UsageHead>, sinceMs: Long): Set<String> =
            warmup?.requestsPending(heads, sinceMs).orEmpty()
    }

    private val perf = PerfRoutes(
        lookup,
        preparation = preparationView,
        projects = projects,
        accounts = accounts,
    )

    /** Only a running application warms the read caches; registering routes alone does not. */
    fun prepare(app: Application) {
        val created = UsageReadWarmup(app, heads, io, log = log)
        warmup = created
        app.monitor.subscribe(ApplicationStarted) {
            created.start()
            // the first project snapshot decodes every transcript head once; build it now, not on the first read
            app.launch(io) {
                HandledFailures.recordResult(
                    Cancellables.runCatchingBestEffort { projects() },
                    "control.usage_read_routes.warm_project_tags",
                    log ?: LogSink(DaemonLog::write),
                )
            }
        }
    }

    fun register(route: Route) {
        route.get("/api/perf/turns") {
            guard.guarded(call) {
                val observations = performance
                if (observations == null) {
                    withContext(io) { perf.turns(call) }
                } else {
                    observations.work.source(call) {
                        withContext(io) {
                            if (!observations.selected(call, "rows")) perf.turns(call)
                        }
                    }
                }
            }
        }
        route.get("/api/perf/price") {
            guard.guarded(call) { withContext(io) { perf.price(call) } }
        }
        mcp?.let { memory ->
            route.get("/api/mcp/memory") {
                guard.guarded(call) { ControlReplies.respond(call, withContext(io) { memory.json() }) }
            }
        }
        route.get("/api/economics") {
            guard.guarded(call) {
                val result = withContext(io) {
                    if (call.request.headers[USAGE_READ_PENDING_HEADER] == "1") {
                        economics.economicsJson(warmup)
                    } else {
                        economics.economicsJson()
                    }
                }
                ControlReplies.respond(call, result)
            }
        }
    }
}
