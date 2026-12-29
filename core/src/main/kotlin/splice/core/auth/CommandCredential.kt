// NEW: custom-provider (issue #680, cp-credential). A provider on `auth = { kind = "command", credential_command }`
// gets its key from the team's own command, as Claude Code's apiKeyHelper does for Anthropic and awsAuthRefresh for
// Bedrock: a short-lived personal key renews by itself and nobody pastes keys.
//
// When it runs: when no key is held, when the held key expires within five minutes (the window the ChatGPT sign-in
// renews in), and once after the provider answers 401 (the retry engine's refused-login path, exchange), one run at a
// time per provider. A run that fails before the held key's expiry leaves that key in use, as the ChatGPT sign-in does.
// The key is held in this object's memory alone: never in a file, a log line, splice's state, the environment of any
// process splice starts (the command runs with the daemon's own environment, to which nothing is added), or an answer
// of the control plane; describe() names its state and expiry, never the key.
package splice.core.auth

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splice.core.topology.COMMAND_AUTH_WIRE
import splice.core.util.DaemonLog
import splice.core.util.LogSink
import splice.core.util.WallClock
import java.time.Instant

/** What a provider's command credential is now: [Held] (with its expiry, when it has one), [None] (never run) or
 *  [Failed]. Read by `/api/auth`, `splice claude`, `splice doctor` and the accounts page; it never carries the key.
 *  [fields] is the one mapping of a state onto the wire those answers share. */
public sealed class CommandCredentialState {
    /** `state`, and `expires_at` or `error` when this state has one. The words are [COMMAND_STATE_HELD],
     *  [COMMAND_STATE_NONE] and [COMMAND_STATE_FAILED], written here and nowhere else. */
    public fun fields(): Map<String, String> = when (this) {
        is Held -> buildMap {
            put(COMMAND_STATE_FIELD, COMMAND_STATE_HELD)
            expiresAt?.let { put(COMMAND_EXPIRES_FIELD, it.toString()) }
        }
        None -> mapOf(COMMAND_STATE_FIELD to COMMAND_STATE_NONE)
        is Failed -> mapOf(COMMAND_STATE_FIELD to COMMAND_STATE_FAILED, COMMAND_ERROR_FIELD to error)
    }

    public data class Held(val expiresAt: Instant?) : CommandCredentialState()

    public data object None : CommandCredentialState()

    /** [error] is what doctor and `splice claude` show. [said] is false when the command printed nothing and [error]
     *  is splice's own words (`exited <code>`, a timeout, no credential): the turn then says the person is not signed
     *  in, not those words. */
    public data class Failed(val error: String, val said: Boolean) : CommandCredentialState()
}

/** What one run of a provider's credential command produced. */
public sealed class CredentialRunResult {
    public class Key(public val token: String, public val expiresAt: Instant?) : CredentialRunResult() {
        override fun toString(): String = "Key(token=<redacted>, expiresAt=$expiresAt)"
    }

    /** [words] is what a failed run is shown as: the command's stderr, or splice's own words when it printed nothing.
     *  [said] is false in that second case, so a turn is not refused in splice's words. */
    public data class Failed(val words: String, val said: Boolean) : CredentialRunResult()
}

/** One run of a provider's credential command. */
public fun interface CredentialRun {
    public suspend operator fun invoke(): CredentialRunResult
}

/** What runs a provider's credential command: core starts no process, so the daemon gives it the one that does. */
public fun interface CredentialRuns {
    /** The run of [command], a provider's `credential_command`. */
    public fun of(command: String): CredentialRun
}

/** One provider's credential, from [run] (a CredentialRuns run of its `credential_command`). Shared by every head of
 *  the provider. */
