// Control-plane tests for Team Server Mode lifecycle, status, configuration, and foreign-shape key import:
// GET /api/server/status, POST /api/server/configure, POST /api/server/start, POST /api/server/stop,
// POST /api/server/keys/import, and GET /api/server/usage?by=command.
package splice.app.control.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.ControlAuth
import splice.app.control.ControlServer
import splice.app.control.ServerLifecycleOutcome
import splice.app.control.ServerModeSource
import splice.app.control.controlServerFor
import splice.app.control.fixture
import splice.core.server.UpstreamSignal
import splice.core.server.UpstreamState
import splice.core.server.UpstreamStateReading
import splice.core.topology.Topology
import splice.core.util.LogSink
import splice.server.profile.ServerMode
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import splice.topology.TopologyParse
import splice.topology.TopologyWriter
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

class ServerControlRoutesTest {

    @Test
    fun `status reports off state, eligible API-key commands, and ineligible personal plans`(@TempDir tempDir: Path) =
        withRig(tempDir, BASE_TOML) { rig ->
            val reply = rig.get("/api/server/status")
            assertEquals(HttpStatusCode.OK, reply.status)
            val body = reply.json()
            assertFalse(body.getValue("enabled").jsonPrimitive.boolean)
            assertFalse(body.getValue("running").jsonPrimitive.boolean)
            assertFalse(body.getValue("share_conflict").jsonPrimitive.boolean)
            assertEquals(rig.configPath.toString(), body["config_path"]?.jsonPrimitive?.content)

            val eligible = body["eligible_commands"]?.jsonArray.orEmpty().map { it.jsonObject }
            val ineligible = body["ineligible_commands"]?.jsonArray.orEmpty().map { it.jsonObject }
            assertTrue(eligible.any { it["name"]?.jsonPrimitive?.content == "claude-team" }, eligible.toString())
            assertTrue(ineligible.any { it["name"]?.jsonPrimitive?.content == "codex" }, ineligible.toString())
            val codexReason = ineligible.first { it["name"]?.jsonPrimitive?.content == "codex" }
                .get("reason")?.jsonPrimitive?.content.orEmpty()
            assertTrue(codexReason.contains("personal plan", ignoreCase = true), codexReason)
        }

    @Test
    fun `a head key beats an earlier wrapper alias in both status and configure`(@TempDir tempDir: Path) {
        val clash = BASE_TOML + "\n[heads.claude-team.claude]\ncommand = \"codex\"\n"
        withRig(tempDir, clash) { rig ->
            val body = rig.get("/api/server/status").json()
            val denied = body.getValue("ineligible_commands").jsonArray.single {
                it.jsonObject["name"]?.jsonPrimitive?.content == "codex"
            }
            assertEquals("codex", denied.jsonObject.getValue("provider").jsonPrimitive.content)
            assertTrue(denied.jsonObject.getValue("reason").jsonPrimitive.content.contains("personal plan"))
            val reply = rig.post("/api/server/configure", """{"listen":"127.0.0.1:3443","commands":["codex"]}""")
            assertEquals(HttpStatusCode.BadRequest, reply.status)
            assertTrue(reply.text.contains("personal plan"))
            assertEquals(clash, Files.readString(rig.configPath))
        }
    }

