// A stop refuses the stopped request's one re-send, so a session's next requests are compared with it for as long as
// that re-send can still come. After that the head must stop comparing: reading a whole conversation to compare it with
// a stop from hours ago costs every later request of the session.
package splice.head.turn

import jdk.jfr.Recording
import jdk.jfr.consumer.RecordedEvent
import jdk.jfr.consumer.RecordingFile
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.head.scripted.ClientRequest
import splice.head.scripted.ScriptedHead
import splice.head.scripted.VirtualTime
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds

private const val SESSION = "stopped-session"
private const val STARTED = "working on it"

/** The JDK's own event for each digest a program asks for, with the stack that asked. */
private const val DIGEST_ASKED = "jdk.SecurityProviderService"

class ExpiredStopMarkTest {
    @Test
    fun `a session's requests are compared with its stopped one only while a re-send can come`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp, VirtualTime()) {
            provider.script(
                reply {
                    anthropicStart()
                    anthropicText(STARTED)
                    hold()
                },
                reply { anthropicAnswer("done") },
            )
            val head = anthropic()
            val stopped = head.client.open(ClientRequest(text = "first", session = SESSION))
            stopped.awaitText(STARTED)
            head.liveTurns.stop(head.liveTurns.list().single().id)
            stopped.finish()

            assertEquals(1, comparisons(tmp.resolve("inside.jfr")) { head.ask("second") }, "inside the window")
            time.advanceBy((STOP_RESEND_WINDOW_MS + 1).milliseconds)
            assertEquals(0, comparisons(tmp.resolve("after.jfr")) { head.ask("third") }, "after the window")
        }
    }

    private suspend fun ScriptedHead.ask(text: String) {
        val answer = client.send(ClientRequest(text = text, stream = false, session = SESSION))
        assertEquals(200, answer.status, answer.describe())
    }

    /** How many times the head read a request's messages to compare them with a stopped one while [block] ran. */
    private suspend fun comparisons(file: Path, block: suspend () -> Unit): Int {
        Recording().use { recording ->
            recording.enable(DIGEST_ASKED).withStackTrace()
            recording.start()
            block()
            recording.stop()
            recording.dump(file)
        }
        return RecordingFile.readAllEvents(file).count(::comparesWithStopped)
    }

    private fun comparesWithStopped(event: RecordedEvent): Boolean =
        event.eventType.name == DIGEST_ASKED &&
            event.stackTrace?.frames.orEmpty().any { it.method.name.startsWith("refusesResend") }
}
