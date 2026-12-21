package splice.sessions.testing

import splice.core.util.LogSink
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.SeatdPeerBridge
import splice.sessions.peerhost.PeerBuild
import splice.sessions.peerhost.PeerHostFiles
import splice.sessions.peerhost.owner.PeerOwnerRetirement
import java.nio.file.Path

/** Prepare the same handover request a second Splice process writes for its helper. */
object PeerHostFixture {
    val currentBuild: String get() = PeerBuild().current()

    fun request(state: Path, name: String) {
        PeerHostFiles(state).request(name, currentBuild)
    }
}

class PeerRetirementFixture(store: PeerStore, log: LogSink, seatd: SeatdPeerBridge? = null) {
    private val retirement = PeerOwnerRetirement(store, log, seatd)

    suspend fun retired(name: String): Boolean = retirement.retired(name)
    suspend fun sweep(): List<String> = retirement.sweep()
}
