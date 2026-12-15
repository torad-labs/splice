package splice.daemonclient.http

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.HandledFailures
import splice.core.util.JsonWire
import splice.core.util.SafeFailureText
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// why: a local connection should not wait on the operating system's network retry budget.
private const val CONNECT_MS = 2_000L

// why: preflight and enrollment consult local state only.
private const val CONTROL_MS = 5_000L

// why: close first drains admitted work for up to five seconds; revoke waits for writer teardown.
private const val MUTATION_MS = 15_000L

// why: a control reply fits in a single Gym v1 record, even when the daemon refuses a stream.
private const val GYM_CONTROL_REPLY_BYTES = 16_384

private const val JSON = "application/json"
private const val NDJSON = "application/x-ndjson"

/** A launch's loopback-only Gym client. HTTP/1.1 keeps an open stream off the mutation connection. */
public class GymControlClient(port: Int, private val mgmtKey: String) : AutoCloseable {
    init {
        // The JDK quotes the rejected header (including its value) in an IllegalArgumentException.
        require(mgmtKey.isNotEmpty() && mgmtKey.all { it in '!'..'~' }) { "Invalid management bearer" }
    }

    private val root = "http://127.0.0.1:$port/api/gym/requests/v1"
    private val http = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .proxy(ProxySelector.of(null))
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofMillis(CONNECT_MS))
        .build()
    private val closed = AtomicBoolean()
    private val streams = ConcurrentHashMap.newKeySet<GymEventStream>()
    private val timer = ScheduledThreadPoolExecutor(1, Thread.ofPlatform().name("gym-control").daemon().factory())
        .apply { removeOnCancelPolicy = true }

    /** Verify without retaining the native key or reporting the daemon's free-form response text. */
    public fun verifyNativeKey(key: String, command: String): GymKeyVerifyReply = exchange(
        failed = { GymKeyVerifyReply.TransportFailure(detail(it, key)) },
    ) {
        val body = buildJsonObject {
            put("key", key)
            put("command", command)
        }
        post("/native-key/verify", body, key).verification(command)
    }

    /** One attempt only: loss of a receipt is not evidence that the binding was never installed. */
    public fun enroll(request: GymEnrollRequest): GymEnrollReply = exchange(
        failed = {
            when (it) {
                is ConnectException, is HttpConnectTimeoutException -> GymEnrollReply.NotConnected(detail(it))
                else -> GymEnrollReply.Uncertain(detail(it))
            }
        },
    ) {
        post("/episodes", GymControlWire.enrollment(request)).enrollment(request)
    }

    /** The caller owns the stream and can close it from another thread while a read is blocked. */
    public fun openStream(episodeId: String): GymStreamOpenReply = exchange(
        failed = { GymStreamOpenReply.TransportFailure(detail(it)) },
    ) {
        // Bound only the handshake. ofInputStream completes at headers, before the first (possibly silent) turn.
        val request = request("${GymControlWire.episode(episodeId)}/stream", NDJSON)
            .timeout(Duration.ofMillis(CONTROL_MS))
            .GET()
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
        if (response.statusCode() == HttpURLConnection.HTTP_OK) {
            val stream = GymEventStream(response.body(), streams)
            streams.add(stream)
            if (closed.get()) {
                stream.close()
                GymStreamOpenReply.TransportFailure("Gym client closed")
            } else {
                GymStreamOpenReply.Opened(stream)
            }
        } else {
            val error = read(response, CONTROL_MS)
            GymStreamOpenReply.Unavailable(response.statusCode(), error.code())
        }
    }

    /** Seal the episode while its stream is still being consumed. */
    public fun closeEpisode(episodeId: String): GymMutationReply {
        val builder = request("${GymControlWire.episode(episodeId)}/close", JSON)
        return mutate(episodeId, "closed", builder.POST(HttpRequest.BodyPublishers.noBody()))
    }

    /** Revoke only a binding belonging to this launch. */
    public fun revokeEpisode(episodeId: String): GymMutationReply =
        mutate(episodeId, "revoked", request(GymControlWire.episode(episodeId), JSON).DELETE())

    public override fun close() {
        if (closed.compareAndSet(false, true)) {
            streams.forEach { it.close() }
            http.shutdownNow()
            http.close()
            timer.close()
        }
    }

    private fun mutate(
        episodeId: String,
        status: String,
        builder: HttpRequest.Builder,
    ): GymMutationReply = exchange(failed = { GymMutationReply.TransportFailure(detail(it)) }) {
        send(builder, MUTATION_MS).mutation(episodeId, status)
    }

    private fun request(path: String, accept: String): HttpRequest.Builder = HttpRequest.newBuilder(URI(root + path))
        .header("Authorization", "Bearer $mgmtKey")
        .header("Accept", accept)

    private fun post(path: String, body: JsonObject, key: String? = null): GymControlResponse = send(
        request(path, JSON)
            .header("Content-Type", JSON)
            .POST(HttpRequest.BodyPublishers.ofByteArray(JsonWire.bytes(body))),
        CONTROL_MS,
        key,
    )

    private fun send(builder: HttpRequest.Builder, timeout: Long, key: String? = null): GymControlResponse {
        val request = builder.timeout(Duration.ofMillis(timeout)).build()
        return read(http.send(request, HttpResponse.BodyHandlers.ofInputStream()), timeout, key)
    }

    // The JDK request timeout ends at the headers with ofInputStream. Bound finite bodies too, never a live stream.
    private fun read(
        response: HttpResponse<InputStream>,
        timeout: Long,
        key: String? = null,
    ): GymControlResponse {
        val status = response.statusCode()
        val json = try {
            response.body().use { body -> boundedBody(body, timeout) }
        } catch (failure: IOException) {
            // A cut 409 still identifies someone else's binding. Only its optional code was lost.
            if (status == HttpURLConnection.HTTP_OK || status == HttpURLConnection.HTTP_CREATED) throw failure
            HandledFailures.record("gym.control.error_body", failure)
            null
        }
        return GymControlResponse(status, json, mgmtKey, key)
    }

    private fun boundedBody(body: InputStream, timeout: Long): JsonObject? {
        val deadline = timer.schedule({ body.close() }, timeout, TimeUnit.MILLISECONDS)
        return try {
            val bytes = body.readNBytes(GYM_CONTROL_REPLY_BYTES + 1)
            bytes.takeIf { it.size <= GYM_CONTROL_REPLY_BYTES }?.let(GymControlWire::parse)
        } finally {
            deadline.cancel(false)
        }
    }

    private fun detail(failure: Exception, key: String? = null): String =
        SafeFailureText.render(failure).takeUnless { mgmtKey in it || (!key.isNullOrEmpty() && key in it) }
            ?: "Gym control request failed"

    private inline fun <T> exchange(failed: (Exception) -> T, send: () -> T): T = try {
        send()
    } catch (failure: IOException) {
        failed(failure)
    } catch (failure: InterruptedException) {
        Thread.currentThread().interrupt()
        failed(failure)
    }
}
