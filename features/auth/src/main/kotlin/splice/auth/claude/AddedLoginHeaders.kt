// NEW: door-default (docs/specs/door-default.md), the ruling of Nov 17, 2026. A Claude provider forwards the caller's
// login, so splice held no credential to ask Anthropic what it serves, and a head with no list kept started with none:
// the door, which runs Claude's models on the Claude logins splice may use, then had no Claude model to list. The list is
// asked with a native Claude Code login read from its own folder, or an added account's token read from its folder as it
// is now; the pool that serves an account's turns renews added tokens, and nothing here does. Native credentials are
// only read, never copied, written or refreshed.
//
// FIXED: 2026-12-15 — the oldest added account's token was sent even after it expired. The pool renews only the
// accounts it serves turns on, so an idle oldest account kept a dead token while newer ones held live ones, and every
// ask drew a 401: one machine's Claude list sat on a copy kept from Dec 6. The first account whose token is still
// alive is asked with now. EndpointModels.presenting watches which account that is and how its token stands, so
// adding an account, or the one asked with dying or coming back alive, asks again at the next recheck. The pool
// renewing a live token is not watched: the same account lists the same models, and a renewal must not re-ask,
// republish, or hold a turn that arrives before the next recheck.
//
// FIXED: 2026-12-15 — a token alive by its expiry can still be refused: revoked, or its account removed at
// Anthropic. The list was asked with that one account alone, so the head sat on its kept list until the token's
// expiry while other accounts held tokens Anthropic accepts. Every account the ask can use is handed over in order,
// the probe passes a refused one on to the next, and a refused one is tried last until its folder holds another
// token. The recheck watches the account tried first, so learning a refusal moves it once and the next recheck finds
// it where it was, and a refused account renewed or signed in again is tried first again at the next recheck. A file
// that names no expiry is tried after every live one: the pool reads it as holding no credential
// (ClaudeFolderDocument), so it serves no turn on it and never renews it.
package splice.auth.claude

import splice.core.auth.CredentialKey
import splice.core.auth.Credentials
import splice.core.util.DaemonLog
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.models.list.HeldLogin
import splice.models.roster.DeclaredHeads
import splice.usage.quota.CLAUDE_OAUTH_BETA
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** The Claude logins splice may use for a provider's list: the native Claude Code login (when configured) and the
 *  accounts added to the head. */
public class AddedLoginHeaders(
    stateDir: Path,
    declared: DeclaredHeads = DeclaredHeads { emptyMap() },
    private val now: WallClock = WallClock(System::currentTimeMillis),
    /** Only the route selected by ClaudeLoginLocations may ask with Claude Code's native login. */
    private val native: ClaudeLoginLocation? = null,
    log: LogSink = LogSink(DaemonLog::write),
) {
    private val accounts = ClaudeRouteAccounts(ClaudeAccountFolders(stateDir), declared)
    private val facts = ClaudeLoginFactsReader()
    private val profiles = ClaudeCredentialProfiles(stateDir, log)
    private val removed = native?.let { ClaudeRemovedOwnLogins(it.storeDir, log) }

    /** The token Anthropic last refused in each account folder, keyed one way. Held in memory only: after a restart
     *  each refused account is asked once more before it is passed over again. */
    private val refused = ConcurrentHashMap<Path, String>()

    /** The accounts [head]'s list is asked with, in the order they are tried; empty when no added account and no
     *  native login holds a token. Read at probe time only; a token never enters a log or a view. */
    public fun of(head: String): List<HeldLogin> = asked(head).map { AddedLogin(it, refused) }

    /** What the roster recheck watches for [head]: the folder of the account tried first and how its token stands,
     *  never the token; null when no added account holds one. A renewal of a live token leaves it as it was. */
    public fun watched(head: String): String? = asked(head).firstOrNull()?.let { "${it.directory} ${it.standing}" }

    /** [head]'s accounts in the order they are tried: those whose token is alive — the native Claude Code login first,
     *  then the added accounts in the pool's oldest-first order — then any whose file names no expiry, then any whose
     *  token Anthropic refused. With none of those, the one that expires last alone, whose refusal then says so. A
     *  provider the gateway serves under its own key is asked with the accounts of a head that serves it
     *  (ClaudeRouteAccounts). */
    private fun asked(head: String): List<AskedAccount> {
        val at = now()
        val added = accounts.of(head)
        val held = listOfNotNull(ownLogin(head, added, at)) + added.mapNotNull { account ->
            facts.lease(account.directory)?.let { lease -> read(account.directory, lease, at) }
        }
        val tried = held.filter { it.standing != Standing.EXPIRED }.sortedBy(AskedAccount::standing)
        return tried.ifEmpty { listOfNotNull(held.maxByOrNull { it.lease.expiresAtMs ?: Long.MIN_VALUE }) }
    }

    /** Check the identity of this exact lease, not a second read of a file Claude Code can renew. */
    private fun ownLogin(head: String, added: List<ClaudeAccount>, at: Long): AskedAccount? {
        val directory = native?.target?.head?.takeIf { it.key == head }?.configDir ?: return null
        val lease = facts.lease(directory) ?: return null
        val login = read(directory, lease, at)
        val account = login.key?.let(profiles::read)?.uuid
        return login.takeUnless { removed?.hidden(account, added) == true }
    }

    /** The account [directory] holds [lease] for, and how that token stands at [at]. */
    private fun read(directory: Path, lease: ClaudeTokenLease, at: Long): AskedAccount {
        val key = CredentialKey.fromCredentials(Credentials.Bearer(lease.token))
        val standing = when {
            lease.expired(at) -> Standing.EXPIRED
            key != null && refused[directory] == key -> Standing.REFUSED
            lease.alive(at) -> Standing.LIVE
            else -> Standing.UNDATED
        }
        return AskedAccount(directory, lease, key, standing)
    }
}

/** How an added account's token stands for an ask, in the order accounts are tried. */
private enum class Standing {
    /** Alive by the expiry its file names. */
    LIVE,

    /** Its file names no expiry, which the pool reads as no credential. */
    UNDATED,

    /** Anthropic refused this very token before its expiry. */
    REFUSED,

    /** Past its expiry: tried only when no account holds anything else. */
    EXPIRED,
}

/** An added account's folder, the token it holds keyed one way beside it, and how that token stood when it was read. */
private data class AskedAccount(
    val directory: Path,
    val lease: ClaudeTokenLease,
    val key: String?,
    val standing: Standing,
)

/** One added account as a login to ask with. Its refusal is filed under its folder with the token keyed one way, so a
 *  later read of that folder tells the very token Anthropic refused from one it renewed or signed in again since. */
private class AddedLogin(
    private val account: AskedAccount,
    private val refusals: MutableMap<Path, String>,
) : HeldLogin {
    override val headers: Map<String, String> =
        mapOf(AUTHORIZATION to "Bearer ${account.lease.token}", ANTHROPIC_BETA to CLAUDE_OAUTH_BETA)

    override fun refused() {
        account.key?.let { refusals[account.directory] = it }
    }
}

// The headers an OAuth login rides in on Anthropic's API: the bearer, and the beta flag that admits it.
private const val AUTHORIZATION = "Authorization"
private const val ANTHROPIC_BETA = "anthropic-beta"
