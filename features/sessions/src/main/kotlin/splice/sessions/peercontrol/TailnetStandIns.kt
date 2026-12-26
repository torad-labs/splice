// NEW: sessions on the owner's machines, as if local, in Claude Code's own tools (docs/peers.md, "Sessions on your
// other machines"; docs/specs/door-network.md decision 7, Dec 21, 2026). For each live session on another of this
// machine's owner's machines, the daemon keeps a stand-in here, the way a named peer's helper stands in for it: a
// registry record in the shared `~/.claude/sessions` under the name the lists show, and an inbox socket the daemon
// owns, so Claude Code's own ListAgents lists the session and its own SendMessage reaches the socket. A message
// written there is sent on over the tailnet to the session it stands for, as from the session here that wrote it.
// A message from that session names this stand-in's socket as its `from`, so a native reply goes back the same way.
//
// The record names a pid of its own, an anchor process the daemon starts (`cat` on a pipe only the daemon writes, as
// peer-host's are), so a daemon that dies takes every anchor with it and no stand-in looks alive with nothing behind
// it. It carries `spliceStandIn`, so splice's own registry reads skip it: it is never listed, resolved, or shared with
// another machine as a session of this one. Never one for a session of this machine (the directory lists only other
// machines), at most MAX_STAND_INS at once, and only with `[share] enabled`. A stand-in whose session or machine
// leaves the directory is removed, record, socket and anchor; the daemon's stop removes them all.
//
// Dec 21, 2026 (docs/peers.md, "Sessions on your other machines"; docs/specs/door-network.md decision 8, addendum of
// Dec 21, 2026): a plain Claude Code session on another machine gets a stand-in too, its record under the session's own
// name (spaces and all), and what is written to it goes to that session by its id. A message a plain session here
// writes to a stand-in was sent on as `shell`, since its name is no peer name; it now goes as `from` its session name
// with `fromSession` its session id, so the other machine shows it by that name and a reply reaches it. Its rate is
// counted by that id; a named peer's send is as it was.
//
// Dec 25, 2026 (docs/peers.md, "When a message is lost"): a lost message is told to the session that wrote it, both
// ways. One written to a stand-in here that could not be sent on gets a receipt. One that came from another machine
// and was lost here, which the stand-in hears by receipt, is told to its writer there (TailnetLosses). A receipt
// goes to the socket the message named, so a stand-in keeps its socket for as long as a message it carried is held
// here: under another name when the lists show the session by another, and on no list while its machine does not list
// it.
package splice.sessions.peercontrol

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.topology.PEER_NAME_PATTERN
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.WallClock
import splice.sessions.note.PeerTargets
import splice.sessions.peer.helper.HelperFiles
import splice.sessions.peer.helper.PeerInboxServer
import splice.sessions.peer.helper.PeerRegistryFiles
import splice.sessions.peer.helper.PeerRegistryRecord
import splice.sessions.peer.helper.RecordPeer
import splice.sessions.peer.helper.SocketBind
import splice.sessions.peer.store.ConnectionInbox
import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.InboundFrame
import splice.sessions.peer.store.InboxHandler
import splice.sessions.peer.store.PeerConfig
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.SenderCheck
import splice.share.client.ListedPeer
import splice.share.client.RemotePeer
import splice.share.client.SessionNames
import splice.share.client.TailnetPeerReply
import splice.storage.process.ProcessRunner
import splice.upstream.Ticker
import splice.upstream.Waiter
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.codemode.ProcessTicker
import splice.upstream.codemode.ProcessWaiter
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.HexFormat
import java.util.UUID

