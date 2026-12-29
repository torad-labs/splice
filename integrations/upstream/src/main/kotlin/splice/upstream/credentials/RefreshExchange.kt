package splice.upstream.credentials

import splice.core.auth.RefreshAttempt
import splice.core.auth.RefreshCall
import splice.core.auth.RefreshOutcome
import splice.core.util.Cancellables
import splice.core.util.SafeFailureText

// Bound the diagnostic excerpt to a short operator-facing message.
private const val REFRESH_ERROR_SNIPPET = 160

/** One uncached read of the provider's document. The two tokens and both operations belong to that same read. */
public class RenewalPair<T>(
    internal val access: String?,
    internal val refresh: String?,
    private val adopt: AdoptPeer,
    internal val persist: PersistGrant<T>,
) {
    /** Cache and serve a peer's access token using the provider's own expiry rules and credential shape. */
    public fun interface AdoptPeer {
        public operator fun invoke(access: String): RefreshOutcome.Refreshed?
    }

    /** Merge a grant into the provider's document. The old refresh token is available for optional rotation. */
    public fun interface PersistGrant<T> {
        public operator fun invoke(refresh: String, grant: T, access: String): RefreshOutcome
    }

    internal fun replacing(prior: String?): RefreshOutcome.Refreshed? =
        access?.takeIf { prior != null && it != prior }?.let { adopt(it) }
}

/** One exchange under [TokenRenewal]'s lock. Only the provider knows how to read, adopt or write its tokens. */
public class RefreshExchange<T>(
    private val call: RefreshCall<T>,
    private val grantedAccess: GrantedAccess<T>,
    private val read: ReadPair<T>,
) : RenewalStage {
    public fun interface GrantedAccess<T> {
        public operator fun invoke(grant: T): String?
    }

    public fun interface ReadPair<T> {
        public operator fun invoke(): RenewalPair<T>?
    }

    override suspend fun renew(prior: String?): RefreshOutcome {
        // TokenRenewal classifies local read errors. Only a failure of the POST is a transport failure.
        val current = read() ?: return RefreshOutcome.NoRefreshToken
        return current.replacing(prior)
            ?: current.refresh?.let { exchange(current, it) }
            ?: RefreshOutcome.NoRefreshToken
    }

    private suspend fun exchange(current: RenewalPair<T>, refresh: String): RefreshOutcome {
        val attempt = Cancellables.runCatchingCancellable { call(refresh) }
            .getOrElse { return RefreshOutcome.TransportFailed(it) }
        return when (attempt) {
            is RefreshAttempt.Granted -> {
                val access = grantedAccess(attempt.tokens)
                if (access != null) {
                    current.persist(refresh, attempt.tokens, access)
                } else {
                    confirm(current, RefreshOutcome.Rejected("refresh response missing access_token"))
                }
            }
            is RefreshAttempt.Refusal -> confirm(current, attempt.rejection)
            is RefreshAttempt.Unavailable -> RefreshOutcome.Unavailable(attempt.detail)
        }
    }

    /** A CLI may rotate without our lock while the POST is in flight. Adopt its new pair without spending it.
     *  Only the refused refresh token still on file confirms the refusal: a failed reread, a document that holds no
     *  tokens, or another refresh token says nothing of the credential there now. */
    private fun confirm(used: RenewalPair<T>, rejection: RefreshOutcome.Rejected): RefreshOutcome {
        val latest = Cancellables.runCatchingCancellable { read() }.getOrElse {
            val detail = SafeFailureText.render(it).take(REFRESH_ERROR_SNIPPET)
            return unconfirmed(rejection, "credential reread failed: $detail")
        }
        if (latest != null && latest.refresh == used.refresh) return rejection
        return latest?.replacing(used.access)
            ?: unconfirmed(rejection, "the credential file changed during the renewal")
    }

    private fun unconfirmed(rejection: RefreshOutcome.Rejected, detail: String): RefreshOutcome.Rejected =
        RefreshOutcome.Rejected("${rejection.reason}; $detail", RefreshOutcome.Rejected.Kind.UNCONFIRMED)
}
