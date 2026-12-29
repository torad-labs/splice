// NEW: an upstream's refusal body is kept to the store's limit like every other body, and says when it was cut.
package splice.head.trace

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import java.nio.file.Path

private const val BODY_CAP = 16

class TraceErrorTextCapTest {
    /** What `splice trace --json` shows of the response to a turn whose upstream refused it with [refusal]. */
    private fun kept(tmp: Path, refusal: String): Pair<String, String> {
        val _ = runBlocking { TracedHead(tmp, status = 400, body = refusal, maxBodyChars = BODY_CAP).turn() }
        val lines = mutableListOf<String>()
        val _ = TraceCommand(
            TerminalOutput { lines += it },
            TerminalOutput { error(it) },
            { TraceHeads.Configured("splice.toml", setOf(TRACED_HEAD)) },
            { tmp.resolve("trace") },
        ).trace(listOf(TRACED_HEAD, "--json"), EnvReader { null })
        val attempt = lines.map { Json.parseToJsonElement(it).jsonObject }.first { "response" in it }
        val response = attempt.getValue("response").jsonObject
        return response.getValue("text").jsonPrimitive.content to response.getValue("truncated").jsonPrimitive.content
    }

    @Test
    fun `a refusal longer than the limit is cut to it and marked cut`(@TempDir tmp: Path) {
        assertEquals("x".repeat(BODY_CAP) to "true", kept(tmp, "x".repeat(100)))
    }

    @Test
    fun `a refusal within the limit is whole and not marked cut`(@TempDir tmp: Path) {
        assertEquals("no such model" to "false", kept(tmp, "no such model"))
    }
}