/** The stand-ins for the sessions on the owner's other machines, kept in step with [rows]' directory. */
public class TailnetStandIns(
    private val parts: PeerParts,
    private val tailnet: TailnetPeerSends,
    private val rows: TailnetPeerRows,
    private val clock: WallClock = WallClock { System.currentTimeMillis() },
    private val ticker: Ticker = ProcessTicker(),
    private val io: CoroutineDispatcher = ProcessDispatchers().io(),
    waiter: Waiter = ProcessWaiter(),
) {
    private val lock = Mutex()
    private val held = LinkedHashMap<String, StandIn>()
    private val rate = PeerSendRate(clock)
    private val peerName = Regex(PEER_NAME_PATTERN)
    private val sessions = SessionNames()
    private val callerId = Regex(CALLER_ID_PATTERN)
    private val random = SecureRandom()
    private val losses = TailnetLosses(parts.log, tailnet, waiter)

    /** One stand-in: its anchor, its socket, the [inbox] and the loop serving it, its record, and its last beat. */
    private data class StandIn(
        val anchor: Process,
        val socket: Path,
        val server: ServerSocketChannel,
        val record: PeerRegistryRecord,
        val inbox: Forwarding,
        val serving: Job,
        var beat: Long,
    ) {
        /** Whether it still answers: its accept loop runs and its anchor is alive. One whose loop failed keeps its
         *  socket open with nobody reading it, so it is replaced, never handed out. */
        val answers: Boolean get() = serving.isActive && anchor.isAlive
    }

    /** Keeps the stand-ins in step with the directory every [STAND_IN_SYNC_MS] until the daemon's scope ends, then removes each
     *  one, so none outlives the daemon that answers for it. */
    public suspend fun run(places: StandInPlaces) {
        try {
            do {
                Cancellables.runCatchingBestEffort { sync(places) }
                    .onFailure { HandledFailures.record("peers.stand_ins.sync", it) }
            } while (ticker.awaitTick(STAND_IN_SYNC_MS))
        } finally {
            withContext(NonCancellable) { lock.withLock { held.keys.toList().forEach(::remove) } }
        }
    }

    /** One step: a stand-in for each live remote session a message can reach, under the name the lists show it by, and
     *  none for any other; at most [MAX_STAND_INS], the sessions a send reaches directly first. A session-only seat gets
     *  none, since no send reaches it. One whose session is listed no more goes, or, while a message it carried is held
     *  here, only leaves the lists. One that stopped answering is removed and made anew. A record not rewritten for
     *  [STAND_IN_BEAT_MS] is rewritten, as a helper's is. */
    public suspend fun sync(places: StandInPlaces) {
        val wanted = rows.listed(rows.localNames(emptyList()))
            .filter { it.peer.alive && it.peer.transport != SESSION_ONLY }
            .sortedBy {
                TRANSPORT_ORDER.indexOf(
                    it.peer.transport,
                ).let { at -> if (at < 0) TRANSPORT_ORDER.size else at }
            }
            .take(MAX_STAND_INS)
            .associateBy { it.peer.key }
        lock.withLock {
            held.filterKeys { it !in wanted }.forEach { (key, standIn) -> unlist(places, key, standIn) }
            wanted.values.forEach { listed -> standInFor(places, listed) }
            val now = clock()
            held.values.filter { now - it.beat >= STAND_IN_BEAT_MS }.forEach { standIn ->
                standIn.beat = now
                standIn.record.heartbeat()?.let { places.log.note("stand-in heartbeat", it) }
            }
        }
    }

    /** The socket [peer] is reached by here, its stand-in listed under [label]; made now when there is none that still
     *  answers, so a reply to a message that just came from it goes back. Null with stand-ins off, or with no room for
     *  one more. */
    internal suspend fun socketOf(peer: RemotePeer, label: String): String? {
        val places = parts.services.services().standIns ?: return null
        return lock.withLock { standInFor(places, ListedPeer(peer, label))?.socket?.toString() }
    }

    /** [standIn], whose session is listed no more: gone, or, while a message it carried is held here, only off the lists,
     *  so the receipt that ends the message still finds its socket. */
    private fun unlist(places: StandInPlaces, key: String, standIn: StandIn) {
        if (standIn.answers && losses.waiting(key)) {
            standIn.record.unlist()?.let { places.log.note("stand-in record", it) }
        } else {
            remove(key)
        }
    }

    /** The stand-in for [listed], on the lists under its label: the one there is, at the socket it has, or a new one
     *  when there is none that still answers. */
    private fun standInFor(places: StandInPlaces, listed: ListedPeer): StandIn? {
        val kept = held[listed.peer.key]?.takeIf { it.answers }
        if (kept == null) {
            remove(listed.peer.key)
            return open(places, listed)
        }
        kept.inbox.listed = listed
        kept.record.list(listed.label)?.let { places.log.note("stand-in record", it) }
        return kept
    }

    /** [message] is about to go to a session here as from [peer]'s stand-in: should it be lost, [peer] is told. */
    internal fun carries(peer: RemotePeer, message: CarriedMessage): Unit = losses.carries(peer, message)

    /** A stand-in for [listed]: its anchor, its socket bound, its record and key file written, and its socket served.
     *  With no room for one more, the first that is on no list gives way. */
    private fun open(places: StandInPlaces, listed: ListedPeer): StandIn? {
        if (held.size >= MAX_STAND_INS) held.entries.firstOrNull { !it.value.record.listed }?.let { remove(it.key) }
        if (held.size >= MAX_STAND_INS) return null
        val anchor = anchor() ?: return null
        val pid = anchor.pid()
        val socket = places.sockets.pathFor(pid)
        val bound = when (val bind = places.sockets.bind(socket)) {
            is SocketBind.Bound -> bind
            is SocketBind.Refused -> {
                places.log.note("stand-in socket", bind.reason)
                anchor.destroy()
                return null
            }
        }
        val peer = RecordPeer(listed.label, UUID.randomUUID().toString(), places.cwd, standIn = listed.peer.machine)
        val identity = HelperFiles().of(pid, clock())
        val record = PeerRegistryRecord(PeerRegistryFiles(places.registryDirs), peer, identity, socket, clock)
        val token = HexFormat.of().formatHex(ByteArray(TOKEN_BYTES).also(random::nextBytes))
        record.publish(token)?.let { reason ->
            places.log.note("stand-in record", reason)
            record.withdraw()
            close(bound.channel, socket, anchor)
            return null
        }
        val inbox = Forwarding(listed, socket, places.scope)
        val server =
            PeerInboxServer(bound.channel, token, inbox, PeerTargets(parts.registry), places.log, io, places.user)
        val serving = places.scope.launch { server.serve() }
        val standIn = StandIn(anchor, socket, bound.channel, record, inbox, serving, clock())
        held[listed.peer.key] = standIn
        return standIn
    }

    /** The stand-in for the session [key] names gone: its loop stopped, its record and key file withdrawn, its socket
     *  and anchor closed. */
    private fun remove(key: String) {
        val standIn = held.remove(key) ?: return
        standIn.serving.cancel()
        standIn.record.withdraw()?.let { parts.log("[peers] a stand-in's record stays: ${LogSafe.str(it)}\n") }
        close(standIn.server, standIn.socket, standIn.anchor)
    }

    private fun close(server: ServerSocketChannel, socket: Path, anchor: Process) {
        HandledFailures.recordResult(
            Cancellables.runCatchingCleanup {
                server.close()
                Files.deleteIfExists(socket)
            },
            "peers.stand_ins.close",
        )
        anchor.destroy()
    }

    /** The pid a stand-in's record names: `cat` on a pipe only the daemon holds, so it ends with the daemon. */
    private fun anchor(): Process? = Cancellables.runCatchingCancellable {
        ProcessRunner().anchor()
    }.fold(
        onSuccess = { it },
        onFailure = { failure ->
            HandledFailures.record("peers.stand_ins.start_anchor", failure)
            null
        },
    )

    /** What came of sending a message on: [word] for the log, and, unless the other machine said that it took it, what
     *  its writer's receipt says of it. */
    private data class Forwarded(val word: String, val receipt: DeliveryStatus? = null)

    /** A message written to [listed]'s stand-in, sent on to the session it stands for: from the named peer here that
     *  wrote it, or from a plain session of the registry by its session name and id, or else by the peer name it
     *  claims (a shell's, there, when it has none), within a registered sender's sendTo and the sender's rate. */
    private suspend fun forward(listed: ListedPeer, frame: InboundFrame.Message, sender: SenderCheck): Forwarded {
        val peer = listed.peer
        val origin = origin(sender)
        val who = origin.id ?: origin.name ?: sender.address ?: UNNAMED_SENDER
        val outcome = refusal(listed, origin, who) ?: sent(peer, origin, frame)
        parts.log(
            "[peers] a message from ${LogSafe.str(who)} to ${LogSafe.str(peer.address)} through its stand-in: " +
                "${LogSafe.str(outcome.word)}\n",
        )
        return outcome
    }

    /** Why a message from [origin], counted as [who], may not go to [listed]; null when it may. */
    private fun refusal(listed: ListedPeer, origin: Origin, who: String): Forwarded? {
        val peer = listed.peer
        val config = origin.config
        val why = when {
            config != null && !parts.store.mayReach(config, listed.label, null, listOf(peer.name, peer.address)) ->
                "outside the sender's sendTo"
            rate.take(who) is SendAllowance.Wait -> "over the send rate"
            else -> return null
        }
        return Forwarded(why, DeliveryStatus.REFUSED)
    }

    /** Who a forwarded message names as its sender: a peer's or a plain session's [name], the session's [id], and a
     *  named peer's registration [config], whose sendTo the send meets. */
    private data class Origin(val name: String?, val id: String?, val config: PeerConfig? = null)

    /** Who [sender] is to the other machine: a named peer by its name; a plain session of the registry (one a live
     *  record on its socket names, and no named peer) by its session name and id; else the peer name it claims, if
     *  any, which there is a shell's message when there is none. */
    private fun origin(sender: SenderCheck): Origin {
        val named = sender.name?.takeIf(peerName::matches)
        val config = named?.let { parts.store.snapshot.peers[it] }
        if (config != null) return Origin(named, null, config)
        val session = sender.sessionId?.takeIf { sender.registered && sessions.id(it) }
            ?: return Origin(named, null)
        return Origin(sessions.shown(sender.name, session), session)
    }

    private suspend fun sent(peer: RemotePeer, origin: Origin, frame: InboundFrame.Message): Forwarded {
        val body = buildJsonObject {
            origin.name?.let { put("from", it) }
            origin.id?.let { put("fromSession", it) }
            put("to", peer.target)
            put("text", frame.text)
            frame.msgId?.takeIf(callerId::matches)?.let { put("id", it) }
        }
        return when (val reply = tailnet.send(peer.machine, body)) {
            is TailnetPeerReply.Answered -> PeerReplies.string(reply.body, "error")
                ?.let { Forwarded(it, DeliveryStatus.REFUSED) } ?: Forwarded("HTTP ${reply.status}")
            is TailnetPeerReply.Unavailable ->
                Forwarded(reply.reason, if (reply.sent) DeliveryStatus.UNCONFIRMED else DeliveryStatus.DROPPED)
        }
    }

    /** The inbox at [socket] of the stand-in for [listed], which answers under its label. Every connection's messages
     *  are forwarded, and the writer of one that could not be, or that may not have arrived, is told by receipt. A
     *  receipt that says a message was lost is passed on. */
    private inner class Forwarding(
        @Volatile var listed: ListedPeer,
        private val socket: Path,
        private val scope: CoroutineScope,
    ) : ConnectionInbox, InboxHandler {
        override fun forConnection(tokenPresented: Boolean): InboxHandler = this

        override suspend fun onMessage(frame: InboundFrame.Message, sender: SenderCheck): DeliveryStatus? {
            val outcome = forward(listed, frame, sender)
            return outcome.receipt?.also { status -> answer(frame, status, outcome.word) }
        }

        /** A loss is passed on apart from the connection: the other machine may take a while to answer. */
        override suspend fun onReceipt(frame: InboundFrame.Receipt, sender: SenderCheck) {
            if (frame.status == DeliveryStatus.HELD) {
                losses.held(listed.peer, frame.origMsgId.orEmpty())
            } else {
                scope.launch { losses.ended(listed.peer, frame) }
            }
        }

        override suspend fun onDenied(frame: InboundFrame.Message) {
            answer(frame, DeliveryStatus.DENIED, "bad peer token")
        }

        private suspend fun answer(frame: InboundFrame.Message, status: DeliveryStatus, detail: String) {
            val to = frame.claimedAddress
            val id = frame.msgId
            val self = PeerSender(socket.toString(), listed.label)
            val told = if (to == null || id == null) null else parts.outbox?.receipt(to, id, status, detail, self)
            if (told != true) {
                parts.log("[peers] the writer of a ${LogSafe.str(status.wire)} message could not be told\n")
            }
        }
    }
}

