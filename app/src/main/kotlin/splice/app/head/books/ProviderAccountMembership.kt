// NEW: a provider's OAuth logins follow their files while splice runs. A login added, removed or renamed on disk is
// published into the live pool, its quota tracker, its holds and its poller, without restarting anything.
package splice.app.head.books

import splice.app.provider.ProviderBuild
import splice.auth.ProviderAccounts
import splice.auth.WiredAccount
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.head.usage.TrackedAccountQuota
import splice.oauth.OAuthAccountFiles
import splice.topology.TopologyLoader
import splice.upstream.codemode.ProcessElapsedNow
import splice.upstream.credentials.AccountMembershipRefresh
import splice.upstream.credentials.AccountPool
import splice.upstream.credentials.PoolAccount
import splice.upstream.retry.RateLimitCooldown
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// why: the operation names HandledFailures records, so an unreadable login folder leaves a line naming its site.
private const val REFRESH_SITE = "provider.account_membership.refresh"
private const val SIGNATURE_SITE = "provider.account_membership.signature"

/** The live membership of one provider's OAuth pool: re-read from disk when its files change, or at once when a
 *  sign-in, removal or rename asks for it. Existing sessions, holds and leased turns of the logins that stay are kept;
 *  a login that left loses its quota tracker, its hold, its pins and its place in the order, and a login that joined
 *  starts with none of them. */
internal class ProviderAccountMembership(
    private val ctx: ProviderBuild,
    private val source: ProviderAccounts,
    private val pool: AccountPool,
    quota: BooksQuota,
    private val stores: ProviderStores,
    private val sharedPools: SharedPools,
    private val log: LogSink,
) : AccountMembershipRefresh {
    private val key = ctx.key
    private val lock = ReentrantLock()
    private val sources = CopyOnWriteArrayList<ProviderAccounts>()
    private val elapsed = ProcessElapsedNow()
    private val files = OAuthAccountFiles()
    private val kind = AuthKindRegistry.from(ctx.providerCfg.auth.kind) as? AuthKind.OAuth
    private val primaryFile: Path? = kind?.let {
        Path.of(TopologyLoader.expandHome(ctx.providerCfg.auth.loginFile ?: it.authFile))
    }
    private val trackers = quota.accounts
    private val poller = quota.polling
    private var signature: List<String>? = null
    private var live: List<WiredAccount> = source.current()

    init {
        // No signature yet: the files may have changed since [source] read them, so the first refresh reads them again.
        watch(source)
    }

    /** Another route over these same logins reads the membership as it is now and follows each change. */
    fun watch(view: ProviderAccounts?) {
        if (view == null) return
        lock.withLock {
            if (sources.none { it === view }) {
                view.publish(live)
                sources += view
            }
        }
    }

    override fun refresh() {
        val next = fingerprint()
        val gone = lock.withLock {
            if (next != null && next == signature) return
            rereadLocked(next)
        }
        forgetPolicies(gone)
    }

    override fun reread() {
        val next = fingerprint()
        val gone = lock.withLock { rereadLocked(next) }
        forgetPolicies(gone)
    }

    /** After [lock] is let go: a press on the console holds the pool and waits for it ([SharedPools.forgetPolicy]). */
    private fun forgetPolicies(gone: List<String>) {
        gone.forEach { label -> sharedPools.forgetPolicy(key, pool, label) }
    }

    /** Publishes the logins as they are on disk, and answers the labels no login holds any more. */
    private fun rereadLocked(nextSignature: List<String>?): List<String> {
        val accounts = Cancellables.runCatchingCancellable { source.reread() }.getOrElse { failure ->
            HandledFailures.record(REFRESH_SITE, failure, log)
            return emptyList()
        }
        if (accounts.isEmpty()) return emptyList()
        val gone = try {
            update(accounts)
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record(REFRESH_SITE, failure, log)
            return emptyList()
        }
        signature = nextSignature
        return gone
    }

    private fun update(accounts: List<WiredAccount>): List<String> {
        val previous = pool.members.associateBy(PoolAccount::label)
        val incoming = accounts.associateBy(WiredAccount::label)
        val removed = previous.keys.filter { label ->
            val account = incoming[label]
            account == null || account.auth !== previous.getValue(label).auth
        }
        removed.forEach { label ->
            trackers.remove(label)?.retire()
            sharedPools.holds.forget(key, label)
        }
        val members = accounts.map { account ->
            previous[account.label]?.takeIf { it.auth === account.auth } ?: newMember(account)
        }
        pool.members = members
        publish(accounts)
        poller.update(accounts, trackers)
        return removed.filterNot(incoming::containsKey)
    }

    private fun newMember(account: WiredAccount): PoolAccount {
        sharedPools.holds.forget(key, account.label)
        val tracker = trackers.computeIfAbsent(account.label) { stores.accountQuota(key, account) }
        return PoolAccount(
            label = account.label,
            primary = account.primary,
            auth = account.auth,
            quota = TrackedAccountQuota(tracker, account.quota.read),
            cooldown = RateLimitCooldown(elapsed, store = sharedPools.holds.forAddedAccount(key, account.label)),
            credentialPresent = account.credential.present,
            extraHeaders = account.extraHeaders,
        )
    }

    private fun publish(accounts: List<WiredAccount>) {
        live = accounts
        sources.forEach { it.publish(accounts) }
    }

    /** A cheap stamp of the login files: only a change sends [refresh] to read them again. */
    private fun fingerprint(): List<String>? {
        val kind = kind ?: return null
        val primary = primaryFile ?: return null
        return Cancellables.runCatchingCancellable {
            val entries = mutableListOf(stamp(primary))
            val dir = files.poolDir(kind, primary)
            if (Files.isDirectory(dir)) {
                Files.newDirectoryStream(dir).use { stream -> stream.forEach { entries += stamp(it) } }
            }
            entries.sorted()
        }.onFailure { failure -> HandledFailures.record(SIGNATURE_SITE, failure, log) }.getOrNull()
    }

    private fun stamp(path: Path): String =
        Cancellables.runCatchingCancellable {
            val size = Files.size(path)
            val modified = Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toInstant()
            "${path.fileName}:$size:$modified"
        }.getOrElse { failure ->
            if (failure is NoSuchFileException) "${path.fileName}:missing" else "${path.fileName}:unreadable"
        }
}
