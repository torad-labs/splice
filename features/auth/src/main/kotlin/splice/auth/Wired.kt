// PORT-OF: splice/app/Daemon.kt (Wired) @ ed5c868 — the provider keeps its legacy primary auth,
// while OAuth heads also carry every discovered credential into head-local account-pool assembly.
package splice.auth

import splice.accounts.claude.ClaudeLoginPlaceId
import splice.core.auth.ClientAuthProvider
import splice.core.auth.RefreshableAuthProvider
import splice.upstream.CredentialHeaders
import splice.upstream.Provider
import splice.upstream.credentials.AccountQuotaSource
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/** One discovered OAuth account, with secrets retained behind [auth]. */
public data class WiredAccount(
    public val label: String,
    public val primary: Boolean,
    public val auth: RefreshableAuthProvider,
    public val quota: WiredAccountQuota,
    public val credential: WiredAccountCredential = WiredAccountCredential(),
    public val extraHeaders: CredentialHeaders? = null,
    /** A read-only native place, never a managed folder or the caller's forwarding placeholder. */
    public val nativePlace: ClaudeLoginPlaceId? = null,
)

/** Where one account's quota is kept on disk, and how a live reading of it is taken. */
public data class WiredAccountQuota(
    public val file: Path,
    public val read: AccountQuotaSource? = null,
)

/** Whether splice can load one account's credential, and when it cannot, why. */
public data class WiredAccountCredential(
    public val present: Boolean = true,
    /** V4-410: why splice will not load this account's credential (a symlinked file), in words. */
    public val refusal: String? = null,
    /** The account a native place's credential proved, once its profile was read: a login to another account in the
     *  same place changes it while the label stays. Null until proved, and for every other kind of account. */
    public val account: String? = null,
)

/** Chooses the legacy primary when readable, otherwise the first readable labeled credential. */
public object WiredAccounts {
    public fun providerAccount(accounts: List<WiredAccount>): WiredAccount {
        val readablePrimary = accounts.singleOrNull { it.primary && it.credential.present }
        return readablePrimary ?: accounts.firstOrNull { it.credential.present }
            ?: accounts.single(WiredAccount::primary)
    }
}

/** Reads an app-owned immutable account publication, without giving a value bundle a mutable handle. */
public fun interface WiredAccountsRead {
    public fun current(): List<WiredAccount>
}

/** A provider's logins as its routes read them, replaced when a reread finds a login added, removed or renamed. */
public class ProviderAccounts(
    initial: List<WiredAccount>,
    private val reread: WiredAccountsRead,
) : WiredAccountsRead {
    private val current = AtomicReference(initial.toList())

    override fun current(): List<WiredAccount> = current.get()

    public fun reread(): List<WiredAccount> = reread.current()

    public fun publish(accounts: List<WiredAccount>) {
        current.set(accounts.toList())
    }
}

/** Provider + default auth chosen by dispatch, plus OAuth accounts when this is a pooled head. */
public data class Wired(
    public val provider: Provider,
    public val auth: RefreshableAuthProvider,
    public val accounts: List<WiredAccount> = emptyList(),
    public val membership: WiredAccountsRead? = null,
    /** The logins a provider's routes read live, and how to read them again from disk. */
    public val accountSource: ProviderAccounts? = null,
) {
    public val liveAccounts: List<WiredAccount> get() = accountSource?.current() ?: membership?.current() ?: accounts

    init {
        val defaultAuth = accounts.takeIf { it.isNotEmpty() }
            ?.let(WiredAccounts::providerAccount)
            ?.auth
        require(defaultAuth == null || auth is ClientAuthProvider || defaultAuth === auth) {
            "wired OAuth accounts must contain the provider's default auth"
        }
    }
}
