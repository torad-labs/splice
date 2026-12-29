package splice.control.mcp

import java.io.ByteArrayOutputStream
import java.io.InputStream

// why: one child JSON frame is bounded before parsing or fan-out. 64 MiB is what the native front takes from a holder,
// so an answer that passes with the hub on passes here too.
internal const val CHILD_FRAME_MIB = 64
private const val CHILD_FRAME_BYTES = CHILD_FRAME_MIB * 1024 * 1024

// why: an eight KiB read buffer bounds staging while amortizing pipe reads across ordinary MCP lines.
private const val CHILD_READ_BYTES = 8192

// why: a JSON-RPC answer has three members, so its id is beside its result, well inside this many bytes of either end.
private const val FRAME_EDGE_BYTES = 256

private const val CHILD_LINE_END: Byte = 10

private const val VERSION_MEMBER = """"jsonrpc"\s*:\s*"2\.0""""
private const val ID_MEMBER = """"id"\s*:\s*(\d+)"""
private const val ANSWER_KEY = """"(?:result|error)"\s*:"""

/** One line of child output, or what is left of one that passed the limit. */
internal sealed class McpChildFrame {
    data class Line(val text: String) : McpChildFrame()

    /** The first and last bytes, as text, of a line read past and dropped. */
    data class Oversized(val head: String, val tail: String) : McpChildFrame() {
        private val idFirst =
            Regex("""^\s*\{\s*(?:$VERSION_MEMBER\s*,\s*)?$ID_MEMBER\s*,\s*(?:$VERSION_MEMBER\s*,\s*)?$ANSWER_KEY""")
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
internal class McpChildLines(private val input: InputStream, private val limit: Int = CHILD_FRAME_BYTES) {
    private val buffer = ByteArray(CHILD_READ_BYTES)
    private var position = 0
    private var available = 0

    fun next(): McpChildFrame? {
        val line = ByteArrayOutputStream()
        while (filled()) {
            val end = lineEnd()
            if (line.size() + end - position > limit) return oversized(line)
            line.write(buffer, position, end - position)
            position = end
            if (tookNewline()) return whole(line)
        }
        return if (line.size() == 0) null else whole(line)
    }

    private fun whole(bytes: ByteArrayOutputStream) =
        McpChildFrame.Line(bytes.toString(Charsets.UTF_8).removeSuffix("\r"))

    /** Reads on to the end of the line, keeping only its two ends, so the next line is still read whole. */
    private fun oversized(line: ByteArrayOutputStream): McpChildFrame {
        val room = limit - line.size()
        line.write(buffer, position, room)
        position += room
        val kept = line.toByteArray()
        val head = kept.copyOf(minOf(kept.size, FRAME_EDGE_BYTES))
        var tail = lastOf(kept)
        while (filled()) {
            val end = lineEnd()
            tail = lastOf(tail + buffer.copyOfRange(position, end))
            position = end
            if (tookNewline()) break
        }
        return McpChildFrame.Oversized(head.toString(Charsets.UTF_8), tail.toString(Charsets.UTF_8))
    }

    private fun lastOf(bytes: ByteArray): ByteArray =
        bytes.copyOfRange(maxOf(0, bytes.size - FRAME_EDGE_BYTES), bytes.size)

    /** Where the line at [position] ends in what was read, or the end of that when the line goes on. */
    private fun lineEnd(): Int = (position until available).firstOrNull { buffer[it] == CHILD_LINE_END } ?: available

    private fun tookNewline(): Boolean {
        val ended = position < available
        if (ended) position++
        return ended
    }

    /** Whether there is something at [position], read now when all before it was used. */
    private fun filled(): Boolean {
        if (position >= available) {
            available = input.read(buffer)
            position = 0
        }
        return available > 0
    }
}
