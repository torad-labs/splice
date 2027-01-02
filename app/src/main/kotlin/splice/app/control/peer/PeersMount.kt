// NEW: Oct 19, 2026 (docs/specs/peer-messaging.md 3): the /api/peers routes. The management routes register, list,
// revoke and rotate peers and set their webhooks, behind the management key. The /api/peers/self routes act as one
// peer, behind that peer's own key (Door.PEER): they send under its name, and read and acknowledge its journal.
// Nothing a request carries names the sender: it is the principal the key opened, and the socket its helper runs on.
//
// Dec 21, 2026 (docs/peers.md, "Message a session on another machine"): the same routes take a message from another
// machine of this machine's owner (TailnetPeerInbox), and a send to `<peer>@<machine>` goes to that machine
// (PeerSendRoute, TailnetPeerSends). Share mode carried both and is removed (Jan 2, 2027): no listener brings such a
// message in, and the seam that sends one reaches no machine (LocalPeerSends).
//
// Dec 21, 2026 (docs/peers.md, "Sessions on your other machines"): the lists show the sessions on the owner's other
// machines as if local (TailnetPeerRows), a plain name nothing here answers to is sent there, and `POST
// /api/peers/locate` tells a shell's `splice peer send` where a plain name is.
//
// Dec 21, 2026 (docs/specs/door-network.md decision 8, addendum of Dec 21, 2026): the list another machine reads also
// holds this machine's plain Claude Code sessions (TailnetSessionRows), and such a session on another machine is sent
// to by its session id and shows its senders by their session names.
//
// Jan 2, 2027 (peers through the gateway): the same delivery, reached from the keyed listener for a device key
// (GatewayPeerInbox), which names the sender's machine by the key it presented.
package splice.app.control.peer

import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.coroutines.launch
import splice.app.control.mount.ControlGuard
import splice.app.control.mount.Door
import splice.core.server.GatewayPeers
import splice.core.util.EnvReader
import splice.launch.LaunchRecipe
import splice.launch.recipe.LaunchCaller
import splice.sessions.peer.store.PeerLimits
import splice.sessions.peercontrol.GatewayPeerHub
import splice.sessions.peercontrol.GatewayPeerInbox
import splice.sessions.peercontrol.LocalPeerSends
import splice.sessions.peercontrol.PEER_MCP_ENDPOINT
import splice.sessions.peercontrol.PEER_MCP_RELAY_ENDPOINT
import splice.sessions.peercontrol.PEER_MCP_SESSION_ENDPOINT
import splice.sessions.peercontrol.PeerCodexRoutes
import splice.sessions.peercontrol.PeerLimitRoute
import splice.sessions.peercontrol.PeerManagementRoutes
import splice.sessions.peercontrol.PeerMcpRelay
import splice.sessions.peercontrol.PeerMcpSession
import splice.sessions.peercontrol.PeerMcpTools
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerRegisterRoute
import splice.sessions.peercontrol.PeerSelfRoutes
import splice.sessions.peercontrol.PeerSendRate
import splice.sessions.peercontrol.PeerSendRoute
import splice.sessions.peercontrol.PeerWebhookRoutes
import splice.sessions.peercontrol.TailnetPeerInbox
import splice.sessions.peercontrol.TailnetPeerSends
import splice.sessions.peercontrol.TailnetStandIns
import splice.sessions.peerhost.PeerMcpLaunch
import splice.sessions.peerhost.StdioMgmtKey
import splice.sessions.peerhost.owner.DesktopProjectChatDiscovery
import splice.share.server.ShareMachine
import splice.share.server.SharePeers

