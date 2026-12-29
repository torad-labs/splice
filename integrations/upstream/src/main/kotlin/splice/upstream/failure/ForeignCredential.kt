// NEW: V4-242 (2026-09-26) — a 401 that names a credential splice did not send is the upstream's failure.
//
// During the Codex outage of 2026-09-25 the HTTP side answered 401 invalid_api_key naming a masked
// OpenAI service key (`sk-svcac…fvMA`), while the account had sent its own sign-in token. Read as
// every 401 is, it told the user their sign-in had expired and took the account out of the pool. An
// upstream masks the key it rejects the same way everywhere: a visible head, a run of stars, a visible
// tail. When no masked key in the body can be the credential that was sent, the credential was not what
// the upstream refused. The comparison runs here, in-process, and the credential goes nowhere else.
package splice.upstream.failure

import kotlinx.serialization.json.JsonPrimitive
import splice.core.auth.Credentials
import splice.core.util.ERR_SNIPPET
import splice.core.util.JsonWire

/** Whether an upstream's authentication failure names a credential other than the one sent. */
public object ForeignCredential {
    /** Whether a masked key a reply names could be the credential [sent], for the foreign-key rule every API type
     *  shares (Replies), and exact masking of that sent credential at the reply boundary. The comparison runs in this
     *  process and the secret goes nowhere else: a credential splice does not hold ([Credentials.ClientForwarded], or
     *  none) could be any key, so it answers true to every mask, which says nothing either way and leaves the reply
     *  read as its status. */
    public fun sentKey(sent: Credentials?): SentKey {
        val secret = secretOf(sent)
        return object : SentKey {
            override fun couldBe(head: String, tail: String): Boolean =
                secret == null || (secret.startsWith(head) && secret.endsWith(tail))

            override fun mask(text: String): String = maskSecret(text, secret)

            override fun maskCut(text: String): String = maskEnd(mask(text), secret)
        }
    }

    /** V4-444: the words the UPSTREAM itself said, for a surface that labels them as its own (the console's Requests
     *  list), bounded and with the credential [sent] masked out. [said] is what the provider said as its reader kept
     *  it (ProviderWordsFilter, which reads the provider's own message field), so nothing splice wrote reaches this
     *  surface and no reading of the body happens twice (failure-handling slice 3). */
    public fun upstreamsWords(said: String?, sent: Credentials?): String? =
        said?.trim()?.takeIf { it.isNotBlank() }?.let { maskSecret(it, secretOf(sent)).take(ERR_SNIPPET) }

    /** V4-444: [text] with the credential that was SENT replaced by a mask, in both plain and JSON-escaped form.
     *  A provider that echoes a request header back into its error body would otherwise carry our key onto client
     *  error quotes or diagnostic surfaces. EXACT, never a pattern: only the one secret in hand is removed, so the
     *  provider's sentence survives whole and no unrelated text is eaten. Short values (< [MIN_SUBSTRING_SECRET_CHARS])
     *  require non-alphanumeric boundaries so a one-letter stub cannot mangle ordinary words like `keep`. */
    private fun maskSecret(text: String, secret: String?): String {
        val value = secret?.takeIf { it.isNotBlank() } ?: return text
        val plain = replaceSecret(text, value)
        val escaped = JsonWire.string(JsonPrimitive(value)).removeSurrounding("\"")
        return if (escaped == value) plain else replaceSecret(plain, escaped)
    }

    /** [text] with the longest start of [secret] it ends in masked, in plain or JSON-escaped form. A start shorter than
     *  [MIN_SUBSTRING_SECRET_CHARS] says too little of the secret to tell it from the text. */
    private fun maskEnd(text: String, secret: String?): String {
        val value = secret?.takeIf { it.isNotBlank() } ?: return text
        val escaped = JsonWire.string(JsonPrimitive(value)).removeSurrounding("\"")
        val left = maxOf(startLeftAtEnd(text, value), startLeftAtEnd(text, escaped))
        return if (left == 0) text else text.dropLast(left) + SHORT_STARS
    }

    private fun startLeftAtEnd(text: String, needle: String): Int =
        (minOf(needle.length - 1, text.length) downTo MIN_SUBSTRING_SECRET_CHARS)
            .firstOrNull { text.regionMatches(text.length - it, needle, 0, it) } ?: 0

    private fun replaceSecret(text: String, needle: String): String {
        if (needle.length >= MIN_SUBSTRING_SECRET_CHARS) return text.replace(needle, SHORT_STARS)
        val bounded = Regex("""(?<![A-Za-z0-9])${Regex.escape(needle)}(?![A-Za-z0-9])""")
        return bounded.replace(text, SHORT_STARS)
    }

    /** The secret splice sent, for comparing a body against it. Null when there is none to compare: a forwarded
     *  client login is one splice never reads. */
    private fun secretOf(sent: Credentials?): String? = when (sent) {
        is Credentials.Bearer -> sent.token
        is Credentials.ApiKey -> sent.key
        Credentials.ClientForwarded, null -> null
    }

    private const val SHORT_STARS = "****"

    // why: secrets of 6+ chars are masked anywhere; shorter values require token boundaries to avoid mangling words.
    private const val MIN_SUBSTRING_SECRET_CHARS = 6
}
