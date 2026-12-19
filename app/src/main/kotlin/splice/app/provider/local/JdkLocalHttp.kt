// NEW: v0.4.0 FEATURES.md §10 — the JDK implementation of the local-runtime probe's network seam.
// Moved out of :dialects-openai-chat (V4-103): the seam (LocalHttp/LocalHttpReply) lives in
// :upstream, and the JDK client — the thing that actually dials — lives here in :app.
package splice.app.provider.local

import splice.app.server.HealthHttp
import splice.core.util.HandledFailures
import splice.upstream.transport.LocalHttp
import splice.upstream.transport.LocalHttpReply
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
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** The one request that is a real turn (LocalRuntimeProbe.live); every other POST is a probe. */
private const val LIVE_PATH = "/chat/completions"

/** [headers] ride on every probe request: the provider's static headers and its bearer, so a runtime
 *  that guards /v1/models (vLLM --api-key) answers the probe the way it answers a turn. */
internal class JdkLocalHttp(
    private val headers: Map<String, String> = emptyMap(),
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(LocalRuntimeTiming().connectTimeoutSeconds()))
        .build(),
    /** How long one request may take to answer; null bounds it by its URL, as every probe always was. */
    private val timeout: Duration? = null,
    private val unreachableEndpoints: MutableSet<String> = ConcurrentHashMap.newKeySet(),
) : LocalHttp {
    private val timing = LocalRuntimeTiming()

    // A failed probe request IS the runtime being unreachable, which LocalHttp's null return spells: a transport
    // failure, a URL no request can be built for, or an interrupt. Anything else propagates.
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
    } catch (failure: URISyntaxException) {
        HandledFailures.record("provider.local_http.parse_url", failure)
        null
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("provider.local_http.build_request", failure)
        null
    } catch (failure: InterruptedException) {
        HandledFailures.record("provider.local_http.interrupted", failure)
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
    fun getBounded(url: String, maxBytes: Int): LocalHttpReply {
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

    private fun send(method: String, url: String, body: String?): LocalHttpReply {
        val reply = client.send(request(method, url, body), HttpResponse.BodyHandlers.ofString())
        return LocalHttpReply(reply.statusCode(), reply.body())
    }

    private fun request(method: String, url: String, body: String?): HttpRequest {
        val builder = HttpRequest.newBuilder(URI(url))
            // Only the live turn may take minutes; a probe POST (Ollama /api/show) is bounded
            // like a GET, so a wedged runtime cannot hold head assembly for 120 s per model.
            // A caller that names its own deadline (a completion readiness probe) gets that one.
            .timeout(
                timeout ?: Duration.ofSeconds(
                    if (url.endsWith(LIVE_PATH)) timing.liveTimeoutSeconds() else timing.probeTimeoutSeconds(),
                ),
            )
            .header("Content-Type", "application/json")
        headers.forEach { (name, value) -> builder.header(name, value) }
        return builder
            .method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
            .build()
    }
}

internal class LocalHttpBodyTooLarge : IOException("HTTP body is too large")

/** A probe client. Without [trust] it trusts Java's default roots, as the local-runtime probes do; a pool's checks pass
 *  their provider's trust and their own request timeout, one client per pool. A client and its selector thread are
 *  created on first use. */
internal class JdkHealthHttp(
    trust: X509TrustManager? = null,
    private val timeout: Duration? = null,
) : HealthHttp {
    private val unreachableEndpoints: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val client by lazy {
        val builder = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(LocalRuntimeTiming().connectTimeoutSeconds()))
        if (trust != null) builder.sslContext(SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) })
        builder.build()
    }

    override fun with(headers: Map<String, String>): LocalHttp =
        JdkLocalHttp(headers, client, timeout, unreachableEndpoints)
}
