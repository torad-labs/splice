// NEW: server mode (docs/specs/server-mode.md, F1). The daemon's part of it: when splice.toml has a `[server]`, the
// keys and the people kept under `<state>/server` and the listener that answers key holders, opened once the heads
// are up and closed first at stop — or started and stopped live in-process from the console. A server mode that can't
// start (a port another program holds, a PEM file that is no certificate, a keys file that cannot be read) is said in
// the log and to every `splice server` verb, and leaves the rest of the daemon serving. The listener reads provider
// endpoints and live pools through DaemonServerUpstreams.
package splice.app.server

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splice.app.control.ManagedHead
import splice.app.control.ServerLifecycleOutcome
import splice.app.control.ServerModeSource
import splice.core.server.GatewayPeers
import splice.core.server.ServedTurnBoard
import splice.core.server.ServerModRoutes
import splice.core.server.UpstreamStateReading
import splice.core.topology.ServerAddress
import splice.core.topology.ServerConfig
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.http.listen.AdoptedBootstrap
import splice.observability.export.TelemetryExportConfig
import splice.observability.served.ServedMetricsExport
import splice.server.pool.UpstreamDirectoryPoll
import splice.server.pool.UpstreamPools
import splice.server.pool.UpstreamStatePoll
import splice.server.profile.ServerMode
import splice.server.relay.TeamGateway
import splice.storage.config.ConfigService
import splice.storage.config.TurnKey
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Path

