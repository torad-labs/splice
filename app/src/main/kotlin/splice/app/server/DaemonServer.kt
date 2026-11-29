// NEW: server mode (docs/specs/server-mode.md, F1). The daemon's part of it: when splice.toml has a `[server]`, the
// keys and the people kept under `<state>/server` and the listener that answers key holders, opened once the heads
// are up and closed first at stop — or started and stopped live in-process from the console. A server mode that can't
// start (a port another program holds, a PEM file that is no certificate, a keys file that cannot be read) is said in
// the log and to every `splice server` verb, and leaves the rest of the daemon serving.
package splice.app.server

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splice.app.control.ManagedHead
import splice.app.control.ServerLifecycleOutcome
import splice.app.control.ServerModeSource
import splice.app.share.ManagedSharedHeads
import splice.core.config.ConfigService
import splice.core.config.TurnKey
import splice.core.server.ServedTurnBoard
import splice.core.server.ServerModRoutes
import splice.core.server.UpstreamStateReading
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.http.listen.AdoptedBootstrap
import splice.observability.served.ServedMetricsExport
import splice.server.ServerMode
import splice.server.ServerReach
import splice.server.TeamGateway
import splice.server.backup.BackupRun
import splice.server.backup.ServerBackupStore
import splice.share.ShareMachine
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessWaiter
import java.nio.file.Path
import java.time.Clock

/** Runtime hooks supplied by [splice.app.Daemon] once heads and doors are assembled, kept so server mode can also be
 *  started or restarted live from the console without rebooting the whole daemon. */
private data class ServerAttachments(
    val heads: Map<String, ManagedHead>,
    val served: ServedTurnBoard,
    val gateway: TeamGateway?,
    val mods: ServerModRoutes?,
)

internal class DaemonServer(
    topology: Topology,
    private val config: ConfigService,
    private val turnKey: TurnKey,
    private val log: LogSink,
    /** splice's state folder; the server keeps its keys and its people under `server/` in it. */
    private val stateDir: Path,
    /** splice.toml's directory, which a relative `tls_cert` or `tls_key` is under. */
    private val configDir: Path,
    /** The pools of the providers that list upstreams (F4), as the heads' providers hold them. */
    private val pools: UpstreamPools,
) : ServerModeSource {
    private val lifecycleLock = Mutex()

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

    @Volatile
    private var availabilityPoll: UpstreamStatePoll? = null

    @Volatile
    private var directories: List<UpstreamDirectoryPoll> = emptyList()

    private val upstreams = DaemonHeadUpstreams(
        pools = pools,
        runtime = object : ServerRuntimeView {
            override fun currentTopology(): Topology = currentTopology

            override fun currentHeads(): Map<String, ManagedHead> = attachments?.heads.orEmpty()

            override fun currentAvailability(): UpstreamStateReading? = availabilityPoll?.reading()
        },
    )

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
     *  [mods] the modes that answer key holders under `/server/mod/<name>/...`, and [adopted] the listening socket
     *  handed over by a socket manager. */
    fun open(
        heads: Map<String, ManagedHead>,
        served: ServedTurnBoard,
        gateway: TeamGateway? = null,
        mods: ServerModRoutes? = null,
        adopted: AdoptedBootstrap? = null,
    ) {
        val captured = ServerAttachments(heads, served, gateway, mods)
        attachments = captured
        if (currentTopology.server.address == null) return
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
                closeLocked(drain = true)
                currentTopology = topology
                pools.capEach(topology.server.limits.inflightPerUpstream)
                val failure = bind(topology, attached, adopted = null)
                ServerLifecycleOutcome(
                    started = failure == null,
                    running = running != null,
                    restartRequired = false,
                    reason = failure,
                )
            }
        }
    }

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
        availabilityPoll?.close()
        availabilityPoll = null
        directories.forEach { it.close() }
        directories = emptyList()
        metricsExport?.close()
        metricsExport = null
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
        val directoryPolls = topology.server.upstreams.map { (provider, source) ->
            UpstreamDirectoryPoll(provider, source, configDir, pools, log)
        }
        return Cancellables.runCatchingBestEffort {
            val offered = ManagedSharedHeads(attached.heads, topology, config, ShareMachine(log).name())
            val folder = stateDir.resolve(SERVER_STATE)
            val env = EnvReader(System::getenv)
            val io = ProcessDispatchers().io()
            val reach = ServerReach(turnKey, attached.served, env, attached.gateway, attached.mods, adopted)
            ServerBackupStore(
                topology.server.backup,
                folder,
                BackupRun(io, Clock.systemUTC(), ProcessWaiter(), log),
            ).restoreIfEmpty(env)
            ServerMode(topology.server, folder, io, log, upstreams = upstreams)
                .also { it.open(address, offered, reach, configDir, secret(topology)) }
        }.fold(
            onSuccess = { mode ->
                availabilityPoll = poll?.also { it.open() }
                directories = directoryPolls.also { list -> list.forEach { it.open() } }
                running = mode
                down = ""
                metricsExport = ServedMetricsExport(config.getConfig().perfExportConfig(), mode.metrics, log)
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
        availabilityPoll?.close()
        availabilityPoll = null
        directories.forEach { it.close() }
        directories = emptyList()
        metricsExport?.close()
        metricsExport = null
    }

    /** The sign-in's client secret from the variable `client_secret_env` names; a variable named and unset is said,
     *  since the identity provider will then refuse every code this server trades. */
    private fun secret(topology: Topology): String? {
        val name = topology.server.signin?.clientSecretEnv?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val value = EnvReader(System::getenv)(name)?.takeIf(String::isNotEmpty)
        if (value == null) log("[server] sign-in: $name is not set, so the identity provider will refuse every code\n")
        return value
    }
}

// The server's folder under splice's state.
private const val SERVER_STATE = "server"

private const val NO_SERVER = "this daemon runs no server: splice.toml has no [server]"
private const val STOPPED_REASON = "server mode is stopped"
private const val NO_LISTEN_REASON = "splice.toml has no [server] listen address configured"
private const val SHARE_CONFLICT_REASON =
    "[server] cannot run beside an enabled [share]: turn sharing off (`splice share off`) first"
