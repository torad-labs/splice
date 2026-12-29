package splice.app.control.api.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.app.control.ControlAuth
import splice.app.control.McpLaunchFolders
import splice.app.control.McpServerClasses
import splice.app.control.mount.McpMount
import splice.client.mcp.McpAccessKey
import splice.control.mcp.McpHost
import splice.core.mcp.DirectoryProbe
import splice.core.mcp.McpSharing
import splice.core.util.EnvReader
import splice.mcp.harness.CodexRpcSync
import splice.mcp.harness.CodexRpcSyncResult
import splice.mcp.harness.McpFrontCheck
import splice.mcp.harness.McpHarnessSyncSeams
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.mcp.McpUserRegistry
import java.nio.file.Files
import java.nio.file.Path

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpHarnessRoutesTest {
    private val client = HttpClient(CIO) { expectSuccess = false }
    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var server: EmbeddedServer<NettyApplicationEngine, *>
    private lateinit var baseUrl: String
    private lateinit var mgmtKey: String
    private lateinit var scopedMcpKey: String
    private lateinit var homeDir: Path
    private lateinit var statePaths: StatePaths

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        homeDir = tmp.resolve("home")
        val stateDir = tmp.resolve("state")
        statePaths = StatePaths(baseOverride = stateDir, homeDir = homeDir)
        seedFixtures(homeDir)

        val keyStore = MgmtKey(statePaths)
        mgmtKey = keyStore.get()
        val accessKey = McpAccessKey(
            stateDir = stateDir,
            managementFile = statePaths.mgmtKeyFile,
            source = keyStore::get,
        )
        scopedMcpKey = accessKey()
        val guard = ControlAuth(keyStore, log = {}).guard()
        val sharing = McpSharing(true, emptySet(), "http://127.0.0.1:0/mcp/", accessKey, DirectoryProbe { false })
        val host = McpHost(sharing, { JsonObject(emptyMap()) }, log = {})
        val env = EnvReader { key -> if (key == "SPLICE_STATE_DIR") stateDir.toString() else null }
        val seams = McpHarnessSyncSeams(
            osName = "Linux",
            frontLive = McpFrontCheck { _, _ -> false },
            codexRpc = CodexRpcSync { _, _ -> CodexRpcSyncResult.Offline },
            bearerOverride = { "SECRET-MCP-BEARER" },
        )
        val harnessRoutes = McpHarnessRoutes(statePaths, home = homeDir, env = env, seams = seams)
        val mount = McpMount(
            host,
            guard,
            McpLaunchFolders(null, McpServerClasses { sharing.plan(it) }, statePaths = statePaths),
            harnessesOverride = harnessRoutes,
        )
        server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            routing { mount.register(this) }
        }.start(wait = false)
        val boundPort = runBlocking { server.engine.resolvedConnectors().first().port }
        baseUrl = "http://127.0.0.1:$boundPort"
    }

    @BeforeEach
    fun resetFixtures() {
        Files.deleteIfExists(McpUserRegistry(statePaths).file)
        seedFixtures(homeDir)
    }

    @AfterAll
    fun tearDown() {
        server.stop(100, 500)
        client.close()
    }

    @Test
    fun `harness routes require management auth, validate inputs, and redact secrets`() = runBlocking {
        assertEquals(HttpStatusCode.Unauthorized, client.get("$baseUrl/api/mcp/harnesses").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("$baseUrl/api/mcp/harnesses/import").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("$baseUrl/api/mcp/harnesses/sync").status)
        val mcpScoped = client.get("$baseUrl/api/mcp/harnesses") {
            header("Authorization", "Bearer $scopedMcpKey")
        }
        assertEquals(HttpStatusCode.Unauthorized, mcpScoped.status)

        val initial = client.get("$baseUrl/api/mcp/harnesses") {
            header("Authorization", "Bearer $mgmtKey")
        }
        assertEquals(HttpStatusCode.OK, initial.status)
        assertEquals("no-store", initial.headers[HttpHeaders.CacheControl])
        val initialText = initial.bodyAsText()
        assertNoSecrets(initialText)
        val availNames = json.parseToJsonElement(initialText).jsonObject
            .getValue("available").jsonArray
            .map { it.jsonObject.getValue("name").jsonPrimitive.content }
        assertTrue("codex-only" in availNames)
        assertTrue("ide-only" in availNames)

        assertEquals(HttpStatusCode.BadRequest, postAuthed("/api/mcp/harnesses/import", "{not-json").status)
        val manualRes = postAuthed("/api/mcp/harnesses/import", """{"sources":["manual"]}""")
        assertEquals(HttpStatusCode.BadRequest, manualRes.status)
        val bogusRes = postAuthed("/api/mcp/harnesses/sync", """{"harnesses":["bogus"]}""")
        assertEquals(HttpStatusCode.BadRequest, bogusRes.status)
    }

    @Test
    fun `unfiltered import skips already-active servers and sync writes agy and codex`() = runBlocking {
        val imported = postAuthed("/api/mcp/harnesses/import", "{}")
        assertEquals(HttpStatusCode.OK, imported.status)
        assertEquals("no-store", imported.headers[HttpHeaders.CacheControl])
        val importText = imported.bodyAsText()
        assertNoSecrets(importText)
        val importJson = json.parseToJsonElement(importText).jsonObject
        val importedNames = importJson.getValue("names").jsonArray.map { it.jsonPrimitive.content }.toSet()
        assertEquals(setOf("codex-only", "ide-only"), importedNames)

        val synced = postAuthed("/api/mcp/harnesses/sync", """{"harnesses":["agy","codex"]}""")
        assertEquals(HttpStatusCode.OK, synced.status)
        val syncText = synced.bodyAsText()
        assertNoSecrets(syncText)
        assertEquals("true", json.parseToJsonElement(syncText).jsonObject.getValue("ok").jsonPrimitive.content)

        val agyConfig = Files.readString(homeDir.resolve(".gemini").resolve("config").resolve("mcp_config.json"))
        assertTrue("codex-only" in agyConfig)
        assertTrue("dev-notes" in agyConfig)
        val codexConfig = Files.readString(homeDir.resolve(".codex").resolve("config.toml"))
        assertTrue("[mcp_servers.dev-notes]" in codexConfig, "codex gained the shared server: $codexConfig")
        assertTrue("model = \"o3\"" in codexConfig, "and keeps the person's own model: $codexConfig")
    }

    @Test
    fun `a list of blank names imports nothing, and a named server imports alone`() = runBlocking {
        val blank = postAuthed("/api/mcp/harnesses/import", """{"servers":[" ",""]}""")
        assertEquals(HttpStatusCode.BadRequest, blank.status, blank.bodyAsText())
        assertFalse(Files.exists(McpUserRegistry(statePaths).file), "nothing was imported")

        val named = postAuthed("/api/mcp/harnesses/import", """{"servers":[" codex-only "]}""")
        assertEquals(HttpStatusCode.OK, named.status)
        val names = json.parseToJsonElement(named.bodyAsText()).jsonObject.getValue("names").jsonArray
        assertEquals(listOf("codex-only"), names.map { it.jsonPrimitive.content })
    }

    @Test
    fun `a sync names the server an app keeps for itself because Splice has another by its name`() = runBlocking {
        val agy = homeDir.resolve(".gemini").resolve("config").resolve("mcp_config.json")
        Files.writeString(agy, """{"mcpServers":{"ast-grep":{"command":"node","args":["own.js"]}}}""")
        val synced = postAuthed("/api/mcp/harnesses/sync", """{"harnesses":["agy","codex"],"import":true}""")
        assertEquals(HttpStatusCode.OK, synced.status)
        val kept = json.parseToJsonElement(synced.bodyAsText()).jsonObject.getValue("outcomes").jsonArray.associate {
            it.jsonObject.getValue("harness").jsonPrimitive.content to it.jsonObject.getValue("kept").toString()
        }
        assertEquals(mapOf("agy" to """["ast-grep"]""", "codex" to "[]"), kept)
        assertTrue("own.js" in Files.readString(agy), "the app's own server stays in its file")
    }

    @Test
    fun `malformed registry fails closed on import and sync, and partial failure reports 500 with state`() =
        runBlocking {
            val registryFile = McpUserRegistry(statePaths).file
            Files.createDirectories(registryFile.parent)
            Files.writeString(registryFile, "{broken")
            val badImport = postAuthed("/api/mcp/harnesses/import", "{}")
            assertEquals(HttpStatusCode.InternalServerError, badImport.status)
            assertEquals("no-store", badImport.headers[HttpHeaders.CacheControl])
            val badSync = postAuthed("/api/mcp/harnesses/sync", """{"harnesses":["agy"]}""")
            assertEquals(HttpStatusCode.InternalServerError, badSync.status)
            assertEquals("{broken", Files.readString(registryFile))

            Files.deleteIfExists(registryFile)
            Files.writeString(homeDir.resolve(".gemini").resolve("config").resolve("mcp_config.json"), "{bad-agy")
            val partial = postAuthed("/api/mcp/harnesses/sync", """{"harnesses":["agy","codex"]}""")
            assertEquals(HttpStatusCode.InternalServerError, partial.status)
            val partialJson = json.parseToJsonElement(partial.bodyAsText()).jsonObject
            assertEquals("false", partialJson.getValue("ok").jsonPrimitive.content)
            val outcomes = partialJson.getValue("outcomes").jsonArray.associate {
                val obj = it.jsonObject
                obj.getValue("harness").jsonPrimitive.content to obj.getValue("ok").jsonPrimitive.content
            }
            assertEquals("false", outcomes["agy"])
            assertEquals("true", outcomes["codex"])
            assertTrue("state" in partialJson)
        }

    private suspend fun postAuthed(path: String, body: String) = client.post("$baseUrl$path") {
        header("Authorization", "Bearer $mgmtKey")
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private fun seedFixtures(home: Path) {
        Files.createDirectories(home.resolve(".gemini").resolve("config"))
        Files.createDirectories(home.resolve(".codex"))
        Files.writeString(
            home.resolve(".claude.json"),
            """{"mcpServers":{"dev-notes":{"type":"http","url":"https://mcp.example.invalid/mcp?key=SECRET-URL",""" +
                """"headers":{"Authorization":"Bearer SECRET-BRAIN"}},""" +
                """"ast-grep":{"command":"uvx","args":["ast-grep-server"]}}}""",
        )
        Files.writeString(
            home.resolve(".gemini").resolve("config").resolve("mcp_config.json"),
            """{"mcpServers":{"ide-only":{"command":"node","args":["ide.js"]}}}""",
        )
        Files.writeString(
            home.resolve(".codex").resolve("config.toml"),
            """
            model = "o3"
            [mcp_servers.codex-only]
            url = "https://codex-only.example/mcp"
            """.trimIndent(),
        )
    }

    private fun assertNoSecrets(text: String) {
        assertFalse("SECRET-BRAIN" in text, text)
        assertFalse("SECRET-URL" in text, text)
        assertFalse("SECRET-MCP-BEARER" in text, text)
    }
}