// why: as often as the directory refreshes; a session that started or ended there shows here within this.
private const val STAND_IN_SYNC_MS = 10_000L

// why: a record not rewritten for 30 minutes reads as stale; a minute keeps it fresh without rewriting it every step.
private const val STAND_IN_BEAT_MS = 60_000L

// why: the sessions one person runs on their other machines at once, a busy build box alone running dozens; each costs
// a small process, a socket and two files, which a few hundred of keep well inside a user's process and file limits.
private const val MAX_STAND_INS = 256

// why: a seat with no splice peer socket takes no sends (docs/wiki/peers-and-harnesses.md), so a stand-in for it would
// list a session that no message can reach.
private const val SESSION_ONLY = "session-only"

// why: when more sessions are live than there is room for, the ones a message reaches directly come first: Claude
// Code sessions, then named peers' helpers, then anything else.
private val TRANSPORT_ORDER = listOf("native", "native-pipe", "helper", "codex")

// why: as peer-host's anchors: SIGHUP ignored, which exec keeps, then `cat` until the daemon's pipe closes.

// why: the size of a helper's peerToken; the key file holds it 0600 and only this user's processes read it.
private const val TOKEN_BYTES = 32

// why: a caller's id as the send routes take one; a msg_id of another shape is not passed on as one.
private const val CALLER_ID_PATTERN = "^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$"

// why: the rate key of a sender the registry names nothing for.
private const val UNNAMED_SENDER = "unnamed"
