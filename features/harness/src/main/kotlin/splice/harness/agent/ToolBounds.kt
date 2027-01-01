// NEW: the limits on a tool splice answers (docs/specs/harness.md, decision 14). Every call of such a tool, whatever
// answers it, has a time limit, and every result a largest size. A handler that does not answer in time is no longer
// waited for and the model is told so in the call's result; a result over its size is cut there and says so. Neither
// ends the turn.
package splice.harness.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import splice.core.util.LogSink
import splice.harness.workers.WorkerPosted
import java.util.concurrent.TimeUnit

/** The limits of the tools of head [head], whose handlers run in [scope]: the head's harness's own, which outlives
 *  the turn that called one. */
internal class ToolBounds(private val head: String, private val scope: CoroutineScope, private val log: LogSink) {
    /** [tool]'s answer to [input], or what the model is told when it did not come within the tool's `timeout_s`.
     *  [posted] hears when the handler has been asked. A handler may block in synchronous I/O even after
     *  cancellation: its job is cancelled on the way out, but it is waited for from outside it, so the limit reaches
     *  the turn whether or not the handler has stopped. */
    suspend fun answer(
        tool: AgentTool.OfPort,
        input: JsonElement,
        posted: WorkerPosted = WorkerPosted { },
    ): AgentToolAnswer {
        val limitS = tool.limits.timeoutS
        val work = scope.async {
            posted.posted()
            tool.answer(input)
        }
        return try {
            withTimeoutOrNull(TimeUnit.SECONDS.toMillis(limitS.toLong())) { work.await() } ?: late(tool, limitS)
        } finally {
            work.cancel()
        }
    }

    private fun late(tool: AgentTool.OfPort, limitS: Int): AgentToolAnswer {
        log("[$head] tool ${tool.label} passed its time limit of $limitS s; the model is told and goes on\n")
        return AgentToolAnswer(
            "${tool.label} did not answer within its time limit of $limitS s, so splice stopped waiting for it. " +
                "The call may still have taken effect: check before calling it again.",
            error = true,
        )
    }

    /** [text] as [tool]'s result: as it is within the tool's `max_result_bytes`, else its start, cut where a
     *  character ends, then a line that says it was cut, the whole within the limit. */
    fun cut(tool: AgentTool, text: String): String {
        val max = tool.limits.maxResultBytes
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= max) return text
        val notice = "\n\n[splice cut this result here: ${tool.label} returned ${bytes.size} bytes and its limit is " +
            "$max (max_result_bytes). Ask for less at a time to read the rest.]"
        var kept = (max - notice.toByteArray(Charsets.UTF_8).size).coerceAtLeast(0)
        // a byte that continues a character is never where the text ends
        while (kept > 0 && bytes[kept].toInt() and UTF8_CONTINUES_MASK == UTF8_CONTINUES) kept--
        log("[$head] tool ${tool.label} returned ${bytes.size} bytes, over its limit of $max; the result is cut\n")
        return String(bytes, 0, kept, Charsets.UTF_8) + notice
    }
}

// why: in UTF-8 a byte of the form 10xxxxxx continues the character the bytes before it began.
private const val UTF8_CONTINUES_MASK = 0xC0
private const val UTF8_CONTINUES = 0x80
