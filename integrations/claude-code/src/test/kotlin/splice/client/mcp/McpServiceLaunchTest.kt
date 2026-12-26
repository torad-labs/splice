package splice.client.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.mcp.McpServerInput
import splice.core.mcp.McpSharing
import splice.core.util.EnvReader
import splice.storage.config.StatePaths
import splice.storage.mcp.McpUserRegistry
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path

class McpServiceLaunchTest {
    @TempDir
    lateinit var home: Path

    private val env = EnvReader { null }
    private val paths by lazy { StatePaths(home.resolve("state"), env, home) }
    private val services by lazy { McpServiceRegistry(home, env, paths) }
    private val registry by lazy { McpUserRegistry(paths) }
    private var callTimeoutMs = 1_800_000L
    private val sharing = McpSharing(
        true,
        emptySet(),
        "http://127.0.0.1:3096/mcp/",
        { "test-key" },
        callTimeout = { callTimeoutMs },
    )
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

    // Dec 21, 2026: the Claude Code Claude Desktop brings runs from claude-code/<version>/<build>/claude, whose own name
    // is no version, so its sessions kept a copy of every plugin's servers.
    @Test
    fun `the hub stands in for a plugin's servers in the Claude Code Claude Desktop brings, by its folder's version`() {
        val folder = Files.createDirectories(home.resolve("repo")).toRealPath()
        val config = Files.createDirectories(home.resolve(".claude/plugins")).parent
        val plugin = Files.createDirectories(home.resolve("plugin"))
        Files.writeString(plugin.resolve(".mcp.json"), """{"mcpServers":{"notes":{"command":"notes-mcp"}}}""")
        val installs = """{"plugins":{"p@m":[{"scope":"user","installPath":"$plugin"}]}}"""
        Files.writeString(config.resolve("plugins/installed_plugins.json"), installs)
        Files.writeString(config.resolve("settings.json"), """{"enabledPlugins":{"p@m":true}}""")
        val build = Files.createDirectories(home.resolve("claude-code/2.1.354/0c55b4b22dc7"))
        val claude = Files.writeString(build.resolve("claude"), "")
        Files.writeString(Files.createDirectories(paths.stateDir.resolve("mcp-hub")).resolve("front.json"), "{}")
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { front ->
            val planner = McpLaunchPlanner(home, home.resolve("none.json"), registry = registry, services = services)
            val at = McpHubFront(front.localPort, paths.stateDir.resolve("mcp-hub"))
            val pid = ProcessHandle.current().pid().toString()
            val hub = { proven: String ->
                McpHubLaunch(planner, sharing, { "test-key" }, at, {}, PluginFlagGate(proven), overlay)
                    .args(HubLaunchFor(config, folder, pid, claude, "")).args
            }
            val file = paths.stateDir.resolve("mcp-hub/launch-$pid.json").toString()
            assertEquals(listOf("--mcp-config", file, "--plugin-dir-no-mcp", plugin.toString()), hub("2.1.354"))
            val notes = { entries(listOf(file)).getValue("plugin_p_notes").jsonObject }
            val address = notes().getValue("url").jsonPrimitive
            assertEquals("http://127.0.0.1:${front.localPort}/mcp/plugin_p_notes", address.content)
            assertEquals("1800000", notes().getValue("timeout").jsonPrimitive.content)
            callTimeoutMs = 3_600_000L
            val _ = hub("2.1.354")
            assertEquals("3600000", notes().getValue("timeout").jsonPrimitive.content, "the next launch waits longer")
            assertEquals(emptyList<String>(), hub("2.1.353"), "a version the flag was never checked on")
        }
    }

    @Test
    fun `a trusted folder loads its own service records, run in the folder and shared, and an untrusted one none`() {
        val config = Files.createDirectories(home.resolve(".claude"))
        val trusted = Files.createDirectories(home.resolve("trusted")).toRealPath()
        val untrusted = Files.createDirectories(home.resolve("untrusted")).toRealPath()
        for (folder in listOf(trusted, untrusted)) {
            val records = Files.createDirectories(folder.resolve(".splice/mcp-services"))
            val record = """{"server":{"command":"notes-server","args":["serve"]}}"""
            Files.writeString(records.resolve("notes.json"), record)
        }
        Files.writeString(home.resolve(".claude.json"), """{"projects":{"$trusted":{"hasTrustDialogAccepted":true}}}""")
        val planner = McpLaunchPlanner(home, home.resolve("managed.json"), registry = registry, services = services)

        val notes = planner.plan(config, trusted).servers.single { it.name == "notes" }
        assertEquals(trusted.toString(), notes.entry.getValue("cwd").jsonPrimitive.content)
        val shared = sharing.plan(listOf(McpServerInput(notes.name, notes.entry, notes.provenance)))
        assertEquals(setOf("notes"), shared.hosted.keys)
        assertFalse(planner.plan(config, untrusted).servers.any { it.name == "notes" })
    }

    @Test
    fun `only a registered record is a service`() {
        val declared = """{"command":"declared","cwd":"$home"}"""
        Files.writeString(home.resolve(".claude.json"), """{"mcpServers":{"notes":$declared}}""")
        val source = McpServiceRegistry(home, env, paths)
        assertTrue(source.inputs().isEmpty())
        val saved = """{"command":"saved","cwd":"$home"}"""
        Files.createDirectories(source.file("notes").parent)
        Files.writeString(source.file("notes"), """{"server":$saved}""")
        assertTrue(source.inputs().isEmpty(), "a record without registered provenance is not a service")
        Files.writeString(source.file("notes"), registered(saved))
        assertEquals(Json.parseToJsonElement(saved), source.inputs().single().entry)
        assertEquals(setOf("notes"), sharing.plan(source.inputs()).hosted.keys)
    }

    private fun registered(server: String): String = """{"server":$server,"provenance":"registered_service"}"""

    private fun entries(args: List<String>): JsonObject =
        Json.parseToJsonElement(Files.readString(Path.of(args.last()))).jsonObject.getValue("mcpServers").jsonObject
}
