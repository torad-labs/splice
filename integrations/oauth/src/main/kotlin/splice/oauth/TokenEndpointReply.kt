// How a token endpoint's failed answer reads, for the three token refreshes (KimiRefresh, GrokRefresh, CodexRefresh).
// Failure-handling slice 4 took their own loop of three POSTs away: one refresh is one exchange, and the turn's retry
// engine asks again 2 s and then 4 s later when this reads the answer as unavailable (final-design.md section 8).
package splice.oauth

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Parameters
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.core.auth.RefreshAttempt
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.wire.HttpStatus

/** Parses a 2xx token-endpoint response body into the provider's refreshed token payload. */
internal fun interface TokenBodyParser<T> {
    operator fun invoke(body: String): T?
}

/** Reads and classifies a token endpoint's response once for CodexRefresh, GrokRefresh and KimiRefresh.
 *  401, 403 or an invalid_grant body is the login refused for good, even under a busy status; 429, 500,
 *  502, 503 and 504 say the endpoint could not answer now; any other status is a denial that is no verdict
 *  on the token. Also shares the standard form-encoded refresh POST used by Codex and Grok. */
internal class TokenEndpointReply(private val json: Json) {
    private val unavailable = setOf(
        HttpStatus.TOO_MANY_REQUESTS,
        HttpStatus.INTERNAL_SERVER_ERROR,
        HttpStatus.BAD_GATEWAY,
        HttpStatus.SERVICE_UNAVAILABLE,
        HttpStatus.GATEWAY_TIMEOUT,
    )

    suspend fun postFormRefresh(
        client: HttpClient,
        tokenUrl: String,
        refreshToken: String,
        clientId: String,
    ): HttpResponse = client.submitForm(
        url = tokenUrl,
        formParameters = Parameters.build {
            append("grant_type", "refresh_token")
            append("refresh_token", refreshToken)
            append("client_id", clientId)
        },
    )

    /** Keep failed refreshes diagnosable without copying an untrusted vendor response into logs. */
    suspend fun <T> classify(
        resp: HttpResponse,
        providerTag: String,
        log: LogSink,
        missingReason: String,
        parse: TokenBodyParser<T>,
    ): RefreshAttempt<T> {
        val status = resp.status.value
        val body = resp.bodyAsText()
        if (!resp.status.isSuccess()) {
            log("[$providerTag] token refresh failed: HTTP $status\n")
            return failed(status, body)
        }
        val tokens = Cancellables.runCatchingCancellable { parse(body) }
            .onFailure { log("[$providerTag] refresh body did not parse: ${SafeFailureText.render(it)}\n") }
            .getOrNull()
        return tokens?.let { RefreshAttempt.Granted(it) } ?: RefreshAttempt.Denied(missingReason)
    }

    fun failed(status: Int, body: String): RefreshAttempt<Nothing> = when {
        status == HttpStatus.UNAUTHORIZED || status == HttpStatus.FORBIDDEN || isInvalidGrant(body) ->
            RefreshAttempt.InvalidGrant("HTTP $status")
        status in unavailable -> RefreshAttempt.Unavailable("HTTP $status")
        else -> RefreshAttempt.Denied("HTTP $status")
    }

    /** A body that will not parse is not an invalid_grant: the status alone decides it. */
    private fun isInvalidGrant(body: String): Boolean {
        val parsed = Cancellables.runCatchingCancellable { json.parseToJsonElement(body) as? JsonObject }
        return parsed.fold(
            onSuccess = { JsonScalars.str(it, "error") == "invalid_grant" },
            onFailure = { failure ->
                HandledFailures.record("oauth.token_endpoint.parse_invalid_grant", failure)
                false
            },
        )
    }
}
