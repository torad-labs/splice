// `splice mcp install NAME --endpoint URL` registers a service that serves its MCP tools itself. The two halves of
// the command that need no daemon run here as the command runs them: the arguments are parsed and the registration
// is written. Then the launch plan's own reader says what every client is handed.
package splice.setup.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.mcp.McpServiceRegistry
import splice.core.util.EnvReader
import splice.mcp.testing.McpServiceFixture
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path

private const val ENDPOINT = "http://127.0.0.1:7740/mcp"
private const val APP = "http://127.0.0.1:7741"

class McpServiceEndpointInstallTest {
    @TempDir
    lateinit var tmp: Path

    private val nothingSet = EnvReader { null }
    private val parser = McpServiceRequestParser()
    private val home: Path get() = tmp.resolve("home")
    private val paths by lazy { StatePaths(tmp.resolve("state"), nothingSet, home) }
    private val services by lazy { McpServiceRegistry(home, nothingSet, paths) }

    @Test
    fun `an install by endpoint replaces a registered launch with its own HTTP entry, and back again`() {
        val launch = Files.writeString(tmp.resolve("launch.json"), """{"command":"bun","args":["server.ts"]}""")

        install("--launch-file", launch.toString())
        val launched = json("""{"command":"bun","args":["server.ts"],"env":{}}""")
        assertEquals(launched, services.inputs().single().entry)

        install("--endpoint", ENDPOINT)
        assertEquals(json("""{"type":"http","url":"$ENDPOINT"}"""), services.inputs().single().entry)

        install("--launch-file", launch.toString())
        assertEquals(launched, services.inputs().single().entry, "a launch keeps nothing of the endpoint it replaces")
    }

    @Test
    fun `an endpoint is refused beside a launch, beside a legacy flag, and when it is no http address`() {
        assertNull(asked("--endpoint", ENDPOINT, "--script", tmp.resolve("server.ts").toString()))
        assertNull(asked("--endpoint", ENDPOINT, "--url", APP))
        assertNull(asked("--endpoint", "file:///etc/hosts"))
        assertNull(asked("--endpoint", "127.0.0.1:7740/mcp"))
        assertEquals("notes", asked("--endpoint", "HTTPS://example.invalid/mcp")?.name, "a scheme has no case")
    }

    @Test
    fun `blank Codex homes never register the working directory and only an existing default gets MCP`() {
        val blank = EnvReader { " " }
        val clients = McpServiceFixture(home)
        McpServiceRegistration(blank).persist(services, checkNotNull(asked("--endpoint", ENDPOINT)))
        assertNull(services.registration("notes")["codex_home"])
        assertNull(clients.nativeHome(null))
        val default = Files.createDirectories(home.resolve(".codex"))
        assertEquals(default, clients.nativeHome(null))
        assertNull(asked("--endpoint", ENDPOINT, "--codex-home", " "))
    }

    @Test
    fun `explicit then registered then general Codex home wins on reinstall`() {
        val general = tmp.resolve("general")
        val explicit = tmp.resolve("explicit")
        val env = EnvReader { key -> general.toString().takeIf { key == "CODEX_HOME" } }
        val request = checkNotNull(asked("--endpoint", ENDPOINT))
        McpServiceRegistration(env).persist(services, request)
        assertEquals(general.toString(), services.registration("notes")["codex_home"]?.jsonPrimitive?.content)
        install("--endpoint", ENDPOINT, "--codex-home", explicit.toString())
        McpServiceRegistration(env).persist(services, request)
        assertEquals(explicit.toString(), services.registration("notes")["codex_home"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a named service keeps its own launch and destination alongside an unchanged service registration`() {
        install("--endpoint", ENDPOINT)
        val first = Files.readString(services.file("notes"))
        val launch = Files.writeString(
            tmp.resolve("worker.json"),
            """{"command":"worker","args":["serve"],"env":{"MODE":"read"}}""",
        )
        val env = EnvReader { if (it == "CODEX_HOME") tmp.resolve("codex-home").toString() else null }
        val registration = McpServiceRegistration(env)
        val flags = listOf("install", "notes-api", "--launch-file", launch.toString())
        registration.persist(services, checkNotNull(parser.parse(flags).request))
        val saved = services.file("notes-api")
        val previous = Files.readString(saved)
        val entry = services.read().single { it.server.name == "notes-api" }
        assertEquals(json(Files.readString(launch)), entry.server.entry)
        assertEquals(tmp.resolve("codex-home").toString(), entry.codexHome)
        val endpoint = listOf("install", "notes-api", "--endpoint", "https://example.invalid/mcp")
        registration.persist(services, checkNotNull(parser.parse(endpoint).request))
        val backup = Files.newDirectoryStream(saved.parent, "notes-api.json.bak-*").use { it.single() }
        assertEquals(previous, Files.readString(backup))
        assertEquals(first, Files.readString(services.file("notes")))
        assertTrue("worker" !in Files.readString(saved))
    }

    @Test
    fun `install refuses names that cannot be a single path segment and mixed transport flags`() {
        listOf("", "..", "../other", "/other", "a/b", "a?b", "a#b", "--script", "a.json.bak").forEach {
            assertNull(parser.parse(listOf("install", it, "--endpoint", ENDPOINT)).request)
        }
        val endpoint = listOf("install", "notes", "--endpoint", ENDPOINT)
        assertNull(parser.parse(endpoint + listOf("--endpoint", ENDPOINT)).request)
        assertNull(parser.parse(endpoint + listOf("--url", APP)).request)
        val script = Files.createFile(tmp.resolve("script")).toString()
        assertEquals("notes", parser.parse(listOf("install", "notes", "--script", script)).request?.name)
        assertNull(parser.parse(listOf("install", "notes", "--launch-file", script, "--url", APP)).request)
    }

    private fun asked(vararg flags: String): McpServiceRequestParser.Request? =
        parser.parse(listOf("install", "notes") + flags).request

    private fun install(vararg flags: String) {
        val request = checkNotNull(asked(*flags)) { "the install was refused" }
        McpServiceRegistration(nothingSet).persist(services, request)
    }

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)
}
