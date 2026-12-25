// NEW: account mutations publish into the head they belong to, without restarting engines or clearing sessions.
package splice.auth.claude

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import splice.auth.WiredAccount
import splice.auth.WiredAccountsRead
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.upstream.Ticker
import splice.upstream.codemode.ProcessTicker
import java.util.concurrent.ConcurrentHashMap

// why: a login lands as files, and only a request's admission rereads them; a session stopped at its limit sends
// none, so the logins are reread this often whether or not anything is in flight.
private const val LOGIN_RECHECK_MS = 30_000L

public fun interface ClaudePoolChange {
    public fun publish()
    public fun withdraw(label: String): Unit = publish()
    public fun completeWithdrawal(label: String): Unit = publish()

    /** [publish], for a sign-in the person just finished as [label]. */
    public fun signedIn(label: String): Unit = publish()

    /** The login [label] is about to leave [source], a head this pool follows. */
    public fun sourceWithdraws(source: String, label: String) {}
}

/** What the daemon does when a login joins a head. */
public fun interface LoginJoined {
    public fun joined(head: String)
}

public class ClaudePoolChanges(private val onJoined: LoginJoined = LoginJoined {}) {
    private val heads = ConcurrentHashMap<String, ClaudePoolChange>()
    private val accounts = ConcurrentHashMap<String, List<WiredAccount>>()
    private val followers = ConcurrentHashMap<String, MutableSet<String>>()

    public fun view(head: String, initial: List<WiredAccount>): WiredAccountsRead {
        accounts.putIfAbsent(head, initial.toList())
        return WiredAccountsRead { accounts.getValue(head) }
    }

    /** The account each head's label last proved, so a login to another account in the same place is a new login. */
    private val proved = ConcurrentHashMap<String, String>()

    /** A login joined [head] when a label is new, or when a place now proves another account than it did: a
     *  second account signed in to ~/.claude, the label stayed native:claude, and nothing woke. */
    public fun accounts(head: String, current: List<WiredAccount>) {
        val swapped = current.filter { reproved(head, it) }
        val before = accounts.put(head, current.toList())?.map { it.label }?.toSet() ?: return
        if (swapped.isNotEmpty() || current.any { it.label !in before }) onJoined.joined(head)
    }

    /** Whether [account] proves another account than its label last did, remembering the one it proves now. A
     *  credential not yet proved says nothing: a token refresh is unproved for a moment and then proves the same one. */
    private fun reproved(head: String, account: WiredAccount): Boolean {
        val now = account.credential.account ?: return false
        val previous = proved.put("$head:${account.label}", now)
        return previous != null && previous != now
    }

    /** Rereads every head's logins every [LOGIN_RECHECK_MS] in [scope], so a login added while every session sits at
     *  its limit, sending nothing, still joins and wakes them. A head whose reread fails is logged and tried again. */
    public fun watch(scope: CoroutineScope, log: LogSink, ticker: Ticker = ProcessTicker()) {
        scope.launch {
            while (ticker.awaitTick(LOGIN_RECHECK_MS)) {
                heads.forEach { (head, change) ->
                    Cancellables.runCatchingBestEffort { change.publish() }.onFailure {
                        log("[accounts] $head: logins not reread (${SafeFailureText.render(it)})\n")
                    }
                }
            }
        }
    }

    public fun bind(head: String, change: ClaudePoolChange) {
        heads[head] = change
    }

    /** Registers [followerKey] to re-read its accounts whenever [sourceKey] publishes or completes a withdrawal. */
    public fun follow(sourceKey: String, followerKey: String) {
        if (sourceKey == followerKey) return
        followers.computeIfAbsent(sourceKey) { ConcurrentHashMap.newKeySet() }.add(followerKey)
    }

    public fun withdraw(head: String, label: String) {
        val primary = heads[head]
        followersOf(head, primary).forEach { it.sourceWithdraws(head, label) }
        primary?.withdraw(label)
    }

    public fun completeWithdrawal(head: String, label: String) {
        val primary = heads[head]
        primary?.completeWithdrawal(label)
        notifyFollowers(head, primary)
    }

    public fun publish(head: String): Boolean {
        val change = heads[head] ?: return false
        change.publish()
        notifyFollowers(head, change)
        return true
    }

    /** [publish], for a sign-in the person just finished as [label] on [head]. */
    public fun signedIn(head: String, label: String): Boolean {
        val change = heads[head] ?: return false
        change.signedIn(label)
        notifyFollowers(head, change)
        return true
    }

    private fun notifyFollowers(sourceHead: String, primary: ClaudePoolChange?) {
        followersOf(sourceHead, primary).forEach(ClaudePoolChange::publish)
    }

    private fun followersOf(sourceHead: String, primary: ClaudePoolChange?): List<ClaudePoolChange> =
        followers[sourceHead].orEmpty().mapNotNull(heads::get).filter { it !== primary }
}
