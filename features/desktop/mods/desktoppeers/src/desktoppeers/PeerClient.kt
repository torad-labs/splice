package desktoppeers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.LocalDaemon
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peerhost.PeerRegistrationBody
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

internal class MailFailure(reason: String, cause: IOException? = null) : IOException(reason, cause)

internal fun interface MailRoute {
    fun call(project: Project, path: String, body: JsonObject?): JsonObject
}

/** Only the registration and directory endpoints accept the management key. Never delegate identity to tool input. */
internal class PeerClient : MailRoute {
    private data class Binding(val project: Project, val file: Path)

    private val daemon =
        LocalDaemon(EnvReader(System::getenv), TerminalOutput { throw MailFailure("Invalid daemon settings") })
    private val base by lazy { daemon.url("/api/peers") }
    private val http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
        .connectTimeout(Duration.ofSeconds(1)).build()
    private val owners = PeerOwnerProcesses()
    private val bindings = ConcurrentHashMap<String, Binding>()

    override fun call(project: Project, path: String, body: JsonObject?): JsonObject {
        if (!owners.live(project.owner)) throw MailFailure("Project process ended")
        if (project.name !in bindings.keys) bindings.entries.removeIf { !owners.live(it.value.project.owner) }
        val binding = bindings.compute(project.name) { _, old ->
            if (old?.project == project && Files.isRegularFile(old.file)) old else register(project)
        } ?: throw MailFailure("Registration unavailable")
        if (path.isEmpty() && body == null) return request("", management(), null)
        require(path.startsWith("/self/"))
        return request(path, Files.readString(binding.file).trim(), body)
    }

    private fun management(): String = daemon.key() ?: throw MailFailure("Local management key unavailable")

    private fun register(project: Project): Binding {
        val options = mapOf("--cwd" to project.cwd.toString(), "--display-name" to project.label)
        val body = PeerRegistrationBody().buildOwned(project.name, options, project.owner)
        val result = request("", management(), body)
        if (Fields.text(result, "name") != project.name) throw MailFailure("Unexpected registration identity")
        return binding(project, result)
    }

    private fun binding(project: Project, result: JsonObject): Binding {
        val file = Path.of(Fields.text(result, "keyFile") ?: throw MailFailure("Missing peer key"))
        val expected = file.parent.fileName.toString() == project.name && file.fileName.toString() == "peer.key"
        if (!expected ||
            file.toRealPath() != file
        ) {
            throw MailFailure("Unexpected peer key location")
        }
        return Binding(project, file)
    }

    private fun diagnostic(path: String, reply: HttpResponse<String>): String {
        val status = reply.statusCode()
        val action = when {
            path.isEmpty() -> "Check the local daemon and peer registration with splice doctor."
            path == "/self/send" -> "Check status with the same ID before retrying."
            path.startsWith("/self/sent/") -> "Use the original send ID. No receipt does not prove non-delivery."
            else -> "Read inbox again before acknowledging."
        }
        // Only peer-facing errors may reach the model. Registration diagnostics can include private paths.
        val reason = if (path.isEmpty()) null else peerReason(reply.body())
        return "Peer service HTTP $status: " + listOfNotNull(reason, action).joinToString(" ")
    }

    private fun peerReason(body: String): String? {
        val row = splice.core.util.JsonScalars.objectOrNull(Json, body) ?: return null
        return Fields.text(row, "error")
    }

    private fun request(path: String, key: String, body: JsonObject?): JsonObject {
        val builder = HttpRequest.newBuilder(URI.create(base + path))
            .timeout(Duration.ofSeconds(REQUEST_SECONDS)).header("Authorization", "Bearer $key")
        if (body != null) {
            builder.header(
                "Content-Type",
                "application/json",
            ).POST(HttpRequest.BodyPublishers.ofString(body.toString()))
        }
        val reply = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        val accepted = java.net.HttpURLConnection.HTTP_OK until java.net.HttpURLConnection.HTTP_MULT_CHOICE
        if (reply.statusCode() !in accepted) throw MailFailure(diagnostic(path, reply))
        return Json.parseToJsonElement(reply.body()).jsonObject
    }
}

// why: leave a second within the five-second request hook budget.
private const val REQUEST_SECONDS = 4L
