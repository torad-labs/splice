// PORT-OF: splice/app/Daemon.kt (start()'s ControlServer construction + bind-failure guard) @
// ed5c868 — invariants unchanged: the 14-argument ControlServer construction, the LaunchService
// materializer it takes, and the boundary-guarded srv.start() bind. Returns the started
// ControlServer, or null when the bind failed (another process owns the control port) — the
// caller's responsibility is to stop what it already started and exit cleanly in that case.
// 2026-10-13: the MCP host wiring left for ControlMcpWiring.kt, the LaunchService for ControlLaunchWiring.kt, the
// session source and driver for ControlSessions.kt, the readings and /health body for ControlHealth.kt, the guard and
// restart successor for ControlServerParts.kt, the console stores for ControlStores.kt and the plugin-flag checks for
// ControlPluginFlags.kt, each by its own seam with its state and its order unchanged (concentration).
package splice.app

import kotlinx.coroutines.cancel
import splice.accounts.signin.ConsoleAccounts
import splice.app.auth.EndpointModels
import splice.app.auth.SignInPlanner
import splice.app.auth.claude.AddedLoginHeaders
import splice.app.auth.claude.ClaudeAccountsArm
import splice.app.auth.claude.ClaudeAccountsSource
import splice.app.auth.claude.LoginJoined
import splice.app.control.ControlOwnership
import splice.app.control.ControlReadings
import splice.app.control.ControlRuntime
import splice.app.control.ControlServer
import splice.app.control.FailedHeads
import splice.app.control.GatewayRoutes
import splice.app.control.HandOver
import splice.app.control.KeyRotation
import splice.app.control.ManagedHead
import splice.app.control.ProcessReads
import splice.app.control.ServerModeSource
import splice.app.daemon.BootedTopology
import splice.app.head.HeadProbeReadings
import splice.app.head.LaunchSpeedWiring
import splice.app.models.PoolAwareHeadModels
import splice.app.models.PoolCatalogRosters
import splice.app.models.PoolModelSnapshots
import splice.app.modes.DaemonModes
import splice.app.mods.mcp.ModMcp
import splice.app.mods.mcp.ModMcpLaunch
import splice.app.mods.run.ModCallRows
import splice.app.provider.ClaudeAccountWiring
import splice.app.provider.HeadBuildInputs
import splice.app.provider.ModelRosters
import splice.app.provider.ProviderAssembly
import splice.app.provider.ServedTargets
import splice.core.config.UserHome
import splice.core.mcp.McpSharing
import splice.core.topology.LaunchDoors
import splice.core.usage.QuotaReadFailures
import splice.core.version.ClientVersionTracker
import splice.head.HeadDeps
import splice.launch.RemoteCommands
import splice.launch.recipe.LaunchPlugins
import splice.launch.recipe.LaunchService
import splice.lifecycle.restart.ShutdownDaemon
import splice.oauth.codex.CodexRefresh
import splice.storage.compaction.CompactionInstructions
import splice.upstream.LifecycleScope
import splice.upstream.codemode.ProcessDispatchers
import java.nio.file.Path

