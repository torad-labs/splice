// What several of the listener's tests stand on beside the rigs (docs/specs/server-mode.md): how they read a refusal,
// the provider of two servers they serve in front of, and the upload that stalls after its first byte.
package splice.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import splice.core.pool.UpstreamPool
import splice.core.topology.UpstreamConfig
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.server.relay.HeadUpstreams
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.http.HttpResponse

/** The Anthropic error Claude Code prints, which [response]'s body must be: its type and its message. */
internal fun anthropicError(response: HttpResponse<String>): Pair<String, String> {
    val error = Json.parseToJsonElement(response.body()).jsonObject.getValue("error").jsonObject
    return error.getValue("type").jsonPrimitive.content to error.getValue("message").jsonPrimitive.content
}

/** The provider `box` as two servers, `gpu-1` and `gpu-2`. Each call makes a pool of its own, so what one test does
 *  to its servers' health and load is that test's alone. */
internal fun twoServerPool(): UpstreamPool = UpstreamPool(
    "box",
    listOf(
        UpstreamConfig("gpu-1", "http://10.0.0.21:8080/v1"),
        UpstreamConfig("gpu-2", "http://10.0.0.22:8080/v1"),
    ),
    LogSink { },
)

/** The server's providers as the daemon would describe them: the head `team` runs on [pool]'s servers. */
internal class PoolUpstreams(private val pool: UpstreamPool) : HeadUpstreams {
    override fun all(): List<UpstreamPool> = listOf(pool)

    override fun of(head: String): UpstreamPool? = pool.takeIf { head == "team" }
}

/** A JSON POST on [socket] whose upload stalls after the first byte of [body]. [request] is its request line and the
 *  headers of the caller's own, each ended with its line end. The first line of the answer, or null when none came in
 *  the time an immediate refusal takes; [timedOut] names the caller where that is recorded. */
internal fun stalledUpload(socket: Socket, request: String, body: String, timedOut: String): String? {
    val head = request + "Content-Type: application/json\r\n" +
        "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n"
    socket.getOutputStream().apply {
        write((head + body.take(1)).encodeToByteArray())
        flush()
    }
    socket.soTimeout = IMMEDIATE_REFUSAL_MS
    return try {
        socket.getInputStream().bufferedReader().readLine()
    } catch (failure: SocketTimeoutException) {
        HandledFailures.record(timedOut, failure)
        null
    }
}

// How long a refusal that waits for no upload may take to come.
private const val IMMEDIATE_REFUSAL_MS = 1_000
