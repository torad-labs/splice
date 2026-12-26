// NEW: one daemon-owned native login owner serves both Accounts and managed launch refusal.
package splice.auth.claude

import kotlinx.coroutines.CoroutineScope
import splice.client.wrap.WrapStateRead
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.storage.config.StatePaths
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.credentials.AccountCredentialIdentitySource.CredentialPresence
import splice.usage.quota.ClientUserAgent

/** One daemon's Claude login machinery: the [owner] of each command's own login, and the [accounts] port the
 *  `client` arm serves a head's added subscriptions through. Both sign in through the same [ClaudeAccountSignIn], so
 *  there is one place that knows how a Claude sign-in is started on this machine, and every one of them adds. */
public data class ClaudeLoginArm(public val owner: ClaudeLoginOwner, public val accounts: ClaudeAccountsPort)

public class ClaudeLoginWiring(
    private val paths: StatePaths,
    private val scope: CoroutineScope,
    private val wrap: WrapStateRead,
    private val log: LogSink,
    private val userAgent: ClientUserAgent = ClientUserAgent { null },
    private val identityRefresh: ClaudeIdentityRefresh? = null,
    private val poolChanges: ClaudePoolChanges? = null,
) {
    public fun create(places: List<ClaudeLoginLocation>): ClaudeLoginArm {
        val home = paths.homeDir
        val dispatcher = ProcessDispatchers().io()
        val native = NativeClaudeAuth(wrap, mapOf("HOME" to home.toString()), dispatcher)
        val profiles = ClaudeCredentialProfiles(paths.stateDir, log)
        val identities = identityRefresh
            ?: ClaudeIdentityRefresh(scope, dispatcher, profiles, ClaudeProfileProbe(userAgent, log), log)
        // One store for both verbs: the sign-in files an account into it, and the arm's remove deletes from it.
        val folders = ClaudeAccountFolders(
            paths.stateDir,
            profileRefresh = identities,
            changes = poolChanges,
            held = NativeLoginHolders(places, profiles, log),
            log = log,
        )
        val signIn = ClaudeAccountSignIn(folders, native, scope, log)
        return ClaudeLoginArm(
            owner = ClaudeLoginOwner(
                places,
                ClaudeLoginRead(paths, log, WallClock(System::currentTimeMillis), identities),
                signIn,
                poolChanges,
            ),
            accounts = ClaudeAccountsPort(signIn, folders),
        )
    }
}

/** A native login holds its account while it can send or renew. Removing it releases the account
 *  for both offline and daemon sign-in, without rewriting the client’s credentials. */
public class NativeLoginHolders(
    private val places: List<ClaudeLoginLocation>,
    private val profiles: ClaudeCredentialProfiles,
    private val log: LogSink,
) : ClaudeHeldLogins {
    public override fun label(head: String, account: String): String? = places.firstOrNull { place ->
        place.target.head.key == head && !ClaudeRemovedOwnLogins(place.storeDir, log).removedAccount(account) &&
            holds(place, account)
    }?.id?.wire

    private fun holds(place: ClaudeLoginLocation, account: String): Boolean {
        val auth = ClaudeNativeAuth(place.target.head.configDir, place.id, profiles, log)
        val evidence = auth.credentialEvidence()
        val sends = evidence.presence == CredentialPresence.PRESENT || evidence.renewable
        return sends && auth.credentialAccount() == account
    }
}
