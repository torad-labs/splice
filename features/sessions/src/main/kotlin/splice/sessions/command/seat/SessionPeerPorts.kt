// NEW: peer bridge port and outcomes shared by `splice launch` and `splice session`.
package splice.sessions.command.seat

import splice.daemonclient.ControlReply
import splice.daemonclient.PostReading

internal sealed class PeerBridgeOutcome {
    data object Ok : PeerBridgeOutcome()

    data object NotPresent : PeerBridgeOutcome()

    data class Skipped(val reason: String) : PeerBridgeOutcome()
}

internal sealed class PeerLookupOutcome {
    data class Attached(val socket: String?) : PeerLookupOutcome()

    data object Pending : PeerLookupOutcome()

    data class Unavailable(val reason: String) : PeerLookupOutcome()
}

internal sealed class PeerSendOutcome {
    data class Sent(val msgId: String?) : PeerSendOutcome()

    data class NotReady(val reason: String) : PeerSendOutcome()

    data class Failed(val reason: String) : PeerSendOutcome()
}

internal interface SessionPeerBridge {
    fun lookup(name: String): PeerLookupOutcome

    fun sendAsPeer(target: String, text: String): PeerSendOutcome

    fun revoke(name: String): PeerBridgeOutcome
}

internal interface PeerControlTransport {
    fun get(url: String, bearer: String): ControlReply?

    fun post(url: String, bearer: String, jsonBody: String): PostReading

    fun delete(url: String, bearer: String): ControlReply?
}
