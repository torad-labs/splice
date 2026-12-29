// NEW: what the peer route tests share: an outbox that keeps what it was given, one frame read off a real socket, and
// the routes' parts over one running helper and one Claude Code session.
package splice.app.control.peer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.sessions.peer.helper.HelperFile
import splice.sessions.peer.helper.HelperFiles
import splice.sessions.peer.helper.PeerStateFiles
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerStore
import splice.sessions.peer.store.SendOutcome
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peerhost.PeerMailbox
import splice.sessions.peerhost.PeerPlaces
import splice.sessions.peerhost.PeerSupervisor
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.upstream.codemode.ProcessDispatchers
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path

/** The peer whose helper runs in [peerParts], and the session its registry holds. */
internal const val PEER = "harbor"
internal const val SEAT = "0a8e7c2b-5d14-4f3a-9b61-2c7e8d9f0a1b"
internal const val SEAT_NAME = "walk-a"

private const val FRAME_WAIT_MS = 5_000L

/** Takes every message, keeping whom it was for and who sent it. No send through it answers a message, so it gives
 *  back no receipt. */
internal class RecordingOutbox : PeerOutbox {
    val sent = mutableListOf<Pair<SessionRecord, PeerSender>>()

    override suspend fun send(target: SessionRecord, text: String, sender: PeerSender, msgId: String?): SendOutcome {
        sent += target to sender
        return SendOutcome.Submitted(msgId ?: "msg-1")
    }

    override suspend fun receipt(
        toAddress: String,
        origMsgId: String,
        status: DeliveryStatus,
        detail: String?,
        sender: PeerSender,
    ): Boolean = false
}

/** The last frame one sender wrote to [server] before it closed its side. */
internal suspend fun oneFrame(server: ServerSocketChannel): JsonObject = withTimeout(FRAME_WAIT_MS) {
    val bytes = runInterruptible(Dispatchers.IO) {
        server.accept().use { Channels.newInputStream(it).readAllBytes() }
    }
    Json.parseToJsonElement(bytes.decodeToString().trim().lines().last()).jsonObject
}

/** The routes' parts as the daemon wires them, with [inbox] where frames leave: [PEER]'s helper.json names this
 *  process as its running helper, and the session [SEAT] is the one registration in the sessions folder. */
internal fun peerParts(dir: Path, store: PeerStore, inbox: PeerOutbox, log: LogSink): PeerParts {
    val state = dir.resolve("state")
    val sessions = Files.createDirectories(dir.resolve("sessions"))
    val pid = ProcessHandle.current().pid()
    Files.writeString(sessions.resolve("$pid.json"), registration(pid, dir.resolve("cc-socks/$pid.sock")))
    val helpers = HelperFiles()
    val me = helpers.self(now = 0L)
    val helper = HelperFile(me.pid, me.procStart, "$dir/run/$PEER.sock", me.startedAt, version = "test")
    helpers.write(PeerStateFiles(state, PEER), helper)
    val places = PeerPlaces(dir.resolve("settings"), state, listOf(sessions), runtimeDir = null)
    val supervisor = PeerSupervisor(store, places, EnvReader { null }, ProcessDispatchers().io(), log)
    val services = PeerServices(supervisor, PeerMailbox(store, state, log))
    val registry = SessionRegistry(sessions, RouteOfPid { SessionRoute.Unknown })
    return PeerParts(store, registry, inbox, PeerServiceSource { services }, log)
}

/** The session's registration as Claude Code writes one: a session, not a peer, so it keeps no ids. */
private fun registration(pid: Long, socket: Path): String = buildJsonObject {
    put("pid", pid)
    put("sessionId", SEAT)
    put("name", SEAT_NAME)
    put("kind", "interactive")
    put("version", "2.1.310")
    put("peerProtocol", 1)
    put("messagingSocketPath", socket.toString())
}.toString()
