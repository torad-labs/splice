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
import splice.app.control.AccountPortsWiring
import splice.app.control.ConsolePortsWiring
import splice.app.control.ConsoleTurnPortsWiring
import splice.app.control.ControlOwnership
import splice.app.control.ControlReadings
import splice.app.control.ControlRuntime
import splice.app.control.ControlServer
import splice.app.control.FailedHeads
import splice.app.control.GatewayBooksSource
import splice.app.control.GatewayPortsWiring
import splice.app.control.GatewayRoutes
import splice.app.control.HandOver
import splice.app.control.KeyRotation
import splice.app.control.LiveConsoleWiring
import splice.app.control.ManagedHead
import splice.app.control.ModPortsWiring
import splice.app.control.ObservationPortsWiring
import splice.app.control.ProcessReads
import splice.app.control.ServerModeSource
import splice.app.control.SessionPortsWiring
import splice.app.control.UsagePortsWiring
import splice.app.daemon.BootedTopology
import splice.app.head.HeadProbeReadings
import splice.app.head.LaunchSpeedWiring
import splice.app.models.PoolAwareHeadModels
import splice.app.models.PoolCatalogRosters
import splice.app.models.PoolModelSnapshots
import splice.app.mods.mcp.ModMcp
import splice.app.mods.mcp.ModMcpLaunch
import splice.app.provider.ClaudeAccountWiring
import splice.app.provider.HeadBuildInputs
import splice.app.provider.ModelRosters
import splice.app.provider.ProviderAssembly
import splice.app.provider.ServedTargets
import splice.auth.EndpointModels
import splice.auth.SignInPlanner
import splice.auth.claude.AddedLoginHeaders
import splice.auth.claude.ClaudeAccountsArm
import splice.auth.claude.ClaudeAccountsSource
import splice.auth.claude.ClaudeLoginOwner
import splice.auth.claude.LoginJoined
import splice.core.config.UserHome
import splice.core.topology.LaunchDoors
import splice.core.usage.QuotaReadFailures
import splice.core.version.ClientVersionTracker
import splice.head.HeadDeps
import splice.launch.RemoteCommands
import splice.launch.recipe.LaunchPlugins
import splice.launch.recipe.LaunchService
import splice.lifecycle.restart.ShutdownDaemon
import splice.modeshost.DaemonModes
import splice.mods.run.ModCallRows
import splice.oauth.codex.CodexRefresh
import splice.storage.compaction.CompactionInstructions
import splice.upstream.LifecycleScope
import splice.upstream.codemode.ProcessDispatchers
import java.nio.file.Path

internal fun interface ControlModes {
    fun create(stores: ControlStores): DaemonModes?
}

