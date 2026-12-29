// A code-mode host that fails before it takes a script can fail with the script's own words in its message: a parser
// quotes what it could not read, a transport quotes the frame it could not send. The head's log is read by people and
// shipped in diagnostics, so the line for a failed start names what kind of failure it was and where it was thrown,
// and never the failure's text.
//
// Driven the way Claude Code drives a codex head in code mode, through /v1/messages. What is checked is the head's log.
package splice.app.provider

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.head.scripted.withScriptedHeads
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeOptions
import splice.upstream.failure.CodeModeStartException
import java.io.IOException
import java.nio.file.Path

private const val SCRIPT_WORDS = "const secret = 'synthetic script text';"
private const val START_LINE = "runtime failed to start: "

/** Where a failure was thrown, as the log names it. */
private val SITE = Regex(" at \\w+\\.kt:\\d+")

class CodeModeStartFailureLogTest {

    @Test
    fun `a failed start logs what kind of failure it was and never the failure's text`(@TempDir tmp: Path) =
        runBlocking {
            val line = startFailureLine(tmp) { CodeModeStartException(IOException(SCRIPT_WORDS)) }

            assertFalse(SCRIPT_WORDS in line, line)
            assertEquals("CodeModeStartException: IOException", line.substringAfter(START_LINE).replace(SITE, ""), line)
        }

    @Test
    fun `a failed start whose causes name each other is logged once and ends`(@TempDir tmp: Path) = runBlocking {
        val line = startFailureLine(tmp) {
            val first = IOException(SCRIPT_WORDS)
            first.initCause(IllegalStateException(SCRIPT_WORDS, first))
            first
        }

        assertFalse(SCRIPT_WORDS in line, line)
        // The first may be a copy: a failure that crosses coroutines is copied, with the original as its cause.
        val named = line.substringAfter(START_LINE).replace(SITE, "").split(": ")
        assertEquals(4, named.size, line)
        assertEquals(setOf("IOException", "IllegalStateException"), named.toSet(), line)
    }

    /** The head's log line for a script whose host fails with [failure] before taking it. */
    private suspend fun startFailureLine(tmp: Path, failure: () -> IOException): String = withScriptedHeads(tmp) {
        val gpt = ScriptedGpt()
        val ledger = BackendLedger(this, gpt)
        val head = CodeModeRigHead(webSocket = false, runtime = { FailingStart(failure) })
        val rig = CodeModeRig.start(this, tmp, ledger, head)
        val talk = CodeModeConversation("synthetic-start-failure", "Run the synthetic script.")

        val answer = rig.turn(talk, gpt.exec("cell:c1"))

        val line = rig.head.log.firstOrNull { START_LINE in it }
        assertNotNull(line) { "the head logged no failed start\n${answer.describe()}\n${ledger.summary(rig)}" }
        line.orEmpty().trimEnd()
    }

    private class FailingStart(private val failure: () -> IOException) : NativeCodeModeLifecycle {
        override suspend fun startNativeSession(
            sessionKey: String,
            source: String,
            tools: Set<String>,
            descriptions: Map<String, String>,
            options: NativeCodeModeOptions,
        ): NativeCodeModeCell = throw failure()

        override fun close() = Unit
    }
}
