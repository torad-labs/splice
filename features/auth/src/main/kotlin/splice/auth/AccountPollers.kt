package splice.auth

import splice.auth.claude.ClaudeNativeQuota
import splice.auth.claude.LoginReadAgain
import splice.core.auth.AuthProvider
import splice.head.usage.QuotaTracker
import splice.usage.quota.QuotaPoller
import java.util.concurrent.CopyOnWriteArrayList

/** One live poller per login. A replacement credential under the same label retires its old poller first. */
public class AccountPollers(private val start: Start) : LoginReadAgain {
    public fun interface Start {
        public operator fun invoke(
            auth: AuthProvider,
            tracker: QuotaTracker,
            label: String?,
            native: ClaudeNativeQuota?,
        ): QuotaPoller?
    }

    private data class Owned(val auth: AuthProvider, val poller: QuotaPoller)

    private val held = LinkedHashMap<String, Owned>()
    private val live = CopyOnWriteArrayList<QuotaPoller>()

    /** Usage readers retain this live list while native logins join and leave. */
    public val pollers: List<QuotaPoller> get() = live

    public override suspend fun readAgain(label: String): Boolean {
        val current = synchronized(this) { held[label]?.poller }
        return current?.readNow() != null
    }

    @Synchronized
    public fun primary(auth: AuthProvider, tracker: QuotaTracker) {
        retain("primary", auth) { start(auth, tracker, null, null) }
    }

    @Synchronized
    public fun update(accounts: List<WiredAccount>, trackers: Map<String, QuotaTracker>) {
        val labels = accounts.mapTo(mutableSetOf(), WiredAccount::label)
        (held.keys - labels).forEach(::remove)
        for (account in accounts) {
            retain(account.label, account.auth) {
                val native = account.quota.read as? ClaudeNativeQuota
                start(account.auth, trackers.getValue(account.label), account.label, native)
            }
        }
    }

    @Synchronized
    public fun remove(label: String) {
        val owner = held.remove(label) ?: return
        owner.poller.stop()
        live.remove(owner.poller)
    }

    private inline fun retain(label: String, auth: AuthProvider, create: () -> QuotaPoller?) {
        if (held[label]?.auth === auth) return
        remove(label)
        val poller = create() ?: return
        held[label] = Owned(auth, poller)
        live.add(poller)
    }
}