internal class DaemonServer(
    topology: Topology,
    private val config: ConfigService,
    turnKey: TurnKey,
    private val log: LogSink,
    /** splice's state folder; the server keeps its keys and its people under `server/` in it. */
    stateDir: Path,
    /** splice.toml's directory, which a relative `tls_cert` or `tls_key` is under. */
    private val configDir: Path,
    /** The pools of the providers that list upstreams (F4), as the heads' providers hold them. */
    private val pools: UpstreamPools,
    private val policyResolver: splice.modeshost.ModePolicyResolver? = null,
    private val lifecycleSource: splice.modeshost.ModeLifecycleSource? = null,
) : ServerModeSource {
    private val lifecycleLock = Mutex()
    private val binding = DaemonServerBinding(config, turnKey, log, stateDir, configDir, pools)

    /** `[server]` as the daemon booted with it: the pools and their checks are made from it once, before any head. */
    private val booted = topology.server

    @Volatile
    private var currentTopology: Topology = topology

    @Volatile
    private var running: ServerMode? = null

    @Volatile
    private var down: String = NO_SERVER

    // The server's per-person metrics on their way to the operator's OTLP collector (F6), while server mode runs.
    @Volatile
    private var metricsExport: ServedMetricsExport? = null

    // Daemon attachments captured at boot so console start/restart reuses the live heads, door and mode routes.
    @Volatile
    private var attachments: ServerAttachments? = null

    // Socket-activated listener captured at boot so live restarts on the same address reuse the inherited descriptor.
    @Volatile
    private var adoptedListener: AdoptedListener? = null

    @Volatile
    private var availabilityPoll: UpstreamStatePoll? = null

    @Volatile
    private var directories: List<UpstreamDirectoryPoll> = emptyList()

    init {
        // The pools hold server mode's per-upstream cap from their first turn, whoever sends it (#791).
        pools.capEach(topology.server.limits.inflightPerUpstream)
    }

    override fun mode(): ServerMode? = running

    override fun absent(): String = down

    override fun availability(): UpstreamStateReading? = availabilityPoll?.reading()

    override fun configuredTopology(): Topology = currentTopology

    /** Captures runtime attachments and opens server mode when `[server]` names an address, serving [heads], which say
     *  how each turn went on [served]. [gateway] serves a team's turns at `/door` on the providers, with no head,
     *  [mods] the modes that answer key holders under `/server/mod/<name>/...`, [adopted] the listening socket
     *  handed over by a socket manager, and [peers] the peer routes a device key reaches under `/gateway/peers`. */
    fun open(
        heads: Map<String, ManagedHead>,
        served: ServedTurnBoard,
        gateway: TeamGateway? = null,
        mods: ServerModRoutes? = null,
        adopted: AdoptedBootstrap? = null,
        peers: GatewayPeers? = null,
    ) {
        val captured = ServerAttachments(heads, served, gateway, mods, policyResolver, lifecycleSource, peers)
        attachments = captured
        val address = currentTopology.server.address ?: return
        if (adopted != null) adoptedListener = AdoptedListener(address, adopted)
        bind(currentTopology, captured, adopted)
    }

    override suspend fun startLive(topology: Topology): ServerLifecycleOutcome = lifecycleLock.withLock {
        val attached = attachments
        when {
            topology.share.enabled -> ServerLifecycleOutcome(
                started = false,
                running = running != null,
                restartRequired = false,
                reason = SHARE_CONFLICT_REASON,
            )
            topology.server.address == null -> ServerLifecycleOutcome(
                started = false,
                running = running != null,
                restartRequired = false,
                reason = NO_LISTEN_REASON,
            )
            attached == null -> ServerLifecycleOutcome(
                started = false,
                running = false,
                restartRequired = true,
                reason = "restart splice to start team server mode",
            )
            else -> {
                val failure = replace(topology, attached)
                val stale = failure == null && atBootOnly(topology.server) != atBootOnly(booted)
                ServerLifecycleOutcome(
                    started = failure == null,
                    running = running != null,
                    restartRequired = stale,
                    reason = failure ?: PROBE_RESTART_REASON.takeIf { stale },
                )
            }
        }
    }

    /** Serves [topology] in place of what is running, and answers why it could not. The running server closes first, as
     *  the two share their keys and may share a port, so a port another program holds is looked for before that, and a
     *  server that then fails to start gives its place back to the one that ran. */
    private suspend fun replace(topology: Topology, attached: ServerAttachments): String? {
        val serving = currentTopology.takeIf { running != null }
        val moved = topology.server.address?.takeIf { serving != null && it.port != serving.server.address?.port }
        moved?.let(::portTaken)?.let { why ->
            return "server mode cannot listen on ${topology.server.listen}: $why; " +
                "${serving?.server?.listen} goes on serving"
        }
        closeLocked(drain = true)
        val why = serve(topology, attached)
        if (why == null || serving == null) return why
        val back = serve(serving, attached)?.let { "and the server before it did not start again: $it" }
        return "$why; ${back ?: "${serving.server.listen} serves again as before"}"
    }

    private fun serve(topology: Topology, attached: ServerAttachments): String? {
        currentTopology = topology
        pools.capEach(topology.server.limits.inflightPerUpstream)
        val inherited = adoptedListener?.takeIf { it.address == topology.server.address }?.bootstrap
        return bind(topology, attached, adopted = inherited)
    }

    private fun portTaken(address: ServerAddress): String? = try {
        ServerSocket().use { it.bind(InetSocketAddress(address.host, address.port)) }
        null
    } catch (failure: IOException) {
        HandledFailures.record("server_mode.port_taken", failure, log)
        SafeFailureText.render(failure)
    }

    /** What of [server] is read only as the daemon boots: the probe, and which providers a directory backs. */
    private fun atBootOnly(server: ServerConfig) = server.probe to server.upstreams.keys

    override suspend fun stopLive(): ServerLifecycleOutcome = lifecycleLock.withLock {
        if (running == null) {
            return@withLock ServerLifecycleOutcome(
                started = false,
                running = false,
                restartRequired = false,
                reason = "server mode is not running",
            )
        }
        closeLocked(drain = true)
        down = STOPPED_REASON
        ServerLifecycleOutcome(started = false, running = false, restartRequired = false, reason = null)
    }

    /** Hand-over step (#885): stops background exporters/pollers and pauses accepting on an adopted listener so the
     *  next daemon takes new turns immediately while [finish] waits out in-flight answers; closes a self-bound
     *  listener now so the next daemon can bind its port. */
    suspend fun retire() = lifecycleLock.withLock {
        stopBackground()
        val kept = running?.retire() ?: false
        if (!kept) running = null
    }

    /** Waits up to [withinMs] for answers retained on an adopted server listener, then closes it cleanly. */
    suspend fun finish(withinMs: Long) = lifecycleLock.withLock {
        running?.finish(withinMs)
        running = null
    }

    /** Closes server mode; set [drain] to false when cutting a retired listener on forced stop. */
    suspend fun close(drain: Boolean = true) = lifecycleLock.withLock {
        closeLocked(drain)
    }

    private fun bind(topology: Topology, attached: ServerAttachments, adopted: AdoptedBootstrap?): String? {
        val address = topology.server.address ?: return NO_LISTEN_REASON
        val poll = topology.server.state?.let { UpstreamStatePoll(it, configDir) }
        // The directory of a provider that is off is not asked for.
        val directoryPolls = topology.server.upstreams.filterKeys { it in topology.providers }
            .map { (provider, source) -> UpstreamDirectoryPoll(provider, source, configDir, pools, log) }
        return Cancellables.runCatchingBestEffort {
            binding.open(topology, address, attached, adopted, poll)
        }.fold(
            onSuccess = { mode ->
                availabilityPoll = poll?.also { it.open() }
                directories = directoryPolls.also { list -> list.forEach { it.open() } }
                running = mode
                down = ""
                metricsExport = ServedMetricsExport(TelemetryExportConfig(config.getConfig()).read(), mode.metrics, log)
                null
            },
            onFailure = { failure ->
                val why = SafeFailureText.render(failure)
                val message = "server mode did not start on ${topology.server.listen}: $why"
                down = message
                log("[server] not serving on ${topology.server.listen}: $why\n")
                message
            },
        )
    }

    private suspend fun closeLocked(drain: Boolean) {
        running?.close(drain = drain)
        running = null
        stopBackground()
    }

    /** Ends what runs beside the listener: the state poll, the directory polls and the metrics export. */
    private suspend fun stopBackground() {
        availabilityPoll?.close()
        availabilityPoll = null
        directories.forEach { it.close() }
        directories = emptyList()
        metricsExport?.close()
        metricsExport = null
    }
}

private data class AdoptedListener(val address: ServerAddress, val bootstrap: AdoptedBootstrap)

private const val NO_SERVER = "this daemon runs no server: splice.toml has no [server]"
private const val STOPPED_REASON = "server mode is stopped"
private const val NO_LISTEN_REASON = "splice.toml has no [server] listen address configured"
private const val PROBE_RESTART_REASON =
    "[server.probe] and added or removed [server.upstreams] tables take effect after splice restart"
private const val SHARE_CONFLICT_REASON =
    "[server] cannot run beside an enabled [share]: turn sharing off (`splice share off`) first"
