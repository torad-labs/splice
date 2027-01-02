// NEW: desktop-door (docs/specs/desktop-door.md); gateway-no-heads. The daemon's part of Claude Desktop's door: the
// door itself, the switch `splice desktop` drives, and what `splice desktop` says. Built with the daemon and opened
// once its providers are up, on the control port, so the door's address is the same at every start. At each start,
// before the routes serve, what an older splice's `splice desktop on` wrote into `~/.claude/settings.json` is taken out
// (DesktopSwitch.tidy).
//
// The door serves every provider in splice.toml itself: a turn is handed to the provider's own serving, and no head is
// read or relayed to. door-default (docs/specs/door-default.md): the terminal's `claude` is the door's second caller
// (TerminalDoor). Decision 9: `claude` on its head hands the door's models to the door (ClaudeHeadLane).
package splice.app.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.accounts.status.CommandLoginCatalog
import splice.app.models.PoolCatalogRosters
import splice.app.provider.ModelRosters
import splice.app.provider.ServingProviders
import splice.client.desktop.DoorSelectors
import splice.client.desktop.GatewayModel
import splice.client.models.AnthropicTiers
import splice.core.model.DesktopRosterRefresh
import splice.core.model.ModelCatalog
import splice.core.topology.ProviderFamilyRule
import splice.core.topology.SwitchedOff
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.WallClock
import splice.desktop.DESKTOP_ERROR_PREFIX
import splice.desktop.DOOR_PATH
import splice.desktop.DesktopCaller
import splice.desktop.DesktopDoor
import splice.desktop.DesktopService
import splice.desktop.FailureSaidOnce
import splice.desktop.NetworkCaller
import splice.desktop.NetworkDoor
import splice.desktop.PickerRows
import splice.desktop.RemoteDoorRelay
import splice.desktop.TeamDoor
import splice.desktop.catalog.CatalogFile
import splice.desktop.catalog.DesktopCodeWindows
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DesktopProviders
import splice.desktop.catalog.DoorCatalog
import splice.desktop.catalog.DoorPoolModels
import splice.desktop.catalog.GatewayModelPolicySource
import splice.desktop.catalog.GatewayModelPolicyStore
import splice.desktop.catalog.LineupDrift
import splice.desktop.catalog.PublishedCatalog
import splice.desktop.catalog.SelectorAliases
import splice.desktop.harness.DesktopHarnessFile
import splice.desktop.harness.DesktopHarnesses
import splice.desktop.harness.HarnessTarget
import splice.desktop.lane.ClaudeHeadLane
import splice.desktop.lane.TerminalDoor
import splice.desktop.record.DesktopKey
import splice.desktop.record.DesktopRecords
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.setup.DesktopAppMode
import splice.desktop.setup.DesktopPolicyLayers
import splice.desktop.setup.DesktopPolicyTarget
import splice.desktop.setup.DesktopPrograms
import splice.desktop.setup.DesktopRuntime
import splice.desktop.setup.DesktopSettingsFile
import splice.desktop.setup.DesktopSettingsTidy
import splice.desktop.setup.DesktopSwitch
import splice.desktop.steer.ActiveDesktopInput
import splice.desktop.steer.DesktopProjectOrigin
import splice.desktop.steer.DesktopSteer
import splice.desktop.steer.DesktopSteerMod
import splice.desktop.steer.GatewayTurnOwner
import splice.desktop.steer.HelperGateway
import splice.desktop.steer.ProjectOrigin
import splice.desktop.steer.SignedSteerPaths
import splice.desktop.steer.SignedSteerVerifier
import splice.head.HeadModels
import splice.http.RefusalVoice
import splice.http.relay.RelaySpeaker
import splice.lifecycle.seatd.SeatdInstaller
import splice.provider.antigravity.ANTIGRAVITY_KEY
import splice.provider.antigravity.door.DoorInput
import splice.share.relay.AuthenticatedRelay
import splice.share.server.ShareMachine
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey
import splice.storage.speed.SessionSpeeds
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessWaiter
import java.nio.file.FileSystemException
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal fun interface DesktopOffParts {
    operator fun invoke(): List<SwitchedOff>
}

