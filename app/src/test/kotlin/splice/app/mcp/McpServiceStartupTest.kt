package splice.app.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.mcp.McpServiceRegistry
import splice.control.mcp.FakeMcpServer
import splice.control.mcp.McpHost
import splice.core.mcp.DirectoryProbe
import splice.core.mcp.McpHarness
import splice.core.mcp.McpSharing
import splice.core.util.EnvReader
import splice.core.wire.HttpStatus
import splice.mcp.harness.CodexRpcSyncResult
import splice.mcp.harness.McpGlobalRead
import splice.mcp.harness.McpHarnessSyncSeams
import splice.mcp.harness.McpServiceStartup
import splice.storage.config.StatePaths
import splice.storage.mcp.McpUserRegistry
import splice.upstream.Waiter
import java.nio.file.Files
import java.nio.file.Path

class McpServiceStartupTest {
    @TempDir
    lateinit var home: Path

    private val env = EnvReader { if (it == "SPLICE_CONFIG") home.resolve("splice.toml").toString() else null }
    private val paths by lazy { StatePaths(home.resolve("state"), env, home) }
    private val services by lazy { McpServiceRegistry(home, env, paths) }
    private val registry by lazy { McpUserRegistry(paths) }
    private val global by lazy { McpGlobalRead(home, {}, services, registry) }
    private val sharing = McpSharing(
        true,
        emptySet(),
        "http://127.0.0.1:3096/mcp/",
        { "access" },
        DirectoryProbe { false },
    )
    private val endpoint = buildJsonObject {
        put("type", "http")
        put("url", "https://example.invalid/mcp")
    }

    @Test
    fun `refresh starts only eligible services and installs native entries by name and home`() = runBlocking {
        val clients = mutableMapOf<Path, Map<String, JsonObject>>()
        val startup = McpServiceStartup(paths, {}) { target, entries ->
            clients[target] = entries
            CodexRpcSyncResult(ok = true)
        }
        val host = McpHost(sharing, global, log = {})
        try {
            val empty = startup.refresh(host, home, null)
            assertEquals("""{"ok":true,"registered":false}""", empty.body)
            val first = home.resolve("first")
            val second = home.resolve("second")
            install("worker", JsonObject(FakeMcpServer.entry() + ("cwd" to JsonPrimitive(home.toString()))), first)
            install("docs", endpoint, first)
            install("catalog", endpoint, second)
            val reply = startup.refresh(host, home, null)
            assertEquals(HttpStatus.OK, reply.status, reply.body)
            assertEquals("""{"ok":true,"registered":true}""", reply.body)
            val servers = Json.parseToJsonElement(host.statusJson()).jsonObject.getValue("servers").jsonObject
            assertEquals(JsonPrimitive(true), servers.getValue("worker").jsonObject["hosted"])
            assertEquals(JsonPrimitive(false), servers.getValue("docs").jsonObject["eligible"])
            val direct = JsonObject(endpoint - "type")
            assertEquals(mapOf("catalog" to direct), clients[second])
            assertEquals(direct, clients.getValue(first)["docs"])
            val worker = clients.getValue(first).getValue("worker")
            assertEquals(JsonPrimitive("http://127.0.0.1:3096/mcp/worker"), worker["url"])
            val headers = worker.getValue("http_headers").jsonObject
            assertEquals(JsonPrimitive("Bearer access"), headers["Authorization"])
        } finally {
            host.stop()
        }
    }

    @Test
    fun `a failed native home does not hide the failure or prevent the other home from refreshing`() = runBlocking {
        val unavailable = home.resolve("unavailable")
        val active = home.resolve("active")
        install("a", endpoint, unavailable)
        install("b", endpoint, active)
        var installed = emptyMap<String, JsonObject>()
        val startup = McpServiceStartup(paths, {}) { target, entries ->
            if (target == active) {
                installed = entries
                CodexRpcSyncResult(ok = true)
            } else {
                CodexRpcSyncResult(ok = false, error = "unavailable")
            }
        }
        val host = McpHost(sharing, global, log = {})
        try {
            val reply = startup.refresh(host, home, null)
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, reply.status)
            assertEquals("""{"ok":false,"registered":true,"error":"unavailable"}""", reply.body)
            assertEquals(setOf("b"), installed.keys)
        } finally {
            host.stop()
        }
    }

    @Test
    fun `connected harness notices a service added after boot and does not prune on corrupt state`() = runBlocking {
        registry.rememberHarnesses(setOf(McpHarness.AGY))
        val config = home.resolve(".gemini/config/mcp_config.json")
        Files.createDirectories(config.parent)
        val seams = McpHarnessSyncSeams(bearerOverride = { "access" }, controlPortOverride = 3096)
        val watcher = McpHarnessAutoSync(home, paths, env, {}, seams, timing = McpAutoSyncTiming(waiter = Waiter {}))
        watcher.syncOnStartup()
        install("docs", endpoint, home.resolve("native"))
        assertTrue(watcher.checkForChanges())
        val synced = Files.readString(config)
        assertTrue("/mcp/compact/docs" in synced)
        Files.writeString(services.file("docs"), "{")
        assertFalse(watcher.checkForChanges())
        assertEquals(synced, Files.readString(config))
        Files.move(services.file("docs"), home.resolve("removed.json"))
        assertTrue(watcher.checkForChanges())
        assertFalse("/mcp/compact/docs" in Files.readString(config))
    }

    private fun install(name: String, server: JsonObject, target: Path) {
        val file = services.file(name)
        Files.createDirectories(file.parent)
        val record = buildJsonObject {
            put("provenance", "registered_service")
            put("server", server)
            put("codex_home", target.toString())
        }
        Files.writeString(file, record.toString())
    }
}
