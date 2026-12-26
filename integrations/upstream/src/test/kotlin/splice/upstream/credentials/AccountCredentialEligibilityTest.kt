// NEW: V4-10 timed credential recovery, evidence reconciliation, and stale-callback ownership.
package splice.upstream.credentials

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.failure.AccountBlock
import splice.core.failure.OwnerStep
import splice.core.util.ElapsedClock
import splice.core.util.LogSink
import splice.storage.auth.CredentialFileIdentity
import splice.upstream.credentials.AccountCredentialIdentitySource.CredentialEvidence
import splice.upstream.credentials.AccountCredentialIdentitySource.CredentialFileEvidenceReader
import splice.upstream.credentials.AccountCredentialIdentitySource.CredentialPresence
import splice.upstream.retry.FileProviderHoldStore
import splice.upstream.retry.RateLimitCooldown
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

class AccountCredentialEligibilityTest {
    /** [AccountPool.select] returns a sealed [Selection]; the chosen-case tests read the account. */
    private fun AccountPool.chosen(sessionId: String?): AccountSelection =
        when (val selection = select(sessionId)) {
            is Selection.Chosen -> selection.account
            is Selection.Exhausted -> throw AssertionError("expected a chosen account, got exhausted")
        }

    @Test
    fun `one reconciliation requests one combined credential observation`() {
        val observations = AtomicInteger()
        val auth = object : RefreshableAuthProvider, AccountCredentialIdentitySource {
            override suspend fun credentials(): Credentials = Credentials.Bearer("secret", "account")
            override suspend fun refresh(): Credentials = credentials()
            override suspend fun describe(): AuthDescription = AuthDescription(true, "test")
            override fun credentialIdentity(): CredentialFileIdentity? = error("split identity observation used")
            override fun credentialPresence(): CredentialPresence = error("split presence observation used")
            override fun credentialEvidence(): CredentialEvidence {
                observations.incrementAndGet()
                return CredentialEvidence(
                    CredentialFileIdentity(1L, 1L, "digest-of-the-observed-credential"),
                    CredentialPresence.PRESENT,
                )
            }
        }
        val account = PoolAccount(
            label = "primary",
            primary = true,
            auth = auth,
            quota = AccountQuotaSource { null },
            cooldown = RateLimitCooldown(ElapsedClock { 0L }),
        )
        observations.set(0)

        account.credentialStatus(1_000_000L)

        assertEquals(1, observations.get())
    }

    @Test
    fun `terminal 401 holds only future selections and reports auth state separately`() {
        val fixture = AccountPoolTest.Fixture()
        val primary = fixture.account("primary", primary = true)
        val backup = fixture.account("plus-a")
        val pool = fixture.pool(primary, backup)

        val inFlight = pool.chosen("session")
        inFlight.markCredentialUnavailable()
        val next = pool.chosen("session")
        val primaryView = pool.view("session").accounts.single { it.primary }

        assertSame(primary, inFlight.account)
        assertSame(backup, next.account)
        assertTrue(primaryView.credential.present, "a rejected credential file is still present")
        assertFalse(primaryView.available)
        assertEquals(1_300_000L, primaryView.credential.excludedUntilEpochMillis)
        assertEquals("terminal_401", primaryView.credential.exclusionReason)
    }

    @Test
    fun `unchanged credentials get one recovery probe and cancellation releases it`() = runBlocking {
        val fixture = AccountPoolTest.Fixture()
        val primary = fixture.account("primary", primary = true)
        val backup = fixture.account("plus-a")
        val pool = fixture.pool(primary, backup)
        pool.chosen("failed").markCredentialUnavailable()
        fixture.advanceWall(300_000L)

        val selections = List(64) { index ->
            async(Dispatchers.Default) { pool.chosen("probe-$index") }
        }.awaitAll()
        val probes = selections.filter { it.account === primary }

        assertEquals(1, probes.size, "one expired auth hold admits exactly one recovery probe")
        assertTrue(selections.filterNot { it in probes }.all { it.account === backup })
        probes.single().releaseCredentialProbe()
        val replacement = pool.chosen("replacement-probe")
        assertSame(primary, replacement.account, "cancellation/failure release makes the probe reusable")
        replacement.releaseCredentialProbe()
    }

    @Test
    fun `a refused login reads unproven once its hold has run out, until a turn is served on it`() {
        val fixture = AccountPoolTest.Fixture()
        val pool = fixture.pool(fixture.account("primary", primary = true))
        fun credential() = pool.view(null).accounts.single().credential
        assertFalse(credential().unproven)
        pool.chosen("refused").markCredentialUnavailable()
        assertFalse(credential().unproven, "it is held, which says more")

        fixture.advanceWall(3 * 3_600_000L)
        assertTrue(credential().unproven)
        assertNull(credential().excludedUntilEpochMillis)

        pool.chosen("asks-again").markTurnSucceeded()
        assertFalse(credential().unproven)
    }

