// NEW: V4-174 — redaction is by NAME CLASS, so a credential header this proxy has never sent
// before lands redacted with no edit to the rule; the names an incident is read from ride whole.
//
// Fix 4 of the Oct 27 Responses fixes: a header a body or a stream carries as a JSON member goes the same way, and a
// refusal that quotes the headers it refused carries them inside a JSON string, where each nesting doubles the
// backslash before every quote. No list of nestings covers what a backend may send, so the property is stated over
// generated ones: at any nesting, a secret-named member keeps its name and loses its value, and a member an incident
// is read from keeps both.
package splice.upstream.transport

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** How deep a member is quoted: 0 is the body itself, 1 a string in it, and so on. */
private const val NESTINGS = 5
private const val TURN_STATE_HEADER = "x-codex-turn-state"
private const val TOKEN = "a-routing-token-no-one-may-read"
private const val KEPT = "x-request-id"
private const val KEPT_VALUE = "req-01HQ"

class HeaderRedactionTest {
    @Test
    fun `local correlation is private by prefix even for provider and credential headers`() {
        val name = "X-SpLiCe-Private-Future"
        val value = "private-sentinel"
        val headers = mapOf(name to value, "x-splice-private-proof" to value)
        val credentials = splice.core.auth.Credentials.ApiKey(value, "x-splice-private-api", "")
        val sent = UpstreamHeaders.compose(credentials, headers)
        assertFalse(sent.keys.any { it.startsWith("x-splice-private-", true) })
        assertFalse(value in HeaderRedaction.redact(headers).toString())
        assertFalse(value in HeaderRedaction.redactText("""{"$name":"$value"}"""))
        val config = splice.core.topology.ForwardHeaders(headers.keys.toList())
        assertTrue(config.carried.isEmpty())
        assertEquals(headers.keys, config.refused.toSet())
    }

    @Test
    fun `every credential-class name is redacted, whatever its casing or vendor prefix`() {
        listOf(
            "Authorization", "authorization", "x-api-key", "X-Goog-Api-Key", "Cookie", "Set-Cookie",
            "X-Session-Token", "x-auth-token", "Proxy-Authorization", "x-client-secret", "X-Amz-Signature",
            "x-password", "x-credential",
            "X-Splice-Mod-Proof",
        ).forEach { name -> assertTrue(HeaderRedaction.isSecret(name), name) }
    }

    @Test
    fun `the headers an incident is diagnosed from ride whole`() {
        listOf(
            "content-type", "anthropic-version", "retry-after", "x-request-id", "anthropic-ratelimit-unified-reset",
            "openai-processing-ms", "content-encoding", "user-agent", "x-codex-turn-id",
        ).forEach { name -> assertFalse(HeaderRedaction.isSecret(name), name) }
    }

    @Test
    fun `at every nesting a secret member loses its value and a diagnostic member keeps it`() {
        repeat(NESTINGS) { nesting ->
            val quote = "\\".repeat((1 shl nesting) - 1) + "\""
            val members = """{${quote}$TURN_STATE_HEADER$quote:${quote}$TOKEN$quote,""" +
                """${quote}$KEPT$quote:${quote}$KEPT_VALUE$quote}"""
            val text = """{"error":{"type":"invalid_request_error","message":"the headers $members name no turn"}}"""

            val redacted = HeaderRedaction.redactText(text)

            assertFalse(TOKEN in redacted, "nesting $nesting keeps a turn state: $redacted")
            assertTrue(
                "$TURN_STATE_HEADER$quote:${quote}${HeaderRedaction.REDACTED}" in redacted,
                "nesting $nesting: $redacted",
            )
            assertTrue("$KEPT$quote:${quote}$KEPT_VALUE" in redacted, "nesting $nesting drops a kept value")

            // Authorization and Cookie are headers of one word, so no '-' tells them from a JSON field.
            val fields = "${quote}prompt_cache_key$quote:${quote}kept$quote,${quote}input_tokens$quote:12"
            val masked = "$quote${HeaderRedaction.REDACTED}$quote"
            assertEquals(
                "{${quote}Authorization$quote:$masked,${quote}cookie$quote:$masked,$fields}",
                HeaderRedaction.redactText(
                    "{${quote}Authorization$quote:${quote}Bearer $TOKEN$quote," +
                        "${quote}cookie$quote:${quote}sid=$TOKEN$quote,$fields}",
                ),
                "nesting $nesting",
            )
        }
    }

