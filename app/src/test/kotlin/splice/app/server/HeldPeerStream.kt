// A device's held connection to its gateway, as a test reads it: `GET /gateway/peers/stream` with the device's key,
// kept open, and the events the gateway writes on it taken one at a time.
package splice.app.server

import java.io.BufferedReader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** The connection held with [key] to the listener on [port]. Closing it is the device going away. */
internal class HeldPeerStream(port: Int, key: String) : AutoCloseable {
    private val http = HttpClient.newHttpClient()
    private val response = http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/gateway/peers/stream"))
            .header("Authorization", "Bearer $key").GET().build(),
        HttpResponse.BodyHandlers.ofInputStream(),
    )
    private val lines: BufferedReader = response.body().bufferedReader()

    /** The status the gateway answered the connection with. */
    val status: Int get() = response.statusCode()

    /** The next event on the stream as its name and data, keepalives passed over; null once the gateway ended the
     *  stream. Waits [seconds] at most. */
    fun event(seconds: Long = EVENT_WAIT_SECONDS): Pair<String, String>? =
        CompletableFuture.supplyAsync(::read).get(seconds, TimeUnit.SECONDS)

    private fun read(): Pair<String, String>? {
        var name = ""
        var data = ""
        while (true) {
            val line = lines.readLine() ?: return null
            when {
                line.startsWith("event:") -> name = line.removePrefix("event:").trim()
                line.startsWith("data:") -> data = line.removePrefix("data:").trim()
                line.isEmpty() && name.isNotEmpty() -> return name to data
            }
        }
    }

    override fun close() {
        response.body().close()
        http.close()
    }
}

// why: the gateway checks a held stream's key every five seconds, so an ended stream is seen within two of those.
private const val EVENT_WAIT_SECONDS = 15L
