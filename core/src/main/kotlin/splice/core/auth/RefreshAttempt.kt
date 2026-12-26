package splice.core.auth

/** One provider refresh POST's classified verdict — the signal RefreshOutcome.Rejected needs to
 *  tell a confirmed-dead token (InvalidGrant) from any other non-retryable rejection (Denied). */
public sealed class RefreshAttempt<out T> {
    /** The endpoint granted rotated tokens. */
    public data class Granted<T>(val tokens: T) : RefreshAttempt<T>()

    /** A refusal applies to the token posted, not necessarily the pair now on file. */
    public sealed class Refusal(public val rejection: RefreshOutcome.Rejected) : RefreshAttempt<Nothing>()

    /** 401/403, or an explicit `error":"invalid_grant"` body. Never repeat the endpoint's detail to the operator. */
    public data class InvalidGrant(val detail: String = INVALID_GRANT_REASON) :
        Refusal(RefreshOutcome.Rejected(INVALID_GRANT_REASON, RefreshOutcome.Rejected.Kind.INVALID_GRANT))

    /** A missing access_token or unrecognized status does not prove the refresh token is dead. */
    public data class Denied(val detail: String) : Refusal(RefreshOutcome.Rejected(detail))

    /** The endpoint could not answer this time (429, 500, 502, 503 or 504): no verdict on the login. One POST is one
     *  exchange, and the turn's retry engine asks again 2 s and then 4 s later (failure-handling slice 4). */
    public data class Unavailable(val detail: String) : RefreshAttempt<Nothing>()
}

/**
 * The one refresh POST — `grant_type=refresh_token` against the provider's token endpoint —
 * returning the classified verdict rather than a nullable token bundle.
 *
 * The OAuth adapter owns the URL, transport and rotated-token shape [T]. Transport failures throw;
 * the renewal stage distinguishes them from a refusal or a failure to read the credential file.
 */
public fun interface RefreshCall<T> {
    public suspend operator fun invoke(refreshToken: String): RefreshAttempt<T>
}
