// NEW: provider-neutral OAuth endpoint and token-refresh shapes, so :integrations-oauth can drive a
// vendor's refresh/login without importing the vendor module. Vendor facts live in each provider.
package splice.upstream.credentials

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.HttpResponse
import io.ktor.http.Parameters
import splice.core.util.EnvReader

/** Where one OAuth kind's token endpoint is and which client it names. */
public interface OAuthEndpointSpec {
    public fun clientId(env: EnvReader): String
    public fun tokenUrl(env: EnvReader): String
}

/** One vendor's refresh-token exchange: how the POST is sent and how its 2xx body becomes tokens. */
public interface TokenRefreshSpec<T> : OAuthEndpointSpec {
    /** Short provider tag used in log lines. */
    public val tag: String

    /** Denial reason when a 2xx body carries no token material. */
    public val missingReason: String

    /** Sends the refresh POST; the default is the standard form grant shared by Codex and Grok. */
    public suspend fun request(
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

    /** Parses a 2xx response body; null when token material is missing or malformed. */
    public fun parse(body: String): T?
}

/** A credential shape a provider module registers for one auth kind (ServiceLoader). */
public interface CredentialShapeProvider {
    public val kind: String
    public fun shape(): CredentialShape
}

/** Resolves the on-disk credential shape for an auth kind, without the caller knowing concrete providers. */
public fun interface CredentialShapeSource {
    public fun shapeFor(kind: String): CredentialShape?
}
