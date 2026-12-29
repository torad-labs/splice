package splice.oauth

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.util.LogSink
import java.nio.file.Files
import java.nio.file.Path

/** A background renewal whose credential lock cannot be opened. A login built over [scope] and [log] queues it on the
 *  test's own [dispatcher], and [runQueued] runs what is queued there. */
class ObstructedPrefetch(dispatcher: CoroutineDispatcher, private val runQueued: () -> Unit) {
    private val escaped = mutableListOf<Throwable>()
    private val lines = mutableListOf<String>()
    val log: LogSink = LogSink { lines += it }
    val scope: CoroutineScope = CoroutineScope(
        SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, failure -> escaped += failure },
    )

    /** [auth] serves [current] at once, and its renewal's failure reaches the log as [tag]'s line and nothing else. */
    suspend fun expectLoggedFailure(auth: RefreshableAuthProvider, file: Path, current: Credentials, tag: String) {
        try {
            assertEquals(current, auth.credentials())
            assertEquals(1, scope.coroutineContext.job.children.count(), "refresh is queued, not awaited")
            // Removing auth before launch is typed absence. An unreadable sibling lock instead
            // fails FileChannel.open: a local read failure in the shared renewal (audit, Nov 9, 2026).
            Files.createDirectory(file.resolveSibling("${file.fileName}.lock"))
            while (scope.coroutineContext.job.children.any()) {
                runQueued()
                yield()
            }
            assertTrue(escaped.isEmpty(), "prefetch must not escape to CoroutineExceptionHandler: $escaped")
            assertEquals(1, lines.count { it.startsWith("[$tag] credential file read failed") })
        } finally {
            scope.cancel()
            runQueued()
        }
    }
}
