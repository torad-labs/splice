// NEW: the daemon assembly (P4-SUP) — one JVM hosting the control plane + every enabled head.
// Builds each head from topology (provider wired to its dialect + auth + stores), starts control
// :3096 and each head port. suspend all the way (the runBlocking bridge lives in Main); version
// handshake = /health version string equality (a daemon bump restarts all heads together — the
// documented change).
package splice.app

import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splice.accounts.signin.ConsoleAccounts
import splice.app.control.FailedHeads
import splice.app.control.HandOver
import splice.app.control.ManagedHead
import splice.app.control.perf.MetricsKey
import splice.app.daemon.BootedModelSources
import splice.app.daemon.BootedTopology
import splice.app.daemon.HeadCatalogs
import splice.app.daemon.LaunchTopology
import splice.app.daemon.TopologyWindows
import splice.app.desktop.DaemonDesktop
import splice.app.head.FollowedWindows
import splice.app.head.HEAD_STOP_BUDGET_MS
import splice.app.head.HeadAgentTools
import splice.app.head.HeadBoot
import splice.app.head.HeadCapabilities
import splice.app.head.HeadKeptFiles
import splice.app.head.HeadMcpServers
import splice.app.head.HeadModeHooks
import splice.app.head.HeadModelLists
import splice.app.head.HeadOthers
import splice.app.head.HeadProbes
import splice.app.head.HeadPromptInputs
import splice.app.head.HeadServerFactory
import splice.app.head.HeadServing
import splice.app.head.HeadShutdown
import splice.app.head.LaunchSpecFactory
import splice.app.head.ManagedHeadFactory
import splice.app.head.ServedProviderAssembly
import splice.app.head.books.QuotaPollSeams
import splice.app.provider.AntigravityJoin
import splice.app.provider.CredentialChanged
import splice.app.provider.LiveRosterCatalog
import splice.app.provider.ProviderBuild
import splice.app.server.DaemonServer
import splice.app.server.GatewayPeersWhenUp
import splice.app.share.DaemonRemotes
import splice.auth.ProviderHoldMigration
import splice.auth.claude.ClaudeAccountMigration
import splice.auth.claude.ClaudeLoginLocations
import splice.client.desktop.DesktopAppConfig
import splice.client.resume.originals.TranscriptOriginals
import splice.core.config.PROVIDER_LAYER_PREFIX
import splice.core.mcp.McpShareChoice
import splice.core.model.DesktopRosterRefresh
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.topology.TopologyKnobLayer
import splice.core.topology.gateway.BooksKeys
import splice.core.util.LogSink
import splice.core.version.ClientVersionTracker
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.setup.DesktopOwnMcp
import splice.desktop.setup.DesktopPolicyOverrides
import splice.desktop.setup.DesktopProfileSync
import splice.desktop.setup.SpliceDesktopMcp
import splice.diagnostics.probe.LocalWindowRefresh
import splice.harness.capabilities.HarnessInputs
import splice.harness.capabilities.HeadHarness
import splice.harness.capabilities.WorkerKeys
import splice.head.compact.CompactionTail
import splice.lifecycle.restart.ShutdownDaemon
import splice.modes.api.ModeCaller
import splice.modeshost.DaemonModes
import splice.modeshost.DeclaredExtensions
import splice.modeshost.ModeBoot
import splice.modeshost.ModeHooks
import splice.modeshost.ModeServerRoutes
import splice.modeshost.ModeTools
import splice.modeshost.ProjectTools
import splice.mods.events.ModSecretSources
import splice.oauth.codex.CodexRefresh
import splice.provider.antigravity.ANTIGRAVITY_KEY
import splice.share.client.RemoteTrees
import splice.share.server.JoinedProviders
import splice.share.server.ServerLogins
import splice.storage.compaction.CompactionInstructions
import splice.storage.compaction.SessionProject
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey
import splice.storage.retired.RetiredHeads
import splice.topology.TopologyLoader
import splice.topology.TopologySnapshot
import splice.topology.TopologyStatePaths
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.credentials.ApiKeyAuthProvider
import splice.usage.quota.ClientUserAgent
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.TimeUnit

internal data class DaemonStartup(
    val adopted: AdoptedServing = AdoptedServing(),
    val handOver: HandOver? = null,
    val modeBoot: ModeBoot? = null,
    val accounts: ConsoleAccounts? = null,
    val traceStores: splice.app.head.HeadTraceStores? = null,
    /** What splice.toml declares, which a later read of it is compared with, where the daemon runs less than that. */
    val declared: Topology? = null,
    val claudeLogins: ClaudeLoginLocations? = null,
)

