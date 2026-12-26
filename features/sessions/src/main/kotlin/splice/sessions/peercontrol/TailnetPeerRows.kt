// NEW: sessions on the owner's machines, as if local (docs/peers.md, "Sessions on your other machines"; docs/specs/
// door-network.md decision 7, Dec 21, 2026). How the sessions on this machine's owner's other machines appear in this
// machine's lists, `GET /api/peers` (so `splice peer list`) and the `list_peers` tool: ordinary rows under their plain
// names, as `<name>@<machine>` only when a session here, or one on another machine, has the same name. A row carries
// its `machine` for a program to read; the line a person reads does not need it. The share listener's `GET /peers`
// never reaches here: another machine is told only of this machine's own sessions, so no list loops.
package splice.sessions.peercontrol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.sessions.registry.SessionAvailability
import splice.share.client.ListedPeer
import splice.share.client.RemotePeerLabels

/** The remote sessions as rows of this machine's lists, named beside the sessions here. */
public class TailnetPeerRows(private val parts: PeerParts, private val tailnet: TailnetPeerSends) {
    /** Each remote session under the name it is listed by, beside the [local] names sessions here answer to. */
    internal suspend fun listed(local: Set<String>): List<ListedPeer> = RemotePeerLabels(local).of(tailnet.directory())

    /** The names sessions here answer to: each registered peer with its seat and display name, each running session
     *  of the registry, and [more] (the live seats a listing already read). */
    internal fun localNames(more: Collection<String>): Set<String> {
        val snap = parts.store.snapshot
        val labels = snap.labels.values.flatMap { listOfNotNull(it.seat, it.displayName) }
        val records = parts.registry.read()
            .filter { it.availability != SessionAvailability.GONE }
            .mapNotNull { it.name }
        return (snap.peers.keys + labels + records + more).toSet()
    }

    /** One row of `GET /api/peers`: what the other machine shares of the session, where it runs, and nothing of this
     *  machine's (no pid, socket, scope, webhook or inbox, which belong to the other machine). */
    internal fun row(listed: ListedPeer): JsonObject = buildJsonObject {
        common(this, listed)
        put("alive", listed.peer.alive)
    }

    /** One row of the `list_peers` tool, with the label a session reads. */
    internal fun toolRow(listed: ListedPeer): JsonObject = buildJsonObject {
        common(this, listed)
        val details = listOfNotNull(listed.peer.seat?.let { "seat: $it" }, "transport: ${transport(listed)}")
        put("label", "${display(listed)} (${details.joinToString(" · ")})")
    }

    private fun common(into: JsonObjectBuilder, listed: ListedPeer) {
        into.put("name", listed.label)
        into.put("peerId", listed.label)
        into.put("displayName", display(listed))
        listed.peer.seat?.let { into.put("seat", it) }
        into.put("transport", transport(listed))
        into.put("source", TAILNET_SOURCE)
        into.put("machine", listed.peer.machine)
    }

    /** The name a person reads: the address on a collision, else the session's own display name. */
    private fun display(listed: ListedPeer): String =
        if (listed.label != listed.peer.name) listed.label else listed.peer.displayName ?: listed.peer.name

    private fun transport(listed: ListedPeer): String = listed.peer.transport ?: TAILNET_SOURCE
}

// why: the `source` a remote row carries, beside seatd's for a discovered seat; the transport of one whose machine
// named none.
private const val TAILNET_SOURCE = "tailnet"
