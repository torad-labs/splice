// The two output pipes of a provider's credential or sign-in command. A pipe closes only when every process that holds
// it has let go, so a helper the command left running (a token agent, a browser) keeps it open long after the command
// itself has exited.
package splice.auth

import splice.core.util.HandledFailures
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Runs [out] and [err], each reading one of a command's pipes to its end, on their own threads. */
internal class CommandPipes(out: Runnable, err: Runnable) {
    private val own = Executor { Thread.startVirtualThread(it) }
    private val reading = CompletableFuture.allOf(
        CompletableFuture.runAsync(out, own),
        CompletableFuture.runAsync(err, own),
    )

    /** Waits, once the command has exited, for what it printed to be read. A pipe still open after [READ_DRAIN_S] is
     *  held by a helper, and everything the command itself printed has been read by then. */
    fun drain() {
        try {
            reading.get(READ_DRAIN_S, TimeUnit.SECONDS)
        } catch (held: TimeoutException) {
            HandledFailures.record("auth.command_pipes.drain", held)
        }
    }
}

/** What a command prints on one pipe, stored until [close]. A helper it left running may write to that pipe for as long
 *  as it lives: that is still read, so its writes keep working, and stored nowhere. */
internal class Printed : OutputStream() {
    private val stored = ByteArrayOutputStream()

    @Volatile private var closed = false

    override fun write(b: Int) {
        if (!closed) stored.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (!closed) stored.write(b, off, len)
    }

    override fun close() {
        closed = true
    }

    fun text(): String = stored.toString(Charsets.UTF_8).trim()
}

// why: once a command exits its pipes close; this only bounds a child that kept them open.
private const val READ_DRAIN_S = 5L
