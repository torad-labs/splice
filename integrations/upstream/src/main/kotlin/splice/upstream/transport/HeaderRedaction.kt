// NEW: V4-174 — the ONE rule for which header values a trace may keep. By NAME CLASS, not by a
// list of the headers we happen to send today: a credential header this proxy learns to forward
// next month (a new provider's `x-goog-api-key`, a session cookie) must land redacted with no edit
// here, so anything whose name says auth, key, token, secret, cookie or session is replaced. The
// name itself is kept — an audit needs to see THAT an Authorization header went out, and to which
// host, without ever seeing what it was. Values that are not secrets ride whole: content-type,
// anthropic-version, retry-after, the rate-limit family, x-request-id — the headers an incident
// is diagnosed from.
//
// Fix 4 of the Oct 27 Responses fixes: a turn state (the ChatGPT backend's x-codex-turn-state routing token) and an
// account id (ChatGPT-Account-ID, which every ChatGPT sign-in head now sends) are kept out the same way, and so are
// such headers where a body or a stream carries them as JSON members: the backend's response.metadata event names
// its turn state, and a websocket frame's client_metadata echoes it. A member quoted INSIDE a JSON string goes the
// same way, whatever its nesting: a refusal that quotes the headers it refused carries the member as `\"name\":\"…\"`
// one level in, and the next level doubles each backslash, so the quoting a match found is the quoting it writes back.
//
// Nov 17, 2026: the header a launched session proves itself in carries the head's turn key, and its name is kept free
// of every word above on purpose, so Claude Code does not copy it onto requests of its own. The name class missed it,
// and a trace of a launched session's turn held the turn key whole. It is redacted by its constant, in a header map
// and wherever a body or a stream carries it as a member.
package splice.upstream.transport

import splice.core.client.LAUNCH_PROOF_HEADER
import splice.core.client.LocalLaunchHeaders
import splice.core.client.MOD_PROOF_HEADER
import java.util.regex.Matcher

/** The credential headers whose names are one word, which no '-' tells apart from a JSON field. */
private val ONE_WORD_HEADERS = listOf("authorization", "cookie")

/** A JSON member name shaped like a header: words joined by '-', or one of [ONE_WORD_HEADERS]. A name spelled with '_'
 *  is a JSON field, not a header (input_tokens, prompt_cache_key), and is never matched. */
private val HEADER_NAME = """(?:(?:[A-Za-z0-9_.]++-)++[A-Za-z0-9_.]++|(?i:${ONE_WORD_HEADERS.joinToString("|")}))"""

/** A JSON string, or the start of one the text's cut left open. */
private const val JSON_STRING = """"(?:[^"\\]++|(?s:\\.))*+(?:"|\\?\z)"""

/** The group of a matched member that holds its value. */
private const val VALUE = "value"

public object HeaderRedaction {
    public const val REDACTED: String = "[redacted]"

    private val secretName = Regex(
        "auth|key|token|secret|cookie|session|credential|signature|password|turn-state|account",
        RegexOption.IGNORE_CASE,
    )

    /** A header-named JSON member with a string value (one the text's cut may have cut short) or an array of them, which
     *  ends at the first ']' outside its strings. Possessive throughout, so a long value is scanned once. */
    private val headerMember = Regex(
        """"(?<name>$HEADER_NAME)"\s*+:\s*+(?<value>$JSON_STRING|\[(?:[^"\]]++|$JSON_STRING)*+(?:]|\z))""",
    )

    /** Match through the opening value quote or bracket. [nestedEnd] finds the end without retrying a
     *  potentially long backreference at every character of the value. */
    private val nestedHeaderMember = Regex(
        """(\\++)"(?<name>$HEADER_NAME)\1"\s*+:\s*+(?<value>\1"|\[)""",
    )

    /** Neither local launch proof can have a credential-like name: the client copies those to its own services. */
    public fun isSecret(name: String): Boolean =
        LocalLaunchHeaders.privateHeader(name) || secretName.containsMatchIn(name) ||
            name.equals(LAUNCH_PROOF_HEADER, ignoreCase = true) || name.equals(MOD_PROOF_HEADER, ignoreCase = true)

    /** The same map, every secret-named value replaced by [REDACTED]. Names and order are kept. */
    public fun redact(headers: Map<String, String>): Map<String, String> =
        headers.mapValues { (name, value) -> if (isSecret(name)) REDACTED else value }

    /** [text], a body or a stream as it went over the wire, with the value of every JSON member named like a secret
     *  header replaced by [REDACTED], at the top level and inside any quoted string. The member's name is kept, and
     *  everything else in the text is untouched. */
    public fun redactText(text: String): String =
        redactMembers(redactMembers(text, nested = false), nested = true)