internal class PeersMount(
    val parts: PeerParts,
    private val guard: ControlGuard,
    policies: splice.control.mcp.McpPolicyLookup? = null,
    /** Where a send to `<peer>@<machine>` goes: no machine in this build; tests name a stand-in for one. */
    tailnet: TailnetPeerSends = LocalPeerSends(parts),
    desktopDiscovery: DesktopProjectChatDiscovery? = null,
) {
    private val rate = PeerSendRate()
    private val limits = PeerLimits(parts.store)
    private val sending = PeerSendRoute(parts, rate, limits, tailnet, desktopDiscovery)
    private val manage = PeerManagementRoutes(parts, rate, limits, sending.rows)
    private val registration = PeerRegisterRoute(parts)
    private val webhooks = PeerWebhookRoutes(parts)
    private val self = PeerSelfRoutes(parts)
    private val standIns = TailnetStandIns(parts, tailnet, sending.rows)
    private val tailnetInbox = TailnetPeerInbox(parts, sending.drivers, manage, tailnet, sending.rows, standIns)
    private val standInPlaces = parts.services.services().standIns
    private val limit = PeerLimitRoute(parts, limits)
    private val codex = PeerCodexRoutes(parts)
    private val tools = PeerMcpTools(parts, sending, self, policies)
    private val session = PeerMcpSession(parts.store, tools)
    private val relay = PeerMcpRelay(parts.store.root.parent, StdioMgmtKey(guard::mintKey))

    /** Peer messaging as another machine of this machine's owner reaches it: its messages, delivered here. */
    val sharePeers: SharePeers get() = tailnetInbox

    /** Peer messaging as the gateway's keyed listener reaches it: messages a device key brought from another of the
     *  owner's machines. This machine's name is read once, when the first of them asks. */
    val gatewayPeers: GatewayPeers by lazy {
        GatewayPeerHub(GatewayPeerInbox(tailnetInbox, ShareMachine(parts.log).name()))
    }

    /** Starts keeping the stand-ins for the sessions on the owner's other machines, in the daemon's scope; nothing
     *  while the services hold no places for them. */
    fun startStandIns() {
        val places = standInPlaces ?: return
        places.scope.launch { standIns.run(places) }
    }

    suspend fun launched(caller: LaunchCaller, recipe: LaunchRecipe, controlPort: Int): LaunchRecipe {
        val pid = caller.launch?.toLongOrNull() ?: return recipe
        val cwd = caller.cwd ?: return recipe
        if (!registration.subscribeClaude(pid, cwd)) return recipe
        val port = controlPort.takeIf { session.supported(pid) }
        return recipe.copy(argv = PeerMcpLaunch(EnvReader(System::getenv)).inFront(recipe.argv, port))
    }

    fun register(route: Route) {
        route.post("/api/peers") { guard.guarded(call) { registration.register(call) } }
        route.post("/api/peers/codex") { guard.guarded(call) { codex.attach(call) } }
        route.delete("/api/peers/codex/{thread}") { guard.guarded(call) { manage.detachCodex(call) } }
        route.get("/api/peers") { guard.guarded(call) { manage.list(call) } }
        route.post("/api/peers/prune") { guard.guarded(call) { manage.prune(call) } }
        route.post("/api/peers/locate") { guard.guarded(call) { sending.locate(call) } }
        route.delete("/api/peers/{name}") { guard.guarded(call) { manage.revoke(call) } }
        route.post("/api/peers/{name}/rotate") { guard.guarded(call) { manage.rotate(call) } }
        route.put("/api/peers/{name}/limit") { guard.guarded(call) { limit.set(call) } }
        route.put("/api/peers/{name}/webhook") { guard.guarded(call) { webhooks.set(call) } }
        route.delete("/api/peers/{name}/webhook") { guard.guarded(call) { webhooks.clear(call) } }
        route.post("/api/peers/{name}/webhook/test") { guard.guarded(call) { webhooks.test(call) } }
        route.post("/api/peers/self/send") { guard.peer.guarded(call) { peer -> sending.send(call, peer) } }
        route.post("/api/peers/self/updates") { guard.peer.guarded(call) { peer -> self.update(call, peer) } }
        route.get("/api/peers/self/updates") { guard.peer.guarded(call) { peer -> self.updates(call, peer) } }
        route.get("/api/peers/self/inbox") { guard.peer.guarded(call) { peer -> self.inbox(call, peer) } }
        route.post("/api/peers/self/inbox/ack") { guard.peer.guarded(call) { peer -> self.ack(call, peer) } }
        route.get("/api/peers/self/sent/{msgId}") { guard.peer.guarded(call) { peer -> self.sent(call, peer) } }
        route.get("/api/peer/list") { guard.guarded(call) { manage.list(call) } }
        route.post("/api/peer/send") { guard.peer.guarded(call) { peer -> sending.send(call, peer) } }
        route.get("/api/peer/status/{msgId}") { guard.peer.guarded(call) { peer -> self.sent(call, peer) } }
        route.post(PEER_MCP_ENDPOINT) { guard.peer.guarded(call) { peer -> tools.post(call, peer) } }
        route.post(PEER_MCP_RELAY_ENDPOINT) { guard.guarded(call, Door.MANAGEMENT_KEY) { relay.answer(call) } }
        route.post(PEER_MCP_SESSION_ENDPOINT) { session.guarded(call) }
        route.get(PEER_MCP_SESSION_ENDPOINT) { session.guarded(call) }
        route.delete(PEER_MCP_SESSION_ENDPOINT) { session.guarded(call) }
    }
}
