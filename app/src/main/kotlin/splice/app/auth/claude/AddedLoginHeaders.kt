// NEW: door-default (docs/specs/door-default.md), the ruling of Nov 17, 2026. A Claude head forwards the
// caller's own login, so splice held no credential to ask Anthropic what it serves, and a head with no list kept
// started with none: the door, which runs Claude's models on the Claude accounts added to splice, then had no Claude
// model to list. The list is asked with an added account's token instead, read from its folder as it is now; the
// pool that serves the account's turns renews that token, and nothing here does.
//
// FIXED: 2026-12-15 — the oldest added account's token was sent even after it expired. The pool renews only the
// accounts it serves turns on, so an idle oldest account kept a dead token while newer ones held live ones, and every
// ask drew a 401: torad-server's Claude list sat on a copy kept from Dec 6. The first account whose token is still
// alive is asked with now. EndpointModels.presenting watches which account that is and whether its token is alive, so
// adding an account, or the one asked with dying or coming back alive, asks again at the next recheck. The pool
// renewing a live token is not watched: the same account lists the same models, and the head's turns run on the
// caller's own login, so a renewal must not re-ask, republish, or hold a turn that arrives before the next recheck.
package splice.app.auth.claude

import splice.core.util.WallClock
import splice.models.roster.DeclaredHeads
import splice.usage.quota.CLAUDE_OAUTH_BETA
import java.nio.file.Path

/** The headers that present a Claude account added to a head, for asking what Anthropic serves it. */
internal class AddedLoginHeaders(
    stateDir: Path,
    declared: DeclaredHeads = DeclaredHeads { emptyMap() },
    private val now: WallClock = WallClock(System::currentTimeMillis),
) {
    private val accounts = ClaudeRouteAccounts(ClaudeAccountFolders(stateDir), declared)
    private val facts = ClaudeLoginFactsReader()

    /** The token of the account [head]'s list is asked with, as a request presents it; null when no added account
     *  holds one. Read at probe time only; the token never enters a log or a view. */
    fun of(head: String): Map<String, String>? {
        val token = asked(head)?.lease?.token ?: return null
        return mapOf(AUTHORIZATION to "Bearer $token", ANTHROPIC_BETA to CLAUDE_OAUTH_BETA)
    }

    /** What the roster recheck watches for [head]: the folder of the account its list is asked with and whether that
     *  account's token is alive, never the token; null when no added account holds one. A renewal of a live token
     *  leaves it as it was. */
    fun watched(head: String): String? = asked(head)?.let { "${it.directory} alive=${it.alive}" }

    /** [head]'s first added account, in the pool's oldest-first order, whose token is still alive; with none alive,
     *  the one that expires last, whose refusal then says no account holds a live token. A provider the gateway serves
     *  under its own key is asked with an account of a head that serves it (ClaudeRouteAccounts). */
    private fun asked(head: String): AskedAccount? {
        val at = now()
        val held = accounts.of(head).mapNotNull { account ->
            facts.lease(account.directory)?.let { AskedAccount(account.directory, it, it.alive(at)) }
        }
        return held.firstOrNull(AskedAccount::alive) ?: held.maxByOrNull { it.lease.expiresAtMs ?: Long.MIN_VALUE }
    }
}

/** An added account's folder, the token it holds, and whether that token was alive when it was read. */
private data class AskedAccount(val directory: Path, val lease: ClaudeTokenLease, val alive: Boolean)

// The headers an OAuth login rides in on Anthropic's API: the bearer, and the beta flag that admits it.
private const val AUTHORIZATION = "Authorization"
private const val ANTHROPIC_BETA = "anthropic-beta"