    @Test
    fun `only recovery-probe failures double the bounded auth hold`() {
        val fixture = AccountPoolTest.Fixture()
        val primary = fixture.account("primary", primary = true)
        val pool = fixture.pool(primary, fixture.account("plus-a"))
        val staleFollower = pool.chosen("stale-follower")
        pool.chosen("first-failure").markCredentialUnavailable()
        staleFollower.markCredentialUnavailable()

        val expectedDelays = listOf(300_000L, 600_000L, 1_200_000L, 2_400_000L, 3_600_000L, 3_600_000L)
        expectedDelays.forEachIndexed { index, expected ->
            val view = pool.view(null).accounts.single { it.primary }
            assertEquals(expected, checkNotNull(view.credential.excludedUntilEpochMillis) - fixture.now.get())
            if (index != expectedDelays.lastIndex) {
                fixture.now.set(checkNotNull(view.credential.excludedUntilEpochMillis))
                pool.chosen("failed-probe-$index").markCredentialUnavailable()
            }
        }
    }

    @Test
    fun `auth hold remains capped after seventy consecutive failed probes`() {
        val fixture = AccountPoolTest.Fixture()
        val primary = fixture.account("primary", primary = true)
        val pool = fixture.pool(primary)
        val ramp = listOf(300_000L, 600_000L, 1_200_000L, 2_400_000L)
        var selection = pool.chosen("initial")

        repeat(70) { index ->
            selection.markCredentialUnavailable()
            val view = pool.view(null).accounts.single()
            val expected = ramp.getOrElse(index) { 3_600_000L }
            assertEquals(expected, checkNotNull(view.credential.excludedUntilEpochMillis) - fixture.now.get())
            if (index < 69) {
                fixture.now.set(checkNotNull(view.credential.excludedUntilEpochMillis))
                selection = pool.chosen("probe-$index")
            }
        }
    }

    @Test
    fun `credential revision changes defeat stale failure races and restore before hold expiry`() {
        val fixture = AccountPoolTest.Fixture()
        val primary = fixture.account("primary", primary = true)
        val pool = fixture.pool(primary, fixture.account("plus-a"))
        val stale = pool.chosen("stale")

        fixture.rotateCredential(primary)
        stale.markCredentialUnavailable()

        assertSame(primary, pool.chosen("after-race").account)
        val held = pool.chosen("held")
        held.markCredentialUnavailable()
        fixture.rotateCredential(primary)
        assertSame(primary, pool.chosen("after-relogin").account)
        assertEquals(null, pool.view(null).accounts.single { it.primary }.credential.exclusionReason)
    }

    @Test
    fun `an unknown stat followed by the same revision preserves the hold and failure count`() {
        val fixture = AccountPoolTest.Fixture()
        val primary = fixture.account("primary", primary = true)
        val pool = fixture.pool(primary, fixture.account("plus-a"))
        pool.chosen("failed").markCredentialUnavailable()
        val original = fixture.hideCredentialIdentity(primary)

        pool.view(null)
        fixture.restoreCredentialIdentity(primary, original)

        var view = pool.view(null).accounts.single { it.primary }
        assertEquals("terminal_401", view.credential.exclusionReason)
        assertEquals(1_300_000L, view.credential.excludedUntilEpochMillis)
        fixture.now.set(checkNotNull(view.credential.excludedUntilEpochMillis))
        pool.chosen("failed-probe").markCredentialUnavailable()
        view = pool.view(null).accounts.single { it.primary }
        assertEquals(600_000L, checkNotNull(view.credential.excludedUntilEpochMillis) - fixture.now.get())
    }

    @Test
    fun `unknown evidence preserves a hold until one later replacement observation recovers`() {
        val fixture = AccountPoolTest.Fixture()
        val primary = fixture.account("primary", primary = true)
        val backup = fixture.account("plus-a")
        val pool = fixture.pool(primary, backup)
        pool.chosen("failed").markCredentialUnavailable()
        fixture.hideCredentialIdentity(primary)

        val held = pool.view(null).accounts.single { it.primary }
        assertEquals("terminal_401", held.credential.exclusionReason)
        assertSame(backup, pool.chosen("while-unknown").account)

        fixture.rotateCredential(primary)

        assertSame(primary, pool.chosen("after-replacement").account)
        assertEquals(null, pool.view(null).accounts.single { it.primary }.credential.exclusionReason)
    }

