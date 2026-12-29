package splice.sessions.peerhost.owner

import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerSnapshot
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.SeatdPeerBridge

/** The seats that ran, by name, and the peers as they were registered just before that was asked. [live] is null when
 *  seatd did not answer: an unknown seat is not a gone one. */
internal data class SeatLook(public val registered: PeerSnapshot, public val live: Set<String>?)

/** A dead/zombie/orphaned owner, gone seatd seat, or archived Desktop project chat retires its registration. */
internal class PeerOwnerRetirement(
    private val store: PeerStore,
    private val log: LogSink,
    private val seatd: SeatdPeerBridge? = null,
    private val processes: PeerOwnerProcesses = PeerOwnerProcesses(),
    private val desktopChats: DesktopProjectChatLiveness = DesktopProjectChatLiveness(),
) {
    /** One look at the seats, for every peer its caller goes through. */
    public suspend fun look(): SeatLook = SeatLook(store.snapshot, seatd?.liveSeatNames())

    /** Retires [name], looking at the seats only when it is bound to one. */
    public suspend fun retired(name: String): Boolean =
        retired(name, if (store.labels[name]?.seat == null) SeatLook(store.snapshot, live = null) else look())

    /** Retires [name] by the [seats] its caller already looked at. */
    public suspend fun retired(name: String, seats: SeatLook): Boolean =
        if (name.startsWith("dp-")) {
            retireDesktopProjectChat(name)
        } else {
            retireDeadOwner(name) || retireGoneSeat(name, seats)
        }

    private suspend fun retireDesktopProjectChat(name: String): Boolean {
        val peer = store.get(name) ?: return false
        if (desktopChats.isLive(name, peer.cwd)) return false
        // The same chat may have registered at another folder since that look.
        val revoked = store.revoke(name) { now -> now.peers[name] == peer }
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

    private suspend fun retireGoneSeat(name: String, seats: SeatLook): Boolean {
        val checked = seats.registered
        val seat = checked.labels[name]?.seat ?: return false
        if (seats.live == null || seat in seats.live) return false
        // The name may have been registered anew, or bound to another seat, since that look.
        val revoked = store.revoke(name) { now ->
            now.peers[name] == checked.peers[name] && now.labels[name]?.seat == seat
        }
        if (revoked) {
            log("[peers] ${LogSafe.str(name)}: seatd seat '${LogSafe.str(seat)}' is no longer live; peer revoked\n")
        }
        return revoked
    }

    /** Sweeps every registered peer once against one look at the seats (seatd's events, else one `seatd list`) and
     *  returns the retired peer names. */
    public suspend fun sweep(): List<String> {
        val seats = look()
        return store.list().mapNotNull { peer ->
            peer.name.takeIf { retired(it, seats) }
        }
    }
}
