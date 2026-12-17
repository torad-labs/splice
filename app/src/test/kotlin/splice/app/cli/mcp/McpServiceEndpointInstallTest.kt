// Nov 11, 2026: `splice mcp install temple --endpoint URL`,
// for a Temple that serves its MCP tools itself. The two halves of the command that need no daemon run here as the
// command runs them: the arguments are parsed and the registration is written. Then the launch plan's own reader says
// what every client is handed.
package splice.app.cli.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.mcp.McpServiceRegistry
import splice.client.mcp.TempleMcpEntry
import splice.core.config.StatePaths
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path

private const val ENDPOINT = "http://127.0.0.1:7740/mcp"

// why: the old Temple's address, which its stdio tools server was given as TEMPLE_URL
private const val APP = "http://127.0.0.1:7741"

class McpServiceEndpointInstallTest {
    @TempDir
    lateinit var tmp: Path

    private val nothingSet = EnvReader { null }
    private val parser = McpServiceRequestParser()
    private val home: Path get() = tmp.resolve("home")
    private val paths by lazy { StatePaths(tmp.resolve("state"), nothingSet, home) }
    private val source by lazy { TempleMcpEntry(home, nothingSet, paths) }
    private val services by lazy { McpServiceRegistry(home, nothingSet, paths) }

    @Test
    fun `an install by endpoint replaces a registered launch with the Temple's own HTTP entry, and back again`() {
        val launch = Files.writeString(tmp.resolve("launch.json"), """{"command":"bun","args":["tools-server.ts"]}""")

        install("--launch-file", launch.toString(), "--url", APP)
        val launched = json("""{"command":"bun","args":["tools-server.ts"],"env":{"TEMPLE_URL":"$APP"}}""")
        assertEquals(launched, source.server()?.entry)

        install("--endpoint", ENDPOINT)
        assertEquals(json("""{"type":"http","url":"$ENDPOINT"}"""), source.server()?.entry)

        install("--launch-file", launch.toString(), "--url", APP)
        assertEquals(launched, source.server()?.entry, "a launch keeps nothing of the endpoint it replaces")
    }

    @Test
    fun `an endpoint is refused beside a launch, beside the app's address, and when it is no http address`() {
        assertNull(asked("--endpoint", ENDPOINT, "--script", tmp.resolve("tools-server.ts").toString()))
        assertNull(asked("--endpoint", ENDPOINT, "--url", APP))
        assertNull(asked("--endpoint", "file:///etc/hosts"))
        assertNull(asked("--endpoint", "127.0.0.1:7740/mcp"))
    }

    @Test
    fun `a named service keeps its own launch and destination alongside an unchanged legacy installation`() {
        install("--endpoint", ENDPOINT)
        val legacy = Files.readString(source.registrationFile)
        val launch = Files.writeString(
            tmp.resolve("worker.json"),
            """{"command":"worker","args":["serve"],"env":{"MODE":"read"}}""",
        )
        val env = EnvReader { if (it == "TEMPLE_CODEX_HOME") tmp.resolve("legacy").toString() else null }
        val registration = McpServiceRegistration(env)
        val flags = listOf("install", "notes-api", "--launch-file", launch.toString())
        registration.persist(services, checkNotNull(parser.parse(flags).request))
        val saved = services.file("notes-api")
        val previous = Files.readString(saved)
        val entry = services.read().single { it.server.name == "notes-api" }
        assertEquals(json(Files.readString(launch)), entry.server.entry)
        assertNull(entry.codexHome)
        val endpoint = listOf("install", "notes-api", "--endpoint", "https://example.invalid/mcp")
        registration.persist(services, checkNotNull(parser.parse(endpoint).request))
        val backup = Files.newDirectoryStream(saved.parent, "notes-api.json.bak-*").use { it.single() }
        assertEquals(previous, Files.readString(backup))
        assertEquals(legacy, Files.readString(source.registrationFile))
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
        assertNull(asked("--script", Files.createFile(tmp.resolve("script")).toString()))
    }

    private fun asked(vararg flags: String): McpServiceRequestParser.Request? =
        parser.parse(listOf("install", "temple") + flags).request

    private fun install(vararg flags: String) {
        McpServiceRegistration(nothingSet).persist(services, checkNotNull(asked(*flags)) { "the install was refused" })
    }

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)
}
