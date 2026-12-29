// What the keepalive tests stand on beside the server itself (docs/specs/server-mode.md, F4): the relay's clock in the
// test's hands, and a client that takes a streamed answer one read at a time. Neither sits through a silence. A wait
// of the relay's ends when the test says its time has passed, and what the client is waiting to hear either comes or
// fails the test at a deadline, by name.
package splice.server

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.fail
import splice.core.topology.ServerConfig
import splice.upstream.Waiter
import java.io.IOException
import java.io.InputStream
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

/** The relay's clock in a test's hands. A wait the relay asks for ends when the test says its time has passed
 *  ([pass]), or the moment it is asked for where a silence lasts any length of time ([flies]). */
internal class SteppedClock : Waiter {
    /** Each wait the relay asked for, in milliseconds, in the order it asked. */
    val asked = CopyOnWriteArrayList<Long>()

    /** Set for a silence of any length: every wait ends at once, as many as the relay asks for. */
    @Volatile
    var flies = false

    /** How many of the relay's waits are parked now, for the test to say their time has passed. */
    val parked = AtomicInteger()

    private val passed = Channel<Unit>()

    override suspend fun wait(ms: Long) {
        asked += ms
        if (flies) return
        parked.incrementAndGet()
        try {
            passed.receive()
        } finally {
            parked.decrementAndGet()
        }
    }

    /** Back once [met] holds, which it must within the deadline any keepalive test waits to. */
    fun awaitUntil(what: String, met: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HEARD_WITHIN_MS)
        while (!met()) {
            check(System.nanoTime() < deadline) { "never happened: $what" }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(PARKED_POLL_MS))
        }
    }

    /** The time the relay is waiting out passes. Back once the relay has seen it pass; a relay that waits for no
     *  time to pass fails the test here. */
    fun pass() {
        val seen = runBlocking { withTimeoutOrNull(HEARD_WITHIN_MS) { passed.send(Unit) } }
        assertNotNull(seen, "the relay was not waiting for any time to pass")
    }
}

/** One turn as its client hears it: the status and type its headers carried, and its body as it comes. The body is
 *  read on a thread of [readers], so a test takes what has come and waits, to a deadline, only for what it names. */
internal class Hearing(response: HttpResponse<InputStream>, readers: Executor) {
    val status: Int = response.statusCode()
    val type: String = response.headers().firstValue("content-type").orElse("").substringBefore(';')

    // Each read of the body as text, and an empty one once it has ended: no read of a body is empty. One reader
    // decodes the whole body, so a character whose bytes came in two reads is still that character.
    private val reads = LinkedBlockingQueue<String>()
    private val unread = StringBuilder()
    private var ended = false

    init {
        readers.execute {
            try {
                response.body().reader().use { body ->
                    val buffer = CharArray(READ_CHARS)
                    generateSequence { body.read(buffer).takeIf { it >= 0 } }.forEach { reads += String(buffer, 0, it) }
                }
            } catch (cut: IOException) {
                reads += "\n[the answer was cut short: $cut]"
            } finally {
                reads += ""
            }
        }
    }

    /** The next block of the stream, an event or a comment with the blank line that ends it, or null once the
     *  stream has ended. [what] names it, for a test that never hears it. */
    fun block(what: String): String? {
        while (BLOCK_END !in unread) {
            if (!more(what)) return null.also { check(unread.isEmpty()) { "the stream ended inside a block: $unread" } }
        }
        val end = unread.indexOf(BLOCK_END) + BLOCK_END.length
        return unread.substring(0, end).also { unread.delete(0, end) }
    }

    /** Everything from here to the end of the answer. */
    fun rest(what: String): String {
        var coming = more(what)
        while (coming) coming = more(what)
        return unread.toString().also { unread.clear() }
    }

    /** Takes the next read of the body, waiting for it to the deadline. False once the body has ended. */
    private fun more(what: String): Boolean {
        if (ended) return false
        val read = reads.poll(HEARD_WITHIN_MS, TimeUnit.MILLISECONDS)
            ?: fail("the client never heard $what; it had heard: $unread")
        if (read.isEmpty()) ended = true else unread.append(read)
        return !ended
    }
}

/** One test's scripted server and server mode in front of it ([BoxFixture]) for a test that sits through no silence:
 *  the relay's waits are the test's to end ([clock]) unless it serves on another waiter, and a client's answer is read
 *  as it comes on [workers]. */
internal class SteppedBoxFixture {
    val clock = SteppedClock()
    val workers: ExecutorService = Executors.newCachedThreadPool()
    private val served = BoxFixture()
    val box: ScriptedBox = served.box

    fun serve(
        state: Path,
        waiter: Waiter = clock,
        configured: (ServerConfig) -> ServerConfig,
    ): Pair<OpenAiRig, String> = served.serve(state, waiter, configured)

    fun stop() {
        served.stop()
        workers.shutdownNow()
    }
}

/** What the client hears of [sent] from its headers on, which have come by now; its body is read on [readers]. */
internal fun hearing(sent: CompletableFuture<HttpResponse<InputStream>>, readers: Executor): Hearing = try {
    Hearing(sent.get(HEARD_WITHIN_MS, TimeUnit.MILLISECONDS), readers)
} catch (failure: TimeoutException) {
    fail("the client never had its answer's headers", failure)
}

/** Whether [block] is one an SSE reader skips: a comment, which is what a keepalive is. */
internal fun keepalive(block: String?): Boolean {
    val lines = block.orEmpty().lines().filter(String::isNotEmpty)
    return lines.isNotEmpty() && lines.all { it.startsWith(":") }
}

// The deadline for anything a keepalive test waits to happen. Nothing waits this long unless the test is failing.
internal const val HEARD_WITHIN_MS = 20_000L

// How long a test that proves an absence looks for a stream that must not open.
internal const val NO_STREAM_WINDOW_MS = 500L

// How often a test looks again for a wait of the relay's to park.
private const val PARKED_POLL_MS = 5L

// The blank line that ends an SSE event or comment.
private const val BLOCK_END = "\n\n"

private const val READ_CHARS = 8 * 1024
