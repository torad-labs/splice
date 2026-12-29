// NEW: V4-444 — the provider each assembled head serves with, by head key, so the Playground builds its one call
// through the head's own provider instead of a hand-built copy of each dialect's request (the copy drifted, and
// ChatGPT refused every Playground send with 400 "Input must be a list"). ManagedHeadFactory registers a head's
// provider when it assembles it; the probe reads it at call time. A head assembled again replaces its entry.
//
// A COMMAND WITH TWO OR MORE LOGINS (failover within one provider) also registers
// its pool and the logins it was built from, so the Playground sends as the login a real turn would use next: the
// pool's own read-only answer (AccountPool.nextTargetLabel), never the head's default credential.
package splice.diagnostics.probe

import splice.auth.Wired
import splice.auth.WiredAccount
import splice.core.auth.AuthProvider
import splice.head.usage.CompareSends
import splice.head.usage.ProviderReplyObserver
import splice.upstream.CredentialHeaders
import splice.upstream.Provider
import splice.upstream.credentials.AccountPool
import splice.upstream.credentials.PoolAccount
import java.util.concurrent.ConcurrentHashMap

/** The login a real turn would use next on a pooled command: its [label], its credential and its own headers. */
public data class PlaygroundLogin(
    public val label: String,
    public val auth: AuthProvider,
    public val headers: CredentialHeaders?,
    public val selectedAccount: PoolAccount? = null,
)

/** One head generation, captured before credentials suspend. Raw provider-only callers supply their own auth. */
public data class PlaygroundTarget(
    public val provider: Provider,
    public val auth: AuthProvider?,
    public val login: PlaygroundLogin?,
    public val observer: ProviderReplyObserver?,
    /** The head's budget and records, so a send is weighed and written like a request; null on a bare provider. */
    public val sends: CompareSends? = null,
    /** Every login of the command's pool is signed out or refused, so no turn could go as one of them now. */
    public val poolClosed: Boolean = false,
)

public class PlaygroundProviders {
    private val byKey = ConcurrentHashMap<String, Binding>()

    private data class Binding(
        val provider: Provider,
        val auth: AuthProvider? = null,
        val observer: ProviderReplyObserver? = null,
        val pool: AccountPool? = null,
        val sends: CompareSends? = null,
    )

    public fun register(key: String, provider: Provider) {
        byKey[key] = Binding(provider)
    }

    /** One publication owns the provider, actual auth, pool and reply receiver of an assembled head. */
    public fun bind(
        key: String,
        wired: Wired,
        pool: AccountPool?,
        observer: ProviderReplyObserver,
        sends: CompareSends? = null,
    ) {
        byKey[key] = Binding(wired.provider, wired.auth, observer, pooled(pool, wired.accounts), sends)
    }

    /** Standalone provider fixtures may attach their pool after registration. Production uses [bind]. */
    public fun logins(key: String, pool: AccountPool?, accounts: List<WiredAccount>) {
        val current = byKey[key] ?: return
        byKey[key] = current.copy(pool = pooled(pool, accounts))
    }

    public operator fun get(key: String): Provider? = byKey[key]?.provider

    public fun target(key: String): PlaygroundTarget? {
        val binding = byKey[key] ?: return null
        val pool = binding.pool?.takeIf { it.active }
        val login = pool?.let(::login)
        return PlaygroundTarget(
            binding.provider,
            binding.auth,
            login,
            binding.observer,
            binding.sends,
            poolClosed = pool != null && login == null,
        )
    }

    private fun pooled(pool: AccountPool?, accounts: List<WiredAccount>): AccountPool? = pool?.also {
        val labels = accounts.map(WiredAccount::label).toSet()
        require(accounts.isEmpty() || labels == it.members.map { member -> member.label }.toSet()) {
            "Playground binding and selector must start with the same accounts"
        }
    }

    private fun login(pool: AccountPool): PlaygroundLogin? {
        val account = pool.nextTargetLabel()?.let { label -> pool.members.singleOrNull { it.label == label } }
            ?: return null
        return PlaygroundLogin(account.label, account.auth, account.extraHeaders, account)
    }
}
