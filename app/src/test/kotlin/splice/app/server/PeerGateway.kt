// A gateway for the peer tests: a real daemon with a keyed listener, the keys it issues, and a request to its listener
// as another machine makes one.
package splice.app.server

import kotlinx.coroutines.runBlocking
import splice.app.desktop.Format
import splice.app.desktop.FormatProvider
import splice.core.testing.TestPorts
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path

/** The gateway's daemon, started under [tmp] with [home] as its machine's home. */
internal class PeerGateway(tmp: Path, home: Path = Files.createDirectories(tmp.resolve("home"))) : AutoCloseable {
    private val control = TestPorts.reserve()

    /** The port its keyed listener answers on. */
    val port: Int = TestPorts.reserve()
    private val http = HttpClient.newHttpClient()
    private val alpha = FormatProvider(Format.MESSAGES, "alpha-1", "alpha-ok")
    private val daemon = ServerModeDaemon(tmp, toml(tmp), control, port, home = home)

    init {
        runBlocking { daemon.start() }
    }

    /** A device key for the owner's machine [name], as `splice server key create --device` prints it. */
    fun device(name: String): String = daemon.command("key", "create", "--person", PEER_OWNER, "--device", name)

    /** A teammate's key. */
    fun member(): String = daemon.command("key", "create", "--person", PEER_MEMBER)

    fun revoke(key: String) {
        daemon.command("key", "revoke", key.substringBeforeLast('_'))
    }

    /** [method] on [path] of the keyed listener with [body], presenting [key]. */
    fun ask(method: String, path: String, body: String?, key: String?): HttpResponse<String> {
        val publisher = body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).method(method, publisher)
            .header("Content-Type", "application/json")
        key?.let { request.header("Authorization", "Bearer $it") }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    override fun close() {
        try {
            runBlocking { daemon.stop() }
        } finally {
            alpha.stop()
            http.close()
        }
    }

    private fun toml(tmp: Path): String {
        val key = tmp.resolve("alpha.json").also { Files.writeString(it, """{"api_key":"alpha-secret-key"}""") }
        return """
            [daemon]
            control_port = $control

            [server]
            listen = "127.0.0.1:$port"
            commands = ["alpha"]
            admins = ["$PEER_OWNER"]
            key_prefix = "team_"

            [providers.alpha]
            dialect = "anthropic-passthrough"
            base_url = "${alpha.baseUrl}"
            auth = { kind = "api-key", file = "$key" }
            [[providers.alpha.models]]
            id = "alpha-1"
            context_window = 200000
        """.trimIndent() + "\n"
    }
}

private const val PEER_OWNER = "ola@example.com"
private const val PEER_MEMBER = "kim@example.com"