    @Test
    fun `plain values preserve separators and redact arrays and cut strings`() {
        val prefix = "\"Vendor_2.0-ToKeN\"\u000b:\t\n"
        val kept = ""","bad--key":"a","prompt_cache_key":"b","$KEPT":"$KEPT_VALUE","""
        val array = """"x-cookie" : [ "one", "two" ]"""
        val cut = """"x-password":"part\"more"""
        assertEquals(
            """$prefix"[redacted]"$kept"x-cookie" : "[redacted]","x-password":"[redacted]"""",
            HeaderRedaction.redactText("""$prefix"a\"b\\c"$kept$array,$cut"""),
        )
        assertEquals("""$prefix"[redacted]"""", HeaderRedaction.redactText("""$prefix["a", "b""""))
        val brackets = """"x-api-key":["a]b","plum\"]cat"],"$KEPT":["a]b"]"""
        assertEquals(""""x-api-key":"[redacted]","$KEPT":["a]b"]""", HeaderRedaction.redactText(brackets))
        assertEquals(""""x-api-key":"[redacted]"""", HeaderRedaction.redactText(""""x-api-key":["a]b","plumcat"""))
        val danglingEscape = prefix + "\"cut\\"
        assertEquals("""$prefix"[redacted]"""", HeaderRedaction.redactText(danglingEscape))
        val diagnostic = "\"$KEPT\":\"cut\\"
        assertEquals(diagnostic, HeaderRedaction.redactText(diagnostic))
    }

    @Test
    fun `at every nesting a secret array loses its values and what follows it stays`() {
        repeat(NESTINGS) { nesting ->
            val quote = "\\".repeat((1 shl nesting) - 1) + "\""
            val members = "{${quote}x-api-key$quote:[${quote}a]b$quote,${quote}$TOKEN$quote]," +
                "${quote}$KEPT$quote:[${quote}$KEPT_VALUE$quote]}"
            val masked = "{${quote}x-api-key$quote:${quote}${HeaderRedaction.REDACTED}$quote," +
                "${quote}$KEPT$quote:[${quote}$KEPT_VALUE$quote]}"

            assertEquals(
                """{"message":"the headers $masked name no login","code":7}""",
                HeaderRedaction.redactText("""{"message":"the headers $members name no login","code":7}"""),
                "nesting $nesting",
            )
        }
        val short = "\\\""
        val cut = """{"message":"sent {${short}x-api-key$short:[${short}$TOKEN"""
        assertEquals(
            """{"message":"sent {${short}x-api-key$short:$short[redacted]$short""",
            HeaderRedaction.redactText(cut),
        )
        assertEquals(
            """{"message":"sent {${short}x-api-key$short:$short[redacted]$short","code":7}""",
            HeaderRedaction.redactText("""{"message":"sent {${short}x-api-key$short:[7","code":7}"""),
            "an array the quoted text cut ends with that text",
        )
    }

    @Test
    fun `a secret header inside a kept header's array is masked`() {
        assertEquals(
            """{"sent-headers":[{"authorization":"[redacted]","$KEPT":"$KEPT_VALUE"}]}""",
            HeaderRedaction.redactText(
                """{"sent-headers":[{"authorization":"Bearer $TOKEN","$KEPT":"$KEPT_VALUE"}]}""",
            ),
        )
    }

    @Test
    fun `kept matches consume overlapping members but do not block the next pass`() {
        val kept = """"$KEPT":["inside"],"$KEPT":"x-key":"overlap""""
        val quoted = """\"x-key\":\"inside\""""
        val nestedOverlap = """\"$KEPT\":\"x-key\":\"overlap\""""
        assertEquals(
            """$kept,"$KEPT":"\"x-key\":\"[redacted]\"",$nestedOverlap,"x-key":"[redacted]"""",
            HeaderRedaction.redactText("""$kept,"$KEPT":"$quoted",$nestedOverlap,"x-key":"after""""),
        )
    }

    @Test
    fun `quoted delimiters use a suffix of longer runs and skip shorter runs`() {
        val short = "\\\""
        val quote = "\\$short"
        val longer = "\\$quote"
        val prefix = "${longer}x-key$quote : $quote"
        val masked = "$prefix[redacted]$quote"
        assertEquals(
            "$masked tail",
            HeaderRedaction.redactText("$prefix$TOKEN$short\n$TOKEN$longer tail"),
        )
        assertEquals(masked, HeaderRedaction.redactText("$prefix$TOKEN\\"))
        val mismatch = "${short}x-key$quote:$quote$TOKEN$quote,${quote}x-key$quote:$longer$TOKEN$quote"
        assertEquals(mismatch, HeaderRedaction.redactText(mismatch))
    }
}
