package splice.sessions.peer.store

import splice.sessions.registry.SessionRecord

/** An outbox whose sends and receipts reach nobody, for a test that looks at neither. A test that keeps the receipts
 *  delegates to it and overrides [receipt]. */
internal object SilentOutbox : PeerOutbox {
    override suspend fun send(
        target: SessionRecord,
        text: String,
        sender: PeerSender,
        msgId: String?,
    ): SendOutcome = SendOutcome.Submitted("unused")

    override suspend fun receipt(
        toAddress: String,
        origMsgId: String,
        status: DeliveryStatus,
        detail: String?,
        sender: PeerSender,
    ): Boolean = true
}
