// NEW: the ONE PKCE pair (review of PR 99). :providers-codex and :providers-grok each declared their
// own `data class Pkce(verifier, challenge)` — name-for-name and field-for-field identical, because
// PKCE (RFC 7636) has no vendor-specific content: the verifier is random bytes and the challenge is
// its S256 digest, both base64url. Two copies of a shared construct is how the two drift; :core is
// where both already meet (each provider depends on it), so the pair lives here and each provider
// keeps only its own generator — the parts that ARE vendor-specific (verifier byte length, the
// authorize-URL param set) stay in CodexOAuth/GrokOAuth where they differ.
package splice.core.auth

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** A PKCE (RFC 7636) verifier and its S256 challenge — both base64url, no padding. Produced by
 *  [PkceGenerator.s256]; the verifier is replayed on the code exchange, the challenge on the
 *  authorize URL. Carries no vendor content, so there is exactly one of these. */
public data class Pkce(val verifier: String, val challenge: String) {
    /** The VERIFIER is the secret — it is replayed on the code exchange, so anything holding it can
     *  complete the flow. The challenge is its S256 digest and rides the authorize URL in the clear,
     *  so it stays readable: redacting it would hide the half that is public by construction. */
    override fun toString(): String = "Pkce(verifier=<redacted>, challenge=$challenge)"
}

/** Shared RFC 7636 S256 PKCE generation and base64url random token helpers for OAuth providers. */
public object PkceGenerator {
    public fun randomToken(bytes: Int, random: SecureRandom = SecureRandom()): String {
        val raw = ByteArray(bytes).also(random::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }

    public fun s256(verifierBytes: Int, random: SecureRandom = SecureRandom()): Pkce {
        val verifier = randomToken(verifierBytes, random)
        val challenge = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        return Pkce(verifier, challenge)
    }
}
