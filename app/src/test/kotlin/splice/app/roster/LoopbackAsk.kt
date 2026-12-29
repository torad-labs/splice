// One request to a daemon port on loopback, as a Claude Code session sends it.
package splice.app.roster

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Posts [body] as JSON to [path] on [port] with the bearer [key], or gets [path] when there is no body. */
internal fun HttpClient.ask(key: String, port: Int, path: String, body: String? = null): HttpResponse<String> {
    val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
        .timeout(Duration.ofSeconds(15))
        .header("Authorization", "Bearer $key")
        .header("x-claude-code-session-id", "synthetic-session")
    if (body != null) {
        builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
    }
    return send(builder.build(), HttpResponse.BodyHandlers.ofString())
}
