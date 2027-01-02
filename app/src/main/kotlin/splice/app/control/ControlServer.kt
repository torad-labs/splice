// PORT-OF: server/src/control/api.mjs + control-server.mjs @ pre-public-port-baseline — the centralized control
// plane (spliced, loopback :3096). Bearer-guarded /api/* aggregating every head, and the console's pages at /
// (removed Oct 7, 2026, back Oct 10 as the drawing on live data, ConsoleMount). Single-daemon
// simplification (plan): heads are IN-PROCESS Head
// objects, so lifecycle is start()/stop() calls and config is ONE shared service — NO PATCH
// fanout (deleted, not ported). File-based truth (auth/usage/compact/logs) so a DOWN head still
// shows last-known state.
//
// HD-24: split into splice.app.control.api (the HTTP surface — payload projections and by-name
// routes) + splice.app.control (this file: ctor/routing/lifecycle, plus ManagedHead/ControlPorts and
// the adapters that project ManagedHead into each feature's contract). One direction of real
// dependency: api -> domain.
//
// LAYOUT-01: each capability owns one MOUNT in splice.app.control.mount or splice.app.control.usage.
// Each mount owns its feature's route objects and registers its rows behind the one ControlGuard. This file keeps
// construction, lifecycle and the order the mounts register in. The table had reached 68 rows importing
// 37 slice packages, which made this one file every feature's edit. Nov 21, 2026: a capability that needs only the
// ports and the guard is built in StandaloneMounts, beside the mount shape, for the same reason.
package splice.app.control

import io.ktor.server.application.Application
import io.ktor.server.application.pluginOrNull
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.routing.getAllRoutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import splice.app.control.api.ControlAudit
import splice.app.control.api.ControlHealthReport
import splice.app.control.api.HeadResolver
import splice.app.control.api.HeadSignals
import splice.app.control.engine.ControlEngine
import splice.app.control.mount.AccountsMount
import splice.app.control.mount.AddMount
import splice.app.control.mount.BoundResource
import splice.app.control.mount.ConfigurationMount
import splice.app.control.mount.ConsoleMount
import splice.app.control.mount.ControlGuard
import splice.app.control.mount.ControlMount
import splice.app.control.mount.DaemonSelfAnswers
import splice.app.control.mount.DiagnosticsMount
import splice.app.control.mount.FleetMount
import splice.app.control.mount.LaunchMount
import splice.app.control.mount.LaunchSessions
import splice.app.control.mount.LifecycleMount
import splice.app.control.mount.ManagerMount
import splice.app.control.mount.McpMount
import splice.app.control.mount.ModelsMount
import splice.app.control.mount.ProjectsMount
import splice.app.control.mount.SessionsMount
import splice.app.control.mount.SessionsWiring
import splice.app.control.mount.StandaloneMounts
import splice.app.control.mount.TeamsMount
import splice.app.control.mount.TraceMount
import splice.app.control.mount.TurnsMount
import splice.app.control.peer.PeersMount
import splice.app.control.usage.UsageMount
import splice.app.head.HeadRemovalAssembly
import splice.app.peer.PeersWiring
import splice.app.provider.ServedTargets
import splice.app.retire.HeadRetirementAssembly
import splice.app.retire.RetirementMount
import splice.core.server.GatewayPeers
import splice.core.util.LogSink
import splice.core.version.ClientVersionTracker
import splice.desktop.steer.DesktopPeerDirectDelivery
import splice.desktop.steer.RecoveredReceiptFactory
import splice.diagnostics.doctor.accounts.AccountRoster
import splice.diagnostics.logs.LogFileSource
import splice.harness.workers.GathererHead
import splice.launch.recipe.HeadlessLaunch
import splice.launch.recipe.LaunchService
import splice.lifecycle.restart.ShutdownDaemon
import splice.sessions.peercontrol.PeerServices
import splice.sessions.registry.SessionSource
import splice.share.server.SharePeers
import splice.storage.config.ConfigService
import splice.topology.TopologySnapshot
import splice.usage.alerts.WebhookClient
import splice.usage.perf.NoProjectTags
import splice.usage.perf.RequestProjects

/** What a control server reports about its heads: the /health body and the per-head signals (a silent runtime, a
 *  quota reset, a full window) the heads route and the doctor read. */
internal class ControlReadings(
    val health: ControlHealthReport,
    private val signals: HeadSignals,
    /** The providers the gateway serves, which every by-key act reaches too (ServedTargets). */
    private val served: ServedTargets = ServedTargets { emptyList() },
) {
    fun resolver(heads: Map<String, ManagedHead>): HeadResolver = HeadResolver(heads, signals, served)
}

