package splice.sessions.peer.journal

import splice.sessions.peer.store.DeliveryStatus
import splice.sessions.peer.store.PeerOutbox
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.SendOutcome
import splice.sessions.registry.SessionRecord

/** The senders' side for a test that does not check it: every message and receipt goes out and reaches no socket. */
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