    @Test
    fun `configure validates fail-closed and leaves splice toml unchanged on errors`(@TempDir tempDir: Path) =
        withRig(tempDir, BASE_TOML) { rig ->
            val before = Files.readString(rig.configPath)

            val badPlan = rig.post(
                "/api/server/configure",
                """{"listen":"127.0.0.1:3443","commands":["codex"],"start":true}""",
            )
            assertEquals(HttpStatusCode.BadRequest, badPlan.status)
            assertTrue(badPlan.json()["findings"]?.jsonArray.orEmpty().isNotEmpty())

            val halfTls = rig.post(
                "/api/server/configure",
                """{"listen":"127.0.0.1:3443","commands":["claude-team"],"tls_cert":"/tmp/cert.pem","start":true}""",
            )
            assertEquals(HttpStatusCode.BadRequest, halfTls.status)

            val notAName = rig.post(
                "/api/server/configure",
                """{"listen":"127.0.0.1:3443","commands":[true],"start":true}""",
            )
            assertEquals(HttpStatusCode.BadRequest, notAName.status)
            assertTrue("each a string" in notAName.text, notAName.text)

            val badListen = rig.post(
                "/api/server/configure",
                """{"listen":"not-an-address","commands":["claude-team"],"start":true}""",
            )
            assertEquals(HttpStatusCode.BadRequest, badListen.status)

            assertEquals(before, Files.readString(rig.configPath), "refused configures must leave splice.toml intact")
        }

    @Test
    fun `configure writes server table preserving comments, starts live, and supports stop and start`(
        @TempDir tempDir: Path,
    ) = withRig(tempDir, BASE_TOML) { rig ->
        val reply = rig.post(
            "/api/server/configure",
            """{
                "listen":"127.0.0.1:3443",
                "commands":["claude-team"],
                "admins":["ops@team.example"],
                "drain_seconds":90,
                "start":true
            }""",
        )
        assertEquals(HttpStatusCode.OK, reply.status)
        val configured = reply.json()
        assertTrue(configured["configured"]?.jsonPrimitive?.boolean == true)
        assertTrue(configured["started"]?.jsonPrimitive?.boolean == true)
        assertTrue(configured["running"]?.jsonPrimitive?.boolean == true)
        assertFalse(configured["restart_required"]?.jsonPrimitive?.boolean == true)

        val saved = Files.readString(rig.configPath)
        assertTrue(saved.contains("# keep this operator comment"), "existing TOML comments must be preserved")
        assertTrue(saved.contains("[server]"), saved)

        val runningStatus = rig.get("/api/server/status").json()
        assertTrue(runningStatus["enabled"]?.jsonPrimitive?.boolean == true)
        assertTrue(runningStatus["running"]?.jsonPrimitive?.boolean == true)
        assertEquals("127.0.0.1:3443", runningStatus["listen"]?.jsonPrimitive?.content)
        assertEquals(90, runningStatus["drain_seconds"]?.jsonPrimitive?.int)
        assertEquals("up", runningStatus["state"]?.jsonObject?.get("state")?.jsonPrimitive?.content)

        Files.writeString(rig.configPath, "[server\n")
        val unreadable = rig.get("/api/server/status").json()
        assertTrue(unreadable["running"]?.jsonPrimitive?.boolean == true, "the listener still runs")
        val why = unreadable["config_error"]?.jsonPrimitive?.content.orEmpty()
        assertTrue("does not parse" in why, "and the file's own fault is said: $why")
        Files.writeString(rig.configPath, saved)

        val stopped = rig.post("/api/server/stop", "{}")
        assertEquals(HttpStatusCode.OK, stopped.status)
        assertTrue(stopped.json()["stopped"]?.jsonPrimitive?.boolean == true)
        assertFalse(rig.get("/api/server/status").json()["running"]?.jsonPrimitive?.boolean == true)

        val restarted = rig.post("/api/server/start", "{}")
        assertEquals(HttpStatusCode.OK, restarted.status)
        assertTrue(restarted.json()["started"]?.jsonPrimitive?.boolean == true)
        assertTrue(rig.get("/api/server/status").json()["running"]?.jsonPrimitive?.boolean == true)
    }

