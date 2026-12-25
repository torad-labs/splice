// Cold-start, renewal, and honest failure reporting for CommandCredential.
package splice.core.auth

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.LogSink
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
    fun `a failed early renewal keeps the held key in use until it expires`() = runTest {
        var nowMs = 100_000L
        val expiry = Instant.ofEpochMilli(700_000L)
        var outcome: CredentialRunResult = CredentialRunResult.Key("tok-1", expiry)
        val cred = CommandCredential(run = CredentialRun { outcome }, clock = WallClock { nowMs })
        assertEquals(Credentials.ApiKey("tok-1"), cred.credentials())
        outcome = CredentialRunResult.Failed("sign-in service unreachable", said = true)

        nowMs = 500_000L
        assertEquals(Credentials.ApiKey("tok-1"), cred.credentials(), "200 seconds of life left is a credential")
        assertEquals(CommandCredentialState.Held(expiry), cred.state)

        nowMs = 700_000L
        assertEquals(LoginAnswer.Unavailable("sign-in service unreachable"), cred.answer(), "expired")
        assertEquals(COMMAND_STATE_FAILED, cred.describe().fields["state"])
    }

    @Test
    fun `a failed early renewal is logged without the command's own words`() = runTest {
        val lines = mutableListOf<String>()
        var outcome: CredentialRunResult = CredentialRunResult.Key("tok-1", Instant.ofEpochMilli(300_000L))
        val cred = CommandCredential(
            run = CredentialRun { outcome },
            clock = WallClock { 100_000L },
            log = LogSink { lines += it },
        )
        cred.credentials()
        assertEquals(emptyList<String>(), lines)

        outcome = CredentialRunResult.Failed("refused synthetic-secret", said = true)
        cred.credentials()
        outcome = CredentialRunResult.Failed("did not answer within 30 seconds", said = false)
        cred.credentials()

        val end = "the held key is used until 1970-01-01T00:05:00Z\n"
        assertEquals(
            listOf(
                "[auth] credential_command failed (the command printed an error); $end",
                "[auth] credential_command failed (did not answer within 30 seconds); $end",
            ),
            lines,
        )
    }

    @Test
    fun `a renewal asked for by name reports the command's failure even while the old key lives`() = runTest {
        var outcome: CredentialRunResult = CredentialRunResult.Key("tok-1", Instant.ofEpochMilli(900_000L))
        val cred = CommandCredential(run = CredentialRun { outcome }, clock = WallClock { 100_000L })
        cred.credentials()
        outcome = CredentialRunResult.Failed("sso session expired", said = true)

        assertNull(cred.refresh())
        assertEquals(CommandCredentialState.Failed("sso session expired", said = true), cred.state)
    }

    @Test
    fun `a key the provider refused is dropped when the command cannot replace it`() = runTest {
        var outcome: CredentialRunResult = CredentialRunResult.Key("tok-1", Instant.ofEpochMilli(900_000L))
        val cred = CommandCredential(run = CredentialRun { outcome }, clock = WallClock { 100_000L })
        val sent = cred.credentials()
        outcome = CredentialRunResult.Failed("sso session expired", said = true)

        assertTrue(cred.exchange(sent) is RefreshOutcome.Rejected)
        assertNull(cred.credentials(), "a refused key is never sent again")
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
