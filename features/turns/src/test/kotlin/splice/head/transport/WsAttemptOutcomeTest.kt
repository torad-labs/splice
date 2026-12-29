// How the head's evidence says a websocket attempt ended. The translator stops reading at the answer's last event, which
// reaches the websocket round as a cancellation; an answer read to its end is still an answer, not a cancelled one.
package splice.head.transport

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.perf.observation.PerfEventKind
import splice.core.perf.observation.PerfObservation
import splice.core.perf.observation.PerfObserver
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

class WsAttemptOutcomeTest {
    @Test
    fun `a websocket answer read to its end is recorded as ok, not cancelled`(@TempDir tmp: Path) = runTest {
        val seen = CopyOnWriteArrayList<PerfObservation>()
        withScriptedHeads(tmp, observer = PerfObserver { seen.add(it) }) {
            provider.script(reply { responsesAnswer("All done.") })
            val answer = responsesOverWebSocket().client.send()
            assertEquals("All done.", answer.text, answer.describe())
        }
        val attempts = seen.filter { it.kind == PerfEventKind.ATTEMPT_FINISHED && it.scope.transport == "ws" }
        assertEquals(listOf<String?>("ok"), attempts.map { it.outcome })
    }
}