    @Test
    fun `share conflict is reported on status and blocks configure and start`(@TempDir tempDir: Path) =
        withRig(tempDir, SHARE_CONFLICT_TOML) { rig ->
            val status = rig.get("/api/server/status").json()
            assertTrue(status["share_conflict"]?.jsonPrimitive?.boolean == true)

            val cfgReply = rig.post(
                "/api/server/configure",
                """{"listen":"127.0.0.1:3443","commands":["claude-team"],"start":true}""",
            )
            assertEquals(HttpStatusCode.BadRequest, cfgReply.status)

            val startReply = rig.post("/api/server/start", "{}")
            assertEquals(HttpStatusCode.Conflict, startReply.status)
            assertTrue(startReply.json()["share_conflict"]?.jsonPrimitive?.boolean == true)
        }

    @Test
    fun `keys import accepts foreign prefix with team and device, and usage supports grouping by command`(
        @TempDir tempDir: Path,
    ) = withRig(tempDir, BASE_TOML) { rig ->
        // One person's requests under two commands, in the ledger the server opens when it starts.
        val rows = listOf(
            ledgerRow("claude-lab", prompt = 7, completion = 1),
            ledgerRow("claude-team", prompt = 100, completion = 10),
            ledgerRow("claude-team", prompt = 200, completion = 20),
        )
        Files.createDirectories(tempDir.resolve(SERVER_STATE))
        Files.write(tempDir.resolve(SERVER_STATE).resolve("ledger.jsonl"), rows)
        val start = rig.post(
            "/api/server/configure",
            """{"listen":"127.0.0.1:3443","commands":["claude-team"],"start":true}""",
        )
        assertEquals(HttpStatusCode.OK, start.status)

        val hash = "a".repeat(SHA256_HEX_LENGTH)
        val imported = rig.post(
            "/api/server/keys/import",
            """{
                "person":"ada@team.example",
                "prefix":"ri_Ab12Cd",
                "hash":"$hash",
                "team":"platform",
                "device":"work-laptop"
            }""",
        )
        assertEquals(HttpStatusCode.Created, imported.status)
        val importedBody = imported.json()
        assertEquals("ri_Ab12Cd", importedBody["prefix"]?.jsonPrimitive?.content)
        assertEquals("work-laptop", importedBody["device"]?.jsonPrimitive?.content)
        assertEquals("platform", importedBody["team"]?.jsonPrimitive?.content)
        assertFalse("hash" in importedBody)

        val duplicate = rig.post(
            "/api/server/keys/import",
            """{"person":"ada@team.example","prefix":"ri_Ab12Cd","hash":"$hash"}""",
        )
        assertEquals(HttpStatusCode.Conflict, duplicate.status)

        val usage = rig.get("/api/server/usage?by=command&since=7d")
        assertEquals(HttpStatusCode.OK, usage.status)
        assertEquals("command", usage.json()["by"]?.jsonPrimitive?.content)
        val used = usage.json().getValue("groups").jsonArray.map { it.jsonObject }.map { group ->
            group.getValue("key").jsonPrimitive.content to
                listOf("requests", "prompt_tokens", "completion_tokens").map { group.getValue(it).jsonPrimitive.int }
        }
        assertEquals(listOf("claude-lab" to listOf(1, 7, 1), "claude-team" to listOf(2, 300, 30)), used)
    }

    /** One served request of ada's an hour ago, as the server writes it in its ledger. */
    private fun ledgerRow(command: String, prompt: Int, completion: Int): String =
        """{"at":"${Instant.now().minusSeconds(SECONDS_PER_HOUR)}","person":"ada@team.example",""" +
            """"device":"ri_Ab12Cd",""" +
            """"command":"$command","route":"messages","status":200,"outcome":"ok",""" +
            """"prompt_tokens":$prompt,"completion_tokens":$completion,"duration_ms":5}"""

