package splice.sessions.peer.store

import splice.sessions.registry.SessionRecord

// The shared types of docs/specs/peer-messaging.md section 6, transcribed from it. Packages A, B, C and D code
// against these; a change to them is a change to the spec first.

/** What a receipt says became of a message. [lost] means it will not arrive; `held` is the one status another receipt
 *  for the same message follows. */
public enum class DeliveryStatus(public val wire: String, public val lost: Boolean = false) {
    HELD("held"),
    DENIED("denied", lost = true),
    EXPIRED("expired", lost = true),
    DELIVERED("delivered"),
    REFUSED("refused", lost = true),
    DROPPED("dropped", lost = true),
    UNCONFIRMED("unconfirmed"),
}

/** Who a frame Splice writes is from: the peer's helper socket and its registered name. Built only from PeerStore.
 *  [socket] is the frame's `from`, where receipts go; [replySocket] is the envelope's `from`, the one address a model
 *  reads and replies to. They differ for native-inbox peers whose receipts go to a return helper and whose replies go
 *  to their session's own inbox.
 *
 *  Dec 21, 2026 (docs/peers.md, "Message a session on another machine"): a sender on another machine of the same
 *  Tailscale owner has no socket here, so [inbox] is false and its frame carries no `from` at all, as a console note
 *  carries none: no receipt goes back, and the receiver replies by [name], `<peer>@<machine>`. */
public data class PeerSender(
    val socket: String,
    val name: String,
    val replySocket: String = socket,
    val inbox: Boolean = true,
) {
    public val address: String get() = "uds:$socket"
    public val replyAddress: String get() = "uds:$replySocket"

    /** The frame's `from`, where receipts go, or null for a sender with no inbox here. */
    public val frameFrom: String? get() = address.takeIf { inbox }

    /** The envelope's `from`, where replies go, or null for a sender with no inbox here. */
    public val replyFrom: String? get() = replyAddress.takeIf { inbox }
}

public sealed class InboundFrame {
    /** [claimedAddress] is where a receipt goes: the frame's `from`, or else the envelope's. [replyAddress] is where a
     *  reply goes: the envelope's `from`, or else the frame's. */
    public data class Message(
        val msgId: String?,
        val claimedAddress: String?,
        val claimedName: String?,
        val text: String,
        val sessionId: String? = null,
        val replyAddress: String? = claimedAddress,
        val journalAck: Boolean = false,
    ) : InboundFrame()

    public data class Receipt(
        val origMsgId: String?,
        val status: DeliveryStatus,
        val detail: String?,
        val claimedAddress: String?,
    ) : InboundFrame()
}

public enum class PeerSubmission(public val wire: String) {
    ACCEPTED("accepted"),
    QUEUED("queued"),
    DELIVERED("delivered"),
}

/** Optional readable name and seatd seat name paired with a peer's stable registration ID. */
public data class PeerLabel(val displayName: String? = null, val seat: String? = null)

public sealed class SendOutcome {
    public data class Submitted(
        val msgId: String,
        val submission: PeerSubmission = PeerSubmission.ACCEPTED,
    ) : SendOutcome()

    public data class Refused(val httpStatus: Int, val reason: String) : SendOutcome()

    public data class Failed(val reason: String) : SendOutcome()
}

public data class SenderCheck(
    val name: String?,
    val sessionId: String?,
    val address: String?,
    val claimedName: String?,
    val registered: Boolean,
)

public data class PeerWebhook(val url: String, val enabled: Boolean, val secretFile: String, val bearerFile: String?)

/** The peer key as the daemon knows it: its id and the hex sha256 of the key. The key itself lives only in peer.key. */
public data class PeerKeyRef(val id: String, val sha256: String)

// why the key is one value: eight constructor parameters trip detekt's LongParameterList, which may be ignored only
// on @Serializable classes. Readers keep the spec's names through keySha256 and keyId.
public data class PeerConfig(
    val name: String,
    val sessionId: String,
    val createdAt: Long,
    val cwd: String,
    val key: PeerKeyRef,
    val sendTo: List<String>,
    val webhook: PeerWebhook?,
) {
    public val keySha256: String get() = key.sha256
    public val keyId: String get() = key.id
}

public data class PeerPrincipal(
    val name: String,
    val sessionId: String,
    val generation: Long,
    val keyId: String,
)

/** A's: frames on the wire. */
public interface PeerOutbox {
    /** Writes [text] to [target] as [sender], under [msgId] when the caller names one, else under a fresh id. */
    public suspend fun send(target: SessionRecord, text: String, sender: PeerSender, msgId: String? = null): SendOutcome

    public suspend fun receipt(
        toAddress: String,
        origMsgId: String,
        status: DeliveryStatus,
        detail: String?,
        sender: PeerSender,
    ): Boolean
}

/** C's: what the helper hands each authenticated frame to, and what it answers. */
public interface InboxHandler {
    public suspend fun onMessage(frame: InboundFrame.Message, sender: SenderCheck): DeliveryStatus?

    public suspend fun onReceipt(frame: InboundFrame.Receipt, sender: SenderCheck)

    public suspend fun onDenied(frame: InboundFrame.Message)
}