    // A name and its quotes cannot contain a colon, so colon order is match order. Even a kept
    // member consumes its entire match, except an array: a header inside it is judged on its own.
    // Only a changed value advances the separate copy cursor.
    private fun redactMembers(text: String, nested: Boolean): String {
        val member = (if (nested) nestedHeaderMember else headerMember).toPattern().matcher(text)
        var result: StringBuilder? = null
        var copied = 0
        var resume = 0
        var colon = text.indexOf(':')
        while (colon >= 0) {
            val start = memberStart(text, colon, nested)
            if (start >= resume && member.region(start, text.length).lookingAt()) {
                val secret = isSecret(member.group("name"))
                resume = memberEnd(text, member, nested, secret)
                val replacement = if (secret) replacement(text, member, nested, resume) else null
                if (replacement != null) {
                    result = (result ?: StringBuilder(text.length))
                        .append(text, copied, member.start(VALUE))
                        .append(replacement)
                    copied = resume
                }
            }
            colon = text.indexOf(':', maxOf(colon + 1, resume))
        }
        return result?.append(text, copied, text.length)?.toString() ?: text
    }

    private fun memberEnd(text: String, member: Matcher, nested: Boolean, secret: Boolean): Int {
        val value = member.start(VALUE)
        return when {
            !secret && text[value] == '[' -> value + 1
            nested -> nestedEnd(text, member)
            else -> member.end()
        }
    }

    private fun replacement(text: String, member: Matcher, nested: Boolean, end: Int): String? {
        val quote = if (nested) member.group(1) + "\"" else "\""
        val masked = "$quote$REDACTED$quote"
        val start = member.start(VALUE)
        return if (end - start == masked.length && text.startsWith(masked, start)) null else masked
    }

    // The closing name quote fixes the only possible slash count. The opening run may be
    // longer: a find can start partway through it. The anchored regex still checks the grammar.
    private fun memberStart(text: String, colon: Int, nested: Boolean): Int {
        var close = colon - 1
        while (close >= 0 && text[close] <= ' ') close--
        if (close < 1 || text[close] != '"') return -1
        val end = beforeSlashes(text, close)
        val slashes = close - end
        if (nested != (slashes > 0)) return -1

        val open = openingQuote(text, end)
        val start = open - slashes
        return if (start >= beforeSlashes(text, open)) start else -1
    }

    private fun openingQuote(text: String, end: Int): Int {
        var open = end - 1
        var hyphen = false
        while (open >= 0) {
            when (text[open]) {
                '"' -> return if (hyphen || oneWordHeader(text, open + 1, end)) open else -1
                '-' -> hyphen = true
                in 'a'..'z', in 'A'..'Z', in '0'..'9', '_', '.' -> Unit
                else -> break
            }
            open--
        }
        return -1
    }

    private fun oneWordHeader(text: String, start: Int, end: Int): Boolean = ONE_WORD_HEADERS.any { name ->
        name.length == end - start && text.regionMatches(start, name, 0, name.length, ignoreCase = true)
    }

    private fun beforeSlashes(text: String, quote: Int): Int {
        var start = quote
        while (start > 0 && text[start - 1] == '\\') start--
        return start
    }

    private fun nestedEnd(text: String, member: Matcher): Int {
        val slashes = member.end(1) - member.start(1)
        val array = text[member.start(VALUE)] == '['
        return if (array) nestedArrayEnd(text, member.end(), slashes) else nestedStringEnd(text, member.end(), slashes)
    }

    // The first ']' outside the array's strings ends it. So does a quote with fewer slashes: it
    // closes the string the array is quoted in, so the text was cut inside the array.
    private fun nestedArrayEnd(text: String, from: Int, slashes: Int): Int {
        var at = from
        while (at < text.length) {
            when (text[at]) {
                ']' -> return at + 1
                '"' -> {
                    val opening = beforeSlashes(text, at)
                    if (at - opening < slashes) return opening
                    at = nestedStringEnd(text, at + 1, slashes)
                }
                else -> at++
            }
        }
        return text.length
    }

    // The first quote with at least this many slashes ends the value, including a suffix
    // of a longer run. Shorter runs are content, and a cut anywhere else consumes the rest.
    private fun nestedStringEnd(text: String, from: Int, slashes: Int): Int {
        var quote = text.indexOf('"', from)
        while (quote >= 0 && quote - beforeSlashes(text, quote) < slashes) {
            quote = text.indexOf('"', quote + 1)
        }
        return if (quote < 0) text.length else quote + 1
    }
}
