// The Claude half of failover within one provider (each provider gets a head, each head can have multiple
// subscriptions; heads are templates, so this serves ANY head
// built from the Claude template, under any key, plain `claude` included).
//
// Turns one command's accounts into the pool entries the head is assembled from. Entry one is the CALLER's own Claude
// Code sign-in: it forwards the caller's credential (ClientAuthProvider), so it is the head's own default auth and
// the pool's primary, and the pre-pool path is what a command with no added account still gets. Each added account
// follows, oldest first, with the credential of its own folder.
//
// A folder splice cannot read keeps its OWN row, with no credential and its own refusal in words (V4-410): the
// label is on the pool because somebody added it, and neither dropping it nor hanging its sentence on a working
// account's row tells the truth about which login needs signing in again.
package splice.app.provider

import splice.accounts.OWN_SIGN_IN_LABEL
import splice.accounts.claude.ClaudeLoginPlacesSource
import splice.auth.WiredAccount
import splice.auth.WiredAccountCredential
import splice.auth.WiredAccountQuota
import splice.auth.claude.ClaudeAccountFolders
import splice.auth.claude.ClaudeFolderAuth
import splice.auth.claude.ClaudeOAuthRefresh
import splice.auth.claude.ClaudeRouteAccounts
import splice.auth.claude.ClaudeTokenRefresh
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.util.LogSink
import splice.models.roster.DeclaredHeads
import splice.storage.config.StatePaths
import splice.upstream.CredentialHeaders
import splice.usage.quota.CLAUDE_OAUTH_BETA

internal class ClaudeAccountWiring(
    private val statePaths: StatePaths,
    private val log: LogSink,
    private val folders: ClaudeAccountFolders = ClaudeAccountFolders(statePaths.stateDir, log = log),
    private val refresh: ClaudeTokenRefresh = ClaudeTokenRefresh(ClaudeOAuthRefresh(log)::rotate),
    private val identities: splice.auth.claude.ClaudeIdentityRefresh? = null,
    nativePlaces: ClaudeLoginPlacesSource = ClaudeLoginPlacesSource { null },
    declared: DeclaredHeads = DeclaredHeads { emptyMap() },
) {
    private val routeAccounts = ClaudeRouteAccounts(folders, declared)
    private val native = ClaudeNativeAccountWiring(statePaths, nativePlaces, log, identities)
    private val owners = LoginOwners()

    /** The static owner key for [head]'s Claude folder, or null when multiple declared heads serve its provider. */
    fun canonicalKey(head: String): String? = routeAccounts.canonicalKey(head)

    /** Declared heads serving [head]'s provider when [head] is a gateway provider route without its own folder. */
    fun servingHeads(head: String): Set<String> = routeAccounts.servingHeads(head)

    /** Native places provide read-only selectable credentials. Without one, [caller] remains the forwarded primary;
     *  managed folders are always separate members, never a replacement for the native login owner. */
    fun accounts(head: String, caller: RefreshableAuthProvider): List<WiredAccount> {
        val added = routeAccounts.of(head)
        val places = native.accounts(head)
        if (added.isEmpty() && places.isEmpty()) return emptyList()
        val primary = places.ifEmpty {
            listOf(
                WiredAccount(
                    label = OWN_SIGN_IN_LABEL,
                    primary = true,
                    auth = caller,
                    quota = WiredAccountQuota(file = statePaths.quotaFile(head)),
                ),
            )
        }
        return primary + added.map { account ->
            WiredAccount(
                label = account.label,
                primary = false,
                auth = owners.held(CLAUDE_FOLDER_LOGIN, account.directory) {
                    ClaudeFolderAuth(
                        account.directory,
                        refresh = refresh,
                        log = log,
                        profiles = splice.auth.claude.ClaudeCredentialProfiles(statePaths.stateDir, log),
                        identities = identities,
                    )
                },
                quota = WiredAccountQuota(file = account.directory.resolve(QUOTA_FILE)),
                credential = WiredAccountCredential(present = account.refusal == null, refusal = account.refusal),
                extraHeaders = ClaudeLoginHeaders,
            )
        }
    }
}

/** The headers a login splice holds for a Claude head adds to each turn it carries (LAN share,
 *  docs/specs/lan-share.md). A held login is an OAuth login, and Anthropic serves one only on a request that names the
 *  OAuth beta. A caller signed in with OAuth names it itself; a node's Claude Code, launched on a word that is no
 *  login, names none. So the held login names it, beside the caller's own flags (ListValuedHeaders joins the lists). */
internal object ClaudeLoginHeaders : CredentialHeaders {
    override suspend fun invoke(credentials: Credentials): Map<String, String> =
        mapOf("anthropic-beta" to CLAUDE_OAUTH_BETA)
}

// why: each added account's quota snapshot lives beside its own credential, so no two logins share a window and
// removing an account takes its usage with it. The primary's stays in the per-head file every install already has.
private const val QUOTA_FILE = "quota.json"

// why: the kind a Claude login added to splice is held under (LoginOwners), beside the OAuth kinds that name their own.
private const val CLAUDE_FOLDER_LOGIN = "claude-folder"
