// A peer inbox that lives in the test: what the test sends on [messages] is what the session's inbox receives.
package splice.provider.antigravity

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import splice.provider.antigravity.peer.DesktopPeerInbox
import splice.provider.antigravity.peer.DesktopPeerInboxFactory
import splice.provider.antigravity.peer.DesktopPeerMessage
import splice.provider.antigravity.peer.DesktopPeerWiring

internal class MemoryPeer {
    val messages = Channel<DesktopPeerMessage>(Channel.UNLIMITED)
    private val inbox = object : DesktopPeerInbox {
        override val socketPath: String? = null
        override val pidDomain: String? = null
        override val procStart: String? = null
        override val incoming: ReceiveChannel<DesktopPeerMessage> = messages

        override fun close() {
            messages.close()
        }
    }
    val wiring = DesktopPeerWiring(inbox = DesktopPeerInboxFactory { _, _, _, _ -> inbox })
}
