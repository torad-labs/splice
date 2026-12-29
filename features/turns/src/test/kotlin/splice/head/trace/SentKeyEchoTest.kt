// NEW: a provider that repeats the key a request carried. The daemon's log and the turn's trace keep what the provider
// said and lose the key, wherever it stands: in a frame that is no JSON, in a page where a stream should be, and at the
// place where a size limit cuts the text, which leaves only the first part of the key.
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
}
