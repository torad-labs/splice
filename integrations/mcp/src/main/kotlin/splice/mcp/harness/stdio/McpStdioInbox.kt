package splice.mcp.harness.stdio

import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicLong

/** The client's lines that wait for their turn, in order. Reading never waits on them, so the end of the client's input
 *  is seen at once; what they hold is bounded instead, and a line past the bound is not taken. */
internal class McpStdioInbox {
    private val lines = Channel<String>(Channel.UNLIMITED)
    private val held = AtomicLong()
    private var handling = 0L

    /** Whether [line] was taken; one alone always is, whatever its size. */
    fun offer(line: String): Boolean {
        val cost = cost(line)
        val total = held.addAndGet(cost)
        val taken = total <= STDIO_INBOX_CHARS || total == cost
        if (taken) lines.trySend(line) else held.addAndGet(-cost)
        return taken
    }

    /** The next line, once the one before it is handled; null after the last. */
    suspend fun next(): String? {
        held.addAndGet(-handling)
        val line = lines.receiveCatching().getOrNull()
        handling = line?.let(::cost) ?: 0
        return line
    }

    /** No more lines come; those taken are still handed out. */
    fun close() {
        lines.close()
    }

    private fun cost(line: String): Long = line.length.toLong() + STDIO_LINE_COST
}

// why: a client's burst waits while the server is slow; 64 MiB, the most one message to a hosted server may be, is far
// past any burst and still a size a desktop spares.
private const val STDIO_INBOX_CHARS = 64L * 1024 * 1024

// why: what a line costs beside its text, so that empty ones are bounded too.
private const val STDIO_LINE_COST = 64L
