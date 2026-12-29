// NEW: peer messaging (docs/specs/peer-messaging.md 1.3 and 3.3) — who a peer's send goes to, and who an inbound frame is from,
// both read from the live registry and never from a request. A target is SessionNoteRoute's: one running record, alone on its
// socket. A sender is `registered` when its claimed address is one live record's socket, which says where the bytes claim to
// come from and never proves who wrote them. A message is checked on its reply address, the one its recipient answers.
package splice.sessions.note

import splice.sessions.peer.store.InboundFrame
import splice.sessions.peer.store.SenderCheck
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource

// why: a session-id prefix shorter than 8 hex characters matches too many sessions to name one (spec 3.3).
private const val MIN_PREFIX_CHARS = 8

/** What a send's `to` resolved to. Every case but [One] carries the reason the route answers with. */
public sealed class PeerTarget {
    public data class One(val record: SessionRecord) : PeerTarget()

    public data class None(val reason: String) : PeerTarget()

    public data class Ambiguous(val reason: String) : PeerTarget()

    public data class NotRunning(val reason: String) : PeerTarget()

    public data class NoSocket(val reason: String) : PeerTarget()

    public data class SharedSocket(val reason: String) : PeerTarget()
}

public class PeerTargets(private val registry: SessionSource) {
    /** The one running record [query] names: an exact session id first, then a name, then a session-id prefix of at
     *  least 8 characters. Each kind is tried only when the kind before it matched no record at all. */
    public fun resolve(query: String): PeerTarget {
        val all = registry.read()
        val named = matches(all, query)
        if (named.isEmpty()) return PeerTarget.None("no session or peer is called $query")
        val running = named.filter { it.availability != SessionAvailability.GONE }
        val record = running.singleOrNull()
        return when {
            running.isEmpty() -> PeerTarget.NotRunning("$query is not running")
            record == null -> PeerTarget.Ambiguous("more than one running session or peer answers to $query")
            else -> validateSocket(record, query, all)
        }
    }

    /** Validates an already-identified live [record] (for example, a native-inbox peer owner already pinned by PID and
     *  procStart): verifies it is live, has a messaging socket, and is still the one session on that socket, without
     *  re-querying by sessionId, which fails when another live process resumed the same session UUID. */
    public fun resolveRecord(record: SessionRecord, label: String): PeerTarget {
        if (record.availability == SessionAvailability.GONE) return PeerTarget.NotRunning("$label is not running")
        return validateSocket(record, label, registry.read())
    }

    private fun validateSocket(record: SessionRecord, label: String, all: List<SessionRecord>): PeerTarget {
        val socket = record.process.messagingSocketPath
        val holders = all.filter {
            it.availability != SessionAvailability.GONE && it.process.messagingSocketPath == socket
        }
        return when {
            socket == null -> PeerTarget.NoSocket("$label has no messaging socket")
            holders.size > 1 ->
                PeerTarget.SharedSocket("more than one running session answers on the socket of $label")
            holders.none { it.sessionId == record.sessionId && it.process.sameAs(record.process) } ->
                PeerTarget.NotRunning("the session of $label is not running any more")
            else -> PeerTarget.One(record)
        }
    }

    /** Who a receipt claiming [address] is from. A hit is the one running record on that socket, and its name and
     *  session id are the registry's; a miss keeps only what the frame claimed. */
    public fun byAddress(address: String?): SenderCheck = check(address, address, null)

    /** Who [frame] is from, checked on its reply address: the one a recipient answers, and so the one `registered`
     *  vouches for. The check's address stays the frame's receipt address, and its claimed name is kept either way. */
    public fun ofMessage(frame: InboundFrame.Message): SenderCheck =
        check(frame.replyAddress, frame.claimedAddress, frame.claimedName)

    /** The one running record on the socket [checked] names, recorded with [address] and [claimedName]. */
    private fun check(checked: String?, address: String?, claimedName: String?): SenderCheck {
        val socket = checked?.takeIf { it.startsWith("uds:") }?.removePrefix("uds:")
        val record = socket?.let { path ->
            registry.read().filter {
                it.availability != SessionAvailability.GONE && it.process.messagingSocketPath == path
            }.singleOrNull()
        }
        return if (record == null) {
            SenderCheck(claimedName, null, address, claimedName, registered = false)
        } else {
            SenderCheck(record.name, record.sessionId, address, claimedName, registered = true)
        }
    }

    private fun matches(all: List<SessionRecord>, query: String): List<SessionRecord> =
        all.filter { it.sessionId == query }
            .ifEmpty { all.filter { it.name == query } }
            .ifEmpty {
                if (query.length < MIN_PREFIX_CHARS) {
                    emptyList()
                } else {
                    all.filter { it.sessionId?.startsWith(query) == true }
                }
            }
}
