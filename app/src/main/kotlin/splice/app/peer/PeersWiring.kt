// NEW: Oct 19, 2026 (docs/specs/peer-messaging.md 7, package D): where the daemon builds peer messaging. The store is
// read once at boot from `<settings dir>/peers/`, which is absent until the first `splice peer register`, so a user who
// never registers one gets no file, no socket and no process: only the routes, which answer an empty list.
//
// Dec 21, 2026 (docs/peers.md, "Sessions on your other machines"): with `[share] enabled`, the daemon keeps a stand-in
// in the registry for each session on the owner's other machines; its places are built here, and the mount starts it.
package splice.app.peer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import splice.app.control.mount.ControlGuard
import splice.app.control.peer.PeersMount
import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.WallClock
import splice.sessions.note.PeerNoteSocket
import splice.sessions.peer.helper.HelperLog
import splice.sessions.peer.helper.PeerSockets
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.DesktopProjectDelivery
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peercontrol.ProcessSeatdCommandRunner
import splice.sessions.peercontrol.ProcessSeatdSubscribe
import splice.sessions.peercontrol.SeatdPeerBridge
import splice.sessions.peercontrol.SeatdSeatEvents
import splice.sessions.peercontrol.StandInPlaces
import splice.sessions.peerhost.PeerMailbox
import splice.sessions.peerhost.PeerPlaces
import splice.sessions.peerhost.PeerSupervisor
import splice.sessions.peerhost.owner.DesktopProjectChatDiscovery
import splice.sessions.registry.SessionSource
import splice.storage.process.LinuxProc
import splice.topology.TopologyLoader
import splice.upstream.codemode.ProcessDispatchers
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal class PeersWiring(
    private val env: EnvReader,
    private val policies: splice.control.mcp.McpPolicyLookup? = null,
) {

    /** The registered peers, under the folder holding splice.toml; reading a missing folder creates nothing. A folder
     *  that cannot be read boots with no peers and says so in [log], so no peer key opens a route until it is fixed.
     *  [reserved] is `[daemon] reserved_peer_names`, names a register is refused on top of the built-in ones. */
    fun store(log: LogSink, reserved: Set<String>): PeerStore {
        val store = PeerStore(settingsDir(), reservedNames = reserved)
        store.loadFailure?.let { log("peers: the peers folder could not be read, so no peer key is admitted: $it") }
        return store
    }

    /** The /api/peers routes over [store] and the session registry. [services] is read at each request, so the helper
     *  supervisor and the journal can be wired after the server is built; until then the routes that need them
     *  answer 503. */
    fun mount(
        store: PeerStore,
        sessions: SessionSource,
        guard: ControlGuard,
        log: LogSink,
        desktopDelivery: DesktopProjectDelivery? = null,
        services: PeerServiceSource,
    ): PeersMount {
        val outbox = PeerNoteSocket(ProcessDispatchers().io(), registryDirs = registryDirs())
        // The seats come from the subscription the services hold once the daemon starts them, else from `seatd list`.
        val seatd = SeatdPeerBridge(ProcessSeatdCommandRunner(env)) { services.services().seats }
        val parts = PeerParts(store, sessions, outbox, services, log, seatd = seatd, desktopDelivery = desktopDelivery)
        return PeersMount(parts, guard, policies)
            .also { it.startStandIns() }
    }

    /**
     * The helper supervisor and the journal over the same [store] the routes and the PEER door use. The supervisor
     * adopts the helpers still running, then reconciles every 10 s and at each seat seatd says ended, in [scope], which
     * the daemon cancels at stop; it holds seatd's event subscription while any peer is registered.
     * No store means no peers at all, and nothing is started. [slice] is the mcpSlice knob's slice, where the host's
     * scope runs under a unit. With [shareEnabled], the stand-ins for the sessions on the owner's other machines are
     * kept in [scope] too.
     */
    fun services(
        store: PeerStore?,
        stateDir: Path,
        slice: String,
        scope: CoroutineScope,
        log: LogSink,
        shareEnabled: Boolean = false,
    ): PeerServices {
        if (store == null) return PeerServices()
        val runtimeDir = resolveRuntimeDir(log)
        val places = PeerPlaces(settingsDir(), stateDir, registryDirs(), runtimeDir, slice)
        val runner = ProcessSeatdCommandRunner(env)
        val seats = SeatdSeatEvents(SeatdPeerBridge(runner), ProcessSeatdSubscribe(env), log)
        val seatd = SeatdPeerBridge(runner) { seats }
        val io = ProcessDispatchers().io()
        val supervisor = PeerSupervisor(store, places, env, io, log, seatd = seatd, seats = seats)
        scope.launch {
            DesktopProjectChatDiscovery(env, log).registerUnarchived(store)
            supervisor.run()
        }
        val standIns = if (shareEnabled) standInPlaces(runtimeDir, stateDir, scope) else null
        val mail = PeerMailbox(store, stateDir, log)
        return PeerServices(supervisor, mail, seats = seats, shareEnabled = shareEnabled, standIns = standIns)
    }

    /** Where the stand-ins live: Claude Code's registry and sockets folders, as a helper's, and a log in [stateDir]. */
    private fun standInPlaces(runtimeDir: Path?, stateDir: Path, scope: CoroutineScope): StandInPlaces {
        val user = System.getProperty("user.name").orEmpty()
        val uid = Cancellables.runCatchingCancellable { LinuxProc().takeIf { Files.exists(it.self) }?.uid() }
            .onFailure { HandledFailures.record("peers.stand_ins.read_uid", it) }.getOrNull()
        val log = HelperLog(stateDir.resolve(STAND_IN_LOG), WallClock { System.currentTimeMillis() })
        return StandInPlaces(
            registryDirs(),
            PeerSockets(runtimeDir, uid, user),
            UserHome.dir(env).toString(),
            log,
            user,
            scope,
        )
    }

    /** Where Claude Code's registry records sit; a send's key file and a receipt's are looked for here. */
    fun registryDirs(): List<Path> = listOf(UserHome.claudeDir(env).resolve("sessions"))

    /** Resolves `$XDG_RUNTIME_DIR`, falling back to `/run/user/<uid>` on Linux so sockets match Claude's folder. */
    private fun resolveRuntimeDir(log: LogSink): Path? {
        val explicit = env("XDG_RUNTIME_DIR")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        if (explicit != null) return explicit
        return Cancellables.runCatchingCancellable {
            val uid = LinuxProc().uid() ?: return null
            val candidate = Path.of("/run/user", uid.toString())
            val ok = Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS) &&
                Files.getOwner(candidate, LinkOption.NOFOLLOW_LINKS).name == System.getProperty("user.name").orEmpty()
            candidate.takeIf { ok }
        }.onFailure {
            log("[peers] runtime directory probe failed: ${SafeFailureText.render(it)}\n")
        }.getOrNull()
    }

    private fun settingsDir(): Path = TopologyLoader.configPath(env).toAbsolutePath().parent
}

// why: the counts and failures of the stand-ins' sockets, beside the daemon's other state; never a peer's folder name.
private const val STAND_IN_LOG = "peer-stand-ins.log"
