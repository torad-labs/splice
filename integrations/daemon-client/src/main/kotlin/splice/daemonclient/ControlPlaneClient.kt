// NEW: tiny HTTP client for the daemon's loopback control plane. Unlike DaemonProbe.request, which drops a non-2xx,
// every call here hands its caller the status, and [send] and [post] the body with it.
package splice.daemonclient

import splice.core.util.HandledFailures
import splice.core.wire.ProbeHttpReply
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI

/** One control-plane answer: the status line and the body that came with it. */
public data class ControlReply(override val status: Int, override val body: String) : ProbeHttpReply

/** What a POST that acts came to ([ControlPlaneClient.post]): the daemon's answer, no connection at all (nothing was
 *  sent), or a connection cut after the body went up (it may have run). */
public sealed class PostReading {
    public data class Answered(public val reply: ControlReply) : PostReading()

    public data object NotConnected : PostReading()

    public data object CutAfterSending : PostReading()
}

public object ControlPlaneClient {

    /** The raw HTTP status of a request, or null if it never connected. Unlike the 2xx-gated
     *  fetch helper this does NOT swallow non-2xx — DaemonStop.stopDaemon needs to SEE a 401/403,
     *  since that names the root cause (mgmt-key mismatch) the escalation ladder would otherwise
     *  silently paper over (F1).
     *
     *  [readTimeoutMs] defaults to the shutdown budget, NOT the liveness-probe 400ms: a busy
     *  daemon that takes longer than that to answer 401/403 would time out into `null` — read
     *  by the caller as "transport drop, expected", so F1's whole point (make the rejection
     *  VISIBLE) would silently not happen in exactly the loaded case it matters. */
    public fun statusOf(
        url: String,
        method: String,
        bearer: String?,
        readTimeoutMs: Int = STATUS_TIMEOUT_MS,
    ): Int? = asked(url, method, bearer, readTimeoutMs) { it.responseCode }

    /** V4-175: status AND body, for the calls whose ANSWER IS A SENTENCE. The control plane writes
     *  every refusal as `{"error": "<reason>"}` — "claude is not currently wrapped", "the
     *  'claude-splice' head is not configured — wrap needs its catalog to materialize" — and a
     *  caller that printed only the code would be hiding the one thing the operator can act on.
     *  Null when it never connected, the same contract [statusOf] carries. */
    public fun send(
        url: String,
        method: String,
        bearer: String?,
        readTimeoutMs: Int = STATUS_TIMEOUT_MS,
    ): ControlReply? = asked(url, method, bearer, readTimeoutMs, ::reply)

    /** What to read from a connection that answered. */
    internal fun interface Answer<T> {
        operator fun invoke(connection: HttpURLConnection): T
    }

    /** One request with no body, as [answer] reads it; null when it never connected. */
    private fun <T> asked(url: String, method: String, bearer: String?, readTimeoutMs: Int, answer: Answer<T>): T? {
        val read = Unanswered.read {
            val connection = URI(url).toURL().openConnection() as HttpURLConnection
            try {
                connection.requestMethod = method
                bearer?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
                connection.connectTimeout = PROBE_TIMEOUT_MS
                connection.readTimeout = readTimeoutMs
                answer(connection)
            } finally {
                connection.disconnect()
            }
        }
        return when (read) {
            is Reading.Answered -> read.value
            Reading.Refused, Reading.Malformed -> null
        }
    }

    /** A non-2xx puts the body on the ERROR stream and leaves inputStream throwing, which is exactly the half that
     *  carries the reason. */
    private fun reply(connection: HttpURLConnection): ControlReply {
        val status = connection.responseCode
        val stream = if (status in OK_RANGE) connection.inputStream else connection.errorStream
        return ControlReply(status, stream?.readBytes()?.decodeToString().orEmpty())
    }

    /** Oct 16, 2026 (`splice console <action>`): POSTs one JSON [json] body that acts, and says which of three things
     *  happened, because an act's caller must not read a cut connection as "the daemon is down": once the body went
     *  up, the act may have run. The body streams at a fixed length, which also keeps the JDK from quietly sending the
     *  POST a second time when the connection drops (its `sun.net.http.retryPost` default). */
    public fun post(url: String, bearer: String, json: String, readTimeoutMs: Int): PostReading =
        withBody(url, "POST", bearer, json, readTimeoutMs)

    /** [post] with additional request headers (e.g. `X-Splice-Foreground-Owner` on door hook calls). */
    public fun postWithHeaders(
        url: String,
        bearer: String,
        json: String,
        readTimeoutMs: Int,
        extraHeaders: Map<String, String>,
    ): PostReading = sendBody(BodyRequest(url, "POST", bearer, json, readTimeoutMs, extraHeaders))

    /** [post] with any [method] that carries a JSON body, such as PUT (`splice peer webhook set`, Oct 19, 2026). */
    public fun withBody(url: String, method: String, bearer: String, json: String, readTimeoutMs: Int): PostReading =
        sendBody(BodyRequest(url, method, bearer, json, readTimeoutMs, emptyMap()))

    private data class BodyRequest(
        val url: String,
        val method: String,
        val bearer: String,
        val json: String,
        val readTimeoutMs: Int,
        val extraHeaders: Map<String, String>,
    )

    private fun sendBody(request: BodyRequest): PostReading {
        val body = request.json.encodeToByteArray()
        val connection = URI(request.url).toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = request.method
            connection.setRequestProperty("Authorization", "Bearer ${request.bearer}")
            connection.setRequestProperty("Content-Type", "application/json")
            request.extraHeaders.forEach { (k, v) -> connection.setRequestProperty(k, v) }
            connection.connectTimeout = PROBE_TIMEOUT_MS
            connection.readTimeout = request.readTimeoutMs
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            val connected = try {
                connection.connect()
                true
            } catch (failure: IOException) {
                HandledFailures.record("daemonClient.controlPlane.connect", failure)
                false
            }
            if (!connected) return PostReading.NotConnected
            return try {
                connection.outputStream.use { it.write(body) }
                PostReading.Answered(reply(connection))
            } catch (failure: IOException) {
                HandledFailures.record("daemonClient.controlPlane.sendBody", failure)
                PostReading.CutAfterSending
            }
        } finally {
            connection.disconnect()
        }
    }

    /** What both halves of a control-plane call agree a success is: the sender picks the stream to
     *  read from it, and a caller picks the sentence to print from it. Two spellings of
     *  "2xx" in two files is one rename away from a refusal being reported as a success. */
    public val OK_RANGE: IntRange = HttpURLConnection.HTTP_OK until HttpURLConnection.HTTP_MULT_CHOICE

    private const val PROBE_TIMEOUT_MS = 400

    // The shutdown POST answers 202 BEFORE tearing down, so its answer comes within this even under load.
    private const val STATUS_TIMEOUT_MS = 3_000
}
