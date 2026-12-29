// NEW: a provider that repeats the key a request carried. The daemon's log and the turn's trace keep what the provider
// said and lose the key, wherever it stands: in a frame that is no JSON, in a page where a stream should be, and at the
// place where a size limit cuts the text, which leaves only the first part of the key.
// A credential header the provider quotes loses its value too when that value is an array, however deep it is quoted.
package splice.head.trace

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.head.SignedInAuth
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/** A made-up key, long enough that a limit can cut inside it. */
private val KEY = "plumcat9-" + "synthetic-".repeat(9) + "end"

/** What is left of [KEY] in a text that lost its end. */
private const val KEY_START = "plumcat9"

/** A made-up credential the request did not carry, so only the name of its header gives it away. */
private const val QUOTED_LOGIN = "plumcat9-other"

/** How deep a header is quoted: 0 is the text itself, 1 a string in it, and so on. */
private const val NESTINGS = 5

private const val STARTED = """data: {"type":"response.created","response":{"id":"resp_1"}}"""

class SentKeyEchoTest {
    /** One turn whose provider answers [status] and [body]: what the daemon logged, and the first reply it traced. */
    private fun turn(tmp: Path, body: String, status: Int = 200, maxBodyChars: Int = 200_000): Pair<String, String> {
        val logged = CopyOnWriteArrayList<String>()
        val head = TracedHead(
            tmp,
            status,
            body,
            maxBodyChars = maxBodyChars,
            login = SignedInAuth(KEY),
            log = LogSink { logged += it },
        )
        val _ = runBlocking { head.turn() }
        val lines = mutableListOf<String>()
        val _ = TraceCommand(
            TerminalOutput { lines += it },
            TerminalOutput { error(it) },
            { TraceHeads.Configured("splice.toml", setOf(TRACED_HEAD)) },
            { tmp.resolve("trace") },
        ).trace(listOf(TRACED_HEAD, "--json"), EnvReader { null })
        val attempt = lines.map { Json.parseToJsonElement(it).jsonObject }.first { "response" in it }
        return logged.joinToString("") to
            attempt.getValue("response").jsonObject.getValue("text").jsonPrimitive.content
    }

    @Test
    fun `a frame that is no JSON is logged and traced without the key it repeats`(@TempDir tmp: Path) {
        val (logged, traced) = turn(tmp, "$STARTED\n\ndata: {\"note\":\"rejected $KEY\", cut\n\n")

        assertTrue("malformed SSE frame skipped: {\"note\":\"rejected ****\", cut" in logged, logged)
        assertFalse(KEY_START in logged, logged)
        assertEquals("$STARTED\n\ndata: {\"note\":\"rejected ****\", cut\n\n", traced)
    }

    @Test
    fun `a page in place of a stream is logged without the part of the key its cut left`(@TempDir tmp: Path) {
        val (logged, _) = turn(tmp, "no $KEY ".repeat(20))

        assertTrue("snippet=\"no **** no ****" in logged, logged)
        assertFalse(KEY_START in logged, logged)
    }

    @Test
    fun `a traced reply cut inside the key loses the part that is left`(@TempDir tmp: Path) {
        val (_, traced) = turn(tmp, "$STARTED\n\ndata: $KEY\n\n", maxBodyChars = STARTED.length + 30)

        assertEquals("$STARTED\n\ndata: ****", traced)
    }

    @Test
    fun `a refusal longer than splice reads loses the part of the key at its end`(@TempDir tmp: Path) {
        val filler = "x".repeat(64 * 1024 - 20)
        val (logged, traced) = turn(tmp, filler + KEY, status = 400)

        assertEquals("$filler****\n[… omitted …]", traced)
        assertFalse(KEY_START in logged, logged)
    }

    @Test
    fun `a refusal that quotes credential headers with array values is traced without them`(@TempDir tmp: Path) {
        val quoted = List(NESTINGS) { nesting ->
            val quote = "\\".repeat((1 shl nesting) - 1) + "\""
            val kept = "${quote}x-request-id$quote:[${quote}req-1$quote]"
            "{\"message\":\"sent {${quote}x-api-key$quote:[${quote}a]b$quote,${quote}$QUOTED_LOGIN$quote],$kept}\"}" to
                "{\"message\":\"sent {${quote}x-api-key$quote:$quote[redacted]$quote,$kept}\"}"
        } + listOf(
            """{"sent-headers":[{"authorization":"Bearer $QUOTED_LOGIN","x-request-id":"req-1"}]}""" to
                """{"sent-headers":[{"authorization":"[redacted]","x-request-id":"req-1"}]}""",
            """{"message":"sent {\"x-api-key\":[7","code":7}""" to
                """{"message":"sent {\"x-api-key\":\"[redacted]\"","code":7}""",
            """{"message":"sent {\"x-api-key\":[\"$QUOTED_LOGIN""" to
                """{"message":"sent {\"x-api-key\":\"[redacted]\"""",
        )
        val (_, traced) = turn(tmp, quoted.joinToString("\n") { it.first }, status = 400)

        assertEquals(quoted.joinToString("\n") { it.second }, traced)
    }
}
