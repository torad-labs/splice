// A provider's credential command says when its key ends. An expiry splice cannot read must not turn into a key that
// never ends, and a key that names none is used until the provider refuses it.
package splice.auth

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.auth.CredentialRunResult
import splice.upstream.codemode.ProcessDispatchers
import java.time.Instant

class CredentialCommandExpiryTest {
    private suspend fun printed(json: String) = CredentialCommand("echo '$json'", ProcessDispatchers().io())()

    @Test
    fun `an expiry that is no date gives no key`() = runBlocking {
        for (expiry in listOf("123", "true", "[]", "{}", "\"tomorrow\"")) {
            assertEquals(
                CredentialRunResult.Failed("printed no credential", said = false),
                printed("""{"token":"synthetic-key","expires_at":$expiry}"""),
                "expires_at: $expiry",
            )
        }
    }

    @Test
    fun `a key names its end, or none`() = runBlocking {
        val ends = Instant.parse("2030-01-02T03:04:05Z")

        val dated = printed("""{"token":"synthetic-key","expires_at":"$ends"}""") as CredentialRunResult.Key
        assertEquals("synthetic-key" to ends, dated.token to dated.expiresAt)
        for (open in listOf("""{"token":"synthetic-key"}""", """{"token":"synthetic-key","expires_at":null}""")) {
            val key = printed(open) as CredentialRunResult.Key
            assertEquals("synthetic-key" to null, key.token to key.expiresAt, open)
        }
    }
}
