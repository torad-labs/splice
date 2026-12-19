// NEW: LAYOUT-01 — the usage capability's routes: quota, perf, economics, budgets, alerts and the
// statusline (features/usage).
package splice.app.control.usage

import io.ktor.server.application.Application
import io.ktor.server.request.receiveText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.withContext
import splice.accounts.claude.ClaudeLoginPlacesSource
import splice.app.ConsoleWiring
import splice.app.control.ConsolePorts
import splice.app.control.ManagedHead
import splice.app.control.UsageHeadAdapter
import splice.app.control.api.HeadResolver
import splice.app.control.mount.ControlGuard
import splice.app.control.mount.ControlReplies
import splice.app.sources.mcp.McpAttached
import splice.app.sources.mcp.McpHolders
import splice.app.sources.mcp.McpMemory
import splice.app.sources.mcp.McpSignatures
import splice.control.mcp.APP_MCP_SLICE
import splice.core.config.Knob
import splice.core.util.LogSink
import splice.core.version.ClientVersionTracker
import splice.storage.config.ConfigService
import splice.storage.retired.RetiredHeads
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.memory.JvmHeap
import splice.usage.alerts.AlertRoutes
import splice.usage.alerts.AlertSource
import splice.usage.alerts.WebhookClient
import splice.usage.budgets.BudgetRoutes
import splice.usage.budgets.BudgetSource
import splice.usage.perf.HeadAccountNames
import splice.usage.perf.NoProjectTags
import splice.usage.perf.PerfPayloads
import splice.usage.perf.RecordedAccounts
import splice.usage.perf.RequestProjects
import splice.usage.quota.UsagePayloads

// why: the perf rows /api/perf returns when the request names no ?tail — the recent end the console's
// table renders first, never the whole ledger.
private const val DEFAULT_PERF_TAIL = 200

internal class UsageMount(
    heads: Map<String, ManagedHead>,
    resolver: HeadResolver,
    private val config: ConfigService,
    clientVersions: ClientVersionTracker,
    private val ports: ConsolePorts,
    private val guard: ControlGuard,
    /** The daemon log, where the startup scan says when each command's history is ready. */
    log: LogSink? = null,
    projects: RequestProjects = RequestProjects { NoProjectTags },
    accounts: RecordedAccounts = RecordedAccounts { HeadAccountNames { null } },
    webhooks: WebhookClient,
) {
    // usage-gateway-turns: the readers read the providers the gateway serves, never the heads (UsageHeadAdapter).
    private val books = UsageHeadAdapter.consoleBooks(ports)
    private val native = ClaudeLoginPlacesSource { ports.claudeLogins }
    private val usageHeads = UsageHeadAdapter.providers(books, native)
    private val usageLookup =
        UsageHeadAdapter.lookup(books, RetiredHeads(config.statePaths.stateDir), config.statePaths, native)
    private val usagePayloads = UsagePayloads(usageHeads)
    private val perfPayloads = PerfPayloads(usageHeads)
    private val performance = splice.app.control.perf.PerfMount(ports, guard)

    private val statusline = StatuslineMount(UsageHeadAdapter.statuslineLookup(resolver), config, clientVersions, guard)

    /** What each session's status line last said, written by each post and read by the manager's state. */
    val lines get() = statusline.lines

    // File scans, cache-monitor waits and folds must not occupy Netty's control request event loops.
    private val fileIo = ProcessDispatchers().io()
    private val usageReads = UsageReadRoutes(
        usageHeads,
        usageLookup,
        fileIo,
        guard,
        log,
        McpMemory(
            McpSignatures({ ports.mcpInventory?.census() }, { ports.mcpSharing }),
            // the same slice the host spawns holders in (ControlPlane.mcpHostConfig); a restart-only knob, read once
            (config.getConfig().asMap()[Knob.MCP_SLICE.key] as? String)?.takeIf { it.isNotBlank() } ?: APP_MCP_SLICE,
            McpHolders(
                McpAttached { ports.mcpAttached?.sessions().orEmpty() },
                ConsoleWiring.sessionsByPid(config.statePaths),
            ),
        ),
        projects = projects,
        accounts = accounts,
    ).also { it.performance = performance }

    // Settings > Your data's one window, with its own wiring: see HistoryWiring.
    private val history = HistoryWiring(ports, config, guard, fileIo, heads)

    // V4-133 (FEATURES.md §5/§6): read at CALL time through the same BudgetSource/AlertSource
    // discipline every other console port keeps — see ConsolePorts.
    private val budgetRoutes = BudgetRoutes(BudgetSource { ports.budgets }, config, usageLookup, usageHeads)
    private val alertRoutes = AlertRoutes(AlertSource { ports.alerts }, webhooks)

    fun prepare(app: Application) = usageReads.prepare(app)

    fun register(route: Route) {
        performance.register(route)
        usageReads.register(route)
        route.get("/api/usage") { guard.guarded(call) { ControlReplies.respond(call, usagePayloads.usageJson()) } }
        route.post("/api/usage/probe") {
            guard.guarded(call) { ControlReplies.respond(call, usagePayloads.probeNowJson()) }
        }
        route.get("/api/perf") {
            guard.guarded(call) {
                val result = withContext(fileIo) {
                    JvmHeap.withObservations(perfPayloads.perfJson(ControlReplies.tail(call, DEFAULT_PERF_TAIL)))
                }
                ControlReplies.respond(call, result)
            }
        }
        route.get("/api/perf/summary") {
            guard.guarded(call) {
                performance.work.source(call) {
                    withContext(fileIo) {
                        if (!performance.selected(call, "summary")) perfPayloads.summary(call)
                    }
                }
            }
        }
        history.register(route)
        route.get("/api/budgets") { guard.guarded(call) { budgetRoutes.read(ports.budgetSpending).send(call) } }
        route.put("/api/budgets") {
            guard.guarded(call) { budgetRoutes.write(call.receiveText(), ports.budgetSpending).send(call) }
        }
        route.get("/api/alerts") { guard.guarded(call) { alertRoutes.read().send(call) } }
        route.put("/api/alerts") { guard.guarded(call) { alertRoutes.write(call.receiveText()).send(call) } }
        route.post("/api/alerts/test") { guard.guarded(call) { alertRoutes.test().send(call) } }
        statusline.register(route)
    }
}
