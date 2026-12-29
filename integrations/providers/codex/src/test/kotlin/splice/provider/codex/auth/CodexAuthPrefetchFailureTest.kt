// NEW: a real lock-open failure in the queued prefetch must reach the head log, not a later test.
package splice.provider.codex.auth

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.Credentials
import splice.oauth.ObstructedPrefetch
import java.nio.file.Files
import java.nio.file.Path

@OptIn(ExperimentalCoroutinesApi::class)
class CodexAuthPrefetchFailureTest {
    @Test
    @Timeout(60)
    fun `background lock failure is safely logged and never escapes`(@TempDir dir: Path) = runBlocking {
        val scheduler = TestCoroutineScheduler()
        val prefetch = ObstructedPrefetch(StandardTestDispatcher(scheduler), scheduler::runCurrent)
        val access = jwt("""{"exp":1120}""")
        val file = dir.resolve("auth.json")
        Files.writeString(file, """{"tokens":{"access_token":"$access","refresh_token":"synthetic-refresh"}}""")
        val auth = CodexAuthProvider(
            authPath = file,
            authCacheMs = 30_000L,
            clock = { 1_000_000L },
            prefetchScope = prefetch.scope,
            refreshCall = { error("obstructed lock must prevent the exchange") },
            log = prefetch.log,
        )
        prefetch.expectLoggedFailure(auth, file, Credentials.Bearer(access, null), "codex-auth")
    }
}