public class CommandCredential(
    private val run: CredentialRun,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    private val log: LogSink = LogSink(DaemonLog::write),
) : RefreshableAuthProvider {
    private val lock = Mutex()

    @Volatile private var held: HeldKey? = null

    @Volatile private var last: CommandCredentialState = CommandCredentialState.None

    /** What the credential is now, for every surface that names it. */
    public val state: CommandCredentialState get() = last

    override suspend fun credentials(): Credentials? = usable()?.let { Credentials.ApiKey(it.token) }

    /** No key to be had is said in the command's words (or that the person is not signed in), so the turn's refusal
     *  says why, not only that. */
    override suspend fun answer(): LoginAnswer =
        credentials()?.let(LoginAnswer::Granted) ?: LoginAnswer.Unavailable(why())

    /** A renewal somebody asked for: the held key is replaced or dropped, so [state] says how the command ended, which
     *  is what `splice login` reads after a sign-in. */
    override suspend fun refresh(): Credentials? = lock.withLock {
        held = null
        runLocked()
    }?.let { Credentials.ApiKey(it.token) }

    /** After a 401: a key another turn already renewed since [refused] was sent is adopted; else the command runs. */
    override suspend fun exchange(refused: Credentials?): RefreshOutcome = lock.withLock {
        val sent = (refused as? Credentials.ApiKey)?.key
        if (sent == null || held?.token == sent) held = null
        usableLocked()?.let { RefreshOutcome.Refreshed(Credentials.ApiKey(it.token)) }
            ?: RefreshOutcome.Rejected(why())
    }

    override suspend fun exchange(): RefreshOutcome = exchange(null)

    /** A sign-in that just finished: the held key is dropped and the command runs once more now. */
    public suspend fun renewNow(): CommandCredentialState {
        refresh()
        return last
    }

    override suspend fun describe(): AuthDescription {
        val snapshot = last
        return AuthDescription(
            present = snapshot is CommandCredentialState.Held && freshUntil(snapshot.expiresAt),
            kind = COMMAND_KIND,
            fields = snapshot.fields(),
            canFetch = snapshot !is CommandCredentialState.Failed,
        )
    }

    private suspend fun usable(): HeldKey? {
        held?.takeIf(::fresh)?.let { return it }
        return lock.withLock { usableLocked() }
    }

    /** The held key while it is fresh, else a new one, else the held one again: [runLocked] leaves only a key that has
     *  not expired. */
    private suspend fun usableLocked(): HeldKey? = held?.takeIf(::fresh) ?: runLocked() ?: held

    private fun fresh(key: HeldKey): Boolean {
        return freshUntil(key.expiresAt)
    }

    private fun freshUntil(expires: Instant?): Boolean {
        if (expires == null) return true
        return expires.toEpochMilli() - clock() > RENEW_BEFORE_MS
    }

    private fun expired(key: HeldKey): Boolean = key.expiresAt != null && key.expiresAt.toEpochMilli() <= clock()

    /** One run's new key, or null when it failed. A failed run drops the held key only once that key has expired. Until
     *  then the state stays held, so the log line is what tells of the failure. */
    private suspend fun runLocked(): HeldKey? = when (val ran = run()) {
        is CredentialRunResult.Key -> HeldKey(ran.token, ran.expiresAt).also {
            held = it
            last = CommandCredentialState.Held(ran.expiresAt)
        }
        is CredentialRunResult.Failed -> {
            val kept = held?.takeUnless(::expired)
            if (kept == null) {
                held = null
                last = CommandCredentialState.Failed(ran.words, ran.said)
            } else {
                // The command's own words may hold a key, so they stay out of the log; splice's own words do not.
                val why = if (ran.said) "the command printed an error" else ran.words
                log("[auth] credential_command failed ($why); the held key is used until ${kept.expiresAt}\n")
            }
            null
        }
    }

    /** The command's own words, or that the person is not signed in when the command printed nothing. Splice's own
     *  `exited <code>` stays on the failed state for doctor and `splice claude`; it is not what a turn is told. */
    private fun why(): String {
        val failed = last as? CommandCredentialState.Failed ?: return COMMAND_NOT_SIGNED_IN
        return failed.error.takeIf { failed.said && it.isNotBlank() } ?: COMMAND_NOT_SIGNED_IN
    }

    /** The key itself, kept out of every rendering. */
    private data class HeldKey(val token: String, val expiresAt: Instant?) {
        override fun toString(): String = "HeldKey(token=<redacted>, expiresAt=$expiresAt)"
    }
}

/** The `state` field [CommandCredential.describe] names its state by, and the three words that field carries. */
internal const val COMMAND_STATE_FIELD: String = "state"
public const val COMMAND_STATE_HELD: String = "held"
public const val COMMAND_STATE_NONE: String = "none"
public const val COMMAND_STATE_FAILED: String = "failed"

private const val COMMAND_KIND = COMMAND_AUTH_WIRE

/** The field the expiry rides under, and the key a credential command prints it by. */
public const val COMMAND_EXPIRES_FIELD: String = "expires_at"

/** The field a failed command's words ride under. */
public const val COMMAND_ERROR_FIELD: String = "error"

/** What a provider on a credential command says of a person it holds no key for, which is also why a turn has no
 *  key when the command failed and said nothing. */
public const val COMMAND_NOT_SIGNED_IN: String = "you are not signed in"

// why: the window the ChatGPT sign-in renews in (CodexAuthProvider's proactive window): a key this close to its expiry
// could lapse mid-turn, so it is renewed before the turn is sent.
private const val RENEW_BEFORE_MS = 5L * 60 * 1000
