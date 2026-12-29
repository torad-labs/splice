// Control-plane status, configuration, and live start/stop routes for Team Server Mode:
//
//   GET  /api/server/status     always 200 (even when server mode is off): config, readiness, eligible commands, state
//   POST /api/server/configure  validates with ServerChecks, writes [server] atomically to splice.toml, starts live
//   POST /api/server/start      starts the configured [server] live in-process (refuses share conflict / invalid config)
//   POST /api/server/stop       stops the running server mode live in-process
package splice.app.control.server

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import splice.app.control.ServerLifecycleOutcome
import splice.app.control.ServerMountPorts
import splice.app.control.mount.ControlGuard
import splice.core.topology.Topology
import splice.core.topology.TopologyFinding
import splice.core.topology.TopologyWriteResult
import splice.core.util.Cancellables
import splice.core.util.SafeFailureText
import splice.http.JsonBody
import splice.topology.TopologyFindings
import splice.topology.TopologyLoader
import splice.topology.TopologyWriter
import java.nio.file.Path

internal class ServerLifecycleRoutes(
    private val ports: ServerMountPorts,
    private val guard: ControlGuard,
) {
    private val jsonBody = JsonBody()

    fun register(route: Route) {
        route.get("/api/server/status") { guard.guarded(call) { status(call) } }
        route.post("/api/server/configure") { guard.guarded(call) { configure(call) } }
        route.post("/api/server/start") { guard.guarded(call) { start(call) } }
        route.post("/api/server/stop") { guard.guarded(call) { stop(call) } }
    }

    private suspend fun status(call: ApplicationCall) {
        val loaded = readTopology()
        val source = ports.serverMode
        val running = source?.mode() != null
        val reading = source?.takeIf { running }?.availability()
        val reason = offReason(running, loaded.topology, loaded.readError, source?.absent())
        val file = ConfigFile(ports.topology?.path?.toString(), loaded.readError)
        ServerLifecycleBodies.status(loaded.topology, running, reason, reading, file).send(call)
    }

    private suspend fun configure(call: ApplicationCall) {
        val writer = ports.topology
        if (writer == null) {
            ServerLifecycleBodies.error(HttpStatusCode.ServiceUnavailable, SERVER_TOPOLOGY_UNWIRED).send(call)
            return
        }
        when (val parsed = ServerConfigureReader.read(jsonBody.parse(call))) {
            is ServerConfigureParse.Invalid ->
                ServerLifecycleBodies.error(HttpStatusCode.BadRequest, parsed.why).send(call)
            is ServerConfigureParse.Valid -> applyConfigure(call, writer, parsed.input)
        }
    }

    private suspend fun applyConfigure(call: ApplicationCall, writer: TopologyWriter, input: ServerConfigureInput) {
        val stored = Cancellables.runCatchingCancellable {
            writer.read()
        }.fold(
            onSuccess = { it },
            onFailure = { failure ->
                val why = "$UNPARSEABLE_FOR_EDIT: ${SafeFailureText.render(failure)}"
                ServerLifecycleBodies.error(HttpStatusCode.InternalServerError, why).send(call)
                return
            },
        )
        val requested = stored.copy(server = input.applyTo(stored.server))
        val findings = serverFindings(requested, writer.path.parent)
        if (findings.isNotEmpty()) {
            ServerLifecycleBodies.findings(findings).send(call)
            return
        }
        when (val result = writer.write(requested, writer.tree(stored))) {
            is TopologyWriteResult.Refused -> ServerLifecycleBodies.findings(result.findings).send(call)
            is TopologyWriteResult.Written -> {
                val outcome = if (input.start) startAfterWrite(requested) else notStartedOutcome()
                ServerLifecycleBodies.configured(outcome, requested.server.listen).send(call)
            }
        }
    }

    private suspend fun start(call: ApplicationCall) {
        val loaded = readTopology()
        val topology = loaded.topology
        val off = topology.switchedOff(SERVER_SECTION)
        when {
            loaded.readError != null ->
                ServerLifecycleBodies.error(HttpStatusCode.InternalServerError, loaded.readError).send(call)
            off != null -> ServerLifecycleBodies.error(HttpStatusCode.UnprocessableEntity, off.text()).send(call)
            topology.share.enabled -> ServerLifecycleBodies.shareConflict(SHARE_CONFLICT_MESSAGE).send(call)
            !topology.server.declared || topology.server.address == null ->
                ServerLifecycleBodies.error(HttpStatusCode.BadRequest, NO_LISTEN_CONFIGURED).send(call)
            else -> runStart(call, topology)
        }
    }

    private suspend fun runStart(call: ApplicationCall, topology: Topology) {
        val findings = serverFindings(topology, ports.topology?.path?.parent)
        if (findings.isNotEmpty()) {
            ServerLifecycleBodies.findings(findings).send(call)
            return
        }
        val source = ports.serverMode
        if (source == null) {
            ServerLifecycleBodies.error(HttpStatusCode.ServiceUnavailable, SERVER_UNWIRED).send(call)
            return
        }
        ServerLifecycleBodies.started(source.startLive(topology), topology.server.listen).send(call)
    }

    private suspend fun stop(call: ApplicationCall) {
        val source = ports.serverMode
        if (source == null) {
            ServerLifecycleBodies.error(HttpStatusCode.ServiceUnavailable, SERVER_UNWIRED).send(call)
            return
        }
        ServerLifecycleBodies.stopped(source.stopLive()).send(call)
    }

    private suspend fun startAfterWrite(requested: Topology): ServerLifecycleOutcome =
        ports.serverMode?.startLive(requested) ?: ServerLifecycleOutcome(
            started = false,
            running = false,
            restartRequired = true,
            reason = RESTART_TO_START,
        )

    private fun notStartedOutcome(): ServerLifecycleOutcome = ServerLifecycleOutcome(
        started = false,
        running = ports.serverMode?.mode() != null,
        restartRequired = false,
        reason = null,
    )

    private fun readTopology(): LoadedTopology {
        val writer = ports.topology
            ?: return LoadedTopology(ports.serverMode?.configuredTopology() ?: Topology(), readError = null)
        return Cancellables.runCatchingCancellable {
            TopologyLoader.inspect(writer.path).topology
        }.fold(
            onSuccess = { LoadedTopology(it, readError = null) },
            onFailure = { failure ->
                val message = "splice.toml does not parse: ${SafeFailureText.render(failure)}"
                LoadedTopology(ports.serverMode?.configuredTopology() ?: Topology(), readError = message)
            },
        )
    }

    private fun serverFindings(topology: Topology, configDir: Path?): List<TopologyFinding> {
        val stateBase = configDir ?: Path.of(".")
        return TopologyFindings.of(
            topology = topology,
            stateBase = stateBase,
            rosters = false,
            configDir = configDir,
        ).filter { it.path == SERVER_SECTION || it.path.startsWith("$SERVER_SECTION.") }
    }

    private fun offReason(running: Boolean, topology: Topology, readError: String?, absent: String?): String? = when {
        running -> null
        readError != null -> readError
        topology.switchedOff(SERVER_SECTION) != null -> topology.switchedOff(SERVER_SECTION)?.text()
        topology.share.enabled -> SHARE_CONFLICT_MESSAGE
        topology.server.declared -> absent?.takeIf(String::isNotBlank) ?: CONFIGURED_BUT_STOPPED
        else -> NOT_CONFIGURED_REASON
    }

    private data class LoadedTopology(val topology: Topology, val readError: String?)
}

private const val SERVER_SECTION = "server"
private const val SERVER_TOPOLOGY_UNWIRED = "the topology writer is not wired for server configuration"
private const val SERVER_UNWIRED = "server mode is not wired into this control plane"
private const val UNPARSEABLE_FOR_EDIT = "splice.toml on disk does not parse, so [server] cannot be edited"
private const val NO_LISTEN_CONFIGURED = "splice.toml has no [server] listen address configured"
private const val RESTART_TO_START = "restart splice to start team server mode"
private const val CONFIGURED_BUT_STOPPED = "Team server mode is configured in splice.toml but currently stopped."
private const val NOT_CONFIGURED_REASON =
    "Team server mode is not configured yet. Choose a listen address and one or more servable commands to start."
private const val SHARE_CONFLICT_MESSAGE =
    "[server] cannot run beside an enabled [share]: share mode answers anyone on the LAN and server mode answers " +
        "only keys; turn sharing off (`splice share off`) first."
