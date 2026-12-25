// A provider's credential or sign-in command may leave a helper running (a token agent, a browser) that inherits its
// output. The command has answered when it exits, so the helper neither delays the answer until it ends nor turns a
// finished sign-in into a failure, and a cancelled turn does not wait its command out.
package splice.auth

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.CredentialRunResult
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.oauth.LoginObserver
import splice.upstream.codemode.ProcessDispatchers
import java.nio.file.Files
import java.nio.file.Path

private const val POLL_MS = 10L

// Well under the 30 seconds a credential command is given, and the minute each helper runs for.
private const val PROMPT_MS = 20_000L

class ProviderCommandHelpersTest {
    @TempDir
    lateinit var dir: Path

    private val io = ProcessDispatchers().io()
    private val pidFile: Path get() = dir.resolve("helper.pid")

    /** Starts a helper that inherits the command's output and outlives it. */
    private val helper: String get() = "sleep 60 & echo $! > '$pidFile';"

    private fun helperProcess(): ProcessHandle? = pidFile.takeIf { Files.exists(it) }
        ?.let { Files.readString(it).trim().toLongOrNull() }
        ?.let { ProcessHandle.of(it).orElse(null) }

    @AfterEach
    fun stopHelper() {
        helperProcess()?.destroyForcibly()
    }

    @Test
    fun `a key is answered while the helper its command started still holds the output`() = runBlocking {
        val ran = CredentialCommand("$helper echo synthetic-key", io)()

        assertEquals("synthetic-key", (ran as CredentialRunResult.Key).token)
        assertTrue(requireNotNull(helperProcess()).isAlive, "the answer came before the helper ended")
    }

    @Test
    fun `a failed command is told in its own words while its helper still holds the output`() = runBlocking {
        val ran = CredentialCommand("$helper echo 'sso session expired' >&2; exit 3", io)()

        assertEquals(CredentialRunResult.Failed("sso session expired", said = true), ran)
        assertTrue(requireNotNull(helperProcess()).isAlive, "the answer came before the helper ended")
    }

    @Test
    fun `cancelling the turn stops the command it waits for`() = runBlocking {
        val turn = async { CredentialCommand("echo $$ > '$pidFile'; exec sleep 60", io)() }
        withTimeout(PROMPT_MS) { while (helperProcess() == null) delay(POLL_MS) }

        withTimeout(PROMPT_MS) { turn.cancelAndJoin() }

        withTimeout(PROMPT_MS) { while (helperProcess()?.isAlive == true) delay(POLL_MS) }
    }

    @Test
    fun `a sign-in that finished is signed in while its browser still holds the output`() = runBlocking {
        val auth = AuthConfig("command", loginCommand = "$helper exit 0", credentialCommand = "echo synthetic-key")
        val provider = ProviderConfig(Dialect.OPENAI_RESPONSES, "https://example.invalid", auth)
        val specs = OAuthLoginSpecs { _, _, _, _, _ -> error("not an OAuth login") }
        val signIn = ConsoleSignIn(LoginObserver { }, io, specs)

        val result = SignInService(signIn).signIn(LoginAttempt("helper-sign-in", provider))

        assertEquals(SignInResult.SignedIn(), result)
        assertTrue(requireNotNull(helperProcess()).isAlive, "the answer came before the helper ended")
    }
}
