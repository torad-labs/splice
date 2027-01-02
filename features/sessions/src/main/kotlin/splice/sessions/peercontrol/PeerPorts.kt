// NEW: Oct 19, 2026 (docs/specs/peer-messaging.md 3 and 7): the parts the /api/peers routes take from packages B and
// C, named by the role each plays for a route. PeersWiring adapts B's supervisor and C's journal, outbox log and webhook
// pusher to these, so the routes read the same whichever file a part lives in.
//
// Dec 21, 2026 (docs/peers.md, "Sessions on your other machines"): where the daemon keeps its stand-ins for the
// sessions on the owner's other machines (StandInPlaces), present only with `[share] enabled`.
package splice.sessions.peercontrol

import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonObject
import splice.core.harness.HarnessCatalog
import splice.core.topology.SHARE_DEFAULT_PORT
import splice.sessions.peer.helper.HelperLog
import splice.sessions.peer.helper.PeerSockets
import splice.sessions.peer.journal.AcknowledgedMessage
import splice.sessions.peer.journal.AcknowledgedRange
import splice.sessions.peer.journal.PeerThreadTicket
import splice.sessions.peer.store.SendOutcome
import splice.sessions.registry.SessionRecord
import java.nio.file.Path

/** A peer's running helper: its pid and the socket it receives on, read from helper.json with its procStart checked. */
public data class RunningHelper(public val pid: Long, public val socket: String)

/** B's supervisor, as the routes use it (spec 3.2 and 4.1). */
public interface PeerHelpers {
    /** Starts [name]'s helper and waits at most 10 s for its registry record: the pid, or null when the wait ran out
     *  and the helper keeps starting. */
    public suspend fun start(name: String): Long?

    /** SIGTERM, SIGKILL after 5 s, then removes the record, key file and socket the helper left. Works on a helper
     *  that is already dead. */
    public suspend fun stop(name: String)

    /** SIGHUP: the helper re-reads peer.json and its webhook secret. */
    public fun reload(name: String)

    /** The helper running for [name] now, or null. */
    public fun running(name: String): RunningHelper?
}

/** One page of a peer's journal (spec 3.3): the records as journaled, the seq to read after next, and the unread. */
public data class InboxPage(
    public val items: List<JsonObject>,
    public val next: Long,
    public val unread: Long,
    public val read: Long = 0L,
)

/** How much a peer's journal holds: every message, and those past its read cursor. */
public data class InboxCounts(public val total: Long, public val unread: Long)

/** What `webhook test` came to: pushed or failed, the receiver's status, and the redacted detail (spec 4.4). */
public data class WebhookTestResult(public val pushed: Boolean, public val httpStatus: Int?, public val detail: String?)

/** One send as the outbox records it: never the text, only its size and SHA-256 (spec 2.3). [msgId] is the id it
 *  carried: the caller's when there was one, else the one it was given, else null for a send that never left. */
public data class SentRecord(
    public val msgId: String?,
    public val to: SessionRecord,
    public val bytes: Int,
    public val outcome: SendOutcome,
    public val digest: String? = null,
    /** The target as the caller named it, which a repeat of the send names again; [to] is what it resolved to. */
    public val asked: String? = null,
)

/** Separate local storage for progress with no inbox delivery. */
public interface PeerProgress {
    public fun record(name: String, entry: JsonObject)
    public fun records(name: String): List<JsonObject>
}

/** C's journal, outbox log and webhook client, per peer, as the routes use them. */
public interface PeerMail {
    public val progress: PeerProgress? get() = null

    /** The journal records after [after], at most [limit], of [kinds] (message, receipt, webhook), in seq order. */
    public fun inbox(name: String, after: Long, limit: Int, kinds: Set<String>): InboxPage

    public fun counts(name: String): InboxCounts

    /** Moves the read cursor to [through]; the part of the journal this call moved it past, which no other call
     *  answers. */
    public fun ack(name: String, through: Long): AcknowledgedRange

    /** The messages a Desktop chat acknowledged with [ack], in seq order: never one that was read another way. */
    public fun acknowledged(name: String): List<AcknowledgedMessage> = emptyList()

    /** Keeps that the writer of [name]'s acknowledged message [seq] needs no more word of it. */
    public fun told(name: String, seq: Long) {}

    /** Latest Project thread dispatch, independent of the read cursor and any eventual receipt. */
    public fun threadTicket(name: String): PeerThreadTicket?

    /** Persist the handoff before exposing its payload to the main chat. */
    public fun recordThreadTicket(name: String, ticket: PeerThreadTicket)

    /** The last seq acknowledged for [name], or 0. */
    public fun readCursor(name: String): Long = 0L

    /** The seq of [msgId] in [name]'s journal, or null when not journaled yet. */
    public fun seqOfMessage(name: String, msgId: String): Long? = null

    /** A Desktop command settled the original [seq], not an explicit inbox acknowledgement. */
    public fun ackMessage(name: String, seq: Long): Long

    /** The `sent/{msgId}` answer: `{msgId, to, at, outcome, receipt}`, or null when this peer sent no such id. */
    public fun sent(name: String, msgId: String): JsonObject?

    /** Appends one outbox record. */
    public fun recordSend(name: String, sent: SentRecord)

    /** The newest send [name] made under [msgId], or null when it made none. */
    public fun prior(name: String, msgId: String): PriorSend?

    /** The outcome of the last finished push, `pushed` or `failed`, or null when none finished. */
    public fun lastWebhookOutcome(name: String): String?

    /** Pushes the test body to [name]'s webhook now. */
    public suspend fun testWebhook(name: String): WebhookTestResult

    /** Why [url] may not be a webhook (https, or http to loopback only), or null when it may. */
    public fun webhookUrlRefusal(url: String): String?

    /** Deletes the revoked peer's journal, outbox and cursors after the host finishes closing its helper. */
    public suspend fun purge(name: String)

    /** A webhook was set or cleared: the next pusher starts at the journal's end, not at an older cursor. */
    public fun webhookChanged(name: String)

    /** Most recent activity timestamp (ms) recorded under `<state dir>/peers/<name>/`, or null when unknown. */
    public fun lastActivityAt(name: String): Long? = null
}

/** What packages B and C plug into the routes: the helper supervisor and the journal. Either may be absent, and the
 *  routes that need it answer 503. */
public data class PeerServices(
    public val helpers: PeerHelpers? = null,
    public val mail: PeerMail? = null,
    public val harnesses: HarnessCatalog = HarnessCatalog(),
    /** The daemon's one subscription to seatd's events, which every seat reader shares while it holds. */
    public val seats: SeatdSeatEvents? = null,
    /** `[share] port`, which a send to `<peer>@<machine>` posts to on the other machine (peers on the tailnet). */
    public val sharePort: Int = SHARE_DEFAULT_PORT,
    /** `[share] enabled` as booted: whether the owner's other machines' sessions are listed and reached by name. */
    public val shareEnabled: Boolean = false,
    /** Where the stand-ins for the sessions on the owner's other machines live; null with `[share]` off. */
    public val standIns: StandInPlaces? = null,
)

/** Where the daemon keeps a stand-in for each session on the owner's other machines: the registry folders its record
 *  goes in, the sockets folder it listens in, the home folder its record names, the log its socket counts into, the
 *  user a connection must run as, and the daemon's scope it is served in. */
public data class StandInPlaces(
    public val registryDirs: List<Path>,
    public val sockets: PeerSockets,
    public val cwd: String,
    public val log: HelperLog,
    public val user: String,
    public val scope: CoroutineScope,
)

public fun interface PeerServiceSource {
    public fun services(): PeerServices
}
