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
import splice.app.control.perf.PerfMount
import splice.core.util.Cancellables
import splice.core.util.DaemonLog
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.mcp.sources.McpMemory
import splice.usage.USAGE_READ_PENDING_HEADER
import splice.usage.UsageHeadLookup
import splice.usage.UsageHeads
import splice.usage.economics.EconomicsPayloads
import splice.usage.perf.PerfRoutes
import splice.usage.perf.RecordedAccounts
import splice.usage.perf.RequestProjects

/** Keeps cold-read preparation and the management opt-in beside the readers they govern. */
internal class UsageReadRoutes(
    private val heads: UsageHeads,
    private val lookup: UsageHeadLookup,
    private val io: CoroutineDispatcher,
    private val guard: ControlGuard,
    private val log: LogSink? = null,
    private val mcp: McpMemory,
    private val projects: RequestProjects,
    private val accounts: RecordedAccounts,
) {
    private val economics = EconomicsPayloads(heads, lookup = lookup)

    private fun prepare(app: Application): UsageReadWarmup {
        val created = UsageReadWarmup(app, heads, io, log = log)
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
        return created
    }

    fun register(route: Route, app: Application?, performance: PerfMount) {
        val warmup = app?.let(::prepare)
        val perf = PerfRoutes(lookup, preparation = warmup, projects = projects, accounts = accounts)
        route.get("/api/perf/turns") {
            guard.guarded(call) {
                performance.work.source(call) {
                    withContext(io) {
                        if (!performance.selected(call, "rows")) perf.turns(call)
                    }
                }
            }
        }
        route.get("/api/perf/price") {
            guard.guarded(call) { withContext(io) { perf.price(call) } }
        }
        route.get("/api/mcp/memory") {
            guard.guarded(call) { ControlReplies.respond(call, withContext(io) { mcp.json() }) }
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
