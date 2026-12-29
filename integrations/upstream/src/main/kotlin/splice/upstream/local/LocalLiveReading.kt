// NEW: v0.4.0 FEATURES.md §10 — what one live probe reply PROVES. A tool call is proven by shape
// (choices[0].delta.tool_calls[].function.name in a stream chunk, or choices[0].message.tool_calls in
// a plain reply, naming the ping tool), never by marker strings: an error chunk whose message text
// mentions tool_calls and ping is not a call. A non-200 reply is described by its status class and
// size only — the body is the runtime's and can echo headers, paths or terminal controls into the
// doctor. Split from LocalRuntimeProbe.kt (review 2026-09-14).
package splice.upstream.local

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.json.SpliceJson
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.core.wire.ProbeHttpReply

private const val SSE_DATA = "data:"
private const val SSE_DONE = "[DONE]"

internal class LocalLiveReading {
    private val json = SpliceJson.ignoreUnknown

    fun read(reply: ProbeHttpReply): LocalLiveProbe {
        val bytes = reply.body.toByteArray().size
        if (reply.status != HttpStatus.OK) {
            val detail = "HTTP ${reply.status} (${statusClass(reply.status)}, $bytes bytes, not shown)"
            return LocalLiveProbe(false, false, detail)
        }
        val chunks = events(reply.body).filter { it.trim() != SSE_DONE }
        val streams = chunks.isNotEmpty()
        val toolCalls = chunks.ifEmpty { listOf(reply.body) }.any { parse(it)?.let(::callsPing) == true }
        val detail = "streamed=$streams tool_calls=$toolCalls ($bytes bytes)"
        return LocalLiveProbe(streams, toolCalls, detail)
    }

    /** The data of each SSE event in [body]: the space after `data:` is optional, and an event's data lines join
     *  with a newline up to the blank line that ends it. */
    private fun events(body: String): List<String> {
        val events = mutableListOf<String>()
        val data = mutableListOf<String>()
        for (line in body.lineSequence() + "") {
            if (line.startsWith(SSE_DATA)) {
                data += line.removePrefix(SSE_DATA).removePrefix(" ")
            } else if (line.isEmpty() && data.isNotEmpty()) {
                events += data.joinToString("\n")
                data.clear()
            }
        }
        return events
    }

    private fun statusClass(status: Int): String = when {
        status == HttpStatus.NOT_FOUND -> "no chat completions at this path"
        status == HttpStatus.UNAUTHORIZED || status == HttpStatus.FORBIDDEN -> "credential refused"
        status >= HttpStatus.INTERNAL_SERVER_ERROR -> "runtime error"
        status >= HttpStatus.BAD_REQUEST -> "request refused"
        else -> "unexpected status"
    }

    private fun callsPing(obj: JsonObject): Boolean {
        val choice = (obj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return false
        return listOf("delta", "message")
            .mapNotNull { (choice[it] as? JsonObject)?.get("tool_calls") as? JsonArray }
            .flatten()
            .any { JsonScalars.str((it as? JsonObject)?.get("function") as? JsonObject, "name") == PING_TOOL }
    }

    // An SSE chunk that is not a JSON object cannot carry a tool call, so null is the complete reading.
    private fun parse(text: String): JsonObject? = try {
        json.parseToJsonElement(text) as? JsonObject
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("upstream.local_live_reading.parse_json", failure)
        null
    }
}
