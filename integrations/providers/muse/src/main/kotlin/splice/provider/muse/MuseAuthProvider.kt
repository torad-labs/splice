// NEW: Muse persisted inference-key provider with bounded re-mint holds and safe persistence.
// NO-EXPIRY-EXEMPT[2026-09-21]: the muse-oauth credential kind carries no expiry and no refresh
// token (MuseCredentialShape reads a flat access_token). That account token is not served to a
// backend — it is the input to key minting, and the minted inference key's lifetime is governed
// by the mint holds below, not by a cached ceiling. There is nothing here to age out, so SH-01's
// synthesized ceiling would force a refresh down a path that does not exist.
package splice.provider.muse

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.LoginAnswer
import splice.core.auth.RefreshAttempt
import splice.core.auth.RefreshOutcome
import splice.core.auth.RefreshableAuthProvider
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.WallClock
import splice.storage.auth.CredentialFileIdentity
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.credentials.AccountCredentialIdentitySource
import splice.upstream.credentials.AccountCredentialIdentitySource.CredentialEvidence
import splice.upstream.credentials.AccountCredentialIdentitySource.CredentialFileEvidenceReader
import splice.upstream.credentials.AccountCredentialIdentitySource.CredentialPresence
import splice.upstream.credentials.RenewalLockFailure
import splice.upstream.credentials.RenewalStage
import splice.upstream.credentials.TokenRenewal
import splice.upstream.retry.SingleFlight
import java.nio.file.Path
import kotlin.coroutines.CoroutineContext

internal const val DEFAULT_RATE_HOLD_MS = 60_000L
internal const val MAX_MINT_HOLD_MS = 3_600_000L

/** A person told to renew the plan sends the message again once they have, so this only joins one burst of chats. */
internal const val INACTIVE_HOLD_MS = 5_000L