internal class DaemonDesktop(
    internal val topology: Topology,
    internal val statePaths: StatePaths,
    private val log: LogSink,
    /** Where Claude Desktop keeps its 3P configuration (desktop-full): the person's own, but a test's fixture home. */
    private val library: DesktopAppLibrary = DesktopAppLibrary(),
    private val turnKey: TurnKey? = null,
    private val sessionSpeeds: SessionSpeeds? = null,
    private val background: CoroutineScope? = null,
    private val onDemandDesktopRefresh: DesktopRosterRefresh? = null,
    private val offParts: DesktopOffParts = DesktopOffParts { topology.off },
    /** The time the steer mailbox reads for its records and polls. */
    private val steerClock: WallClock = WallClock(System::currentTimeMillis),
) : DesktopPolicyTarget, HarnessTarget, CommandLoginCatalog {
    fun off() = offParts()

    private val key = DesktopKey(statePaths.desktopKeyFile, log)
    private val records = DesktopRecords(statePaths.desktopFile, log)

    /** Opt-in per-provider model serving policy for `/door/v1/models` (defaults to latest per family). */
    val modelPolicies = GatewayModelPolicyStore(statePaths.stateDir, log)

    /** Which program each Desktop session runs on, by model prefix, for every provider in splice.toml and Antigravity
     *  (desktop-harnesses). */
    override val harnesses = DesktopHarnesses(
        DesktopHarnessFile(statePaths.desktopHarnessesFile),
        topology.providers.mapValues { (key, provider) -> ProviderFamilyRule().of(key, provider) },
        topology.daemon.antigravity,
        topology.harnessCatalog,
        log,
    )

    /** What splice changes in Claude Desktop: its configuration in Desktop's library and the helper that names. */
    private val app = DesktopAppMode(
        records,
        library,
        DesktopPrograms(statePaths.stateDir, statePaths.envReader),
        topology.desktop,
    )

    /** The terminal's `claude` on this door. */
    val claude = TerminalDoor(topology, statePaths, log, turnKey)

    /** The door as another machine reaches it through the share listener (door-network). */
    val network = NetworkDoor()

    /** The door as a keyed team reaches it through the team listener (gateway-no-heads). */
    val team = TeamDoor()

    /** What reads an old selector as a provider's: the gateway's own table, built from splice.toml. */
    private val aliases =
        SelectorAliases(
            topology.providers.keys,
            topology.door.selectorPrefixes,
            topology.heads.values,
            topology.offProviders,
        )

    /** `claude` on its head, which hands the door's models to the door (door-default, decision 9). */
    val headLane = ClaudeHeadLane(topology, aliases)

    /** The door and its switch once [open] has run; null before, which the routes answer as unavailable. */
    @Volatile
    var opened: DesktopService? = null
        private set

    private data class Publication(
        val providers: ServingProviders,
        val desktopOnly: ServingProviders,
        val rosters: ModelRosters,
        val lineups: DesktopProviders,
        val door: String,
    )

    /** Readers see all sources together, and only after the initial catalog and picker have been published. */
    @Volatile
    private var publication: Publication? = null
    val servedProviders: ServingProviders? get() = publication?.providers
    private val io = ProcessDispatchers().io()
    private val publishing = Mutex()

    /** A republish a drifted lineup asked for is on its way: a drift read meanwhile asks for none, and a read after it
     *  asks again if the door still differs. */
    private val drifting = AtomicBoolean(false)

    /** Each thing that can fail at every beat or read, said once until it succeeds again. */
    private val failures = FailureSaidOnce(log)

    /** The gateway's books of every provider it serves (GatewayBooks), once [open] has run; none before. */
    fun books(): List<splice.app.control.GatewayBooks> = servedProviders?.invoke().orEmpty().mapNotNull { it.books }

    /** The door on [controlPort], serving [providers], with the model catalog of the providers signed in now published
     *  before any route serves it, and again whenever [rosters] ask a provider's list with a new credential or a login
     *  or a context window drifts from it, which [rosters]' credential beat checks too. Claude Desktop's lists also
     *  carry [desktopOnly]'s models, which only its launcher runs (desktop-antigravity). */
    suspend fun open(
        providers: ServingProviders,
        desktopOnly: ServingProviders,
        controlPort: Int,
        rosters: ModelRosters,
        poolRosters: PoolCatalogRosters,
        projectOrigin: ProjectOrigin = DesktopProjectOrigin(),
        gatewayOwns: GatewayTurnOwner = GatewayTurnOwner { false },
    ) {
        val machine = ShareMachine(log).name()
        val catalog = PublishedCatalog(CatalogFile(statePaths.modelCatalogFile, log), io)
        val pools = DoorPoolModels(topology.providers, poolRosters)
        val lineups = DesktopProviders(
            providers,
            desktopOnly,
            aliases,
            catalog,
            GatewayModelPolicySource(modelPolicies::get),
            pools,
            LineupDrift { _, _ -> drifted() },
        )
        withContext(io) { harnesses.publish() }
        val door = "http://127.0.0.1:$controlPort$DOOR_PATH"
        // A selector, by the prefixes the gateway reads as one provider's; an Anthropic ID never is one, whatever a
        // prefix looks like, since it is the person's own pick.
        val tiers = AnthropicTiers()
        val selectors = DoorSelectors { model -> tiers.tierOf(model) == null && aliases.of(model) != null }
        val tidy = DesktopSettingsTidy(DesktopSettingsFile(), records, selectors, log)
        val runtime = DesktopRuntime(app) { SeatdInstaller(statePaths.envReader).onMachine() != null }
        val switch = DesktopSwitch(lineups, records, key, door, runtime, tidy, log)
        switch.tidy()
        // Under the lock every republication takes: one a roster or a drift asks for while the door opens is written
        // before this one or after it, never between its catalog and Desktop's list.
        publishing.withLock {
            val first = Publication(providers, desktopOnly, rosters, lineups, door)
            publishCatalog(first, lineups.readSnapshot())
            publication = first
        }
        val (lane, terminal) = claude.open(lineups, door, controlPort = controlPort)
        headLane.open(lineups)
        val desktopCaller = DesktopCaller(key, records, log, servers = { app.servers()?.names })
        val callers = listOf(desktopCaller, terminal)
        val xdgConfig = statePaths.envReader("XDG_CONFIG_HOME")
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let(Path::of)
            ?: splice.core.config.UserHome.dir().resolve(".config")
        val steerPaths = SignedSteerPaths(statePaths.stateDir, xdgConfig)
        val steer = DesktopSteer(
            statePaths.desktopSteerFile,
            SignedSteerVerifier(steerPaths.keyPaths()),
            steerPaths,
            steerClock,
            projectDirectory = statePaths.projectInbox,
            gatewayOwns = gatewayOwns,
            gateway = object : ActiveDesktopInput {
                override fun forSession(session: String): DoorInput? = matches(session).singleOrNull()

                override fun matches(session: String): List<DoorInput> =
                    desktopOnly().filterIsInstance<ActiveDesktopInput>().flatMap { it.matches(session) }
            },
        )
        if (controlPort > 0) {
            withContext(io) { DesktopSteerMod(statePaths, steerPaths, log).lay(controlPort) }
        }
        val doorway = DesktopDoor(
            callers,
            lineups,
            sessionSpeeds = sessionSpeeds,
            desktop = topology.desktop,
            helpers = steer.projects?.let { HelperGateway(it.coordinator, steerClock, projectOrigin) },
        )
        team.open(lineups, topology)
        network.open(doorway, NetworkCaller(lane, machine), lane, PickerRows(claude::rows), machine)
        // desktop-remote-door: Claude (Splice) on another machine's door, through a relay that sends no key there.
        val speaker = RelaySpeaker(RefusalVoice(DESKTOP_ERROR_PREFIX), "desktop")
        val relay = AuthenticatedRelay(
            turnKey ?: TurnKey(MgmtKey(statePaths)),
        ).open(machine, log, speaker, ProcessWaiter())
        val remote = RemoteDoorRelay(desktopCaller, records, relay)
        opened = DesktopService(doorway, switch, lane, remote, lineups, records, steer)
    }

    /** Command credentials live in memory. No login file change will publish them before the next list read.
     *  Join any in-flight publication and recheck under its lock, without querying upstream model endpoints. */
    override suspend fun publishLoginChanges() {
        failures.said(LOGINS_NOT_CHECKED, Cancellables.runCatchingBestEffort { republishIfDrifted() })
    }

    suspend fun checkLogins() {
        val source = publication?.lineups ?: return
        failures.said(LOGINS_NOT_CHECKED, Cancellables.runCatchingBestEffort { source.check() })
    }

    /** The model catalog built again from the providers signed in now and served from here on: a provider's credential
     *  changed (a sign-in, a sign-out, a key set), or Antigravity joined. Nothing before [open]. One publication at a
     *  time, catalog and Desktop's settings together, so the last one written is always read from the newest state. */
    suspend fun republish() {
        // Run to its end whoever asked. A turn waiting on a new credential's list (ModelRosters.awaitCurrent) and a
        // console refresh ask from a call their caller can hang up on; cut off there, the publication left the catalog
        // and Desktop's list of before while PublishedCatalog.builtFrom already named the providers of now, so no read
        // or beat asked for it again.
        withContext(NonCancellable) {
            publishing.withLock {
                val active = publication ?: return@withLock
                publishCatalog(active, active.lineups.readSnapshot())
            }
        }
    }

    /** The catalog built again from the providers signed in now. One that cannot be built (a fault in the build: a disk
     *  that refuses the file is CatalogFile's to say) is said once, and the door and Desktop's list go on with the
     *  catalog before. What it was built from is kept all the same (PublishedCatalog.builtFrom), so no read
     *  asks for it again until a provider signs in or out; thrown, it was a republish and an UNCAUGHT trace at every
     *  read. */
    private suspend fun publishCatalog(active: Publication, snapshot: DesktopLineup) {
        failures.said(CATALOG_NOT_PUBLISHED, Cancellables.runCatchingBestEffort { active.lineups.publish(snapshot) })
        publish(active.door, active.lineups.withPublished(snapshot))
    }

    /** The door read other providers signed in, or other windows, than its catalog was built from: a login went
     *  missing or came back with no credential file changing, or a context window moved (an edit to splice.toml, a
     *  window a local runtime serves), and no roster recheck republished. Published again off the read or the beat
     *  that noticed, one at a time; a door opened without a [background] scope (a test's) only reads on. */
    private fun drifted() {
        val scope = background ?: return
        if (!drifting.compareAndSet(false, true)) return
        // Cleared on completion, not in a finally: a launch the scope cancels before it starts runs no finally.
        scope.launch { republishIfDrifted() }.invokeOnCompletion { drifting.set(false) }
    }

    /** Re-checks drift under the publication lock before logging or publishing: a read that overlapped an in-flight
     *  publication sees the freshly published baseline here and exits without an extra identical republish. */
    private suspend fun republishIfDrifted() {
        withContext(NonCancellable) {
            publishing.withLock {
                val active = publication ?: return@withLock
                val source = active.lineups
                val snapshot = source.readSnapshot()
                val now = source.windowsOf(snapshot)
                val builtFrom = source.builtFrom()
                if (now == builtFrom) return@withLock
                val out = (builtFrom.keys - now.keys).sorted()
                val back = (now.keys - builtFrom.keys).sorted()
                val what = if (out.isEmpty() && back.isEmpty()) {
                    val moved = now.filter { (key, windows) -> builtFrom[key] != windows }.keys.sorted()
                    "the context windows of $moved differ from the published catalog"
                } else {
                    "signed in now differs from the published catalog (out: $out, in: $back)"
                }
                log("[models] $what; publishing again\n")
                publishCatalog(active, snapshot)
            }
        }
    }

    /** Re-writes the current model list and policy into every Desktop library pointing at the door, including newly
     *  created side-by-side (`library.beside()`) folders, without re-fetching upstream providers. Answers each library
     *  that could not be written, with why. */
    suspend fun publishAgain(): List<String> = publishing.withLock {
        val active = publication ?: return@withLock emptyList()
        publish(active.door, active.lineups.lineup())
    }

    /** Re-queries every provider's live model endpoint (plus Antigravity when wired) and republishes the catalog. */
    suspend fun refreshModels() {
        publication?.rosters?.resolve()
        onDemandDesktopRefresh?.refresh()
        republish()
    }

    override fun antigravityServed(): Boolean? =
        publication?.desktopOnly?.invoke()?.any { it.key == ANTIGRAVITY_KEY }

    /** splice's policy for Desktop, the console's values among it (DesktopPolicyLayers). */
    override val policyLayers: DesktopPolicyLayers
        get() = library.layers.beside(publication?.door?.let(::appliedOn))

    /** The configuration a Claude Desktop applies on [door] now: the person's own Desktop's, or that of one run beside
     *  it; null when none does. */
    private fun appliedOn(door: String): JsonObject? =
        (listOf(library) + library.beside()).firstNotNullOfOrNull { desktop ->
            Cancellables.runCatchingCancellable { (desktop.onDoor(door) ?: desktop.onDoor(app.relay(door)))?.second }
                .onFailure { log("[desktop] ${desktop.config.library} was not read: ${SafeFailureText.render(it)}\n") }
                .getOrNull()
        }

    /** The console's Desktop policy given to every Claude Desktop on the door, each key of [reset] put back to splice's
     *  policy, its model list as it stands; how many configurations changed, or null before [open]. A change is kept
     *  as a write of splice's configuration under a revision of its own, so [restartPending] says Desktop has yet to
     *  read it. */
    override suspend fun publishPolicy(reset: Set<String>): Int? = publishing.withLock {
        val at = publication?.door ?: return@withLock null
        withContext(io) {
            val written = write(at, models = null, reset)
            if (written.refused.isNotEmpty()) throw FileSystemException(written.refused.joinToString("; "))
            written.changed
        }
    }

    /** The door's [models], where they are given, and splice's policy written into every Claude Desktop's applied
     *  configuration on [door], or on the relay beside it (Claude (Splice) on another machine's door,
     *  desktop-remote-door). One that can't be written is said, and the rest are still written. Each key of [reset],
     *  and each one an earlier publication could not give everywhere, goes back to splice's policy, and they are kept
     *  for the next publication while a configuration can't be written: unlike a value set in the console, a reset is
     *  held nowhere else. A policy change, now ([models] null) or owed since one was refused, is written under a new
     *  revision, recorded only once a configuration carries it: Desktop could never send one that none does. */
    private fun write(door: String, models: JsonArray?, reset: Set<String> = emptySet()): Written {
        val before = records.get()
        val policyChange = models == null || before.policyOwed
        val revision = if (policyChange) UUID.randomUUID().toString() else before.configRevision
        val due = before.policyResets + reset
        val refused = mutableListOf<String>()
        val changed = (listOf(library) + library.beside()).count { desktop ->
            Cancellables.runCatchingCancellable {
                desktop.publish(door, models, due, revision) ||
                    desktop.publish(app.relay(door), reset = due, revision = revision)
            }.onFailure {
                val why = "${desktop.config.library} was not written: ${SafeFailureText.render(it)}"
                refused += why
                log("[desktop] $why\n")
            }.getOrDefault(false)
        }
        if (policyChange) {
            val owed = refused.isNotEmpty()
            Cancellables.runCatchingCancellable {
                records.update {
                    it.copy(
                        policyOwed = owed,
                        policyResets = if (owed) due else emptySet(),
                        configWrittenAt = if (changed > 0) Instant.now().toString() else it.configWrittenAt,
                        configRevision = if (changed > 0) revision else it.configRevision,
                    )
                }
            }.onFailure {
                val why = "the policy change was not recorded: ${SafeFailureText.render(it)}"
                refused += why
                log("[desktop] $why\n")
            }
        }
        return Written(changed, refused)
    }

    /** What one publication came to: how many configurations [changed], and each file it could not write, with why. */
    private data class Written(val changed: Int, val refused: List<String>)

    /** Whether Claude Desktop, on splice's configuration, has not been reopened since splice last changed it, which it
     *  reads only at launch. A Desktop run beside the person's own (Claude (Splice)) counts as on splice's
     *  configuration when its library applies one on the door. Null when no Desktop is, where the door can't tell. */
    override fun restartPending(): Boolean? {
        app.relaunched()?.let { return !it }
        val at = publication?.door ?: return null
        return if (library.beside().any { it.onDoor(at) != null }) !records.get().seenSinceWritten() else null
    }

    override suspend fun gatewayModels(): List<GatewayModel> {
        val lineup = publication?.lineups?.lineup() ?: return emptyList()
        return DoorCatalog(lineup, topology.desktop).door
            .map { GatewayModel(it.desktopId, it.fact.label, it.provider.key) }
    }

    /** The published catalog's model list for a legacy head on [providerKey] whose own catalog is [headCatalog].
     *  Returns null before [open], or for a head that forwards each caller's own login (outside the door's catalog),
     *  so the head answers from its own live catalog in the same dual wire shape. */
    fun headModels(providerKey: String, headCatalog: ModelCatalog): HeadModels = HeadModels {
        val source = publication?.lineups ?: return@HeadModels null
        val lineup = source.lineup()
        if (lineup.leftOut.any { it.provider == providerKey && it.forwardsClientAuth }) return@HeadModels null
        DoorCatalog(lineup.serving { it.key == providerKey }).forHead(headCatalog)
    }

    /** The model list and splice's policy given to every Claude Desktop whose applied configuration points at [door]:
     *  the person's own, and each one run beside it on a config folder of its own. Answers each library that could not
     *  be written, with why. */
    private suspend fun publish(door: String, lineup: DesktopLineup): List<String> {
        val catalog = DoorCatalog(lineup, topology.desktop)
        val models = catalog.inferenceModels(records.get().defaultModel)
        return withContext(io) {
            Cancellables.runCatchingCancellable {
                DesktopCodeWindows(statePaths.stateDir).publish(catalog)
            }.onFailure { log("[desktop] the window catalog was not written: ${SafeFailureText.render(it)}\n") }
            write(door, models).refused
        }
    }
}

// What the log says when the catalog could not be built again, before why.
private const val CATALOG_NOT_PUBLISHED =
    "the model catalog was not published again; the door serves the one before, and no read asks for another " +
        "until a provider signs in or out"

// What the log says when the credential beat could not check the logins the door serves, before why.
private const val LOGINS_NOT_CHECKED =
    "the logins the door serves were not checked against its catalog; the next beat checks again"
