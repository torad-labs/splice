// NEW: the OAuth flows' own ports, moved out of app/AppPorts.kt with the flows (LAYOUT-01). Named by
// role, never by shape: two request builders and one response parser share `(String) -> String`, and
// sharing a type would let a credential-shaped string be posted upstream or a form body be written
// to auth.json.
package splice.oauth

import kotlinx.serialization.json.JsonObject

// why: 192 bits of entropy for OAuth CSRF state and OIDC nonce parameters.
public const val OAUTH_STATE_BYTES: Int = 24

/**
 * Builds the x-www-form-urlencoded token-exchange body for a real authorization code.
 *
 * Per-provider because the grant bodies genuinely differ (codex and grok disagree on which of
 * `client_id`, `code_verifier` and `redirect_uri` they require), and the ENCODING happens inside —
 * an unencoded `code` reaching the wire is an auth failure the operator sees as an opaque 400.
 */
public fun interface ExchangeForm {
    public operator fun invoke(code: String): String
}

/** Result of translating a token-endpoint success body into a credential object to persist. */
public sealed class AuthJsonResult {
    /** [json] is what the sign-in writes. [drops] names the fields a previous sign-in derived from its own account,
     *  which must not outlive it when this one lands on the same file (Muse's minted key and subscription facts). */
    public data class Credential(
        public val json: JsonObject,
        public val drops: Set<String> = emptySet(),
    ) : AuthJsonResult()

    public data class Refused(public val reason: String) : AuthJsonResult()
}

/**
 * Turns a token-endpoint SUCCESS body into the exact `auth.json` object to persist, or a typed
 * refusal when required fields are absent or unparseable.
 *
 * ONE role under two spellings until now: [OAuthLoginFlow]'s browser-redirect spec and
 * [DeviceLoginFlow]'s device-code spec each declared their own `toAuthJson`, and they are the same
 * contract — the two flows differ in how the grant is OBTAINED, never in what a provider's
 * credential file looks like afterwards. Unified here, and both specs now name it.
 *
 * The resulting object is encoded once when written through `SecureFile.writeAtomic0600`.
 */
public fun interface AuthJsonFromResponse {
    public operator fun invoke(responseBody: String): AuthJsonResult
}
