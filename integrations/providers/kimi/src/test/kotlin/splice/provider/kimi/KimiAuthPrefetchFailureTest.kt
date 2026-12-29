// NEW: a real lock-open failure in the queued prefetch must reach the head log, not a later test.
package splice.provider.kimi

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
class KimiAuthPrefetchFailureTest {
    @Test
    @Timeout(60)
    fun `background lock failure is safely logged and never escapes`(@TempDir dir: Path) = runBlocking {
        val scheduler = TestCoroutineScheduler()
        val prefetch = ObstructedPrefetch(StandardTestDispatcher(scheduler), scheduler::runCurrent)
        val file = dir.resolve("auth.json")
        Files.writeString(
            file,
            """{"access_token":"synthetic-current","refresh_token":"synthetic-refresh",""" +
                """"expires_at":1120,"expires_in":3600}""",
        )
        val auth = KimiAuthProvider(
            authPath = file,
            authCacheMs = 30_000L,
            clock = { 1_000_000L },
            prefetchScope = prefetch.scope,
            refreshCall = { error("obstructed lock must prevent the exchange") },
            log = prefetch.log,
        )
        val current = Credentials.ApiKey("synthetic-current", "x-api-key", "")
        prefetch.expectLoggedFailure(auth, file, current, "kimi-auth")
    }
}
