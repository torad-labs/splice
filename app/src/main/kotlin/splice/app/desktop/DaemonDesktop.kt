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
import splice.app.desktop.catalog.CatalogFile
import splice.app.desktop.catalog.DesktopCodeWindows
import splice.app.desktop.catalog.DesktopLineup
import splice.app.desktop.catalog.DesktopProviders
import splice.app.desktop.catalog.DoorCatalog
import splice.app.desktop.catalog.DoorPoolModels
import splice.app.desktop.catalog.GatewayModelPolicySource
import splice.app.desktop.catalog.GatewayModelPolicyStore
import splice.app.desktop.catalog.LineupDrift
import splice.app.desktop.catalog.PublishedCatalog
import splice.app.desktop.catalog.SelectorAliases
import splice.app.desktop.harness.DesktopHarnessFile
import splice.app.desktop.harness.DesktopHarnesses
import splice.app.desktop.harness.HarnessTarget
import splice.app.desktop.lane.ClaudeHeadLane
import splice.app.desktop.lane.TerminalDoor
import splice.app.desktop.record.DesktopKey
import splice.app.desktop.record.DesktopRecords
import splice.app.desktop.setup.DesktopAppLibrary
import splice.app.desktop.setup.DesktopAppMode
import splice.app.desktop.setup.DesktopPolicyLayers
import splice.app.desktop.setup.DesktopPolicyTarget
import splice.app.desktop.setup.DesktopPrograms
import splice.app.desktop.setup.DesktopSettingsFile
import splice.app.desktop.setup.DesktopSettingsTidy
import splice.app.desktop.setup.DesktopSwitch
import splice.app.desktop.setup.SeatdPresence
import splice.app.models.PoolCatalogRosters
import splice.app.provider.CredentialBeat
import splice.app.provider.CredentialChanged
import splice.app.provider.ModelRosters
import splice.app.provider.ServingProviders
import splice.client.desktop.DoorSelectors
import splice.client.desktop.GatewayModel
import splice.client.models.AnthropicTiers
import splice.core.model.ModelCatalog
import splice.core.topology.ProviderFamilyRule
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.head.HeadModels
import splice.http.RefusalVoice
import splice.http.relay.RelaySpeaker
import splice.lifecycle.seatd.SeatdInstaller
import splice.provider.antigravity.ANTIGRAVITY_KEY
import splice.share.relay.AuthenticatedRelay
import splice.share.server.ShareMachine
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey
import splice.storage.speed.SessionSpeeds
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessWaiter
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/** Re-queries Desktop-only providers (such as Antigravity) during an on-demand catalog refresh. */
internal fun interface DesktopRosterRefresh {
    suspend fun refresh()
}

