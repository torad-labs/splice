// Streamable HTTP transport seam and lazy JDK HttpClient implementation for `/mcp/compact/{name}`.
package splice.control.mcp.compact

import kotlinx.coroutines.future.await
import splice.http.HttpClients
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

// why: bounds upstream HTTP MCP handshake and tool-call wait time cleanly.
private const val COMPACT_UPSTREAM_TIMEOUT_SECONDS = 60L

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

/** Transport seam so upstream Streamable HTTP tests run hermetically without real sockets. */
internal fun interface CompactHttpExchange {
    suspend fun exchange(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
    ): CompactHttpReply
}

/** Default `java.net.http.HttpClient` Streamable HTTP transport (plain UTF-8 JSON, never gzipped). */
internal class JdkCompactHttpExchange : CompactHttpExchange {
    private val client: HttpClient by lazy {
        HttpClients().jdk(
            connectTimeout = Duration.ofSeconds(COMPACT_UPSTREAM_TIMEOUT_SECONDS),
            redirects = HttpClient.Redirect.NORMAL,
        )
    }

    override suspend fun exchange(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
    ): CompactHttpReply {
        val builder = HttpRequest.newBuilder(URI(url))
            .timeout(Duration.ofSeconds(COMPACT_UPSTREAM_TIMEOUT_SECONDS))
        headers.forEach { (k, v) -> builder.header(k, v) }
        when (method) {
            "DELETE" -> builder.DELETE()
            else -> builder.POST(HttpRequest.BodyPublishers.ofString(body.orEmpty(), StandardCharsets.UTF_8))
        }
        val response = client.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            .await()
        return CompactHttpReply(
            status = response.statusCode(),
            contentType = response.headers().firstValue("content-type").orElse(null),
            sessionId = response.headers().firstValue(UPSTREAM_SESSION_HEADER).orElse(null),
            body = response.body().orEmpty(),
        )
    }
}
