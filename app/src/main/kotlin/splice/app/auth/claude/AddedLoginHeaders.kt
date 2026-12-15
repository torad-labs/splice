// NEW: door-default (docs/specs/door-default.md), the ruling of Nov 17, 2026. A Claude head forwards the
// caller's own login, so splice held no credential to ask Anthropic what it serves, and a head with no list kept
// started with none: the door, which runs Claude's models on the Claude accounts added to splice, then had no Claude
// model to list. The list is asked with an added account's token instead, read from its folder as it is now; the
// pool that serves the account's turns renews that token, and nothing here does.
//
// FIXED: 2026-12-15 — the oldest added account's token was sent even after it expired. The pool renews only the
// accounts it serves turns on, so an idle oldest account kept a dead token while newer ones held live ones, and every
// ask drew a 401: torad-server's Claude list sat on a copy kept from Dec 6. The first account whose token is still
// alive is asked with now, and EndpointModels.presenting watches that token, so adding an account or the pool renewing
// the one asked with is a changed credential the roster recheck asks again for.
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

    /** [token] as a request presents it; null when no added account holds one. */
    fun of(head: String): Map<String, String>? {
        val token = token(head) ?: return null
        return mapOf(AUTHORIZATION to "Bearer $token", ANTHROPIC_BETA to CLAUDE_OAUTH_BETA)
    }

    /** The token [head]'s list is asked with: its first added account, in the pool's oldest-first order, whose token
     *  is still alive; with none alive, the one that expires last, whose refusal then says no account holds a live
     *  token. A provider the gateway serves under its own key is asked with an account of a head that serves it
     *  (ClaudeRouteAccounts). Read at probe time only; the value never enters a log or a view. */
    fun token(head: String): String? {
        val leases = accounts.of(head).mapNotNull { facts.lease(it.directory) }
        val at = now()
        val chosen = leases.firstOrNull { it.alive(at) } ?: leases.maxByOrNull { it.expiresAtMs ?: Long.MIN_VALUE }
        return chosen?.token
    }
}

// The headers an OAuth login rides in on Anthropic's API: the bearer, and the beta flag that admits it.
private const val AUTHORIZATION = "Authorization"
private const val ANTHROPIC_BETA = "anthropic-beta"