internal data class ControlStart(
    val adopted: AdoptedServing = AdoptedServing(),
    val handOver: HandOver? = null,
    val routes: GatewayRoutes? = null,
    val remotes: RemoteCommands? = null,
    val server: ServerModeSource? = null,
    val desktop: splice.app.desktop.DaemonDesktop? = null,
    val accounts: ConsoleAccounts? = null,
    val books: GatewayBooksSource = GatewayBooksSource { desktop?.books().orEmpty() },
)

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
    performanceHeads: Set<String> = emptySet(),
    modeFactory: ControlModes = ControlModes { null },
    telemetry: splice.usage.observability.PerfTelemetry? = null,
) {
    // Views over [daemon], never copies: a stored copy would fix the value at construction.
    private val statePaths get() = daemon.statePaths
    private val config get() = daemon.config
    private val log get() = daemon.log
    private val boundary = DaemonBoundary()
    private val sessionWiring = ControlSessions(daemon)
    private val parts = ControlServerParts(daemon, topology)
    private val claudeLogin = ClaudeLoginSlot()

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
    private val claudeIdentities = splice.auth.claude.ClaudeIdentityRefresh(
        probeScope,
        ProcessDispatchers().io(),
        splice.auth.claude.ClaudeCredentialProfiles(statePaths.stateDir, log),
        splice.auth.claude.ClaudeProfileProbe(
            splice.usage.quota.ClientUserAgent(clientVersions::newestClaudeCodeUserAgent),
            log,
        ),
        log,
    )

    /** The console's stores and its one publisher (ControlStores): Daemon hands [console] to HeadServerFactory before
     *  any head exists, and [start] hands the stores to the ControlServer. */
    private val stores = ControlStores(
        daemon,
        probeScope,
        modeServers = ModeServerNames(::modeServers),
    )
    private fun modeServers() = modes?.catalog?.modes?.map { it.manifest.server }?.toSet().orEmpty()

    internal val modes: DaemonModes? = modeFactory.create(stores)
    internal val teams = stores.teams
    internal val budgets = stores.budgets
    internal val alerts = stores.alerts
    internal val perfRows = stores.perfRows
    internal val foregroundTools = stores.foregroundTools
    internal val modLaunches = stores.modLaunches
    internal val installedMods = stores.mods
    internal val modRunner = stores.modRunner
    internal val modProjects = stores.modProjects

    internal val performance = telemetry ?: splice.usage.observability.PerfTelemetry(
        config,
        performanceHeads,
        perfRows,
        alerts,
        log,
        createIdentity = splice.app.observability.PerfBuildIdentity::create,
    )

    internal val providerAssembly = ProviderAssembly(
        statePaths,
        probeScope,
        log,
        refreshCall,
        performance = performance,
        claudeAccounts = ClaudeAccountWiring(
            statePaths,
            log,
            identities = claudeIdentities,
            nativePlaces = splice.accounts.claude.ClaudeLoginPlacesSource { claudeLogin.owner },
            declared = topology.declaredHeads,
        ),
    )

    /** One view of name ownership and live servers for launches, Desktop and requests to /mcp. */
    internal val personMcpNames = stores.personMcpNames
    internal val ownMcp = ModMcp(modRunner, personMcpNames) { modes }
    private val modeHost = splice.modeshost.ModeHostServices(modLaunches)
    internal val modePolicies = splice.modeshost.ModePolicyResolver(splice.modeshost.ModesNow { modes }, log = log)
    internal val modeLifecycle = splice.modeshost.ModeLifecycleSource(
        splice.modeshost.ModesNow {
            modes
        },
        splice.modeshost.ModeLaunchLookup(modeHost::launch),
        log,
    )
    internal val modeLaunchClaims = splice.modeshost.ModeLaunchClaimer(splice.modeshost.ModesNow { modes }, log)
    private val mcp = ControlMcpWiring(daemon, mcpHosting, ownMcp, modePolicies, topology.snapshot) { head ->
        performance.recorder.takeIf { head in performance.sources.heads() }
    }

    internal val modSessions = stores.modSessions
    internal val modTurns = splice.mods.events.ModObservationGate(modSessions, stores.modTurns)
    internal val modTracking = splice.mods.ModSessionTracking(
        probeScope,
        stores.mods.presence,
        modSessions,
        modLaunches,
        statePaths.envReader(splice.app.daemon.SPLICE_SUCCEEDS).let { predecessor ->
            splice.mods.handover.ModHandoverStarts(predecessor != null, predecessor?.toLongOrNull())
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
        services: ControlStart = ControlStart(),
    ): ControlServer? {
        // Knob.DEBUG is the daemon-wide verbose-logging switch (env CLAUDEX_DEBUG / CODEX_PROXY_DEBUG):
        // when it is on, the daemon marks its own log so the extra verbosity can be told apart. This
        // is the one production read of the knob — the accessor had no consumer before V4-110.
        if (config.getConfig().debug) log("[daemon] debug logging enabled\n")
        val home = statePaths.rootDir.parent ?: statePaths.rootDir
        val sharing = mcp.planner(controlPort)
        val bound = mcp.host(home, sharing, heads.values.mapNotNull { it.launchSpec })
        providerAssembly.codeModeCatalogs.attach(bound.host)
        val mcpServices = mcp.services(bound, home)
        val health = ControlHealth(topology, clientVersions, bound.verdict)
        // One session source serves the sessions routes and the heads route's client pids. A session launched on a
        // door (this machine's, on this control port, or a `[remote.*]` one) is placed on it (door-sessions).
        val doors = LaunchDoors(topology.launches.remote, controlPort)
        val sessions = sessionWiring.source(home, heads, doors, console, foregroundTools)
        modRunner.attachSessions(ModCallRows(sessions, modLaunches, stores.modText, modSessions))
        val signals = health.signals(heads, sessions, probes, home)
        val guard = parts.guard()
        val listen = services.adopted.control(controlPort)
        val launcher = launcher(home, bound, controlPort, heads, services)
        // The launch service wires the Claude login arm, which is what fills the slot: read the owner here, beside the
        // call that fills it, so a reordering of this function fails with this sentence instead of a null far below.
        val claudeOwner = checkNotNull(claudeLogin.owner) { "the launch service fills the Claude login slot" }
        val srv = ControlServer(
            listen,
            heads,
            config,
            guard,
            log,
            ports = consolePorts(services, bound, controlPort, claudeOwner),
            peerServices = parts.peers(guard, probeScope),
            snapshot = topology.snapshot,
            readings = ControlReadings(
                health.report(heads, failedHeads, headCount, probes, signals),
                signals,
                // a provider served with no head is acted on by its key as a head is (control-acts-by-provider)
                ServedTargets { services.desktop?.servedProviders?.invoke().orEmpty().mapNotNull { it.target } },
            ),
            runtime = ControlRuntime(
                launchService = launcher,
                shutdownDaemon = shutdownDaemon,
                sessions = sessions,
                mcpHost = bound.host,
                mcpServices = mcpServices,
                clientVersions = clientVersions,
            ),
            webhooks = stores.webhooks,
        )
        providerAssembly.codeModeControls.liveness?.served =
            splice.mods.sessions.HeadlessSessionRows { srv.ports.modLaunches }
        providerAssembly.claudePoolChanges.onJoined = LoginJoined { head -> srv.sessionWake?.joined(head) }
        providerAssembly.claudePoolChanges.watch(probeScope, log)
        stores.loginAlerting(srv, topology).watch(probeScope)
        return if (ownership.bind(srv, controlPort, listen.handOn(guard))) {
            modTracking.start()
            srv.also { mcp.onControlBound(mcpServices, probeScope, home, it.listeningPort, it.mcpHarnessSyncLock) }
        } else {
            null
        }
    }

    private fun launcher(
        home: Path,
        bound: ControlMcp,
        port: Int,
        heads: Map<String, ManagedHead>,
        services: ControlStart,
    ): LaunchService {
        val sharing = bound.host.sharing
        val modMcp = ModMcpLaunch(ownMcp, modLaunches, sharing, statePaths.stateDir, log)
        return launch.service(
            home,
            sharing,
            port,
            bound.live,
            modLaunches,
            plugins = LaunchPlugins(
                peerLaunch = modMcp.asPeerLaunch(),
                remotes = services.remotes,
                speeds = speeds.of(heads, services.desktop?.servedProviders),
                door = services.desktop?.claude,
            ),
        ).also { gatherers.attach(it, heads) }
    }

    private fun consolePorts(
        services: ControlStart,
        bound: ControlMcp,
        controlPort: Int,
        claudeOwner: ClaudeLoginOwner,
    ): LiveConsoleWiring {
        val wiring = ConsolePortsWiring(topology, modelRosters, statePaths.configBackupsDir, log)
        val generic = services.accounts ?: wiring.accounts()
        return LiveConsoleWiring(
            mod = ModPortsWiring(installedMods, modRunner, modLaunches),
            session = SessionPortsWiring(
                stores.activity,
                teams,
                sessionWiring.driver(),
                ProcessReads { sessionWiring.processes() },
                sessionFallbacks,
                compactionInstructions,
            ),
            observation = ObservationPortsWiring(
                performance,
                ConsoleTurnPortsWiring(
                    console.providerTraces,
                    providerAssembly.codeModeControls,
                    foregroundTools,
                    console.liveTurns,
                    console.replies,
                ),
                console.wires,
                statePaths.traceDir,
                statePaths,
                services.books,
            ),
            usage = UsagePortsWiring(
                budgets,
                alerts,
                stores.spending,
                bound.inventory,
                bound.host.sharing,
                bound.attached,
            ),
            account = AccountPortsWiring(
                ClaudeAccountsArm(generic, ClaudeAccountsSource { claudeLogin.accounts }),
                claudeOwner,
                wiring.keys(),
                quotaReadFailures,
                topology.declaredHeads,
                topology.snapshot?.let(ModelsWiring::localRuntimes),
            ),
            setup = wiring.setup(
                KeyRotation(daemon.mgmtKey, daemon.mcpAccess, statePaths, log),
                services.handOver,
                services.routes,
                parts.successor(controlPort),
                playground,
            ),
            gateway = GatewayPortsWiring(
                modePolicies,
                modeLaunchClaims,
                modes,
                services.desktop,
                services.server,
            ),
        )
    }

    internal fun successorStateDir(): Path = parts.successorStateDir()
}
