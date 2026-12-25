package splice.control.mcp

import java.io.Reader

// why: one child JSON frame is bounded before parsing or fan-out. 64 MiB is what the native front takes from a holder,
// so an answer that passes with the hub on passes here too.
internal const val CHILD_FRAME_MIB = 64
private const val CHILD_FRAME_CHARS = CHILD_FRAME_MIB * 1024 * 1024

// why: an eight KiB read buffer bounds staging while amortizing pipe reads across ordinary MCP lines.
private const val CHILD_READ_CHARS = 8192

// why: a JSON-RPC answer names its id in its first or last member, well inside this many characters of either end.
private const val FRAME_EDGE_CHARS = 256

private const val VERSION_MEMBER = """"jsonrpc"\s*:\s*"2\.0""""
private const val ID_MEMBER = """"id"\s*:\s*(\d+)"""
private const val ANSWER_KEY = """"(?:result|error)"\s*:"""

/** One line of child output, or what is left of one that passed the limit. */
internal sealed class McpChildFrame {
    data class Line(val text: String) : McpChildFrame()

    /** The first and last characters of a line read past and dropped. */
    data class Oversized(val head: String, val tail: String) : McpChildFrame() {
        private val idFirst = Regex("""^\s*\{\s*(?:$VERSION_MEMBER\s*,\s*)?$ID_MEMBER\s*,\s*$ANSWER_KEY""")
        private val answerFirst = Regex("""^\s*\{\s*(?:$VERSION_MEMBER\s*,\s*)?$ANSWER_KEY""")
        private val idLast = Regex(""",\s*$ID_MEMBER\s*(?:,\s*$VERSION_MEMBER\s*)?\}\s*$""")

        /** The host's id of the request this line answered, or null when it was no answer. */
        fun answered(): Long? {
            val id = idFirst.find(head) ?: answerFirst.find(head)?.let { idLast.find(tail) }
            return id?.groupValues?.get(1)?.toLongOrNull()
        }
    }
}

/** Reads newline-delimited child output without letting BufferedReader.readLine retain an unbounded frame. */
internal class McpChildLines(private val reader: Reader, private val limit: Int = CHILD_FRAME_CHARS) {
    private val buffer = CharArray(CHILD_READ_CHARS)
    private var position = 0
    private var available = 0

    fun next(): McpChildFrame? {
        val line = StringBuilder()
        var code = read()
        while (code >= 0 && code != '\n'.code) {
            if (line.length >= limit) return oversized(line, code)
            line.append(code.toChar())
            code = read()
        }
        return if (code < 0 && line.isEmpty()) null else McpChildFrame.Line(line.toString().removeSuffix("\r"))
    }

    /** Reads on to the end of the line, keeping only its two ends, so the next line is still read whole. */
    private fun oversized(line: StringBuilder, next: Int): McpChildFrame {
        val head = line.take(FRAME_EDGE_CHARS).toString()
        val tail = StringBuilder(line.takeLast(FRAME_EDGE_CHARS))
        var code = next
        while (code >= 0 && code != '\n'.code) {
            if (tail.length >= FRAME_EDGE_CHARS * 2) tail.delete(0, FRAME_EDGE_CHARS)
            tail.append(code.toChar())
            code = read()
        }
        return McpChildFrame.Oversized(head, tail.toString())
    }

    private fun read(): Int {
        if (position >= available) {
            do {
                available = reader.read(buffer)
            } while (available == 0)
            position = 0
        }
        return if (available < 0) -1 else buffer[position++].code
    }
}