public class Daemon internal constructor(
    /** What splice.toml says, less the parts a start left out. */
    topology: Topology,
    private val statePaths: StatePaths,
    private val log: LogSink = LogSink { System.err.print(it) },
    private val shutdownDaemon: ShutdownDaemon = ShutdownDaemon {},
    private val refreshCall: TokenUrlRefreshCall = TokenUrlRefreshCall(CodexRefresh(log)::refresh),
    // JW-04: the booted config identity (sha-256 of the parsed bytes + the resolved path).
    // Defaults keep every existing test constructor compiling; Main always passes both.
    private val topologyDigest: String = "",
    private val topologyPath: Path? = null,
    private val startup: DaemonStartup = DaemonStartup(),
) {
    internal val adopted get() = startup.adopted

    private val declared = startup.declared ?: topology

    /** What this daemon runs: splice.toml's topology, and each gateway it joins as one more provider. */
    private val running: Topology = JoinedProviders(ServerLogins(statePaths.serverLoginsDir)).with(topology)

    private fun modesFor(stores: ControlStores): DaemonModes? = startup.modeBoot?.let { boot ->
        DaemonModes(
            boot.fixed,
            running.modes,
            running.providers.keys.toList(),
            statePaths.stateDir,
            stores.personMcpNames,
            boot.externalSources,
            folder = boot.folder,
            projects = ProjectTools(statePaths, boot, stores.modRunner, log),
        )
    }

    /** `[server] drain_seconds` as booted, so [DaemonRun] scales its stop and handover deadlines to match (#885). */
    internal val serverDrainSeconds: Int get() = running.server.drainSeconds

    internal val modes: DaemonModes? get() = controlPlane.modes

    // Topology TOML ([daemon] + [defaults]) feeds the headOverrides layer so reasoning
    // display is operator-editable without recompiling. Env and runtime PATCH still win.
    // [heads.<key>.overrides] rides the per-head layer: heads share ONE ConfigService (one JVM,
    // unlike the Node lineage's process-per-head), so without this a knob tuned for one upstream
    // hit all of them — e.g. kimi's 40-min upstreamTimeoutMs also gave codex a 40-min ceiling.
    private val config = TopologyStatePaths(statePaths.envReader).settings(running, statePaths)
        .also { it.observeSnapshots(splice.upstream.memory.JvmHeap.budget) }
    private val mgmtKey = MgmtKey(statePaths)
    private val clientVersions = ClientVersionTracker()

    private val snapshot = topologyPath?.let {
        TopologySnapshot(it, TopologyLoader.LoadedTopology(topology, topologyDigest, declared = declared))
    }

    // Nov 12, 2026: the price table follows the project's main branch between releases (PriceRefresh). The table the
    // last refresh kept is taken here, before any catalog below takes a price, when it is not older than this build's.
    private val prices = LifecycleWiring.priceRefresh(statePaths, snapshot, log).also { it.seed() }

    /** The topology's directory: a relative `system_prompt_file` or `[compaction] file =` resolves
     *  against it. Hoisted above [controlPlane] (V4-136) because the shared compaction resolver
     *  below needs it, and that resolver is handed to the control plane. */
    private val topologyDir = (topologyPath ?: TopologyLoader.configPath(statePaths.envReader)).toAbsolutePath().parent

    /** V4-136: ONE compaction resolver, SHARED. The console route reports the resolver the daemon
     *  actually compacts with — including its live file cache — rather than a rebuilt copy that
     *  would agree with this one only by luck. Constructed once and handed to both [compactionTail]
     *  and [controlPlane], so there is no second instance to drift. */
    private val compactionInstructions =
        CompactionInstructions(running.compaction, topologyDir, log = log)

    /** V4-162: the context windows splice.toml declares, re-read while the daemon runs, and the
     *  version the control plane publishes as running. Hoisted above [controlPlane], which reports
     *  it; its catalogs resolve through [buildInputs] at re-read time, after start() built the heads. */
    private val topologyWindows: TopologyWindows = TopologyWindows(
        topologyPath,
        declared,
        topologyDigest,
        object : HeadCatalogs {
            override fun catalogFor(
                key: String,
                head: HeadConfig,
                provider: ProviderConfig,
                legacyKnobsGovern: Boolean,
            ) = buildInputs.catalogFor(key, head, provider, legacyKnobsGovern, applyLocalClamp = false)

            override fun servedCatalogFor(build: ProviderBuild, declared: Topology) =
                buildInputs.servedCatalog(build, declared, applyLocalClamp = false)
        },
        log,
        snapshot = snapshot,
        bootOff = running.off,
        compaction = compactionInstructions,
    )

    private val poolCatalogKeys = BooksKeys(running).poolCatalogKeys()
    private val controlPlane = ControlPlane(
        DaemonEnvironment(statePaths, config, mgmtKey, log),
        shutdownDaemon,
        // The booted config's identity and what it declared, as one value — three parameters until
        // the width ratchet caught this constructor at 13. declaredHeads is still built HERE and not
        // in ControlPlane, because this is the only place that holds the Topology: ControlPlane
        // carries the digest and the path, never the object, and a second read of the file the heads
        // were built from can diverge from it.
        BootedTopology(
            digest = topologyDigest,
            snapshot = snapshot,
            path = topologyPath,
            models = BootedModelSources(
                ModelsWiring.declaredHeads(running),
                poolCatalogKeys.filterValues { running.providers[it]?.discovery?.disabledByExclude != true },
            ),
            running = topologyWindows,
            alertCommand = running.daemon.alertCommand.orEmpty(),
            reservedPeerNames = running.daemon.reservedPeerNames.orEmpty().toSet(),
            launches = LaunchTopology(
                running.remote,
                running.harnessCatalog,
                (startup.claudeLogins ?: ClaudeLoginLocations(statePaths)).read(running),
                clientScripts = running.daemon.clientScripts != false,
            ),
            extensions = DeclaredExtensions(topologyPath, running.capabilities),
        ),
        refreshCall,
        mcpHosting = McpHostingSettings(share = McpShareChoice { topologyWindows.mcpShare }).with(running.daemon),
        clientVersions = clientVersions,
        compactionInstructions = compactionInstructions,
        performanceHeads = BooksKeys(running).read(),
        modeFactory = ControlModes(::modesFor),
        modSecrets = ModSecretSources(statePaths.envReader, providers = running.providers),
        rosterChanged = CredentialChanged { republishDesktop() },
    ).also {
        // `[server.probe]` and `[server.upstreams.<provider>]`: set before any head (and so any pool) is built.
        // Assigned rather than passed: every constructor between here and the pools is at its width ceiling.
        it.providerAssembly.upstreamPools.configure(
            running.server.probe,
            topologyDir,
            running.server.upstreams.keys,
        )
    }

    // The collaborators the file-level/same-file helpers became (Kotlin style law, 2026-08-15;
    // diffused into splice.app.head / splice.app.provider, 2026-08-17). All are stateless or hold
    // only their own probe bookkeeping; one instance each keeps the wiring readable.
    // #525: each head is started as soon as it is assembled (HeadBoot).
    private val headBoot = HeadBoot(
        HeadsStart { built, failed -> headProbes.startDaemonHeads(built, failed, controlPlane.probeScope, log) },
    )
    private val performance = controlPlane.performance
    private val headProbes = HeadProbes()
    private val headShutdown = HeadShutdown()

    // internal, not private: DaemonPerHeadConfigTest calls buildInputs.providerContext(...)
    // directly to pin that each head resolves against getConfig(key) — see HeadBuildInputs' KDoc.
    // Inferred so this file does not name HeadBuildInputs (concentration, 2026-08-19).
    internal val buildInputs get() = controlPlane.buildInputs

    // The directory a relative `file =` / `system_prompt_file =` resolves against: the topology's
    // own directory, so a config kept beside its text files moves as one unit.
    private val launchSpecFactory = LaunchSpecFactory(
        running,
        controlPlane.signInPlanner,
        mgmtKey,
        controlPlane.buildInputs,
    )

    // V4-130: ONE session-to-cwd resolver over every head's projects tree (then the vanilla one), for
    // both the compaction tail and the heads' prompt layers. The vanilla-only default missed every
    // headless session of a head that keeps its own tree.
    private val sessionProject = SessionProject(
        headProjectsDirs = launchSpecFactory.headProjectsTrees(),
        heap = splice.upstream.memory.JvmHeap.budget,
    )
    private val compactionTail = CompactionTail(compactionInstructions, sessionProject)

    /** Claude Desktop's Code tab (docs/specs/desktop-door.md): its door on the control port, and `splice desktop`. */
    private val desktop = DaemonDesktop(
        running,
        statePaths,
        log,
        DesktopAppLibrary(
            DesktopAppConfig(statePaths.envReader),
            // Read the same live servers that answer the bridge's requests.
            profileSync = DesktopProfileSync(
                statePaths.envReader,
                mcp = SpliceDesktopMcp(
                    statePaths.envReader,
                    pathsAt = statePaths,
                    own = DesktopOwnMcp(statePaths.stateDir, controlPlane.ownMcp),
                ),
            ),
            overrides = DesktopPolicyOverrides(statePaths.desktopPolicyOverridesFile),
            log = log,
        ),
        offParts = topologyWindows::off,
        turnKey = TurnKey(mgmtKey),
        sessionSpeeds = controlPlane.providerAssembly.sessionSpeeds,
        background = controlPlane.probeScope,
        onDemandDesktopRefresh = DesktopRosterRefresh { refreshDesktop() },
    )

    private suspend fun republishDesktop() {
        desktop.republish()
    }

    private suspend fun refreshDesktop() {
        antigravity.refresh(controlPlane.probeScope)
    }

    private val daemonStrip = running.daemon.systemPromptStripFor(
        topologyDir,
        readFile = splice.core.prompt.SystemPromptFileRead { Files.readString(it) },
    )

    private val headServerFactory =
        HeadServerFactory(
            config,
            mgmtKey,
            log,
            compactionTail,
            clientVersions,
            HeadPromptInputs(topologyDir, running.projects, sessionProject, daemonStrip),
            // V4-134: the control plane's publisher, so every head reports to the stores the console reads.
            console = controlPlane.console,
            adopted = adopted,
            others = HeadOthers(desktop.headLane::forHead),
            models = HeadModelLists(desktop::headModels),
            turnObservers = controlPlane.modTurns,
            modePolicies = controlPlane.modePolicies,
            lifecycleSource = controlPlane.modeLifecycle,
            credentialAccountNames = controlPlane.credentialAccountNames,
            sentCredentials = controlPlane.sentCredentials,
            performance = performance,
            capabilities = HeadCapabilities(
                running.capabilities,
                statePaths.headsDir,
                controlPlane.gatherers,
                HeadMcpServers(launchSpecFactory.headConfigDirs(), statePaths),
                // A gateway route is keyed `providers.<p>` where a head of an older splice.toml took the name p; its
                // modes are p's, switched under `[modes.<name>] heads.<p>`.
                HeadAgentTools { key ->
                    controlPlane.modes?.let { ModeTools(it, key.removePrefix(PROVIDER_LAYER_PREFIX)) }
                },
                hooks = HeadModeHooks { key ->
                    controlPlane.modes?.let { ModeHooks(it, key.removePrefix(PROVIDER_LAYER_PREFIX)) }
                },
            ),
        )
    private val managedHeadFactory = ManagedHeadFactory(
        statePaths = statePaths,
        providerAssembly = controlPlane.providerAssembly,
        serving = HeadServing(headServerFactory, controlPlane.playgroundProviders),
        launchSpecFactory = launchSpecFactory,
        log = log,
        quotaSeams = QuotaPollSeams(
            controlPlane.probeScope,
            log,
            // The probes present the Claude Code this daemon has actually seen, which is the identity Anthropic's
            // usage endpoint buckets by (ClaudeUsageProbe). One tracker, the same one every head observes into.
            clientUserAgent = ClientUserAgent(clientVersions::newestClaudeCodeUserAgent),
            readFailures = controlPlane.quotaReadFailures,
        ),
        perfSources = controlPlane.perfRows,
        sessionFallbacks = controlPlane.sessionFallbacks,
        traceStores = startup.traceStores ?: splice.app.head.HeadTraceStores(statePaths),
        keepsFiles = running.off.isNotEmpty(),
    )

    // #525 (Nov 13, 2026): the heads in splice.toml's order whatever order they were assembled in, and safe to read
    // while a later head is still being added, since a head now serves before the last one is assembled.
    private val headOrder = running.heads.keys.withIndex().associate { (index, key) -> key to index }
    private val heads = ConcurrentSkipListMap<String, ManagedHead>(
        compareBy<String> { headOrder[it] ?: Int.MAX_VALUE }.thenBy { it },
    )

    /** Every provider in splice.toml, served by the gateway on its own, with no head (gateway-no-heads). */
    private val providers = ServedProviderAssembly(
        running,
        buildInputs,
        managedHeadFactory,
        log,
        FollowedWindows { ctx, provider ->
            // A joined gateway is no provider of splice.toml's: its windows are the ones it lists.
            if (ctx.providerCfg.joined) return@FollowedWindows LiveRosterCatalog(ctx).attached()
            topologyWindows.attach(ctx, legacyKnobsGovern = false, servedAs = "$PROVIDER_LAYER_PREFIX$provider")
        },
    )

    /** The commands this machine runs on another machine's splice (`[remote.<command>]`). */
    private val remoteCommands = DaemonRemotes(running, statePaths.stateDir)

    /** Server mode: a team's keys and the listener that answers them, when splice.toml has a `[server]`. */
    private val server = DaemonServer(
        running,
        config,
        TurnKey(mgmtKey),
        log,
        statePaths.stateDir,
        topologyDir,
        controlPlane.providerAssembly.upstreamPools,
        policyResolver = controlPlane.modePolicies,
        lifecycleSource = controlPlane.modeLifecycle,
    )

    /** desktop-antigravity: Antigravity, a provider only Claude Desktop runs, once agy says what it offers; never asked
     *  while Antigravity is off: by the console's Desktop harnesses, else splice.toml's `[daemon] antigravity = false`
     *  (desktop-harnesses), read as the daemon starts. */
    private val antigravity = AntigravityJoin(
        config,
        log,
        enabled = desktop.harnesses.boot(),
        declared = running.declaresProvider(ANTIGRAVITY_KEY),
        policies = controlPlane.modePolicies.desktop(),
        modes = controlPlane.modes?.let { modes ->
            val inputs = HarnessInputs(
                emptyList(),
                null,
                WorkerKeys { env -> ApiKeyAuthProvider(env).keyNow() },
                tools = ModeTools(modes, ANTIGRAVITY_KEY),
                hooks = ModeHooks(modes, ANTIGRAVITY_KEY),
            )
            HeadHarness().direct(ANTIGRAVITY_KEY, inputs, log)
        },
        systemStrip = daemonStrip?.resolve()?.let { splice.core.prompt.ParagraphStrip(it.text, "daemon") },
    )
    private val stopLock = Mutex()
    private var stopped = false

    // #523: set once this daemon has handed over to the next one; its stop then closes only its heads.
    private var retired = false

    private suspend fun startRosters(legacySolo: Set<String>) {
        ClaudeAccountMigration(statePaths.stateDir, log).beforeDiscovery(running)
        ProviderHoldMigration(statePaths, log).beforePools(running)
        val rosterProviders = rosterProviders(legacySolo).filterKeys { it !in poolCatalogKeys }
        controlPlane.modelRosters.resolve(rosterProviders)
        controlPlane.modelRosters.start(
            controlPlane.probeScope,
            rosterProviders,
            firstModels(),
            desktop::checkLogins,
        )
    }

    public suspend fun start() {
        performance.start()
        // The key the operator's Prometheus scrapes /api/perf/metrics with, where it can be copied (exporters.md).
        if (config.getConfig().telemetryPrometheusEnabled) MetricsKey(mgmtKey).writeCredentials(statePaths, log)
        val cfg = config.getConfig()
        // TOML feeds ConfigService's topology layer; state/env/runtime override it consistently.
        // Resolved before the head loop so every launch recipe points at the actual listener.
        val controlPort = cfg.controlPort
        // Mods and control read the same live head map, including heads added as startup progresses.
        val sessions = controlPlane.sessions(heads, controlPort)
        controlPlane.prepareModObservations(sessions)
        // PER-HEAD BOOT ISOLATION (audit 2026-07-18): one head that fails to assemble (a valid
        // TOML the builder can't wire, e.g. a registered auth kind on an incompatible dialect) must
        // NOT abort the whole daemon with a stack trace to /dev/null. Log the degraded head and
        // serve the rest.
        // DR-80: the legacy single-head knobs may govern only the sole head of their kind — for
        // two-plus same-kind heads nothing was seeded, and the unconditional overwrite handed
        // every sibling the first head's (or the default) port/model/base.
        val legacySolo = TopologyKnobLayer(running).soleLegacyHeadKeys()
        // V4-260: a head removed from splice.toml leaves no compaction answers, code-mode state or
        // trace days behind; this start is the first moment it is known to be gone.
        // A command removed from Models is recorded as retired and keeps everything it wrote.
        val retiredHeads = RetiredHeads(statePaths.stateDir)
        // A command added back is no longer retired: its history joins it again, once.
        retiredHeads.all().filter { it.key in running.heads }.forEach { retiredHeads.rejoin(it.key) }
        val retired = retiredHeads.all().map { it.key }
        // The providers a gateway turn runs on keep their state under their own keys, which no head of that name held.
        val traces = HeadKeptFiles(statePaths, log, keeps = running.off.isNotEmpty()).ofRemovedHeads(running, retired)
        TranscriptOriginals(statePaths).sweep(log)
        // 2026-09-22: every head's endpoint is asked what it serves — all at once, bounded, before any
        // catalog exists — so each picker is its declared rows plus what its provider lists.
        startRosters(legacySolo)
        // Start heads BEFORE opening the control plane so a launch-shim that sees /health and
        // immediately POSTs /launch/<head> does not race a still-binding head (503 head is not
        // running) — the assembly starts each head through headProbes.startDaemonHeads, which binds
        // that head's port; controlPlane.start below binds the control port, so it must run after.
        val failed = assembleHeads(controlPort, legacySolo, traces)
        headProbes.startRuntimeWatch(
            running,
            controlPlane.probeScope,
            log,
            LocalWindowRefresh(controlPlane.buildInputs::refreshLocalModels),
        )
        val remotes = remoteCommands.remotes(
            RemoteTrees(launchSpecFactory::remoteTrees),
            launchSpecFactory.remotePolicy(),
        )
        // And the server listener, with its keys: `splice server key create` asks the control plane for them.
        server.open(
            heads,
            headServerFactory.served,
            desktop.team,
            modes?.let(::ModeServerRoutes),
            adopted.server(),
            GatewayPeersWhenUp(controlPlane.ownership::gatewayPeers),
        )
        openDesktop(controlPort)
        joinAntigravity()
        controlPlane.start(
            controlPort = controlPort,
            heads = heads,
            failedHeads = object : FailedHeads {
                override fun invoke(): Int = failed.size

                override fun reasons(): Map<String, String> = failed.toMap()
            },
            headCount = running.heads.size,
            probes = headProbes,
            sessions = sessions,
            services = ControlStart(adopted, startup.handOver, providers, remotes, server, desktop, startup.accounts),
        ) ?: return closeListeners()
        // The launch composition above wires Claude's native login places and publishes them into the provider's pool.
        // Publish the door's catalog and Desktop configuration again so a login usable at boot (Claude Code's own
        // login) is in the models and Desktop's list from the first read, not only after the next roster beat.
        desktop.republish()
        // MCP hub step 6: each installed Claude Code version's --plugin-dir-no-mcp verdict, checked in the background.
        controlPlane.pluginFlagChecks.request()
        prices.start()
        val degraded = if (failed.isEmpty()) "" else " DEGRADED=${failed.keys}"
        log("[daemon] up: control :$controlPort, heads ${heads.keys}$degraded\n")
    }

    private suspend fun openDesktop(controlPort: Int) {
        val changes = controlPlane.providerAssembly.upstreamPools.modelChanges
        val openingRevision = changes.value
        val openingMods = controlPlane.ownMcp.modNames(ModeCaller.DESKTOP.wire)
        antigravity.restore(controlPlane.probeScope)
        desktop.open(providers, antigravity, controlPort, controlPlane.modelRosters, controlPlane.poolCatalogRosters)
        modes?.folder?.let { folder ->
            controlPlane.probeScope.launch(ProcessDispatchers().io()) {
                folder.watch(log, controlPlane.installedMods, DesktopRosterRefresh { desktop.publishAgain() })
            }
        }
        controlPlane.probeScope.launch(ProcessDispatchers().io()) {
            controlPlane.ownMcp.publishChanges(DesktopRosterRefresh { desktop.publishAgain() }, initial = openingMods)
        }
        if (running.server.upstreams.isNotEmpty()) {
            controlPlane.probeScope.launch {
                // Do not miss a change during open; the publisher always reads the current snapshot.
                changes.dropWhile { it == openingRevision }.collect { desktop.republish() }
            }
        }
    }

    /** desktop-antigravity: Antigravity's models are asked of agy in the background, since agy asks Google for them;
     *  once they arrive Desktop's list is published again with them, and refreshed periodically afterwards. */
    private fun joinAntigravity() {
        controlPlane.probeScope.launch {
            if (antigravity.join(controlPlane.probeScope)) desktop.republish()
            antigravity.startRefresh(
                controlPlane.probeScope,
                splice.app.provider.AntigravityChanged { desktop.republish() },
            )
        }
    }

    /** Every endpoint asked what it serves: each head's provider by head key, and each provider the gateway serves with
     *  no head by the key its books live under. */
    private fun rosterProviders(legacySolo: Set<String>): Map<String, ProviderConfig> =
        running.heads.mapNotNull { (key, head) ->
            val declared = running.providers[head.provider] ?: return@mapNotNull null
            // The provider the head's turns dial, the legacy knob remap applied as its build applies it, so discovery
            // asks the endpoint the head will actually use.
            val effective = if (key in legacySolo) {
                buildInputs.resolveProviderConfig(declared, config.getConfig(key))
            } else {
                declared
            }
            key to effective.copy(picker = head.picker ?: effective.picker)
        }.toMap().let { heads ->
            heads + providers.rosterProviders().mapValues { (key, provider) ->
                val head = heads[key]
                val headDiscovers = head != null && head.discovery.enabled(head)
                if (provider.isLocal && headDiscovers) provider.copy(picker = true) else provider
            }
        }

    private fun firstModels(): Set<String> = providers.firstModels() + running.heads.mapNotNull { (key, head) ->
        val provider = running.providers[head.provider] ?: return@mapNotNull null
        key.takeIf { head.servedOn(provider).selectsFirstModel }
    }

    /** Assembles every head and starts each one as it is built (HeadBoot), then the gateway's providers over the books
     *  the heads built first, one runtime each ([traces], the trace keys a removed head left kept). #525: the first
     *  heads serve before the last is assembled, and no re-read of splice.toml runs until every head and every served
     *  provider has attached to it. */
    private suspend fun assembleHeads(
        controlPort: Int,
        legacySolo: Set<String>,
        traces: Set<String>,
    ): Map<String, String> {
        topologyWindows.assembling = true
        try {
            return headBoot.assembleDaemonHeads(running, statePaths, heads, log) { key, head, providerCfg ->
                val legacy = key in legacySolo
                val ctx = buildInputs.providerContext(key, head, providerCfg, legacyKnobsGovern = legacy)
                // V4-162: attached before assembly, so every holder of the catalog (provider, launch spec,
                // statusline) reads the windows splice.toml declares NOW.
                managedHeadFactory.assembleHead(topologyWindows.attach(ctx, legacy), controlPort)
            }.also { providers.open(traces) }
        } finally {
            topologyWindows.assembling = false
        }
    }

    /** #523: the hand-over to the next daemon, which is the stop below with one difference: a head whose provider
     *  can finish an answer beside another daemon keeps the turns already answering. Everything else this process
     *  holds that the next daemon needs is closed here, in the stop's own order (the control server, the probes and
     *  sign-ins, the performance recorder), but for what rides on the control server, which
     *  stops first, and the control server's engine: here it stops taking connections, and it stops in [finish]. When
     *  this returns the caller releases the daemon lock and the next daemon boots; [finish] then waits for the kept
     *  turns. Returns how many were kept.
     *
     *  The probe scope ends here although kept turns are still streaming, which the stop never allows. It has to: a
     *  login's renewal and an open sign-in are the next daemon's from the hand-over on, and two daemons renewing one
     *  login would spend its refresh token twice. So a kept turn cannot renew its login in this process. It needs
     *  to only for a second upstream attempt after its token ran out, and that attempt fails here. */
    public suspend fun retire(): Int = stopLock.withLock {
        if (stopped || retired) return@withLock 0
        // A hosted MCP child takes up to two seconds to die. It dies first, while the heads still take turns: after
        // them, that wait was part of the stretch in which no daemon serves (2.4 to 2.5 s of it in eight of the
        // thirteen hand-overs of Nov 12, 2026).
        controlPlane.ownership.quiet()
        // The mods stop after that wait: a turn taken during it is offered their tools and can call them.
        controlPlane.modRunner.beginHandover(config.getConfig().controlPort, mgmtKey)
        headProbes.fenceStarts()
        controlPlane.ownership.fence()
        retireListeners()
        headProbes.closeStarts()
        val routes = heads.values.map { it.head } + providers.running()
        val kept = headShutdown.retireHeads(routes, HEAD_STOP_BUDGET_MS, log) {
            controlPlane.ownership.leave()
        }
        val handedOver = System.nanoTime()
        controlPlane.modLaunches.stop()
        controlPlane.modTracking.stop()
        controlPlane.modRunner.leave(controlPlane.modSessions.confirmations)
        val chats = antigravity.retire()
        closeBackground(HANDOVER_RECORDS_MS)
        // #525 (2026-11-13): the lock is freed when this returns, and the next daemon boots from there. No line said
        // how long this daemon still held it: the stretch from the heads' hand-over to the next daemon's first line
        // read 0.22 s at one restart of that day and 0.44 s at the next two, and nothing told this daemon's part of
        // it from the next one's.
        val closedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - handedOver)
        log("[daemon] retire: background work closed ${closedMs}ms after the heads; the lock is freed next\n")
        retired = true
        kept + chats
    }

    /** Finish retained replies (heads, providers, Antigravity Door chats and any adopted team server listener) before
     *  closing the old control engine. No daemon lock is held while they end. */
    public suspend fun finish(withinMs: Long) {
        val routes = heads.values.map { it.head } + providers.running()
        val began = System.nanoTime()
        try {
            supervisorScope {
                val serverFinish = launch { server.finish(withinMs) }
                val antigravityFinish = launch { antigravity.finish(withinMs) }
                headShutdown.finishHeads(routes, withinMs, log)
                antigravityFinish.join()
                serverFinish.join()
            }
        } finally {
            controlPlane.ownership.close()
            val closedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
            log("[daemon] retire: control closed ${closedMs}ms after the lock was freed\n")
            controlPlane.modRunner.stop("handover")
        }
    }

    public suspend fun stop(): Unit = stopLock.withLock {
        if (!stopped) {
            // Both fences first and without waiting: a stop cut short by its deadline while a head start holds the
            // gate must still keep startup from starting a head or binding the control port after it. [stopped] is set
            // at the END, so a pass that was cut short is finished by the next call, never taken for done.
            headProbes.fenceStarts()
            controlPlane.ownership.fence()
            // No other machine's turn starts on a head that is about to drain. Server mode's drain (#791, #885,
            // `[server] drain_seconds`) runs here while the heads still serve the turns it waits for. When
            // `drain_seconds` is positive, Main scaled the cooperative cap by that drain + close margin so the server
            // gets its full drain and the heads still keep [HEAD_STOP_BUDGET_MS] afterward.
            val began = System.nanoTime()
            if (!retired) closeListeners() else server.close(drain = false)
            val listenersMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)

            // Heads stop in PARALLEL under a phase DEADLINE, then control stops — see
            // [HeadShutdown.stopHeads]. The supervisor scope + stopFailureHandler live there so an
            // exception escaping one head's stop (a type outside runCatchingDaemonBoundary's list)
            // can't cancel the siblings' drains/flushes nor skip control.stop — it surfaces on
            // stderr/daemon.log instead of the JVM default, a black hole once production redirects
            // stderr to /dev/null.
            headProbes.closeStarts()
            val routes = heads.values.map { it.head } + providers.running()
            val headBudgetMs = if (running.server.drainSeconds > 0 && !retired) {
                HEAD_STOP_BUDGET_MS
            } else {
                (HEAD_STOP_BUDGET_MS - listenersMs).coerceAtLeast(0L)
            }
            headShutdown.stopHeads(routes, headBudgetMs, log) { controlPlane.ownership.close() }
            controlPlane.modLaunches.stop()
            controlPlane.modTracking.stop()
            controlPlane.modRunner.stop()

            // A daemon that handed over closed these then, before the next daemon opened its own.
            if (!retired) closeBackground(Long.MAX_VALUE)
            antigravity.close()
            stopped = true
        }
    }

    /** Hand-over counterpart to [closeListeners]: pauses an adopted team server listener without draining behind the
     *  daemon lock (closing a self-bound one so the next daemon can bind it). */
    private suspend fun retireListeners() {
        server.retire()
    }

    /** The listener that brings other machines' turns to the heads here: server mode's. */
    private suspend fun closeListeners() {
        server.close()
    }

    /** What runs beside the heads, closed once the heads no longer take turns. Probe cancellation runs AFTER the
     *  heads have drained: the probe scope is the scope ProviderAssembly hands every provider, so cancelling it first
     *  means a SingleFlight token refresh raised by a turn still streaming inside the drain is cancelled by a job
     *  that turn does not own — a foreign CancellationException in a live turn. The performance recorder waits for its
     *  queued writes for [recordsMs] at most. */
    private suspend fun closeBackground(recordsMs: Long) {
        prices.close()
        headProbes.stop()
        managedHeadFactory.closeEvidenceLoads()
        controlPlane.cancelProbes()
        performance.close(recordsMs)
        topologyWindows.close()
    }
}

// why: no daemon serves until the retiring one lets go, and a close takes about 0.1 s. On Dec 22, 2026 a busy disk held
// one for 11 s. Writes still queued after this land while the kept turns finish.
private const val HANDOVER_RECORDS_MS = 1_000L
