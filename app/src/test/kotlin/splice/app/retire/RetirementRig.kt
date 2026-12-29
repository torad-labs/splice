package splice.app.retire

// head-catalog (gw-retire): the retire and restore routes as the daemon mounts them, over one head whose own Claude
// folder sits beside a person's home in a temp dir. A test asks the routes what `splice claude retire` and `restore`
// ask, and reads the folders afterwards.
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import splice.app.control.ControlAuth
import splice.app.head.HeadRemovalFacts
import splice.app.head.RegisteredSessions
import splice.core.util.LogSink
import splice.launch.install.WrapperBinSource
import splice.launch.install.WrapperLinks
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path

/** What a retire or restore route answered: its status, `ok`, and every line it said. */
internal data class RetirementAnswer(val status: HttpStatusCode, val ok: Boolean, val said: List<String>)

internal class RetirementRig(root: Path) {
    /** The person's home, whose `.claude` holds what a head's folder links to. */
    val home: Path = Files.createDirectories(root.resolve("home"))

    /** The head's own Claude folder. */
    val folder: Path = Files.createDirectories(home.resolve(".claude-astra"))

    private val paths = StatePaths(baseOverride = root.resolve("state"))

    /** Where retiring leaves its dated backups, one dir per head. */
    val backups: Path = paths.headBackupsDir

    private val key = MgmtKey(paths)
    private val log = LogSink {}
    private val lane = object : RetiringLane {
        override fun lane(): String? = null

        override suspend fun toGateway(): String = ""

        override suspend fun selectors(key: String): List<String> = emptyList()
    }
    private val retirement = HeadRetirement(
        RetiringHeads { listOf(RetiringHead(HEAD, COMMAND, folder, selector = null, gateway = false)) },
        paths,
        HeadRemovalFacts(paths, emptyMap(), RegisteredSessions { null }),
        WrapperLinks(WrapperBinSource { root.resolve("bin") }, log),
        lane,
        home,
    )

    val mount = RetirementMount(retirement, ControlAuth(key, log).guard())

    /** `POST /api/claude/<act>` with [body], as the CLI sends it. */
    suspend fun ask(client: HttpClient, act: String, body: String): RetirementAnswer {
        val reply = client.post("/api/claude/$act") {
            header(HttpHeaders.Authorization, "Bearer ${key.get()}")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        val answer = Json.parseToJsonElement(reply.bodyAsText()).jsonObject
        val said = answer.getValue("said").jsonArray.map { it.jsonPrimitive.content }
        return RetirementAnswer(reply.status, answer.getValue("ok").jsonPrimitive.boolean, said)
    }

    companion object {
        const val HEAD = "astra"
        const val COMMAND = "claude-astra"
    }
}
