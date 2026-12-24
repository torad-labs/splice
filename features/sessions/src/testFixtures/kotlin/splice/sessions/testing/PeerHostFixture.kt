package splice.sessions.testing

import kotlinx.serialization.json.JsonObject
import splice.core.util.LogSink
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.SeatdPeerBridge
import splice.sessions.peercontrol.TailnetSessionRows
import splice.sessions.peerhost.HELPER_MAIN_CLASS
import splice.sessions.peerhost.PEER_BUILD_FLAG
import splice.sessions.peerhost.PEER_HOST_COMMAND
import splice.sessions.peerhost.PEER_SETTINGS_FLAG
import splice.sessions.peerhost.PEER_STATE_FLAG
import splice.sessions.peerhost.PeerBuild
import splice.sessions.peerhost.PeerHostFiles
import splice.sessions.peerhost.owner.PeerOwnerRetirement
import splice.sessions.registry.SessionSource
import java.nio.file.Path

/** Prepare the same handover request a second Splice process writes for its helper. */
object PeerHostFixture {
    val currentBuild: String get() = PeerBuild().current()

    fun command(settings: Path, state: Path, registry: Path, runtime: Path): List<String> = listOf(
        HELPER_MAIN_CLASS, PEER_HOST_COMMAND,
        PEER_SETTINGS_FLAG, settings.toString(), PEER_STATE_FLAG, state.toString(),
        "--registry", registry.toString(), "--runtime", runtime.toString(), PEER_BUILD_FLAG, currentBuild,
    )

    fun sessionRows(registry: SessionSource, listed: List<JsonObject>): List<JsonObject> =
        TailnetSessionRows(registry).rows(listed)

    /** The pid of the host serving [state]'s peers; null until one has started. */
    fun hostPid(state: Path): Long? = PeerHostFiles(state).host()?.pid

    fun request(state: Path, name: String) {
        PeerHostFiles(state).request(name, currentBuild)
    }
}

class PeerRetirementFixture(store: PeerStore, log: LogSink, seatd: SeatdPeerBridge? = null) {
    private val retirement = PeerOwnerRetirement(store, log, seatd)

    suspend fun retired(name: String): Boolean = retirement.retired(name)
    suspend fun sweep(): List<String> = retirement.sweep()
}
