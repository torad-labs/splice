// What the tests of a head in front of the mock ChatGPT upstream share: its login, the rig of a class that builds one
// head per test, the error a client reads, a bare-socket request, and the waits on state no signal announces.
package splice.head

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.bearerAuth
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.upstream.Waiter
import splice.upstream.codemode.ProcessWaiter
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

// why 10s: a closed connection ends the read at once; this only bounds a head that answered nothing and kept it open.
internal const val RAW_READ_TIMEOUT_MS = 10_000

// why 10s: a stop starts to wait within milliseconds; this only bounds one that never drains.
private const val DRAIN_ENTRY_MS = 10_000L

/** A login that always answers the same bearer. */
internal class FixedBearerAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("tok-test", "acct-test")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}

/** What a class that builds an isolated head per test keeps for all of them. */
internal class MockHeadRig(val tmp: Path) : AutoCloseable {
    val mock = MockChatGptUpstream()
    val client = HttpClient(CIO) { defaultRequest { bearerAuth("test-inference-token") } }
    val catalog = solCatalog()

    /** Heads built so far: each one's store files are keyed by it, since the port it binds (0, so
     *  the OS assigns one with no lease-then-bind window) is not known until it starts. */
    var built = 0
        private set

    fun nextHead(): Int = ++built

    override fun close() {
        client.close()
        mock.stop()
    }
}

/** The words of the first error event in [sse], or null when it has none. */
internal fun sseErrorWords(sse: String): String? = sse.lineSequence()
    .dropWhile { it != "event: error" }
    .drop(1)
    .firstOrNull()
    ?.removePrefix("data: ")
    ?.let { Json.parseToJsonElement(it).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content }

/** POST /v1/messages with [body] as the bytes of one HTTP/1.1 request. */
internal fun rawMessagesPost(port: Int, body: String): ByteArray {
    val request = "POST /v1/messages HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
        "Authorization: Bearer test-inference-token\r\nContent-Type: application/json\r\n" +
        "Content-Length: ${body.toByteArray().size}\r\n\r\n$body"
    return request.toByteArray()
}

/** Sends [body] over a bare socket: every byte the head wrote back before it closed the connection. A head that keeps
 *  the connection open fails the read with a socket timeout. */
internal fun rawMessagesAnswer(port: Int, body: String): String = Socket("127.0.0.1", port).use { socket ->
    socket.soTimeout = RAW_READ_TIMEOUT_MS
    socket.getOutputStream().apply {
        write(rawMessagesPost(port, body))
        flush()
    }
    socket.getInputStream().readAllBytes().toString(Charsets.UTF_8)
}

/** Whether [cond] came true within [capMs], looked at every [pollMs] and once more at the end: for gate, mock and file
 *  state that changes server-side with no signal to await. */
internal suspend fun becomesTrue(capMs: Long, pollMs: Long = 50L, cond: () -> Boolean): Boolean {
    val deadline = System.currentTimeMillis() + capMs
    while (System.currentTimeMillis() < deadline) {
        if (cond()) return true
        delay(pollMs)
    }
    return cond()
}

/** A head's waiter that tells when its stop drains. A stop refuses new turns before it first waits, so its first wait
 *  is the moment a request meets a stopping head. The turn path waits here too, so a test arms it right before the
 *  stop; every wait stays real. */
internal class DrainSignal : Waiter {
    private val armed = AtomicBoolean(false)
    private val draining = CompletableDeferred<Unit>()
    private val process = ProcessWaiter()

    override suspend fun wait(ms: Long) {
        if (armed.get()) draining.complete(Unit)
        process.wait(ms)
    }

    fun arm() = armed.set(true)

    suspend fun awaitDrain() = withTimeout(DRAIN_ENTRY_MS) { draining.await() }
}
