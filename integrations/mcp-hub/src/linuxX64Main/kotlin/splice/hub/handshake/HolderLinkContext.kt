package splice.hub.handshake

import splice.hub.io.Clock
import splice.hub.lifecycle.HubFiles
import splice.hub.lifecycle.Links
import splice.hub.lifecycle.Timers
import splice.hub.relay.Relay
import splice.hub.replace.Routes

internal data class HolderLinkContext(
    val files: HubFiles,
    val connections: Links,
    val timers: Timers,
    val clock: Clock,
    val routes: Routes,
    val relay: Relay,
)
