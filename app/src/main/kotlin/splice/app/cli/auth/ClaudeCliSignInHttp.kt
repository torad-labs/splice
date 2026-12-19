// HTTP helper for `splice login <client-head>` (signin-claude-cli), calling the local daemon's
// /api/auth/{head}/login endpoints with the daemon's management key.
package splice.app.cli.auth

import kotlinx.serialization.json.JsonObject
import splice.app.cli.AdminSupport
import splice.core.json.SpliceJson
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.core.wire.HttpStatus
import splice.daemonclient.MgmtKeyRead
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

// why: bounds each control-plane poll during a CLI Claude sign-in so a stuck daemon cannot hang forever.
private const val SIGNIN_HTTP_TIMEOUT_S = 15L

internal data class CliHttpResponse(
    val status: Int,
    val body: JsonObject?,
    val failure: String? = null,
) {
    val ok: Boolean get() = status in HttpStatus.OK..HttpStatus.MAX_SUCCESS
}

internal interface ClaudeCliSignInClient {
    fun mgmtKey(): String?
    fun getJson(url: String, key: String): JsonObject?
    fun postJson(url: String, key: String, body: String): JsonObject?
    fun post(url: String, key: String, body: String): CliHttpResponse
}

internal class ClaudeCliSignInHttp : ClaudeCliSignInClient {
    private val json = SpliceJson.ignoreUnknown
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(SIGNIN_HTTP_TIMEOUT_S))
        .build()

    override fun mgmtKey(): String? = when (val read = AdminSupport.readMgmtKey()) {
        is MgmtKeyRead.Present -> read.key
        is MgmtKeyRead.Absent, is MgmtKeyRead.Unreadable -> null
    }

    override fun getJson(url: String, key: String): JsonObject? = clientBody(
        send(
            HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(SIGNIN_HTTP_TIMEOUT_S))
                .header("Authorization", "Bearer $key")
                .GET()
                .build(),
        ),
    )

    override fun postJson(url: String, key: String, body: String): JsonObject? = clientBody(post(url, key, body))

    override fun post(url: String, key: String, body: String): CliHttpResponse = send(
        HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(SIGNIN_HTTP_TIMEOUT_S))
            .header("Authorization", "Bearer $key")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
    )

    private fun clientBody(response: CliHttpResponse): JsonObject? =
        response.body.takeIf { response.status in HttpStatus.OK until HttpStatus.INTERNAL_SERVER_ERROR }

    private fun send(req: HttpRequest): CliHttpResponse = Cancellables.runCatchingBestEffort {
        val res = http.send(req, HttpResponse.BodyHandlers.ofString())
        val parsed = Cancellables.runCatchingBestEffort {
            json.parseToJsonElement(res.body()) as? JsonObject
        }.onFailure { HandledFailures.record("cli.claude_sign_in.parse_body", it) }.getOrNull()
        CliHttpResponse(res.statusCode(), parsed)
    }.getOrElse { failure ->
        CliHttpResponse(0, null, SafeFailureText.render(failure))
    }
}
