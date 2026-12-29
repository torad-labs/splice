// HTTP helper for `splice login <client-head>` (signin-claude-cli), calling the local daemon's
// /api/auth/{head}/login endpoints with the daemon's management key.
package splice.setup.auth

import kotlinx.serialization.json.JsonObject
import splice.core.json.SpliceJson
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.core.wire.HttpStatus
import splice.daemonclient.MgmtKeyFile
import splice.daemonclient.MgmtKeyRead
import splice.http.HttpClients
import java.net.ConnectException
import java.net.URI
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration

// why: bounds each control-plane poll during a CLI Claude sign-in so a stuck daemon cannot hang forever.
private const val SIGNIN_HTTP_TIMEOUT_S = 15L

// why: the daemon's answers here are a few hundred bytes, and `logins` holds one of them for each open sign-in.
private const val SIGN_IN_REPLY_BYTES = 262_144

/** The daemon's answer. [status] is 0 where there was none; then [sent] says whether it may have had the request. */
internal data class CliHttpResponse(
    val status: Int,
    val body: JsonObject?,
    val failure: String? = null,
    val sent: Boolean = true,
) {
    val answered: Boolean get() = status != 0
    val ok: Boolean get() = status in HttpStatus.OK..HttpStatus.MAX_SUCCESS
}

internal interface ClaudeCliSignInClient {
    fun mgmtKey(file: Path): String?
    fun get(url: String, key: String): CliHttpResponse
    fun post(url: String, key: String, body: String): CliHttpResponse
}

internal class ClaudeCliSignInHttp : ClaudeCliSignInClient {
    private val json = SpliceJson.ignoreUnknown
    private val http = HttpClients().jdk(Duration.ofSeconds(SIGNIN_HTTP_TIMEOUT_S))

    override fun mgmtKey(file: Path): String? = when (val read = MgmtKeyFile().read(file)) {
        is MgmtKeyRead.Present -> read.key
        is MgmtKeyRead.Absent, is MgmtKeyRead.Unreadable -> null
    }

    override fun get(url: String, key: String): CliHttpResponse = send(
        HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(SIGNIN_HTTP_TIMEOUT_S))
            .header("Authorization", "Bearer $key")
            .GET()
            .build(),
    )

    override fun post(url: String, key: String, body: String): CliHttpResponse = send(
        HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(SIGNIN_HTTP_TIMEOUT_S))
            .header("Authorization", "Bearer $key")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
    )

    private fun send(req: HttpRequest): CliHttpResponse = Cancellables.runCatchingBestEffort {
        val res = http.send(req, HttpResponse.BodyHandlers.ofInputStream())
        val bytes = res.body().use { it.readNBytes(SIGN_IN_REPLY_BYTES + 1) }
        if (bytes.size > SIGN_IN_REPLY_BYTES) {
            CliHttpResponse(res.statusCode(), null, "the daemon's answer is larger than $SIGN_IN_REPLY_BYTES bytes")
        } else {
            CliHttpResponse(res.statusCode(), parsed(bytes.decodeToString()))
        }
    }.getOrElse { failure ->
        val sent = failure !is ConnectException && failure !is HttpConnectTimeoutException
        CliHttpResponse(0, null, SafeFailureText.render(failure), sent)
    }

    private fun parsed(text: String): JsonObject? = Cancellables.runCatchingBestEffort {
        json.parseToJsonElement(text) as? JsonObject
    }.onFailure { HandledFailures.record("cli.claude_sign_in.parse_body", it) }.getOrNull()
}
