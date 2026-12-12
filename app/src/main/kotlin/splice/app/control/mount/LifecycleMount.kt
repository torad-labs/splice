// NEW: LAYOUT-01 — the daemon's own lifecycle on the control plane: the drain-and-stop, the restart the
// host unit completes, and the upgrade status (features/lifecycle). V4-220: the restart waits for the
// compactions the heads' gates hold (RestartAfterCompactions), read in-process off each head's health.
// V4-220 item 4: and `splice upgrade` from the console (UpgradeRunRoutes), run out of process.
package splice.app.control.mount

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.app.cli.ConfigPreflight
import splice.app.control.ConsolePorts
import splice.app.control.ManagedHead
import splice.app.daemon.Generations
import splice.app.daemon.RETIRE_PREDECESSOR_PARAM
import splice.core.head.TurnRouteLifetime
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.head.HeadDeps
import splice.lifecycle.restart.CompactionsInFlight
import splice.lifecycle.restart.DaemonRestarts
import splice.lifecycle.restart.DaemonRoutes
import splice.lifecycle.restart.RestartAfterCompactions
import splice.lifecycle.restart.RestartConfigCheck
import splice.lifecycle.restart.STANDALONE_STOP_PARAM
import splice.lifecycle.restart.ShutdownDaemon
import splice.lifecycle.upgrade.CompactionSlot
import splice.lifecycle.upgrade.UpgradeCheckRoutes
import splice.lifecycle.upgrade.UpgradeChecksSource
import splice.lifecycle.upgrade.UpgradeRoute
import splice.lifecycle.upgrade.UpgradeRunRoutes
import splice.lifecycle.upgrade.UpgradeRunsSource
import splice.upstream.LifecycleScope
import splice.upstream.codemode.ProcessDispatchers

/** [ports] is read at CALL time: ControlPlane assigns [LifecyclePorts.supervised] and
 *  [LifecyclePorts.upgrade] after the server is constructed. */