    @Test
    fun `persistent unknown stat on a seeded credential still admits one timed probe`() {
        val fixture = AccountPoolTest.Fixture()
        val primary = fixture.account("primary", primary = true, credential = CredentialState.IDENTITY_UNKNOWN)
        val backup = fixture.account("plus-a")
        val pool = fixture.pool(primary, backup)
        pool.chosen("failed").markCredentialUnavailable()
        fixture.advanceWall(300_000L)

        val probe = pool.chosen("probe")
        val follower = pool.chosen("follower")

        assertSame(primary, probe.account)
        assertSame(backup, follower.account)
        val held = pool.view(null).accounts.single { it.primary }
        assertEquals("recovery_probe_in_flight", held.credential.exclusionReason)
        probe.releaseCredentialProbe()
    }

    @Test
    fun `stale clean turn success cannot clear a newer credential hold`() {
        val fixture = AccountPoolTest.Fixture()
        val primary = fixture.account("primary", primary = true)
        val backup = fixture.account("plus-a")
        val pool = fixture.pool(primary, backup)
        val stale = pool.chosen("stale")
        fixture.rotateCredential(primary)
        pool.chosen("new-revision").markCredentialUnavailable()

        stale.markTurnSucceeded()

        val view = pool.view(null).accounts.single { it.primary }
        assertEquals("terminal_401", view.credential.exclusionReason)
        assertEquals(1_300_000L, view.credential.excludedUntilEpochMillis)
        assertSame(backup, pool.chosen("after-stale-success").account)
    }

    @Test
    fun `stale refresh success cannot clear a newer credential hold`() {
        val fixture = AccountPoolTest.Fixture()
        val primary = fixture.account("primary", primary = true)
        val backup = fixture.account("plus-a")
        val pool = fixture.pool(primary, backup)
        val stale = pool.chosen("stale")
        fixture.rotateCredential(primary)
        pool.chosen("new-revision").markCredentialUnavailable()

        stale.markCredentialRefreshSucceeded()

        val view = pool.view(null).accounts.single { it.primary }
        assertEquals("terminal_401", view.credential.exclusionReason)
        assertEquals(1_300_000L, view.credential.excludedUntilEpochMillis)
        assertSame(backup, pool.chosen("after-stale-refresh").account)
    }

    @Test
    fun `a block outlasts a rewritten credential file that names the same account, and ends at another`() {
        val fixture = AccountPoolTest.Fixture()
        val primary = fixture.account("primary", primary = true)
        val backup = fixture.account("plus-a")
        val pool = fixture.pool(primary, backup)
        val block = AccountBlock(OwnerStep.ALLOW_SUBSCRIPTION_ACCESS, "the organization's settings")
        fixture.signIn(primary, "account-one")
        pool.chosen("refused").markCredentialUnavailable(block)

        fixture.rotateCredential(primary)

        assertSame(backup, pool.chosen("after-rewrite").account, "the same account in a rewritten file is still held")
        assertEquals(block, pool.view(null).accounts.single { it.primary }.credential.block)

        fixture.signIn(primary, "account-two")
        fixture.rotateCredential(primary)

        assertSame(primary, pool.chosen("after-sign-in").account, "another account signed in there is not blocked")
        assertNull(pool.view(null).accounts.single { it.primary }.credential.block)
    }

    @Test
    fun `a block is still named once its hold has run out, until the login serves a turn`() {
        val fixture = AccountPoolTest.Fixture()
        val primary = fixture.account("primary", primary = true)
        val backup = fixture.account("plus-a")
        val pool = fixture.pool(primary, backup)
        val block = AccountBlock(OwnerStep.ALLOW_SUBSCRIPTION_ACCESS, "the organization's settings")
        pool.chosen("refused").markCredentialUnavailable(block)

        fixture.advanceWall(300_000L)

        val lapsed = pool.view(null).accounts.single { it.primary }.credential
        assertEquals(block, lapsed.block, "nothing has shown that its owner acted")
        assertNull(lapsed.excludedUntilEpochMillis, "the hold's time has run out, so the next turn may ask it")
        val asked = pool.chosen("asks-again")
        assertSame(primary, asked.account)

        asked.markTurnSucceeded()

        assertNull(pool.view(null).accounts.single { it.primary }.credential.block)
    }