internal class ControlPlane(
    /** The daemon's shared environment: its state, its settings, its management key and its log sink. */
    private val daemon: DaemonEnvironment,
    private val shutdownDaemon: ShutdownDaemon,
    /** JW-04 + V4-127: the booted config's identity (sha-256 of the parsed bytes, the resolved
     *  path) and what it declared, as one value. These were three separate parameters until
     *  2026-09-18, when the second of two unrelated rows took this constructor to 13 against the
     *  width ratchet's max of 12 — see BootedTopology.kt for why these three and not some other
     *  three. Still never the Topology object itself: only Daemon holds that. */
    private val topology: BootedTopology = BootedTopology(),
    refreshCall: TokenUrlRefreshCall = TokenUrlRefreshCall(CodexRefresh(daemon.log)::refresh),
    /** v0.4.0 shared MCP hosting knobs ([daemon] mcp_hosting / mcp_hosting_exclude). */
    private val mcpHosting: McpHostingSettings = McpHostingSettings(),
    private val clientVersions: ClientVersionTracker = ClientVersionTracker(),
    /** V4-136: the daemon's ONE compaction resolver, handed on to the control server so
     *  /api/compaction/instructions reports the resolver the daemon actually compacts with. */
    private val compactionInstructions: CompactionInstructions = CompactionInstructions(),
    /** The control listener a socket manager handed this process, when it did. */
) {
    // Views over [daemon], never copies: a stored copy would fix the value at construction.
    private val statePaths get() = daemon.statePaths
    private val config get() = daemon.config
    private val log get() = daemon.log
    private val boundary = DaemonBoundary()
    private val sessionWiring = ControlSessions(daemon)
    private val parts = ControlServerParts(daemon, topology)
    private val claudeLogin = ClaudeLoginSlot()

    /** LAN share: the commands this machine runs on another's heads, assigned by Daemon before [start] (the launch
     *  service asks them for a name no head here has). Null runs none. */
    internal var remoteCommands: RemoteCommands? = null

    /** The modes the daemon carries (modes/README.md), assigned by Daemon before [start]. Null serves none. */
    internal var modes: DaemonModes? = null

    /** Server mode (docs/specs/server-mode.md), assigned by Daemon before [start]; null answers its routes 409. */
    internal var serverMode: ServerModeSource? = null

    /** Claude Desktop's door (docs/specs/desktop-door.md), assigned by Daemon before [start]. */
    internal var desktop: splice.app.desktop.DaemonDesktop? = null

    /** The heads the Context Getter starts its gatherer on (docs/specs/harness.md, decision 9): handed to every head's
     *  harness before [start], and given the launch service [start] makes. */
    internal val gatherers = splice.app.head.LaunchedGatherers()

    /** Captures the owner only at send time, after launch composition has wired the live native places. */
    internal val credentialAccountNames = HeadDeps.CredentialAccountNames { key ->
        // The row records the account's ref, never its email or id (labels only, 2026-10-12).
        claudeLogin.owner?.accountForCredential(key)?.ref
    }

    /** Each head's sent credential digest, read by the same late-wired owner: which login carries that head, and
     *  which carries each session the request named. */
    internal val sentCredentials = HeadSentCredentials { head, session, key ->
        claudeLogin.owner?.sent(head, session, key)
    }

    /** 2026-09-22: every head's DISCOVERED models — Daemon.start() resolves them before any head is
     *  assembled, and each head's catalog reads its own through [buildInputs]. */
    internal val poolCatalogRosters = PoolCatalogRosters(
        topology.models.poolCatalogKeys,
        PoolModelSnapshots { providerAssembly.upstreamPools.modelSnapshot(it) },
    )
    internal val modelRosters = ModelRosters(
        statePaths,
        log,
        PoolAwareHeadModels(
            EndpointModels(
                log = log,
                added = AddedLoginHeaders(
                    statePaths.stateDir,
                    topology.declaredHeads,
                    nativeConfigDir = (statePaths.rootDir.parent ?: statePaths.rootDir)
                        .resolve(UserHome.CLAUDE_DIR),
                ),
            ),
            poolCatalogRosters,
        ),
    )

    // Held here so Daemon can drop the app.provider + spi imports (concentration, 2026-08-19).
    // probeScope is the daemon's OWN scope — ProviderAssembly must receive the SAME instance
    // stop() cancels; constructing a second one would leak prefetch coroutines.
    internal val signInPlanner = SignInPlanner()
    internal val buildInputs = HeadBuildInputs(config, signInPlanner, modelRosters)
    internal val probeScope = LifecycleScope(ProcessDispatchers().background())

    /** MCP hub step 6: the --plugin-dir-no-mcp verdicts and their check (ControlPluginFlags). */
    private val pluginFlags = ControlPluginFlags(daemon, probeScope)
    internal val pluginFlagChecks = pluginFlags.checks

    /** The daemon's one record of failed limits reads: each login's poller writes it, /api/accounts reads it. */
    internal val quotaReadFailures = QuotaReadFailures()

    /** The control server's owner from construction to the stop: see [ControlOwnership]. */
    internal val ownership = ControlOwnership(boundary, log, shutdownDaemon)
    private val claudeIdentities = splice.app.auth.claude.ClaudeIdentityRefresh(
        probeScope,
        ProcessDispatchers().io(),
        splice.app.auth.claude.ClaudeCredentialProfiles(statePaths.stateDir, log),
        splice.app.auth.claude.ClaudeProfileProbe(
            splice.usage.quota.ClientUserAgent(clientVersions::newestClaudeCodeUserAgent),
            log,
        ),
        log,
    )
    internal val providerAssembly = ProviderAssembly(
        statePaths,
        probeScope,
        log,
        refreshCall,
        claudeAccounts = ClaudeAccountWiring(
            statePaths,
            log,
            identities = claudeIdentities,
            nativePlaces = splice.accounts.claude.ClaudeLoginPlacesSource { claudeLogin.owner },
            declared = topology.declaredHeads,
        ),
    )

    /** The console's stores and its one publisher (ControlStores): Daemon hands [console] to HeadServerFactory before
     *  any head exists, and [start] hands the stores to the ControlServer. */
    private val stores = ControlStores(
        daemon,
        probeScope,
        modeServers = ModeServerNames { modes?.catalog?.modes?.map { it.manifest.server }?.toSet().orEmpty() },
    )
    internal val teams = stores.teams
    internal val budgets = stores.budgets
    internal val alerts = stores.alerts
    internal val perfRows = stores.perfRows
    internal val foregroundTools = stores.foregroundTools
    internal val modLaunches = stores.modLaunches
    internal val installedMods = stores.mods
    internal val modRunner = stores.modRunner
    internal val modProjects = stores.modProjects

    /** One view of name ownership and live servers for launches, Desktop and requests to /mcp. */
    internal val personMcpNames = stores.personMcpNames
    internal val ownMcp = ModMcp(modRunner, personMcpNames) { modes }
    private val ports = splice.app.control.ConsolePorts()
    private val modeHost = splice.app.modes.ModeHostServices(ports)
    internal fun attachModes(factory: splice.app.head.HeadServerFactory) {
        factory.modePolicies = modePolicies
        factory.lifecycleSource = modeLifecycle
    }
    internal fun attachModes(server: splice.app.server.DaemonServer) {
        server.policyResolver = modePolicies
        server.lifecycleSource = modeLifecycle
    }
    internal val modePolicies = splice.app.modes.ModePolicyResolver(splice.app.modes.ModesNow { modes }, log = log)
    internal val modeLifecycle = splice.app.modes.ModeLifecycleSource(
        splice.app.modes.ModesNow {
            modes
        },
        splice.app.modes.ModeLaunchLookup(modeHost::launch),
        log,
    )
    internal val modeLaunchClaims = splice.app.modes.ModeLaunchClaimer(splice.app.modes.ModesNow { modes }, log)
    private val mcp = ControlMcpWiring(daemon, mcpHosting, ownMcp, modePolicies)

    init {
        ports.modePolicies = modePolicies
        ports.modeLifecycle = modeLifecycle
        ports.modeLaunchClaims = modeLaunchClaims
    }
    private val health = ControlHealth(topology, clientVersions, mcp)

    internal val modSessions = stores.modSessions
    internal val modTurns = splice.app.mods.events.ModObservationGate(modSessions, stores.modTurns)
    internal val modTracking = splice.app.mods.ModSessionTracking(
        probeScope,
        stores.mods.presence,
        modSessions,
        modLaunches,
        statePaths.envReader(splice.app.daemon.SPLICE_SUCCEEDS).let { predecessor ->
            splice.app.mods.handover.ModHandoverStarts(predecessor != null, predecessor?.toLongOrNull())
        },
    ).also { modRunner.handoverStarts = it.starts }

    internal fun prepareModObservations(providers: Map<String, splice.core.topology.ProviderConfig>) {
        stores.rememberModCredentials(providers)
        modRunner.start(recoveredSessions = modTracking.ready)
    }
    internal val sessionFallbacks = stores.sessionFallbacks
    internal val playgroundProviders = stores.playgroundProviders
    internal val playground = stores.playground
    internal val console = stores.console

    internal var performance: splice.app.observability.PerfTelemetry? = null
        set(value) {
            field = value
            providerAssembly.performance = value
            mcp.observations = splice.control.mcp.observation.McpPerfRecorders { head ->
                value?.recorder?.takeIf { head in value.sources.heads() }
            }
        }

    /** gpt-speed: /fast and /ultrafast over the speeds every head's turns read ([ProviderAssembly.sessionSpeeds]). */
    private val speeds = LaunchSpeedWiring(providerAssembly.sessionSpeeds, modelRosters)

    /** The daemon's one LaunchService, built at [start]: it fills [claudeLogin] as it wires the Claude login arm. */
    private val launch = ControlLaunchWiring(
        daemon,
        topology,
        pluginFlags.holds,
        ClaudeLoginInputs(
            probeScope,
            splice.usage.quota.ClientUserAgent(clientVersions::newestClaudeCodeUserAgent),
            claudeIdentities,
            providerAssembly.claudePoolChanges,
            claudeLogin,
        ),
        ownMcp.jars,
    )

    internal fun cancelProbes() {
        probeScope.cancel()
        stores.webhooks.close()
    }

    /** The sockets a manager handed the daemon, assigned by Daemon before [start] (see [AdoptedServing]). The
     *  default binds the control port itself, which is every start without a socket manager. */
    internal var adopted: AdoptedServing = AdoptedServing()

    /** #523: the hand-over's two requests, assigned by Daemon before [start] and published to the lifecycle routes. */
    internal var handOver: HandOver? = null

    /** The console's sign-in and account edits in place of the daemon's own, assigned by Daemon before [start]; null
     *  keeps the daemon's own. */
    internal var accounts: ConsoleAccounts? = null

    /** The gateway's provider routes, assigned by Daemon before [start] and published to the lifecycle routes. */
    internal var gatewayRoutes: GatewayRoutes? = null

    /** Constructs and binds the control plane. Returns null (having already called
     *  [shutdownDaemon] and logged) when the bind fails — defense in depth for the
     *  restart-into-a-still-bound-port race (BS-4 DEFECT B): unlike a per-head start, an uncaught
     *  EADDRINUSE here (a prior daemon that freed the lock but not yet the control port) would
     *  crash the new daemon to /dev/null, leaving zero serving. Exit cleanly instead — Main's
     *  finally stops the heads we started and releases the lock.
     *
     *  A [controlPort] of 0 binds an OS-assigned port, read back from the returned server's
     *  [ControlServer.listeningPort]. The MCP endpoint prefix and the resume hook's port are built
     *  from the ARGUMENT before the bind, so 0 serves only callers that exercise neither — the
     *  wiring tests; the daemon always passes its configured port. */
    internal suspend fun start(
        controlPort: Int,
        heads: Map<String, ManagedHead>,
        failedHeads: FailedHeads,
        // Configured total so readyHeads + failedHeads == heads holds even when a head fails to
        // ASSEMBLE (it never enters `heads`) — review 2026-07-23.
        headCount: Int,
        probes: HeadProbeReadings,
    ): ControlServer? {
        // Knob.DEBUG is the daemon-wide verbose-logging switch (env CLAUDEX_DEBUG / CODEX_PROXY_DEBUG):
        // when it is on, the daemon marks its own log so the extra verbosity can be told apart. This
        // is the one production read of the knob — the accessor had no consumer before V4-110.
        if (config.getConfig().debug) log("[daemon] debug logging enabled\n")
        val home = statePaths.rootDir.parent ?: statePaths.rootDir
        val sharing = mcp.planner(controlPort)
        val mcpHost = mcp.host(home, sharing, heads.values.mapNotNull { it.launchSpec })
        providerAssembly.codeModeCatalogs.attach(mcpHost)
        val mcpServices = mcp.services(mcpHost, home)
        // One session source serves the sessions routes and the heads route's client pids. A session launched on a
        // door (this machine's, on this control port, or a `[remote.*]` one) is placed on it (door-sessions).
        val doors = LaunchDoors(topology.launches.remote, controlPort)
        val sessions = sessionWiring.source(home, heads, doors, console, foregroundTools)
        modRunner.attachSessions(ModCallRows(sessions, modLaunches, stores.modText, modSessions))
        val signals = health.signals(heads, sessions, probes, home)
        val guard = parts.guard()
        val listen = adopted.control(controlPort)
        val launcher = launcher(home, sharing, controlPort, heads)
        val srv = ControlServer(
            listen,
            heads,
            config,
            guard,
            log,
            readings = ControlReadings(
                health.report(heads, failedHeads, headCount, probes, signals),
                signals,
                // a provider served with no head is acted on by its key as a head is (control-acts-by-provider)
                ServedTargets { desktop?.servedProviders?.invoke().orEmpty().mapNotNull { it.target } },
            ),
            runtime = ControlRuntime(
                ports = ports,
                launchService = launcher,
                shutdownDaemon = shutdownDaemon,
                sessions = sessions,
                mcpHost = mcpHost,
                mcpServices = mcpServices,
                clientVersions = clientVersions,
            ),
            webhooks = stores.webhooks,
        )
        wireConsolePorts(srv)
        // Oct 19, 2026: the peer helpers and their journals, over the same store the guard admits peer keys from.
        parts.wirePeers(srv, guard, probeScope)
        parts.wireRestartSuccessor(srv, controlPort)
        return if (ownership.bind(srv, controlPort, listen.handOn(guard))) {
            modTracking.start()
            srv.also { mcp.onControlBound(mcpServices, probeScope, home, it.listeningPort, it.mcpHarnessSyncLock) }
        } else {
            null
        }
    }

    private fun launcher(home: Path, sharing: McpSharing, port: Int, heads: Map<String, ManagedHead>): LaunchService {
        val modMcp = ModMcpLaunch(ownMcp, modLaunches, sharing, statePaths.stateDir, log)
        return launch.service(
            home,
            sharing,
            port,
            mcp.hubLive,
            modLaunches,
            plugins = LaunchPlugins(
                peerLaunch = modMcp.asPeerLaunch(),
                remotes = remoteCommands,
                speeds = speeds.of(heads, desktop?.servedProviders),
                door = desktop?.claude,
            ),
        ).also { gatherers.attach(it, heads) }
    }

    /** Every port [srv] takes after construction, extracted out of [start] (LongMethod — the same
     *  reason ControlServer's own route table split into [ControlServer.consoleRoutes]).
     *
     *  V4-136: [compactionInstructions] is assigned HERE, immediately after construction, because a
     *  constructor parameter would widen ControlServer to 18 and the width ratchet forbids it. The
     *  compiler therefore cannot check this line, which is exactly why a pin exists: removing it
     *  must fail a test, not just leave the route answering its named 5xx in production.
     *
     *  V4-127/V4-137: [ConsoleWiring.wire]'s four ports carry the same hazard and the same pin
     *  (ConsoleWiringPinTest). V4-130/V4-131: the SAME stores/team store the heads already write through. V4-133:
     *  [ConsoleWiring.wireV4133] carries the same hazard for the budget/alert stores and the
     *  playground probe, and V4-239's [ConsoleWiring.wireVerbReads] for the models, trace and wire reads. */

    private fun wireConsolePorts(srv: ControlServer) {
        srv.ports.performance = performance
        performance?.let { srv.wirePerformance(it) }
        srv.ports.turns.codeMode = providerAssembly.codeModeControls
        srv.ports.turns.foreground = foregroundTools
        srv.ports.modLaunches = modLaunches
        providerAssembly.codeModeControls.liveness?.served = splice.app.mods.sessions.HeadlessSessionRows(srv.ports)
        srv.ports.compaction = compactionInstructions
        srv.ports.claudeLogins = claudeLogin.owner
        srv.ports.serverMode = serverMode
        srv.ports.desktop = desktop
        srv.ports.gatewayBooks = splice.app.control.GatewayBooksSource { desktop?.books().orEmpty() }
        srv.ports.modes = modes
        srv.ports.mods = stores.mods
        srv.ports.modRunner = modRunner
        srv.ports.quotaReadFailures = quotaReadFailures
        srv.ports.sessionFallbacks = sessionFallbacks
        srv.ports.lifecycle.keyRotation = KeyRotation(daemon.mgmtKey, daemon.mcpAccess, statePaths, log)
        srv.ports.lifecycle.handOver = handOver
        srv.ports.lifecycle.gatewayRoutes = gatewayRoutes
        providerAssembly.claudePoolChanges.onJoined = LoginJoined { head -> srv.sessionWake?.joined(head) }
        providerAssembly.claudePoolChanges.watch(probeScope, log)
        srv.ports.budgetSpending = console.budgets
        srv.ports.mcpInventory = mcp.inventory
        srv.ports.mcpSharing = mcp.sharing
        srv.ports.mcpAttached = mcp.attached
        ConsoleWiring.wire(srv, topology, modelRosters, statePaths.configBackupsDir, log)
        accounts?.let { srv.ports.accounts = it }
        srv.ports.activity = console.stores
        srv.ports.teams = teams
        srv.ports.sessionDriver = sessionWiring.driver()
        srv.ports.processes = ProcessReads { sessionWiring.processes() }
        ConsoleWiring.wireV4133(srv, budgets, alerts, playground)
        stores.loginAlerting(srv, topology).watch(probeScope)
        ConsoleWiring.wireVerbReads(srv, topology, statePaths, console)
        // A Claude head's add and remove go through folders splice owns, which the generic accounts port refuses
        // by kind. Wrapped AFTER ConsoleWiring.wire assigns that port, and reading the arm per call, so a daemon
        // with no Claude head wraps a port that simply never answers "client".
        srv.ports.accounts = srv.ports.accounts?.let { generic ->
            ClaudeAccountsArm(generic, ClaudeAccountsSource { claudeLogin.accounts })
        }
    }

    /** Pin the environment override to the live state directory, not its parent: the wrong parent
     *  mints a second management key and strands the daemon's prior history after restart. */
    internal fun successorStateDir(): Path = parts.successorStateDir()
}