internal class LifecycleMount(
    private val shutdownDaemon: ShutdownDaemon,
    private val ports: ConsolePorts,
    private val guard: ControlGuard,
    private val heads: Map<String, ManagedHead>,
    log: LogSink,
) {
    /** Every route this daemon would stop: the heads and the gateway's provider routes, read per call. */
    private fun routes(): List<TurnRouteLifetime> =
        heads.values.map { it.head } + ports.lifecycle.gatewayRoutes?.running().orEmpty()

    private val compactions = object : CompactionsInFlight {
        override fun invoke(): List<CompactionSlot> = routes().flatMap { route ->
            route.gate().live.filter { it.compact }.map { CompactionSlot(route.key, it.ageMs) }
        }

        override fun stopWholeHeads(): Set<String> = routes().filterNot { it.handsOver }.map { it.key }.toSet()

        override fun hold(forMs: Long, heads: Collection<String>?): String? {
            routes().filter { heads == null || it.key in heads }.forEach { it.compactionHold?.hold(forMs) }
            return null
        }
    }
    private val restart = RestartAfterCompactions(compactions, LifecycleScope(ProcessDispatchers().background()), log)

    /** The daemon's ONE restart decision and wait; AddMount's save takes its restart through it too. */
    internal val restarts = DaemonRestarts(restart)

    // the drain cap the commands themselves stop with (HeadServerFactory builds every head on HeadPolicy's default)
    private val daemonRoutes = DaemonRoutes(
        restarts,
        HeadDeps.HeadPolicy().stopDrainMs,
        RestartConfigCheck { ConfigPreflight(EnvReader(System::getenv)).refusal() },
    )
    private val upgradeRoute = UpgradeRoute()
    private val upgradeRuns = UpgradeRunRoutes(UpgradeRunsSource { ports.lifecycle.upgradeRuns }, log)
    private val upgradeChecks =
        UpgradeCheckRoutes(UpgradeChecksSource { ports.lifecycle.upgradeChecks }, ProcessDispatchers().io())

    fun register(route: Route) {
        route.post("/api/daemon/shutdown") { guard.guarded(call) { shutdown(call) } }
        // The same drain as shutdown: the unit or the armed detached successor brings it back.
        // A failed successor arm refuses before this daemon drains. #523: where the launcher runs daemons side by
        // side, the restart asks it for the next one instead, and this daemon hands over to it.
        route.post("/api/daemon/restart") {
            guard.guarded(call) {
                daemonRoutes.restartJson(
                    call,
                    ports.lifecycle.restartBy(shutdownDaemon),
                    ports.lifecycle.supervised,
                    ports.lifecycle.handsOver(),
                )
            }
        }
        route.get("/api/daemon/restart") {
            guard.guarded(call) { daemonRoutes.statusJson(call, ports.lifecycle.handsOver()) }
        }
        // #523: the next daemon, started beside this one, asks it to hand over. The 202 goes out first, as on
        // shutdown: the hand-over closes this server.
        route.post("/api/daemon/retire") { guard.guarded(call) { retire(call) } }
        // A restart run from a shell (`splice restart`, `splice upgrade`) holds new compactions before it reads
        // the ones in flight (CompactionWait); the console's restart holds them in-process through [compactions].
        // The hold lapses by itself, so it is bounded here: a typo cannot hold compactions for a day.
        route.post("/api/daemon/compactions/hold") { guard.guarded(call) { holdCompactions(call) } }
        // Key rotation (Oct 26, 2026): `splice rotate-key`. The answer is paths and words, never a key.
        route.post("/api/mgmt-key/rotate") { guard.guarded(call) { rotateKey(call) } }
        route.get("/api/upgrade") { guard.guarded(call) { upgradeRoute.upgradeJson(call, ports.lifecycle.upgrade) } }
        route.post("/api/upgrade") { guard.guarded(call) { upgradeRuns.start(call) } }
        route.get("/api/upgrade/run") { guard.guarded(call) { upgradeRuns.status(call) } }
        route.post("/api/upgrade/check") { guard.guarded(call) { upgradeChecks.check(call) } }
    }

    private suspend fun shutdown(call: ApplicationCall) {
        // Check at acceptance: the CLI's last health probe and this POST can reach different generations.
        // An unqualified stop (including the launcher's) still means to stop the service itself.
        val expected = call.request.queryParameters[STANDALONE_STOP_PARAM]
        if (expected != null) {
            val supervised = ports.lifecycle.handOver != null || Generations().launcher() != null
            val replaced = expected.isNotEmpty() && expected.toLongOrNull() != ProcessHandle.current().pid()
            if (supervised || replaced) {
                call.respondText(
                    """{"error":"not the requested standalone daemon"}""",
                    ContentType.Application.Json,
                    HttpStatusCode.Conflict,
                )
                return
            }
        }
        call.respondText("{}", ContentType.Application.Json, HttpStatusCode.Accepted)
        shutdownDaemon()
    }

    private suspend fun retire(call: ApplicationCall) {
        val target = call.request.queryParameters[RETIRE_PREDECESSOR_PARAM]
        val retire = ports.lifecycle.handOver?.retire
        when {
            target != null && target.toLongOrNull() != ProcessHandle.current().pid() ->
                call.respondText(
                    """{"error":"the retirement request targets another daemon generation"}""",
                    ContentType.Application.Json,
                    HttpStatusCode.Conflict,
                )
            retire == null ->
                call.respondText(
                    """{"error":"this daemon cannot hand over to another; restart it instead"}""",
                    ContentType.Application.Json,
                    HttpStatusCode.ServiceUnavailable,
                )
            else -> {
                call.respondText("{}", ContentType.Application.Json, HttpStatusCode.Accepted)
                retire()
            }
        }
    }

    private suspend fun holdCompactions(call: ApplicationCall) {
        val ms = call.request.queryParameters["ms"]?.toLongOrNull()?.takeIf { it in 1..MAX_COMPACTION_HOLD_MS }
        if (ms == null) {
            call.respondText(
                """{"error":"ms must be a hold in milliseconds, at most $MAX_COMPACTION_HOLD_MS"}""",
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            return
        }
        val rawHeads = call.request.queryParameters["heads"]?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
        val known = routes().map { it.key }.toSet()
        val unknown = rawHeads.orEmpty().filterNot { it in known }
        if (unknown.isNotEmpty()) {
            call.respondText(
                buildJsonObject { put("error", "unknown head(s): ${unknown.joinToString(", ")}") }.toString(),
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            return
        }
        val targets = rawHeads?.takeIf { it.isNotEmpty() }
        val _ = compactions.hold(ms, targets)
        val held = targets ?: known.toList()
        val reply = buildJsonObject {
            put("held_ms", ms)
            putJsonArray("heads") { held.forEach { add(it) } }
        }
        call.respondText(reply.toString(), ContentType.Application.Json, HttpStatusCode.OK)
    }

    private suspend fun rotateKey(call: ApplicationCall) {
        val rotation = ports.lifecycle.keyRotation
        if (rotation == null) {
            call.respondText(
                """{"error":"this daemon cannot replace its management key"}""",
                ContentType.Application.Json,
                HttpStatusCode.ServiceUnavailable,
            )
            return
        }
        call.respondText(rotation.rotate().toString(), ContentType.Application.Json, HttpStatusCode.OK)
    }
}

// why: the longest hold a restart asks for is the whole-turn cap plus the stop after it; an hour bounds any knob
// setting a person could reasonably give that cap while refusing a hold no restart would ask for.
private const val MAX_COMPACTION_HOLD_MS = 3_600_000L
