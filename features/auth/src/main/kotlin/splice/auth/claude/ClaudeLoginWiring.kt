// NEW: one daemon-owned native login owner serves both Accounts and managed launch refusal.
package splice.auth.claude

import kotlinx.coroutines.CoroutineScope
import splice.client.wrap.WrapStateRead
import splice.core.topology.Topology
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
    public fun create(topology: Topology): ClaudeLoginArm {
        val home = paths.rootDir.parent ?: paths.rootDir
        val places = ClaudeLoginLocations(home, paths).read(topology)
        val dispatcher = ProcessDispatchers().io()
        val native = NativeClaudeAuth(wrap, mapOf("HOME" to home.toString()), dispatcher)
        val profiles = ClaudeCredentialProfiles(paths.stateDir, log)
        val identities = identityRefresh
            ?: ClaudeIdentityRefresh(scope, dispatcher, profiles, ClaudeProfileProbe(userAgent, log), log)
        // A command's own login holds its account while it can send for it, or while its command renews it on its
        // next run. Signing in the account of a login that is signed out adds that account, so the person has it again.
        // A login the person removed from splice holds nothing either: splice neither lists nor serves it, so signing
        // its account in adds it (Nov 21, 2026: a removed login's account answered Already added and was on no card).
        val held = ClaudeHeldLogins { head, account ->
            places.firstOrNull { place ->
                place.target.head.key == head &&
                    !ClaudeRemovedOwnLogins(place.storeDir, log).removedAccount(account) &&
                    ClaudeNativeAuth(place.target.head.configDir, place.id, profiles, log).let { auth ->
                        val evidence = auth.credentialEvidence()
                        val sends = evidence.presence == CredentialPresence.PRESENT || evidence.renewable
                        sends && auth.credentialAccount() == account
                    }
            }?.id?.wire
        }
        // One store for both verbs: the sign-in files an account into it, and the arm's remove deletes from it.
        val folders = ClaudeAccountFolders(
            paths.stateDir,
            profileRefresh = identities,
            changes = poolChanges,
            held = held,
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
