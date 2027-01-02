// What the server-mode daemon tests share: a daemon over one splice.toml, its `splice server` verbs, and the requests its
// callers make of it.
package splice.app.server

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import splice.app.Daemon
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.head.awaitListening
import splice.server.command.ServerCommand
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

private const val CHECK_AGAIN_MS = 50L

/** A daemon over [toml], kept as [dir]'s splice.toml beside its state folder. [ports] are the ones [toml] names, which
 *  [start] waits for. With a [home], the daemon reads that folder as its person's home and nothing else of the
 *  environment, so the Claude Code sessions it sees are the ones registered there. */
internal class ServerModeDaemon(
    private val dir: Path,
    toml: String,
    private vararg val ports: Int,
    log: LogSink = LogSink { },
    home: Path? = null,
) {
    private val config = Files.writeString(dir.resolve("splice.toml"), toml)
    private val stateDir = dir.resolve("state")
    val paths = if (home == null) {
        StatePaths(baseOverride = stateDir)
    } else {
        StatePaths(baseOverride = stateDir, envReader = EnvReader { name -> "$home".takeIf { name == "HOME" } })
    }
    private val daemon = Daemon(TopologyLoader.parse(toml), statePaths = paths, log = log, topologyPath = config)

    suspend fun start() {
        daemon.start()
        awaitListening(*ports)
    }

    suspend fun stop() = daemon.stop()

    /** Runs one `splice server` verb on this daemon's state: its first line, which for `key create` is the key. */
    fun command(vararg args: String): String {
        val ran = attempt(*args)
        assertEquals(0, ran.exit, ran.said)
        return ran.said.lines().first()
    }

    /** Runs one `splice server` verb that may be refused: how it exited and everything it printed, on either stream. */
    fun attempt(vararg args: String): VerbRun {
        val env = mapOf("SPLICE_CONFIG" to "$config", "SPLICE_STATE_DIR" to "$stateDir", "HOME" to "$dir")
        val printed = StringBuilder()
        val says = TerminalOutput { printed.appendLine(it) }
        val exit = ServerCommand(says, says, EnvReader { env[it] }).run(args.toList())
        return VerbRun(exit, printed.toString())
    }
}

/** How one `splice server` verb went. */
internal data class VerbRun(val exit: Int, val said: String)

/** The requests a test makes of a server-mode daemon on this machine. */
internal object ServerModeHttp {
    /** A request to [path] on [port] with [bearer]'s key, due within ten seconds. */
    fun request(port: Int, path: String, bearer: String): HttpRequest.Builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer $bearer")

    /** The models list [request] answers with, once the catalog the daemon publishes holds a model. */
    suspend fun awaitModels(http: HttpClient, request: HttpRequest): JsonObject = withTimeout(10_000) {
        var listed = models(http, request)
        while (listed == null) {
            delay(CHECK_AGAIN_MS)
            listed = models(http, request)
        }
        listed
    }

    private fun models(http: HttpClient, request: HttpRequest): JsonObject? {
        val answer = http.send(request, HttpResponse.BodyHandlers.ofString())
        return answer.body().takeIf { answer.statusCode() == 200 }
            ?.let { Json.parseToJsonElement(it).jsonObject }
            ?.takeIf { it.getValue("data").jsonArray.isNotEmpty() }
    }
}
