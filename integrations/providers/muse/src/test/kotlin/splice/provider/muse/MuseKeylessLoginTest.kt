// A Muse login that holds an account token and no key to send: a sign-in whose first mint granted none. The first turn
// mints the key, as the sign-in says it will. The fixtures are the top-level ones in MuseAuthProviderFixesTest.kt.
package splice.provider.muse

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.Credentials
import splice.core.auth.LoginAnswer
import splice.core.auth.RefreshOutcome
import splice.core.failure.FailureCause
import splice.core.util.WallClock
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

class MuseKeylessLoginTest {

    @Test
    fun `the first turn on a login with no key mints it, and the next one sends it`(@TempDir tempDir: Path) = runTest {
        val file = authFile(tempDir, apiKey = "")
        val mints = AtomicInteger()
        val auth = provider(file) { accessToken, _ ->
            assertEquals("account-access", accessToken)
            MuseMintAttempt.Granted(usageKey("minted-${mints.incrementAndGet()}"))
        }
        assertTrue(auth.describe().present, "an account token is a login: the person is signed in")

        assertEquals(LoginAnswer.Granted(Credentials.Bearer("minted-1")), auth.answer())
        assertEquals(LoginAnswer.Granted(Credentials.Bearer("minted-1")), auth.answer())

        assertEquals(1, mints.get())
        assertTrue("minted-1" in Files.readString(file))
    }

    @Test
    fun `a renewal for a login that had no key sends the one minted since`(@TempDir tempDir: Path) = runTest {
        val auth = provider(authFile(tempDir)) { _, _ -> error("a second mint could revoke the key on file") }

        assertEquals(RefreshOutcome.Refreshed(Credentials.Bearer("persisted-key")), auth.exchange(null))
    }

    @Test
    fun `a mint that cannot answer goes to the turn's retry engine, never to not signed in`(
        @TempDir tempDir: Path,
    ) = runTest {
        val mints = AtomicInteger()
        val auth = provider(authFile(tempDir, apiKey = "")) { _, _ ->
            if (mints.incrementAndGet() == 1) {
                MuseMintAttempt.Unavailable("key mint unavailable (HTTP 503)")
            } else {
                MuseMintAttempt.Granted(usageKey("minted-key"))
            }
        }

        val first = auth.answer()

        assertTrue(first is LoginAnswer.Unrenewed && first.outcome is RefreshOutcome.Unavailable, "$first")
        assertEquals(LoginAnswer.Granted(Credentials.Bearer("minted-key")), auth.answer())
    }

    @Test
    fun `a mint that refuses the account ends the turn with its reason`(@TempDir tempDir: Path) = runTest {
        val auth = provider(authFile(tempDir, apiKey = ""), clock = WallClock { 0L }) { _, _ ->
            MuseMintAttempt.SubscriptionRequired("https://www.meta.ai/")
        }

        val refused = auth.answer()

        assertTrue(refused is LoginAnswer.Refused, "$refused")
        assertTrue((refused as LoginAnswer.Refused).cause is FailureCause.Provider.NeedsPayment, "$refused")
    }

    @Test
    fun `a file with neither a key nor an account token is no login`(@TempDir tempDir: Path) = runTest {
        val auth = provider(authFile(tempDir, accessToken = "", apiKey = "")) { _, _ -> error("nothing to mint with") }

        assertEquals(LoginAnswer.Missing, auth.answer())
        assertFalse(auth.describe().present)
    }
}
