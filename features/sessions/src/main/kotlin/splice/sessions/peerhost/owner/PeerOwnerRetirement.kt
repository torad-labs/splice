package splice.sessions.peerhost.owner

import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.SeatdPeerBridge

/** A dead/zombie/orphaned owner, gone seatd seat, or archived Desktop project chat retires its registration. */
internal class PeerOwnerRetirement(
    private val store: PeerStore,
    private val log: LogSink,
    private val seatd: SeatdPeerBridge? = null,
    private val processes: PeerOwnerProcesses = PeerOwnerProcesses(),
    private val desktopChats: DesktopProjectChatLiveness = DesktopProjectChatLiveness(),
) {
    public suspend fun retired(name: String, liveSeats: Set<String>? = null): Boolean =
        if (name.startsWith("dp-")) {
            retireDesktopProjectChat(name)
        } else {
            retireDeadOwner(name) || retireGoneSeat(name, liveSeats)
        }

    private suspend fun retireDesktopProjectChat(name: String): Boolean {
        val peer = store.get(name) ?: return false
        if (desktopChats.isLive(name, peer.cwd)) return false
        val revoked = store.revoke(name)
        if (revoked) {
            log("[peers] ${LogSafe.str(name)}: its Desktop project chat was archived or removed, so it is revoked\n")
        }
        return revoked
    }

    private suspend fun retireDeadOwner(name: String): Boolean {
        val owner = store.nativeOwners[name] ?: return false
        if (processes.live(owner)) return false
        val revoked = store.revoke(name, expectedOwner = owner)
        if (revoked) {
            log("[peers] ${LogSafe.str(name)}: its native owner ended or became orphaned, so it is revoked\n")
        }
        return revoked
    }

    private suspend fun retireGoneSeat(name: String, liveSeats: Set<String>?): Boolean {
        val seat = store.labels[name]?.seat ?: return false
        val seats = liveSeats ?: fetchLiveSeats()
        if (seats == null || seat in seats) return false
        val revoked = store.revoke(name)
        if (revoked) {
            log("[peers] ${LogSafe.str(name)}: seatd seat '${LogSafe.str(seat)}' is no longer live; peer revoked\n")
        }
        return revoked
    }

    /** Sweeps every registered peer once against one look at the seats (seatd's events, else one `seatd list`) and
     *  returns the retired peer names. */
    public suspend fun sweep(): List<String> {
        val liveSeats = fetchLiveSeats()
        return store.list().mapNotNull { peer ->
            peer.name.takeIf { retired(it, liveSeats) }
        }
    }

    private suspend fun fetchLiveSeats(): Set<String>? =
        seatd?.liveSeatNames()
}