/** Reads and re-mints one Muse account's persisted inference key. */
public class MuseAuthProvider(
    private val authPath: Path,
    private val log: LogSink,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    private val mintCall: MuseKeyMintCall,
    private val authCacheMs: Long,
    private val prefetchScope: CoroutineScope? = null,
    flightContext: CoroutineContext = ProcessDispatchers().background(),
) : RefreshableAuthProvider, AccountCredentialIdentitySource {
    private val lockPathText = authPath.resolveSibling("${authPath.fileName}.lock").toString()
    private val lockLog = LogSink { message ->
        log(message.replace(lockPathText, "<muse-credential-lock>"))
    }
    private val kept = MuseKeptKey(authPath, lockLog)
    private val store = MuseCredentialStore(authPath, log, clock, kept.retained)
    private val mintFlight = SingleFlight<MintFlightResult>(flightContext)
    private val holds = MuseMintHolds(clock)
    private val pollBackoff = MusePollBackoff(clock, log)
    private val oauth = MuseOAuth()
    private val verdict = MuseMintVerdict(holds, oauth, store, log, clock)
    private val mintPersistence = MuseMintPersistence()
    private val noKey = Credentials.Bearer("")
    private val renewal = TokenRenewal(
        authPath,
        "muse-auth",
        clock,
        lockLog,
        prefetchScope,
        RenewalStage(::renewMuse),
        kept.retained,
        probeFile = false,
        lockFailure = RenewalLockFailure { failure ->
            lockLog("[muse-auth] credential lock unavailable (${SafeFailureText.render(failure)}); refresh skipped")
        },
    )

    init {
        prefetchScope?.coroutineContext?.get(Job)?.invokeOnCompletion { mintFlight.close() }
    }

    override suspend fun credentials(): Credentials? {
        kept.flush()
        val snapshot = store.read(authCacheMs) ?: return null
        return (served(snapshot) as? LoginAnswer.Granted)?.credentials
    }

    /** Muse's key mint can refuse this login, and its reason is the turn's ending (failure-handling slice 3): an
     *  inactive subscription says to renew it, a rate-limited mint is a soft limit until its hold ends, and a denied
     *  mint is forbidden. Before this the turn ended as NoLogin and told a signed-in person to sign in. Audit, Nov 9,
     *  2026: only a mint a turn asked for, after its key stopped working, records a refusal; the usage poll's mint and
     *  a mint that could not answer never do, so the stored key keeps serving while it works. */
    override suspend fun answer(): LoginAnswer {
        kept.flush()
        val snapshot = store.read(authCacheMs) ?: return LoginAnswer.Missing
        holds.refusal(snapshot)?.let { return LoginAnswer.Refused(it) }
        return served(snapshot)
    }

    /** The stored key, or a key minted now where the login has none to send: a sign-in whose mint granted none left
     *  only the account token, and an inactive subscription's stored key is refused until a mint grants another. */
    private suspend fun served(snapshot: MuseCredentialSnapshot): LoginAnswer {
        val key = snapshot.apiKey?.let { Credentials.Bearer(it) }
        return when {
            key != null && !holds.blocksCredentials(snapshot) -> LoginAnswer.Granted(key)
            snapshot.accessToken == null -> LoginAnswer.Missing
            else -> minted(key)
        }
    }

    /** One key mint for a lookup, asked about [stored], the key the lookup found and cannot send (null: none). A
     *  refusal answers with the cause the mint just recorded; a mint that could not answer goes to the turn's retry
     *  engine, which asks it again. */
    private suspend fun minted(stored: Credentials.Bearer?): LoginAnswer {
        val outcome = exchange(stored)
        if (outcome is RefreshOutcome.Refreshed) return LoginAnswer.Granted(outcome.credentials)
        val refusal = store.read()?.let { holds.refusal(it) }
        return if (refusal == null) LoginAnswer.Unrenewed(outcome, stored) else LoginAnswer.Refused(refusal)
    }

    override suspend fun refresh(): Credentials? = (exchange() as? RefreshOutcome.Refreshed)?.credentials

    override suspend fun exchange(): RefreshOutcome = renewal.exchange()

    /** One key mint for a turn whose key stopped working, read whole by the turn's retry engine: a mint that could not
     *  answer is [RefreshOutcome.Unavailable], which the engine asks again, and never a hold (audit, Nov 9, 2026).
     *  [refused] is the key the refused request sent: when the file already holds another key, a mint since replaced
     *  it and that key is the answer, never a second mint that could revoke the one other turns now send (Nov 10).
     *  Null is a login that had no key to send, so any key on file by now is a mint that landed since. */
    override suspend fun exchange(refused: Credentials?): RefreshOutcome = renewal.exchange(refused ?: noKey)

    private suspend fun renewMuse(refusedKey: String?): RefreshOutcome {
        val snapshot = store.read()
            ?: return RefreshOutcome.Rejected("no readable muse credential")
        val accessToken = snapshot.accessToken
        val replacing = snapshot.keyReplacing(refusedKey)
        return when {
            renewal.latch.isLatched(snapshot.identity) ->
                RefreshAttempt.InvalidGrant().rejection
            holds.suppresses(snapshot) -> RefreshOutcome.Rejected("key mint held", refusal = holds.refusal(snapshot))
            replacing != null -> RefreshOutcome.Refreshed(Credentials.Bearer(replacing))
            // V4-292: only a missing token says so; a failed exchange ran `?:` into this line too.
            accessToken == null -> {
                log("[muse-auth] account access token missing; sign in again before refreshing")
                RefreshOutcome.NoRefreshToken
            }
            else -> mint(accessToken, snapshot)
        }
    }

    /**
     * Poller-only mint for `subs_usage`. Does not persist and does not take the credential lock.
     * Obeys the holds [exchange] records: a live hold is a null with no POST. What the poll's own mint answers records
     * no hold and no refusal (audit, Nov 9, 2026): one refused or failed poll held every turn for up to an hour though
     * the stored key still worked, and a turn whose key stops working renews it itself. The poll keeps its own backoff
     * instead ([MusePollBackoff]): a refused poll waits before it asks again, and a definite "subscription inactive"
     * shows in [describe] while every turn still serves the stored key.
     * Returns only the subs_usage object, and an empty object when a granted mint
     * carries none: Muse answered and has no usage for this account, which clears the bars (Oct 10, 2026), where a
     * null is only "nothing was asked".
     */
    public suspend fun usageFields(): JsonObject? {
        val snapshot = store.read() ?: return null
        // The probe and its reading are one function since slice 3: this class gained answer(), and splitting the
        // two halves of one poll is what pushed it over the function ceiling, so the holds read as one line here.
        val accessToken = snapshot.accessToken?.takeUnless {
            renewal.latch.isLatched(snapshot.identity) || holds.suppresses(snapshot) ||
                pollBackoff.waits(snapshot)
        } ?: return null
        return when (val attempt = attemptFor(accessToken, snapshot)) {
            is MuseMintAttempt.Granted -> {
                holds.clear()
                pollBackoff.clear()
                attempt.key.fields["subs_usage"] as? JsonObject ?: JsonObject(emptyMap())
            }
            is MuseMintAttempt.InvalidAccountToken -> {
                invalidAccountToken(accessToken, allowChangedTokenRetry = false)
                null
            }
            is MuseMintAttempt.SubscriptionRequired,
            is MuseMintAttempt.RateLimited,
            is MuseMintAttempt.Denied,
            is MuseMintAttempt.Unavailable,
            -> {
                pollBackoff.refused(snapshot, attempt)
                null
            }
        }
    }

    // Failure-handling slice 3: the plan-tier rejection this used to veto on is read as what it is by MuseReplies
    // (a plan limit, never a refused login), so no refresh is planned for it and this provider carries no rule
    // about a body. The default answer — refresh a refused login — is this provider's answer.

    override suspend fun describe(): AuthDescription = store.describe(holds, pollBackoff, renewal.latch)

    override fun observedCredentialKey(): String? = store.observedCredentialKey()

    override fun credentialIdentity(): CredentialFileIdentity? = credentialEvidence().identity

    override fun credentialPresence(): CredentialPresence = credentialEvidence().presence

    override fun credentialEvidence(): CredentialEvidence = CredentialFileEvidenceReader.read(authPath)

    private suspend fun mint(
        accessToken: String,
        snapshot: MuseCredentialSnapshot,
        allowChangedTokenRetry: Boolean = true,
    ): RefreshOutcome = when (val attempt = attemptFor(accessToken, snapshot)) {
        is MuseMintAttempt.Granted -> {
            val ctx = currentCoroutineContext()
            val guard = MuseMintWriteGuard { ctx.ensureActive() }
            // A key whose write fails is kept and served until it is written (MuseKeptKey), so false here is only a
            // login that changed under the mint or a file that cannot be read.
            if (mintPersistence.keepGranted(kept.retained, accessToken, attempt.key, log, guard)) {
                store.clearCache()
                holds.clear()
                pollBackoff.clear()
                RefreshOutcome.Refreshed(Credentials.Bearer(attempt.key.apiKey))
            } else {
                RefreshOutcome.Rejected("minted key discarded: the credential changed or cannot be read")
            }
        }
        is MuseMintAttempt.InvalidAccountToken ->
            invalidAccountToken(accessToken, allowChangedTokenRetry)
        is MuseMintAttempt.SubscriptionRequired,
        is MuseMintAttempt.RateLimited,
        is MuseMintAttempt.Denied,
        is MuseMintAttempt.Unavailable,
        -> verdict.hold(snapshot, attempt)
    }

    private suspend fun attemptFor(
        accessToken: String,
        snapshot: MuseCredentialSnapshot,
    ): MuseMintAttempt {
        val mint = suspend {
            val attempt = Cancellables.runCatchingCancellable {
                mintCall(accessToken, MuseMintMode.REFRESH)
            }.getOrElse { failure ->
                // Audit, Nov 9, 2026: a mint the request never reached is no verdict on the account and holds nothing.
                store.clearCache()
                MuseMintAttempt.Unavailable("key mint transport failed (${SafeFailureText.render(failure)})")
            }
            MintFlightResult(accessToken, snapshot.identity, attempt)
        }
        // A coalesced mint for another token or file state answers nothing here: this one mints on its own.
        val flown = mintFlight.run { mint() }
        return if (flown.forToken(accessToken, snapshot)) flown.attempt else mint().attempt
    }

    private suspend fun invalidAccountToken(
        usedAccessToken: String,
        allowChangedTokenRetry: Boolean,
    ): RefreshOutcome {
        val current = store.read()
        val currentAccessToken = current?.accessToken
        return when {
            currentAccessToken == usedAccessToken -> {
                renewal.latch.latch(current.identity)
                store.clearCache()
                log("[muse-auth] account access token rejected; sign in again")
                RefreshAttempt.InvalidGrant().rejection
            }
            allowChangedTokenRetry && currentAccessToken != null ->
                mint(currentAccessToken, current, allowChangedTokenRetry = false)
            currentAccessToken == null -> {
                log("[muse-auth] account access token rejected, and the credential file holds none now; sign in again")
                RefreshOutcome.NoRefreshToken
            }
            else -> {
                log(
                    "[muse-auth] account access token rejected, and the credential file's token changed since; " +
                        "the next refresh tries the new one",
                )
                RefreshOutcome.Rejected("account access token changed during the mint")
            }
        }
    }
}

private data class MintFlightResult(
    val accessToken: String,
    val identity: CredentialFileIdentity?,
    val attempt: MuseMintAttempt,
) {
    /** The token is the single-flight KEY, so this type holds one by construction. */
    override fun toString(): String =
        "MintFlightResult(accessToken=<redacted>, identity=$identity, attempt=$attempt)"

    fun forToken(token: String, snapshot: MuseCredentialSnapshot): Boolean =
        accessToken == token && identity == snapshot.identity
}