    private fun withRig(tempDir: Path, toml: String, block: suspend (Rig) -> Unit) = runBlocking {
        val configPath = tempDir.resolve("splice.toml")
        Files.writeString(configPath, toml)
        val paths = StatePaths(baseOverride = tempDir.resolve("state"))
        val mgmt = MgmtKey(paths, log = {})
        val key = mgmt.get()
        val server = controlServerFor(
            port = 0,
            heads = emptyMap(),
            config = ConfigService(paths),
            auth = ControlAuth(mgmtKey = mgmt, log = {}),
        )
        val fakeSource = FakeServerSource(tempDir.resolve(SERVER_STATE), TopologyLoader.parse(toml))
        server.fixture.topology = TopologyWriter(
            configPath,
            paths.configBackupsDir,
            TopologyParse(TopologyLoader::parse),
        )
        server.fixture.serverMode = fakeSource
        val client = HttpClient(CIO) { expectSuccess = false }
        server.start()
        try {
            block(Rig(server, client, key, configPath))
        } finally {
            server.stop()
            client.close()
        }
    }

    private class Rig(
        private val control: ControlServer,
        private val client: HttpClient,
        private val key: String,
        val configPath: Path,
    ) {
        suspend fun get(path: String): Reply {
            val response = client.get("http://127.0.0.1:${control.listeningPort}$path") {
                header("Authorization", "Bearer $key")
            }
            return Reply(response.status, response.bodyAsText())
        }

        suspend fun post(path: String, body: String): Reply {
            val response = client.post("http://127.0.0.1:${control.listeningPort}$path") {
                header("Authorization", "Bearer $key")
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            return Reply(response.status, response.bodyAsText())
        }
    }

    private data class Reply(val status: HttpStatusCode, val text: String) {
        fun json(): JsonObject = Json.parseToJsonElement(text).jsonObject
    }

    private class FakeServerSource(
        private val folder: Path,
        private var currentTopology: Topology,
    ) : ServerModeSource {
        private var active: ServerMode? = null
        private var reason: String = "this daemon runs no server: splice.toml has no [server]"

        override fun mode(): ServerMode? = active

        override fun absent(): String = reason

        override fun configuredTopology(): Topology = currentTopology

        override fun availability(): UpstreamStateReading? = if (active == null) {
            null
        } else {
            UpstreamStateReading(
                signal = UpstreamSignal(UpstreamState.Up, message = "ready"),
                lastChecked = Instant.parse("2026-11-29T12:00:00Z"),
            )
        }

        override suspend fun startLive(topology: Topology): ServerLifecycleOutcome {
            currentTopology = topology
            active = ServerMode(topology.server, folder, Dispatchers.IO, LogSink {})
            reason = ""
            return ServerLifecycleOutcome(started = true, running = true, restartRequired = false)
        }

        override suspend fun stopLive(): ServerLifecycleOutcome {
            active = null
            reason = "server mode is stopped"
            return ServerLifecycleOutcome(started = false, running = false, restartRequired = false)
        }
    }
}

private const val SHA256_HEX_LENGTH = 64
private const val SECONDS_PER_HOUR = 3_600L

// The folder the rig's server keeps its books in, under the test's own folder.
private const val SERVER_STATE = "state/server"

private val BASE_TOML = """
# keep this operator comment
[providers.teambox]
dialect = "openai-chat"
base_url = "http://127.0.0.1:8080/v1"
auth = { kind = "api-key", env = "TEAMBOX_API_KEY" }

[[providers.teambox.models]]
id = "team-model"
label = "team-model"
context_window = 131072

[providers.codex]
dialect = "openai-responses"
base_url = "https://chatgpt.com/backend-api/codex"
auth = { kind = "chatgpt-oauth" }

[[providers.codex.models]]
id = "gpt-5.4"
label = "gpt-5.4"
context_window = 272000

[heads.claude-team]
provider = "teambox"
port = 3101
discovery_prefix = "claude-team--"
pinned_model = "team-model"

[heads.codex]
provider = "codex"
port = 3099
discovery_prefix = "claude-codex--"
pinned_model = "gpt-5.4"
""".trimIndent() + "\n"

private val SHARE_CONFLICT_TOML = BASE_TOML + """

[share]
enabled = true
port = 3098
""".trimIndent() + "\n"
