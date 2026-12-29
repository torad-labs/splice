// NEW: v0.4.0 FEATURES.md §10 — the JDK implementation of the local-runtime probe's network seam.
// Moved out of :dialects-openai-chat (V4-103): the seam (LocalHttp/LocalHttpReply) lives in
// :upstream, and the JDK client — the thing that actually dials — lives beside the transport.
package splice.upstream.transport

import splice.core.util.HandledFailures
import splice.http.HttpClients
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection.HTTP_MULT_CHOICE
import java.net.HttpURLConnection.HTTP_OK
import java.net.URI
import java.net.URISyntaxException
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** The one request that is a real turn (LocalRuntimeProbe.live); every other POST is a probe. */
private const val LIVE_PATH = "/chat/completions"

/** [headers] ride on every probe request: the provider's static headers and its bearer, so a runtime
 *  that guards /v1/models (vLLM --api-key) answers the probe the way it answers a turn. */
public class JdkLocalHttp(
    private val headers: Map<String, String> = emptyMap(),
    private val client: HttpClient =
        HttpClients().jdk(Duration.ofSeconds(LocalRuntimeTiming().connectTimeoutSeconds())),
    /** How long one request may take to answer whole, headers and body; null bounds it by its URL, as every probe
     *  always was. */
    private val timeout: Duration? = null,
    private val unreachableEndpoints: MutableSet<String> = ConcurrentHashMap.newKeySet(),
) : LocalHttp {
    private val timing = LocalRuntimeTiming()

    // A failed probe request IS the runtime being unreachable, which LocalHttp's null return spells: a transport
    // failure, an answer that did not come whole in time, a URL no request can be built for, or an interrupt.
    // Anything else propagates.
    override fun invoke(method: String, url: String, body: String?): LocalHttpReply? = try {
        send(method, url, body).also { unreachableEndpoints.remove(endpointKey(url)) }
    } catch (failure: ConnectException) {
        recordUnreachable(url, "provider.local_http.send", failure)
        null
    } catch (failure: HttpConnectTimeoutException) {
        recordUnreachable(url, "provider.local_http.connect_timeout", failure)
        null
    } catch (failure: IOException) {
        HandledFailures.record("provider.local_http.send", failure)
        null
    } catch (failure: TimeoutException) {
        HandledFailures.record("provider.local_http.unfinished_answer", failure)
        null
    } catch (failure: URISyntaxException) {
        HandledFailures.record("provider.local_http.parse_url", failure)
        null
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("provider.local_http.build_request", failure)
        null
    } catch (failure: InterruptedException) {
        HandledFailures.record("provider.local_http.interrupted", failure)
        // The caller asks the next runtime after a null, so it has to see that its thread was told to stop.
        Thread.currentThread().interrupt()
        null
    }

    // Record the first disconnect per endpoint until it answers again instead of flooding daemon.log on
    // every local runtime liveness poll while a local server is stopped.
    private fun recordUnreachable(url: String, tag: String, failure: Throwable) {
        if (unreachableEndpoints.add(endpointKey(url))) {
            HandledFailures.record(tag, failure)
        }
    }

    private fun endpointKey(url: String): String = try {
        val parsed = URI(url)
        "${parsed.scheme}://${parsed.authority}"
    } catch (failure: URISyntaxException) {
        HandledFailures.record("provider.local_http.endpoint_key", failure)
        url
    }

    /** The external state probe needs a bounded answer, without waiting for a non-2xx body at all. */
    public fun getBounded(url: String, maxBytes: Int): LocalHttpReply {
        val reply = client.send(request("GET", url, null), HttpResponse.BodyHandlers.ofInputStream())
        return reply.body().use { stream ->
            val status = reply.statusCode()
            val body = if (status in HTTP_OK until HTTP_MULT_CHOICE) {
                val bytes = stream.readNBytes(maxBytes + 1)
                if (bytes.size > maxBytes) throw LocalHttpBodyTooLarge()
                bytes.decodeToString(throwOnInvalidSequence = true)
            } else {
                ""
            }
            LocalHttpReply(status, body)
        }
    }

    /** One exchange, bounded whole: Java 21's request timeout ends at the headers, so a server that sent them and then
     *  stopped sending its body held its caller, a head being built included, for good. */
    private fun send(method: String, url: String, body: String?): LocalHttpReply {
        val answer = client.sendAsync(request(method, url, body), HttpResponse.BodyHandlers.ofString())
        val reply = try {
            answer.get(limit(url).toMillis(), TimeUnit.MILLISECONDS)
        } catch (failure: ExecutionException) {
            throw checkNotNull(failure.cause) { "a failed exchange names no cause: $failure" }
        } finally {
            // Closes the connection of an exchange the time or an interrupt ended; an answered one is past cancelling.
            val _ = answer.cancel(true)
        }
        return LocalHttpReply(reply.statusCode(), reply.body())
    }

    /** Only the live turn may take minutes; a probe POST (Ollama /api/show) is bounded like a GET, so a wedged runtime
     *  cannot hold head assembly for 120 s per model. A caller that names its own deadline (a completion readiness
     *  probe) gets that one. */
    private fun limit(url: String): Duration = timeout ?: Duration.ofSeconds(
        if (url.endsWith(LIVE_PATH)) timing.liveTimeoutSeconds() else timing.probeTimeoutSeconds(),
    )

    private fun request(method: String, url: String, body: String?): HttpRequest {
        val builder = HttpRequest.newBuilder(URI(url))
            .timeout(limit(url))
            .header("Content-Type", "application/json")
        headers.forEach { (name, value) -> builder.header(name, value) }
        return builder
            .method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
            .build()
    }
}

public class LocalHttpBodyTooLarge : IOException("HTTP body is too large")

/** A probe client. Without [trust] it trusts Java's default roots, as the local-runtime probes do; a pool's checks pass
 *  their provider's trust and their own request timeout, one client per pool. A client and its selector thread are
 *  created on first use. */
public class JdkHealthHttp(
    trust: X509TrustManager? = null,
    private val timeout: Duration? = null,
) : HealthHttp {
    private val unreachableEndpoints: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val client by lazy {
        val tls = trust?.let { manager -> SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) } }
        HttpClients().jdk(Duration.ofSeconds(LocalRuntimeTiming().connectTimeoutSeconds()), sslContext = tls)
    }

    override fun with(headers: Map<String, String>): LocalHttp =
        JdkLocalHttp(headers, client, timeout, unreachableEndpoints)
}
