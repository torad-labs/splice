// The mod's long poll as the steer tests hold it: a test may steer a session only once its poll is waiting.
package splice.app.desktop

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import splice.desktop.steer.DesktopSteer

private const val WAITING_BOUND_MS = 5_000L

/** Returns once [poll] waits for [session]'s next message. A poll that ended first fails the test with its answer. */
internal suspend fun DesktopSteer.awaitWaiting(session: String, poll: Deferred<*>) = withTimeout(WAITING_BOUND_MS) {
    while (!isListening(session)) {
        if (poll.isCompleted) error("the poll ended before anything was sent to it: ${poll.await()}")
        yield()
    }
}
