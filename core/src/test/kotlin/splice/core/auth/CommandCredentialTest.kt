// Cold-start, renewal, and honest failure reporting for CommandCredential.
package splice.core.auth

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.WallClock
import java.time.Instant

class CommandCredentialTest {
    @Test
    fun `cold start can supply a key without eagerly running the credential command`() = runTest {
        val cred = CommandCredential(
            run = CredentialRun { error("reading status must not execute a helper") },
            clock = WallClock { 100_000L },
        )

        val described = cred.describe()
        assertFalse(described.present, "no key has been fetched")
        assertTrue(described.canSupply, "cold-start command credential must not read as signed out before turn 1")
        assertEquals("command", described.kind)
        assertEquals("none", described.fields["state"])
    }

    @Test
    fun `held credential stays present across short-lived expiry and renews on next turn`() = runTest {
        var nowMs = 100_000L
        var next = 1
        val cred = CommandCredential(
            run = CredentialRun {
                val n = next++
                CredentialRunResult.Key("tok-$n", Instant.ofEpochMilli(nowMs + 600_000L))
            },
            clock = WallClock { nowMs },
        )

        assertEquals(Credentials.ApiKey("tok-1"), cred.credentials())
        val fresh = cred.describe()
        assertTrue(fresh.present)
        assertEquals(COMMAND_STATE_HELD, fresh.fields["state"])
        assertEquals(Instant.ofEpochMilli(700_000L).toString(), fresh.fields[COMMAND_EXPIRES_FIELD])

        // Advance past expiry: describe() must stay present so the next turn can renew instead of dropping out.
        nowMs = 800_000L
        assertTrue(cred.describe().canSupply)
        assertFalse(cred.describe().present)
        assertEquals(Credentials.ApiKey("tok-2"), cred.credentials())
        assertEquals(COMMAND_STATE_HELD, cred.describe().fields["state"])
    }

    @Test
    fun `failed command run honestly reports not present until renewal succeeds`() = runTest {
        var outcome: CredentialRunResult = CredentialRunResult.Failed("sso session expired", said = true)
        val cred = CommandCredential(
            run = CredentialRun { outcome },
            clock = WallClock { 100_000L },
        )

        assertNull(cred.credentials())
        val failed = cred.describe()
        assertFalse(failed.present, "a command that ran and failed must report present=false")
        assertFalse(failed.canSupply)
        assertEquals(COMMAND_STATE_FAILED, failed.fields["state"])
        assertEquals("sso session expired", failed.fields["error"])

        outcome = CredentialRunResult.Key("tok-recovered", Instant.ofEpochMilli(900_000L))
        val renewed = cred.renewNow()
        assertTrue(renewed is CommandCredentialState.Held)
        val recovered = cred.describe()
        assertTrue(recovered.present)
        assertEquals(COMMAND_STATE_HELD, recovered.fields["state"])
    }
}
