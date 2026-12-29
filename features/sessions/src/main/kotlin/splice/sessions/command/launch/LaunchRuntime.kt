// NEW: caller peer-identity check and retry pause seam for `splice launch claude`.
package splice.sessions.command.launch

import splice.core.util.EnvReader
import splice.sessions.command.peer.PEER_KEY_FILE_ENV
import splice.sessions.command.peer.PEER_NAME_ENV
import splice.sessions.command.seat.SeatdRunner
import java.nio.file.Path

internal interface CallerIdentity {
    fun isPeerBound(): Boolean
}

internal interface PeerWaitPause {
    /** Waits [ms]. An interrupt ends the wait with an [InterruptedException]. */
    fun pauseMs(ms: Long)
}

internal class EnvCallerIdentity(
    private val env: EnvReader,
) : CallerIdentity {
    override fun isPeerBound(): Boolean =
        !env(PEER_KEY_FILE_ENV).isNullOrBlank() || !env(PEER_NAME_ENV).isNullOrBlank()
}

internal class ThreadPeerWaitPause : PeerWaitPause {
    override fun pauseMs(ms: Long) {
        Thread.sleep(ms)
    }
}

internal data class LaunchRuntime(
    val directRunner: SeatdRunner,
    val defaultWorkDir: Path,
    val caller: CallerIdentity,
    val pause: PeerWaitPause,
)
