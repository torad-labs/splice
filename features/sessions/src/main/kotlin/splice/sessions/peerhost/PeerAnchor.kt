// NEW: Dec 29, 2026: how peer-host and the daemon's stand-ins start the process whose pid a registry record names.
package splice.sessions.peerhost

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.storage.process.ProcessRunner

/** Starts anchors: `cat` on a pipe only this process holds, so each ends with it. A failure is counted as [failure]. */
internal class PeerAnchor(private val failure: String) {
    /** A running anchor, or null when none could be started. */
    fun start(): Process? = Cancellables.runCatchingCancellable { ProcessRunner().anchor() }
        .onFailure { HandledFailures.record(failure, it) }
        .getOrNull()
}