internal class ControlServer(
    /** The port to serve on, and the socket a manager already holds for it (see [ControlListen]). */
    private val listen: ControlListen,
    private val heads: Map<String, ManagedHead>,
    private val config: ConfigService,
    /** The door every route runs behind, and the request admission, both built by ControlPlane. */
    private val guard: ControlGuard,
    private val log: LogSink,
    /** The /health body served on the liveness row, read per request, and the per-head readings the heads route
     *  and the doctor read. */
    private val readings: ControlReadings,
    val ports: ConsolePorts,
    peerServices: PeerServices = PeerServices(),
    snapshot: TopologySnapshot? = null,
    /** The runtime collaborators the mounts share: launch, shutdown, the session registry, shared MCP
     *  hosting (null keeps the control plane exactly as before) and the client version tracker. */
    private val runtime: ControlRuntime = ControlRuntime(),
    /** Shared webhook client owned by [ControlPlane]; null lets standalone server instances own and close one. */
    webhooks: WebhookClient? = null,
) {
    // Views over [runtime], never copies: a stored copy would fix the value at construction.
    private val launchService: LaunchService? get() = runtime.launchService
    private val headless = launchService?.let(::HeadlessLaunch)
    internal val catalogs get() = runtime.mcpHost?.catalogs

    internal fun gatherer(key: String): GathererHead? {
        val head = heads[key] ?: return null
        return GathererHead(LaunchHeadAdapter.adapt(head), headless ?: return null)
    }

    private val shutdownDaemon: ShutdownDaemon get() = runtime.shutdownDaemon
    private val sessions: SessionSource? get() = runtime.sessions
    private val clientVersions: ClientVersionTracker get() = runtime.clientVersions

    /** The roster /api/accounts serves, for the daemon's own reading of it (LoginAlerting). */
    internal fun accountRoster(): AccountRoster = AccountRoster { accounts.accountsJson() }

    private val resolver = readings.resolver(heads)
    private val audit = ControlAudit(log)

    private val fleet = FleetMount(
        heads,
        resolver,
        audit,
        guard,
        ports,
        LogFileSource(config.statePaths.logsDir.resolve("daemon.log")),
    )
    private val lifecycle = LifecycleMount(shutdownDaemon, ports, guard, heads, log, readings.health)

    // V4-220 item 3: the add's save restarts through lifecycle's own restarts, never a second path.
    private val add = AddMount(ports, guard, lifecycle.restarts, shutdownDaemon, log)
    private val removal = HeadRemovalAssembly(config, ports, runtime, heads, log).build()

    // Nov 19, 2026: `splice claude retire`, `restore` and `check` (head-catalog), beside the removal.
    private val retirement = RetirementMount(
        HeadRetirementAssembly(config, ports, runtime, heads, log, ports.declaredHeads).build(),
        guard,
    )
    private val configuration = ConfigurationMount(config, readings.health.staleness(), ports, guard, removal)
    private val accounts = AccountsMount(heads, resolver, ports, guard, log, config.statePaths.stateDir, add.restart)
    private val turns = TurnsMount(heads, resolver, config, ports, guard)
    private val trace = TraceMount(resolver, config, ports, guard)
    private val sessionWiring = SessionsWiring(sessions, heads, config, ports, log)

    /** What a login added after a plan limit does for the sessions it stopped (ControlPlane hooks the pool to it). */
    internal val sessionWake: SessionWake? get() = sessionWiring.sessionWake
    private val sessionMount = SessionsMount(sessions, sessionWiring, heads, config, guard, ports, launchService)
    private val teams = TeamsMount(sessionWiring, sessions, ports, guard)
    private val projects = ProjectsMount(sessionWiring, sessions, config, ports, guard)
    internal val requestProjects: RequestProjects = projects.requestTags ?: RequestProjects { NoProjectTags }
    internal val performanceNames = accounts.performanceNames()

    private val ownedWebhooks: WebhookClient? = if (webhooks == null) WebhookClient() else null
    private val usage = UsageMount(
        heads,
        resolver,
        config,
        clientVersions,
        ports,
        guard,
        log,
        projects = requestProjects,
        accounts = accounts.recordedNames(),
        webhooks = webhooks ?: requireNotNull(ownedWebhooks),
    )

    // Oct 15, 2026: the splice manager the composer opens, started and moved through the same drive (ManagerMount).
    private val managerMount = ManagerMount(sessionWiring, sessions, heads, resolver, config, guard, usage.lines)

    // V4-230: the daemon's doctor reads these three answers in process; over loopback, from inside the
    // request it was serving, it read its own /health as "stopped" in 3 page loads of 6.
    private val diagnostics = DiagnosticsMount(
        resolver,
        ports,
        guard,
        log,
        DaemonSelfAnswers(heads, config, readings.health, fleet, accounts, ports),
    )

    private val models = ModelsMount(heads, ports, guard)

    // Oct 10, 2026: the console's pages at /, open rows that carry no data (ConsoleMount). Oct 26, 2026: and its
    // sign-in, a single-use code traded for the console key, so no address carries a key.
    private val console = ConsoleMount(guard)

    private val desktopPeerDelivery: DesktopPeerDirectDelivery? = sessions?.let {
        guard.peers?.let { store ->
            DesktopPeerDirectDelivery(
                steer = { ports.desktop?.opened?.steer },
                mail = { peerServices.mail },
                log = log,
                store = store,
                receiptFor = RecoveredReceiptFactory { peer, id, sender, address ->
                    peers?.parts?.desktopReceipt(peer, id, sender, address)
                },
            )
        }
    }

    // Oct 19, 2026: named peers (docs/specs/peer-messaging.md 3), over the store the guard admits peer keys from.
    private val peers: PeersMount? = sessions?.let { source ->
        guard.peers?.let { store ->
            // Claude Code's registry and the outbox sit under the home this daemon was selected with, the same one
            // the store the guard admits from was read with (ControlServerParts).
            PeersWiring(
                config.statePaths.envReader,
                ports.modePolicies,
            ).mount(store, source, guard, log, desktopPeerDelivery) { peerServices }
        }
    }

    /** Peer messaging as the share listener reaches it (peers on the tailnet), or null with no peer routes here. */
    internal val sharePeers: SharePeers? get() = peers?.sharePeers

    /** Peer messaging as the gateway's keyed listener reaches it, or null with no peer routes here. */
    internal val gatewayPeers: GatewayPeers? get() = peers?.gatewayPeers

    private val launchSessions = LaunchSessions(sessions, ports, config.statePaths)
    private val launch = LaunchMount(
        heads,
        resolver,
        launchService,
        audit,
        log,
        guard,
        launchSessions,
        topology = ports.desktop?.topology,
        peerLaunch = peers?.let { mount ->
            LaunchService.PeerLaunch { caller, recipe -> mount.launched(caller, recipe, listeningPort) }
        },
    )

    // Nov 16, 2026: Claude Desktop's Code tab (docs/specs/desktop-door.md): its door and `splice desktop`.
    private val desktop = DesktopRoutes(
        ports,
        guard,
        ClaudeLink { launchService?.wrap },
        threads = desktopPeerDelivery?.threads,
    )

    // Nov 21, 2026: the capabilities that need only the ports and the guard (the console's pilot, the modes, a
    // server's keys and budgets) are built beside the mount shape, so adding one is not an edit of this file.
    private val standalone = StandaloneMounts(ports, guard, config)

    // The order the rows register in: MCP last, and only when the daemon hosts MCP at all (null keeps the control
    // plane exactly as before). The MCP host is a bound resource: the server starts it after the bind.
    private val mcp: McpMount? = runtime.mcpHost?.let { host ->
        McpMount(
            host,
            guard,
            McpLaunchFolders(sessions, McpServerClasses { host.sharing.plan(it) }, statePaths = config.statePaths),
            runtime.mcpServices,
            config.statePaths,
            log,
            snapshot = snapshot,
        )
    }

    /** Shared lock serializing `/api/mcp/harnesses/{import,sync}` with daemon background harness auto-sync. */
    internal val mcpHarnessSyncLock: Mutex? get() = mcp?.harnessSyncLock
    private fun mounts(app: Application?): List<ControlMount> = listOf(
        ControlMount(fleet::register),
        ControlMount(lifecycle::register),
        ControlMount(add::register),
        ControlMount(configuration::register),
        ControlMount { usage.register(it, app) },
        ControlMount(accounts::register),
        ControlMount(turns::register),
        ControlMount(trace::register),
        ControlMount(sessionMount::register),
        ControlMount(teams::register),
        ControlMount(projects::register),
        ControlMount(managerMount::register),
        ControlMount(diagnostics::register),
        ControlMount(models::register),
        ControlMount(launch::register),
    ) + standalone.rows +
        listOf(ControlMount(desktop::register), ControlMount(retirement::register), ControlMount(console::register)) +
        listOfNotNull(peers?.let { ControlMount(it::register) }, mcp)
    private val resources: List<BoundResource> = listOfNotNull(mcp, sessionWake)

    internal val engineShell = ControlEngine(
        listen,
        guard,
        readings,
        ::mounts,
        standalone.last,
        runtime.callDispatcher,
    )

    @Volatile
    private var server: EmbeddedServer<NettyApplicationEngine, *>? = null

    /** Set by the first [stop] and never cleared: a server stopped at any point, before its bind included, refuses to bind. */
    private var stopRequested = false
    private var resourcesStopped = false

    /** What the connector actually bound in the current [start]; null while stopped. */
    @Volatile
    private var boundPort: Int? = null

    /** Whether the listener is up, from the moment the bound engine is published until the stop. A start that failed
     *  while this is true failed after the bind, and a port conflict is a failure while it is false. */
    internal val bound: Boolean get() = boundPort != null

    /** Whether a start got as far as asking for the port: a failure before that is no port conflict. */
    @Volatile
    internal var triedToBind = false
        private set

    /** The port this control plane listens on: the one its connector BOUND while running — the
     *  OS-assigned one when it was constructed with port 0 — and the configured [ControlListen.port] otherwise.
     *  A caller that wants a free port passes 0 and reads this after [start]: leasing a number with
     *  ServerSocket(0) and handing it here to bind later leaves a window in which anything else may
     *  take it (the BindException class of CI run 35881955038). */
    public val listeningPort: Int get() = boundPort ?: listen.port

    /** v0.4.0 review: every route the running engine serves, read off its router, so the test that walks
     *  every door takes the list from here and never from a list kept beside it (a route added with the
     *  wrong door would otherwise pass). Empty while stopped. */
    internal fun routeTable(): List<RoutingNode> =
        server?.application?.pluginOrNull(RoutingRoot)?.getAllRoutes().orEmpty()

    /** Suspend since 2026-09-23, for the one read below: Ktor 3 publishes the bound port only
     *  through the engine's suspend resolvedConnectors(). */
    public suspend fun start() {
        guard.mintKey() // mint eagerly BEFORE the port opens — a dashboard load must not race it
        // Queue unread Desktop project chat messages before accepting new sends so new arrivals never skip ahead.
        desktopPeerDelivery?.startRecovery()
        val engine = engineShell.open()
        refuseWhenStopped()
        triedToBind = true
        engine.start(wait = false)
        // Netty's start binds with bind(...).sync() and completes the resolved connectors before it
        // returns (read from the 3.5.2 bytecode), so this never actually waits.
        val port = engine.engine.resolvedConnectors().single().port
        publish(engine, port)
        // under the monitor [stop] takes: a stop that ran between the publish and here already stopped resources that
        // had not started, so starting them now would leave them running in a daemon that is stopping
        synchronized(this) {
            if (stopRequested) throw CancellationException("the control server was stopped before its resources ran")
            resources.forEach { it.start() }
        }
    }

    private fun refuseWhenStopped() {
        if (synchronized(this) { stopRequested }) {
            throw CancellationException("the control server was stopped before it bound")
        }
    }

    /** The engine is bound; it becomes this server's own, which [stop] closes, unless a [stop] already ran, before or while it
     *  bound. That stop found no engine to close, so the bound listener is closed here and the start ends
     *  cancelled, because a listener nobody owns would outlive the daemon that opened it. */
    private fun publish(engine: EmbeddedServer<NettyApplicationEngine, *>, port: Int) {
        val stoppedWhileBinding = synchronized(this) {
            if (!stopRequested) {
                boundPort = port
                server = engine
            }
            stopRequested
        }
        if (stoppedWhileBinding) {
            engineShell.stop(engine)
            throw CancellationException("the control server was stopped while it was binding")
        }
    }

    /** #525: stops what rides on the listener and leaves the listener up. A hand-over calls it before the heads stop
     *  taking turns, because a hosted MCP child takes up to two seconds to die and that wait used to fall between the
     *  heads closing admission and the next daemon serving. [stop] then finds the resources stopped. */
    @Synchronized
    public fun quiet() {
        stopRequested = true
        stopResources()
    }

    @Synchronized
    public fun stop() {
        stopRequested = true
        try {
            stopResources()
        } finally {
            engineShell.stop(server)
            server = null
            boundPort = null
        }
    }

    /** Once, under this server's monitor: [quiet] may have stopped them before [stop]. Each is stopped whatever an
     *  earlier one threw, and what was thrown goes on once all have been. */
    private fun stopResources() {
        if (resourcesStopped) return
        resourcesStopped = true
        try {
            stopEach(resources.iterator())
        } finally {
            try {
                desktopPeerDelivery?.close()
            } finally {
                ownedWebhooks?.close()
            }
        }
    }

    private fun stopEach(left: Iterator<BoundResource>) {
        if (!left.hasNext()) return
        try {
            left.next().stop()
        } finally {
            stopEach(left)
        }
    }
}
