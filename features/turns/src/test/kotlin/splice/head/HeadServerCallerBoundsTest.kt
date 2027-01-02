// A backend that streams a call through the head's tool caller and never finishes it, through the real HeadServer and a
// real HTTP upstream. The call is held until its arguments are whole, so what is held has to meet the size guard every
// other answer meets: the client is told the answer grew too large, and the upstream is hung up on.
package splice.head

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.ResponsesToolChanges
import splice.dialect.responses.ResponsesToolQuirks
import splice.upstream.transport.BufferCapacity
import java.nio.file.Path
import java.util.concurrent.CountDownLatch

private const val TOO_LARGE = "answer grew larger than splice can hold"
private const val CHUNK_CHARS = 1_000_000

class HeadServerCallerBoundsTest(@param:TempDir private val tmp: Path) {

    private val quirks = ResponsesQuirks(
        providerTag = "caller",
        lite = ResponsesLiteQuirks(),
        tools = ResponsesToolQuirks(toolChanges = ResponsesToolChanges.THROUGH_CALLER),
    )

    @Test
    fun `a caller call whose arguments never end is cut at the size guard`() {
        val chunk = "x".repeat(CHUNK_CHARS)
        assertCutAsTooLarge { upstream ->
            upstream.event(callerCall(0))
            repeat(BufferCapacity.MAX_BUFFERED_CHARS / CHUNK_CHARS + 2) {
                upstream.event(
                    """{"type":"response.function_call_arguments.delta","output_index":0,"delta":"$chunk"}""",
                )
            }
        }
    }

    @Test
    fun `caller calls that keep opening and never finish are cut at the size guard`() {
        assertCutAsTooLarge { upstream ->
            repeat(BufferCapacity.MAX_TOOL_INDEX_ENTRIES + 2) { upstream.event(callerCall(it)) }
        }
    }

    /** The answer [events] writes, left open after its last event as a stalled backend leaves it. */
    private fun assertCutAsTooLarge(events: (ResponsesEvents) -> Unit) {
        val testOver = CountDownLatch(1)
        ResponsesStreamHead(tmp, quirks) { upstream, _ ->
            events(upstream)
            testOver.await()
        }.use { head ->
            val reply = runBlocking { head.turn() }
            testOver.countDown()
            assertTrue(TOO_LARGE in reply, "the client's last events: ${reply.takeLast(600)}")
            assertFalse("CallToolByName" in reply, "a size failure must not publish unfinished calls to the client")
        }
    }

    private fun callerCall(at: Int): String =
        """{"type":"response.output_item.added","output_index":$at,"item":{"type":"function_call",""" +
            """"id":"fc_$at","call_id":"call_$at","name":"CallToolByName","arguments":""}}"""
}
