package splice.client.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.StatePaths
import splice.core.mcp.McpUserRegistry
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path

class McpServiceLaunchTest {
    @TempDir
    lateinit var home: Path

    private val env = EnvReader { null }
    private val paths by lazy { StatePaths(home.resolve("state"), env, home) }
    private val services by lazy { McpServiceRegistry(home, env, paths) }
    private val registry by lazy { McpUserRegistry(paths) }
    private val sharing = McpSharing(true, emptySet(), "http://127.0.0.1:3096/mcp/", { "test-key" })
    private val overlay by lazy {
        HostedMcpOverlay(home, sharing, paths.stateDir, {}, registry = registry, services = services)
    }

    @Test
    fun `installed stdio and HTTP reach isolated and wrapped launches without adopting unrelated files`() {
        val remote = """{"type":"http","url":"https://example.invalid/mcp"}"""
        val launch = """{"command":"worker","cwd":"$home"}"""
        val dir = Files.createDirectories(services.file("docs").parent)
        Files.writeString(services.file("docs"), registered(remote))
        Files.writeString(services.file("worker"), registered(launch))
        Files.writeString(dir.resolve("stale.json.bak-123"), registered(launch))
        Files.writeString(dir.resolve("not signed.json"), registered(launch))
        Files.writeString(dir.resolve("unregistered.json"), """{"server":$launch}""")
        Files.writeString(services.file("broken"), "{")
        Files.writeString(home.resolve(".claude.json"), """{"mcpServers":{"docs":$launch,"other":$remote}}""")

        val isolated = entries(overlay.managedArgs("isolated"))
        assertEquals(setOf("docs", "worker"), isolated.keys)
        assertEquals(Json.parseToJsonElement(remote), isolated["docs"])
        val worker = isolated.getValue("worker").jsonObject
        assertEquals("http://127.0.0.1:3096/mcp/worker", worker.getValue("url").jsonPrimitive.content)
        val headers = worker.getValue("headers").jsonObject
        assertEquals("Bearer test-key", headers.getValue("Authorization").jsonPrimitive.content)
        assertEquals("isolated", headers.getValue("X-Splice-Head").jsonPrimitive.content)
        assertEquals(isolated, entries(overlay.args("isolated")))
    }

    @Test
    fun `hub fallback honors disabled services and local overrides without sharing the local cwd`() {
        val folder = Files.createDirectories(home.resolve("repo")).toRealPath()
        Files.createDirectories(folder.resolve(".git"))
        val config = Files.createDirectories(home.resolve(".claude"))
        val service = """{"command":"worker","cwd":"$home"}"""
        Files.createDirectories(services.file("worker").parent)
        Files.writeString(services.file("worker"), registered(service))
        Files.writeString(services.file("docs"), registered(service))
        val local = """{"command":"local","cwd":"$folder"}"""
        val project = """{"disabledMcpServers":["docs"],"mcpServers":{"worker":$local}}"""
        Files.writeString(
            home.resolve(".claude.json"),
            """{"mcpServers":{"docs":{"command":"old"}},"projects":{"$folder":$project}}""",
        )
        val hub = McpHubLaunch(
            McpLaunchPlanner(home, home.resolve("managed.json"), registry = registry, services = services),
            sharing,
            { "test-key" },
            McpHubFront(0, paths.stateDir),
            {},
            PluginFlagGate("unused"),
            overlay,
        )
        val args = hub.args(HubLaunchFor(config, folder, null, null, "wrapped")).args
        val selected = entries(args)
        assertFalse("docs" in selected)
        assertEquals(Json.parseToJsonElement(local), selected["worker"])
    }

    @Test
    fun `legacy declarations still beat the environment and do not grant registered cwd authority`() {
        val tool = Files.createFile(home.resolve("tools-server.ts"))
        val legacy = EnvReader { if (it == "TEMPLE_TOOLS_SERVER") tool.toString() else null }
        val declared = """{"command":"declared","cwd":"$home"}"""
        Files.writeString(home.resolve(".claude.json"), """{"mcpServers":{"temple":$declared}}""")
        val source = McpServiceRegistry(home, legacy, paths)
        assertEquals(Json.parseToJsonElement(declared), source.inputs().single().entry)
        val saved = """{"command":"saved","cwd":"$home"}"""
        Files.createDirectories(source.file("temple").parent)
        Files.writeString(source.file("temple"), """{"server":$saved}""")
        assertEquals(Json.parseToJsonElement(saved), source.inputs().single().entry)
        assertEquals(emptySet<String>(), sharing.plan(source.inputs()).hosted.keys)
        Files.writeString(source.file("temple"), registered(saved))
        assertEquals(setOf("temple"), sharing.plan(source.inputs()).hosted.keys)
    }

    private fun registered(server: String): String = """{"server":$server,"provenance":"registered_service"}"""

    private fun entries(args: List<String>): JsonObject =
        Json.parseToJsonElement(Files.readString(Path.of(args.last()))).jsonObject.getValue("mcpServers").jsonObject
}