internal class DaemonDesktop(
    internal val topology: Topology,
    internal val statePaths: StatePaths,
    private val log: LogSink,
    /** Where Claude Desktop keeps its 3P configuration (desktop-full): the person's own, but a test's fixture home. */
    private val library: DesktopAppLibrary = DesktopAppLibrary(),
    private val turnKey: TurnKey? = null,
    private val sessionSpeeds: SessionSpeeds? = null,
) : DesktopPolicyTarget, HarnessTarget {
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
        SelectorAliases(topology.providers.keys, topology.door.selectorPrefixes, topology.heads.values)

    /** `claude` on its head, which hands the door's models to the door (door-default, decision 9). */
    val headLane = ClaudeHeadLane(topology, aliases)

    /** The door and its switch once [open] has run; null before, which the routes answer as unavailable. */
    @Volatile
    var opened: DesktopService? = null
        private set

    /** The door's providers once [open] has run; null before. */
    @Volatile
    private var lineups: DesktopProviders? = null

    /** The gateway's served providers once [open] has run; null before. */
    @Volatile
    var servedProviders: ServingProviders? = null
        private set

    /** The providers only Desktop runs (Antigravity) once [open] has run; null before. */
    @Volatile
    private var desktopOnly: ServingProviders? = null

    @Volatile
    private var rosters: ModelRosters? = null

    /** Wired by Daemon once Antigravity is set up so on-demand refreshes also re-read agy. */
    @Volatile
    internal var onDemandDesktopRefresh: DesktopRosterRefresh? = null

    @Volatile
    private var door: String? = null
    private val io = ProcessDispatchers().io()
    private val publishing = Mutex()

    /** A republish a drifted lineup asked for is on its way: a drift read meanwhile asks for none, and a read after it
     *  asks again if the door still differs. */
    private val drifting = AtomicBoolean(false)

    /** The daemon's own scope, wired by Daemon before [open]: a door whose lineup drifted republishes on it. */
    @Volatile
    internal var background: CoroutineScope? = null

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
        this.servedProviders = providers
        this.desktopOnly = desktopOnly
        this.rosters = rosters
        withContext(io) { harnesses.publish() }
        this.lineups = lineups
        rosters.credentialChanged = CredentialChanged { republish() }
        val door = "http://127.0.0.1:$controlPort$DOOR_PATH"
        // A selector, by the prefixes the gateway reads as one provider's; an Anthropic ID never is one, whatever a
        // prefix looks like, since it is the person's own pick.
        val tiers = AnthropicTiers()
        val selectors = DoorSelectors { model -> tiers.tierOf(model) == null && aliases.of(model) != null }
        val tidy = DesktopSettingsTidy(DesktopSettingsFile(), records, selectors, log)
        val switch = DesktopSwitch(lineups, records, key, door, app, tidy, log).also {
            it.seatdInstalled = SeatdPresence { SeatdInstaller(statePaths.envReader).ready() }
        }
        switch.tidy()
        // Under the lock every republication takes: one a roster or a drift asks for while the door opens is written
        // before this one or after it, never between its catalog and Desktop's list.
        publishing.withLock {
            val snapshot = lineups.readSnapshot()
            publishCatalog(lineups, snapshot)
            this.door = door
            publish(door, lineups.withPublished(snapshot))
        }
        // Wired once the first catalog is published: a beat before it compared the logins with a catalog built for no
        // provider, said every provider signed in had drifted, and published a second time.
        rosters.credentialBeat = CredentialBeat {
            failures.said(LOGINS_NOT_CHECKED, Cancellables.runCatchingBestEffort { lineups.check() })
        }
        val (lane, terminal) = claude.open(lineups, door, controlPort = controlPort)
        headLane.open(lineups)
        val desktopCaller = DesktopCaller(key, records, log)
        val callers = listOf(desktopCaller, terminal)
        val doorway = DesktopDoor(callers, lineups, sessionSpeeds = sessionSpeeds, desktop = topology.desktop)
        team.open(lineups, topology)
        network.open(doorway, NetworkCaller(lane, machine), lane, PickerRows(claude::rows), machine)
        // desktop-remote-door: Claude (Splice) on another machine's door, through a relay that sends no key there.
        val speaker = RelaySpeaker(RefusalVoice(DESKTOP_ERROR_PREFIX), "desktop")
        val relay = AuthenticatedRelay(
            turnKey ?: TurnKey(MgmtKey(statePaths)),
        ).open(machine, log, speaker, ProcessWaiter())
        val remote = RemoteDoorRelay(desktopCaller, records, relay)
        opened = DesktopService(doorway, switch, lane, remote, lineups, records)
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
                val source = lineups ?: return@withLock
                val snapshot = source.readSnapshot()
                publishCatalog(source, snapshot)
                door?.let { publish(it, source.withPublished(snapshot)) }
            }
        }
    }

    /** The catalog built again from the providers signed in now. One that cannot be built (a fault in the build: a disk
     *  that refuses the file is CatalogFile's to say) is said once, and the door and Desktop's list go on with the
     *  catalog before. What it was built from is kept all the same (PublishedCatalog.builtFrom), so no read
     *  asks for it again until a provider signs in or out; thrown, it was a republish and an UNCAUGHT trace at every
     *  read. */
    private suspend fun publishCatalog(source: DesktopProviders, snapshot: DesktopLineup) =
        failures.said(CATALOG_NOT_PUBLISHED, Cancellables.runCatchingBestEffort { source.publish(snapshot) })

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
                val source = lineups ?: return@withLock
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
                publishCatalog(source, snapshot)
                door?.let { publish(it, source.withPublished(snapshot)) }
            }
        }
    }

    /** Re-writes the current model list and policy into every Desktop library pointing at [door], including newly
     *  created side-by-side (`library.beside()`) folders, without re-fetching upstream providers. */
    suspend fun publishAgain() {
        publishing.withLock {
            val source = lineups ?: return
            door?.let { publish(it, source.lineup()) }
        }
    }

    /** Re-queries every provider's live model endpoint (plus Antigravity when wired) and republishes the catalog. */
    suspend fun refreshModels() {
        rosters?.resolve()
        onDemandDesktopRefresh?.refresh()
        republish()
    }

    override fun antigravityServed(): Boolean? = desktopOnly?.invoke()?.any { it.key == ANTIGRAVITY_KEY }

    /** splice's policy for Desktop, the console's values among it (DesktopPolicyLayers). */
    override val policyLayers: DesktopPolicyLayers get() = library.layers

    /** The console's Desktop policy given to every Claude Desktop on the door, each key of [reset] put back to splice's
     *  policy, its model list as it stands; how many configurations changed, or null before [open]. A change is kept
     *  as a write of splice's configuration, so [restartPending] says Desktop has yet to read it. */
    override suspend fun publishPolicy(reset: Set<String>): Int? = publishing.withLock {
        val at = door ?: return@withLock null
        withContext(io) {
            val written = (listOf(library) + library.beside()).count { desktop ->
                // Claude (Splice) on another machine's door names the relay beside this door (desktop-remote-door).
                val doors = listOf(at, app.relay(at))
                val wrote = Cancellables.runCatchingCancellable {
                    doors.map { desktop.publish(it, reset = reset) }.any { it }
                }
                wrote.fold(
                    onSuccess = { it },
                    onFailure = {
                        log("[desktop] the policy was not written: ${SafeFailureText.render(it)}\n")
                        false
                    },
                )
            }
            if (written > 0) records.update { it.copy(configWrittenAt = Instant.now().toString()) }
            written
        }
    }

    /** Whether Claude Desktop, on splice's configuration, has not been reopened since splice last changed it, which it
     *  reads only at launch. A Desktop run beside the person's own (Claude (Splice)) counts as on splice's
     *  configuration when its library applies one on the door. Null when no Desktop is, where the door can't tell. */
    override fun restartPending(): Boolean? {
        app.relaunched()?.let { return !it }
        val at = door ?: return null
        return if (library.beside().any { it.onDoor(at) != null }) !records.get().seenSinceWritten() else null
    }

    override suspend fun gatewayModels(): List<GatewayModel> {
        val lineup = lineups?.lineup() ?: return emptyList()
        return DoorCatalog(lineup, topology.desktop).door
            .map { GatewayModel(it.desktopId, it.fact.label, it.provider.key) }
    }

    /** The published catalog's model list for a legacy head on [providerKey] whose own catalog is [headCatalog].
     *  Returns null before [open], or for a head that forwards each caller's own login (outside the door's catalog),
     *  so the head answers from its own live catalog in the same dual wire shape. */
    fun headModels(providerKey: String, headCatalog: ModelCatalog): HeadModels = HeadModels {
        val source = lineups ?: return@HeadModels null
        val lineup = source.lineup()
        if (lineup.leftOut.any { it.provider == providerKey && it.forwardsClientAuth }) return@HeadModels null
        DoorCatalog(lineup.serving { it.key == providerKey }).forHead(headCatalog)
    }

    /** The model list and splice's policy given to every Claude Desktop whose applied configuration points at [door]:
     *  the person's own, and each one run beside it on a config folder of its own. */
    private suspend fun publish(door: String, lineup: DesktopLineup) {
        val catalog = DoorCatalog(lineup, topology.desktop)
        val models = catalog.inferenceModels(records.get().defaultModel)
        withContext(io) {
            Cancellables.runCatchingCancellable {
                DesktopCodeWindows(statePaths.stateDir).publish(catalog)
            }.onFailure { log("[desktop] the window catalog was not written: ${SafeFailureText.render(it)}\n") }
            (listOf(library) + library.beside()).forEach { desktop ->
                Cancellables.runCatchingCancellable { desktop.publish(door, models) }
                    .onFailure { log("[desktop] the configuration was not written: ${SafeFailureText.render(it)}\n") }
            }
        }
    }
}

/** Where the door is answered on the control port. */
internal const val DOOR_PATH = "/door"

// What the log says when the catalog could not be built again, before why.
private const val CATALOG_NOT_PUBLISHED =
    "the model catalog was not published again; the door serves the one before, and no read asks for another " +
        "until a provider signs in or out"

// What the log says when the credential beat could not check the logins the door serves, before why.
private const val LOGINS_NOT_CHECKED =
    "the logins the door serves were not checked against its catalog; the next beat checks again"

/** Where the door was answered before it had two callers; it still is, for a Desktop set up then. */
internal const val DESKTOP_PATH = "/desktop"
