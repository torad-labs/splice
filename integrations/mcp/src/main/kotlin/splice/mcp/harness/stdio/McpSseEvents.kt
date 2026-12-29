// NEW: desktop-3p-parity (Nov 23, 2026). A Server-Sent Events stream read one event at a time, for the stdio MCP
// bridge (`splice mcp stdio`): the `event:` name (`message` when it is absent or empty) and its `data:` lines joined,
// complete only at the blank line that ends it. Comments and other fields are skipped, an event with no data is no
// event, and one the stream cut off before its blank line is not dispatched.
package splice.mcp.harness.stdio

import java.io.BufferedReader

/** One event from an SSE stream: its name (`message` where the stream names none) and its data. */
internal data class McpSseEvent(public val name: String, public val data: String)

// SSE lets a stream open with one byte order mark, which belongs to no field.
private const val SSE_BYTE_ORDER_MARK = "\uFEFF"

internal class McpSseEvents(private val reader: BufferedReader) {
    private var started = false

    /** The next complete event, or null when the stream ended first. */
    public fun next(): McpSseEvent? {
        val pending = Pending()
        var line = line()
        while (line != null && !pending.take(line)) line = line()
        return if (line == null) null else pending.event()
    }

    private fun line(): String? {
        val line = reader.readLine()
        if (started) return line
        started = true
        return line?.removePrefix(SSE_BYTE_ORDER_MARK)
    }

    /** The event being read: what its lines said so far. */
    private class Pending {
        private var name = STDIO_SSE_DEFAULT_EVENT
        private val data = StringBuilder()
        private var hasData = false

        /** [line] taken in; true when it ends an event that carries data. */
        fun take(line: String): Boolean {
            val field = line.substringBefore(':')
            val value = line.substringAfter(':', "").removePrefix(" ")
            when {
                line.isEmpty() -> if (!hasData) name = STDIO_SSE_DEFAULT_EVENT
                line.startsWith(':') -> Unit
                field == "event" -> name = value.ifEmpty { STDIO_SSE_DEFAULT_EVENT }
                field == "data" -> {
                    if (hasData) data.append('\n')
                    data.append(value)
                    hasData = true
                }
            }
            return line.isEmpty() && hasData
        }

        fun event(): McpSseEvent = McpSseEvent(name, data.toString())
    }
}

/** The name SSE gives an event its stream does not name. */
internal const val STDIO_SSE_DEFAULT_EVENT: String = "message"
