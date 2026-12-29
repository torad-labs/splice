// Streamable HTTP transport seam and lazy JDK HttpClient implementation for `/mcp/compact/{name}`.
package splice.control.mcp.compact

import kotlinx.coroutines.suspendCancellableCoroutine
import splice.http.HttpClients
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CompletionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// why: a server that takes longer to connect, shake hands or end a session is not answering; a forwarded request has
// the live request budget instead.
internal const val COMPACT_HANDSHAKE_SECONDS = 60L

internal const val UPSTREAM_SESSION_HEADER = "Mcp-Session-Id"
internal const val UPSTREAM_PROTOCOL_HEADER = "MCP-Protocol-Version"

/** Declared upstream HTTP MCP target resolved from Splice's global MCP inputs. */
internal data class CompactHttpTarget(
    val name: String,
    val url: String,
    val headers: Map<String, String>,
)

/** Raw HTTP response from an upstream Streamable HTTP MCP server. */
internal data class CompactHttpReply(
    val status: Int,
    val contentType: String?,
    val sessionId: String?,
    val body: String,
)

/** Whether one message of an event stream is the answer its request waits for. */
internal fun interface CompactAwaited {
    operator fun invoke(message: String): Boolean
}

/** Transport seam so upstream Streamable HTTP tests run hermetically without real sockets. The caller bounds the
 *  exchange by cancelling it. An event stream is read up to the [CompactAwaited] message, whether or not it ends. */
internal fun interface CompactHttpExchange {
    suspend fun exchange(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        awaited: CompactAwaited,
    ): CompactHttpReply
}

internal object CompactMedia {
    fun eventStream(contentType: String?): Boolean =
        contentType.orEmpty().substringBefore(';').trim().equals("text/event-stream", ignoreCase = true)
}

/** Default `java.net.http.HttpClient` Streamable HTTP transport (plain UTF-8 JSON, never gzipped). */
internal class JdkCompactHttpExchange : CompactHttpExchange {
    private val client: HttpClient by lazy {
        HttpClients().jdk(
            connectTimeout = Duration.ofSeconds(COMPACT_HANDSHAKE_SECONDS),
            redirects = HttpClient.Redirect.NORMAL,
        )
    }

    override suspend fun exchange(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        awaited: CompactAwaited,
    ): CompactHttpReply {
        val builder = HttpRequest.newBuilder(URI(url))
        headers.forEach { (k, v) -> builder.header(k, v) }
        when (method) {
            "DELETE" -> builder.DELETE()
            else -> builder.POST(HttpRequest.BodyPublishers.ofString(body.orEmpty(), StandardCharsets.UTF_8))
        }
        val response = answer(builder.build(), awaited)
        return CompactHttpReply(
            status = response.statusCode(),
            contentType = contentType(response.headers()),
            sessionId = response.headers().firstValue(UPSTREAM_SESSION_HEADER).orElse(null),
            body = response.body(),
        )
    }

    private fun contentType(headers: HttpHeaders): String? = headers.firstValue("content-type").orElse(null)

    /** A caller that stops waiting drops the request with `cancel(true)`, the one way the JDK's client closes it; a
     *  plain cancel leaves its connection open until the upstream answers. */
    private suspend fun answer(request: HttpRequest, awaited: CompactAwaited): HttpResponse<String> {
        val handler = HttpResponse.BodyHandler<String> { head ->
            CompactHttpBody(CompactMedia.eventStream(contentType(head.headers())), awaited)
        }
        val sending = client.sendAsync(request, handler)
        return suspendCancellableCoroutine { waiting ->
            waiting.invokeOnCancellation { sending.cancel(true) }
            sending.whenComplete { response, failure ->
                if (failure == null) {
                    waiting.resume(response)
                } else {
                    waiting.resumeWithException((failure as? CompletionException)?.cause ?: failure)
                }
            }
        }
    }
}