    @Test
    fun `a login its provider blocked is still blocked after a restart, until another account signs in there`(
        @TempDir state: Path,
    ) {
        val fixture = AccountPoolTest.Fixture()
        val kept = FileProviderHoldStore(state.resolve("head-primary-provider-hold.json"), LogSink { })
        val primary = fixture.keeping(fixture.account("primary", primary = true), kept)
        val backup = fixture.account("plus-a")
        val block = AccountBlock(OwnerStep.ALLOW_SUBSCRIPTION_ACCESS, "the organization's settings")
        fixture.signIn(primary, "account-one")
        fixture.pool(primary, backup).chosen("refused").markCredentialUnavailable(block)

        val restarted = fixture.pool(primary.copy(), backup)

        assertSame(backup, restarted.chosen("after-restart").account, "the refused login is not asked again")
        assertEquals(block, restarted.view(null).accounts.single { it.primary }.credential.block)

        fixture.signIn(primary, "account-two")
        val signedIn = primary.copy()
        val signedInWhileDown = fixture.pool(signedIn, backup)

        assertSame(signedIn, signedInWhileDown.chosen("new-sign-in").account, "another account is not blocked")
        assertNull(kept.loginHold().load(), "a hold on the account that left is not kept")
    }

    @Test
    fun `a login refused for its credential is still held after a restart, until that file changes`(
        @TempDir state: Path,
    ) {
        val fixture = AccountPoolTest.Fixture()
        val kept = FileProviderHoldStore(state.resolve("head-primary-provider-hold.json"), LogSink { })
        val primary = fixture.keeping(fixture.account("primary", primary = true), kept)
        val backup = fixture.account("plus-a")
        fixture.pool(primary, backup).chosen("refused").markCredentialUnavailable()

        val restarted = fixture.pool(primary.copy(), backup)

        assertSame(backup, restarted.chosen("after-restart").account, "the refused login is not asked again")
        assertEquals(
            fixture.now.get() + 300_000L,
            restarted.view(null).accounts.single { it.primary }.credential.excludedUntilEpochMillis,
        )

        fixture.rotateCredential(primary)

        val renewed = primary.copy()
        assertSame(renewed, fixture.pool(renewed, backup).chosen("new-file").account)
    }

    @Test
    fun `missing credentials stay unavailable until a recreated revision appears`() {
        val fixture = AccountPoolTest.Fixture()
        val primary = fixture.account("primary", primary = true, credential = CredentialState.MISSING)
        val backup = fixture.account("plus-a")
        val pool = fixture.pool(primary, backup)

        assertSame(backup, pool.chosen("missing").account)
        val missingView = pool.view(null).accounts.single { it.primary }
        assertFalse(missingView.credential.present)
        assertEquals("credential_missing", missingView.credential.exclusionReason)
        assertEquals(null, missingView.credential.excludedUntilEpochMillis)

        fixture.rotateCredential(primary)

        assertSame(primary, pool.chosen("recreated").account)
        assertTrue(pool.view(null).accounts.single { it.primary }.credential.present)
    }

    @Test
    fun `turn and refresh success reset the failure series to five minutes`() {
        val fixture = AccountPoolTest.Fixture()
        val primary = fixture.account("primary", primary = true)
        val pool = fixture.pool(primary, fixture.account("plus-a"))
        pool.chosen("first").markCredentialUnavailable()
        fixture.advanceWall(300_000L)
        pool.chosen("second").markCredentialUnavailable()
        fixture.advanceWall(600_000L)

        val successfulTurn = pool.chosen("turn-success")
        successfulTurn.markTurnSucceeded()
        successfulTurn.markCredentialUnavailable()
        var view = pool.view(null).accounts.single { it.primary }
        assertEquals(300_000L, checkNotNull(view.credential.excludedUntilEpochMillis) - fixture.now.get())
        fixture.advanceWall(300_000L)

        val successfulRefresh = pool.chosen("refresh-success")
        fixture.rotateCredential(primary)
        successfulRefresh.markCredentialRefreshSucceeded()
        successfulRefresh.markCredentialUnavailable()
        view = pool.view(null).accounts.single { it.primary }
        assertEquals(300_000L, checkNotNull(view.credential.excludedUntilEpochMillis) - fixture.now.get())
    }

    // V4-70: THE READ FAILURE MUST FAIL OPEN, and this is the one way the content digest could make
    // things WORSE than the bug it fixes — a transient read error turned into a lockout. The reader
    // takes the digest inside the same best-effort block as its stat, so an unreadable path yields
    // NO identity rather than a stale one, and a null identity is the latch's word for UNKNOWN
    // (never suppresses). Pinned here because this is where the identity is actually produced from
    // a real path; the latch-level half lives in InvalidGrantLatchTest.
    @Test
    fun `an unreadable credential file yields no identity, never a stale one`() {
        val missing = java.nio.file.Path.of("/nonexistent/dir/credential-that-cannot-be-read.json")
        val evidence = CredentialFileEvidenceReader.read(missing)
        assertNull(evidence.identity, "an unreadable file must produce UNKNOWN, not an identity")
        assertNotEquals(CredentialPresence.PRESENT, evidence.presence)
    }
}
