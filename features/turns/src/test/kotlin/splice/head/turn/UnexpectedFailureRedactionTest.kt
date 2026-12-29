// An exception's message can quote what it failed on: a header, a body, a stored login. The line a defect leaves in the
// head's log names the exception and where it was thrown, and withholds what it said.
package splice.head.turn

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.Credentials
import splice.core.perf.OutcomeTag
import splice.dialect.anthropic.PassthroughProvider
import splice.dialect.anthropic.PassthroughQuirks
import splice.head.awaitPerfRow
import splice.head.scripted.ClientRequest
import splice.head.scripted.withScriptedHeads
import splice.upstream.Provider
import java.nio.file.Path

private const val SESSION = "defect-session"

/** Not a real credential: what a parser's message quotes when it fails on a stored login. */
private const val QUOTED = "synthetic-quoted-token"

private class RefusedHeaderException(message: String) : IllegalArgumentException(message)

/** A provider with a bug: it fails on a header it cannot build, and its message quotes the header. */
private class DefectiveProvider(delegate: Provider) : Provider by delegate {
    override fun extraHeaders(creds: Credentials): Map<String, String> =
        throw RefusedHeaderException("""unexpected value in {"token":"$QUOTED"}""")
}

class UnexpectedFailureRedactionTest {
    @Test
    fun `an unexpected failure's log line names the exception and withholds its message`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            val head = custom("defective") { tuning, _ ->
                DefectiveProvider(PassthroughProvider(tuning, PassthroughQuirks(tuning.key)))
            }

            val answer = head.client.send(ClientRequest(session = SESSION))
            val row = awaitPerfRow(head.perfFile) { SESSION in it }

            assertNotNull(answer.error, answer.describe())
            assertEquals(
                OutcomeTag.UNEXPECTED.wire,
                Json.parseToJsonElement(checkNotNull(row)).jsonObject["outcome"]?.jsonPrimitive?.content,
            )
            val line = head.log.single { "turn ERROR unexpected" in it }
            assertTrue("RefusedHeaderException" in line, "the class says which bug it was: $line")
            assertTrue("UnexpectedFailureRedactionTest.kt:" in line, "the place it was thrown: $line")
            assertFalse(head.log.any { QUOTED in it }, "no line repeats the message")
        }
    }
}
