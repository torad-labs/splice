package splice.mcp.harness.stdio

import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicLong

/** The client's lines the server is not done with, handed out in order. Reading never waits on them, so the end of the
 *  client's input is seen at once. What they hold together is bounded instead; a line past the bound is not taken. */
internal class McpStdioInbox {
    private val lines = Channel<String>(Channel.UNLIMITED)
    private val held = AtomicLong()

    /** Whether [line] was taken; one alone always is, whatever its size. */
    fun offer(line: String): Boolean {
        val cost = cost(line)
        val total = held.addAndGet(cost)
        val taken = total <= STDIO_INBOX_CHARS || total == cost
        if (taken) lines.trySend(line) else held.addAndGet(-cost)
        return taken
    }

    /** The next line, null after the last. It counts until it is [done]. */
    suspend fun next(): String? = lines.receiveCatching().getOrNull()

    /** The server is done with [line], or the bridge gave up on it. */
    fun done(line: String) {
        held.addAndGet(-cost(line))
    }

    /** No more lines come; those taken are still handed out. */
    fun close() {
        lines.close()
    }

    private fun cost(line: String): Long = line.length.toLong() + STDIO_LINE_COST
}

// why: a client's burst waits while the server is slow; 64 Mi characters is far past any burst and still a size a
// desktop spares.
private const val STDIO_INBOX_CHARS = 64L * 1024 * 1024

// why: what a line costs beside its text, so that empty ones are bounded too.
private const val STDIO_LINE_COST = 64L
