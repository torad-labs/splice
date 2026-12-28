package splice.sessions.peercontrol

import splice.core.mcp.McpHarness
import splice.sessions.peer.store.PeerConfig
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerSnapshot
import splice.sessions.registry.SessionAvailability
import splice.sessions.registry.SessionRecord

/**
 * A view for addressing only. The store, peer credentials, lifetime and progress journal stay bound to
 * the original registration. Sessions started before versioned seatd-pipe was recognized may already
 * have a live agy helper. Use their actual Desktop inbox and keep that helper for return receipts.
 */
internal class PeerSeatDirectory(private val processes: PeerOwnerProcesses = PeerOwnerProcesses()) {
    fun routing(snapshot: PeerSnapshot): PeerSnapshot {
        val candidates = snapshot.nativeOwners.mapNotNull { (name, owner) ->
            val child = name !in snapshot.nativeInboxes && snapshot.harnesses[name] == McpHarness.AGY.definition.wire
            if (child) processes.desktopParent(owner)?.let { name to it } else null
        }
        val bridges = candidates.filter { (_, parent) ->
            parent !in snapshot.nativeOwners.values && candidates.count { it.second == parent } == 1
        }.toMap()
        if (bridges.isEmpty()) return snapshot
        return snapshot.copy(
            nativeOwners = snapshot.nativeOwners + bridges,
            nativeInboxes = snapshot.nativeInboxes + bridges.keys,
        )
    }

    /** Derive extra names only from a live owner's kernel identity. A label alone cannot claim a socket. */
    fun aliases(
        snap: PeerSnapshot,
        peer: PeerConfig,
        seats: List<SeatdSeat>,
        records: List<SessionRecord>,
    ): Set<String> {
        val label = snap.labels[peer.name]
        val aliases = listOfNotNull(label?.seat, label?.displayName).toMutableSet()
        val owner = snap.nativeOwners[peer.name]?.takeIf(processes::live) ?: return aliases
        val seat = seats.singleOrNull { it.alive && it.pid == owner.pid }
        if (seat != null) {
            aliases += seat.seat
            aliases += "cc-${owner.pid}"
            seat.hostSession?.let(aliases::add)
        }
        if (peer.name in snap.nativeInboxes) {
            val record = records.singleOrNull {
                it.availability != SessionAvailability.GONE &&
                    it.process.pid == owner.pid && it.process.procStart == owner.procStart
            }
            record?.name?.let(aliases::add)
            record?.sessionId?.let(aliases::add)
        }
        return aliases
    }
}
