// End-to-end integration tests for request-lifecycle-only modes (modes/gather): verifies GET /api/modes metadata,
// zero MCP/door tool injection, session_start execution on Turn 1, byte-identical replay on Turn 2, compaction drop,
// and persisted gather metadata via GET /api/modes/gather/last.
package splice.app.modes

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.head.HeadAgentTools
import splice.app.head.HeadCapabilities
import splice.app.head.HeadModeHooks
import splice.core.mode.ModeSetting
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import splice.harness.agent.AgentSession
import splice.head.port.HarnessEnd
import splice.head.port.HarnessRequest
import splice.head.port.HarnessShape
import splice.head.port.HarnessTurn
import splice.head.port.Held
import splice.modes.api.ModeCatalogReader
import splice.modes.api.ModeRequest
import splice.modeshost.DaemonModes
import splice.modeshost.ModeHooks
import splice.modeshost.ModeMcp
import splice.modeshost.ModeRows
import splice.modeshost.ModeTools
import java.nio.file.Files
import java.nio.file.Path

class GatherModeLifecycleTest {
    private val catalog = ModeCatalogReader(Thread.currentThread().contextClassLoader).read()

    private class FakeTurn(
        override val sending: JsonObject,
        private val workspace: Path,
    ) : HarnessTurn {
        override val id: String = "turn-1"
        override val holdable: Boolean = true
        override fun built(body: JsonObject): JsonObject? = null
        override fun folder(session: String?): Path? = workspace
        override suspend fun hold() = Unit
        override fun says(message: String, color: String) = Unit
        override fun saysUntilAnswered(message: String, color: String) = Unit
        override suspend fun release(held: Held) = Unit
    }

    private fun openingBody(text: String): JsonObject = buildJsonObject {
        put("model", "demo-model")
        put("stream", true)
        put("tools", buildJsonArray { add(buildJsonObject { put("name", "Read") }) })
        put(
            "messages",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("role", "user")
                        put("content", text)
                    },
                )
            },
        )
    }

    private fun sampleWorkspace(tmp: Path): Path {
        val workspace = Files.createDirectories(tmp.resolve("my-service"))
        Files.writeString(workspace.resolve("README.md"), "# My Service\n\n## Run Tests\n")
        Files.writeString(workspace.resolve("go.mod"), "module example.com/my-service\n")
        val cmdDir = Files.createDirectories(workspace.resolve("cmd/server"))
        Files.writeString(cmdDir.resolve("MainHandler.go"), "package main\n")
        return workspace
    }

    private fun onlyGatherModes(state: Path): DaemonModes = DaemonModes(
        catalog = catalog.copy(modes = listOf(checkNotNull(catalog.mode("gather")))),
        settings = mapOf("gather" to ModeSetting(on = true)),
        providers = listOf("acme"),
        stateDir = state,
    )

    @Test
    fun `gather exposes lifecycle-only metadata and injects zero MCP servers or door tools`(
        @TempDir tmp: Path,
    ) = runBlocking<Unit> {
        val state = Files.createDirectories(tmp.resolve("state"))
        val workspace = sampleWorkspace(tmp)
        val modes = DaemonModes(
            catalog = catalog,
            settings = mapOf("gather" to ModeSetting(on = true)),
            providers = listOf("acme"),
            stateDir = state,
        )

        val row = ModeRows(modes).all().getValue("modes").jsonArray.map { it.jsonObject }
            .single { it.getValue("name").jsonPrimitive.content == "gather" }
        assertTrue(row.getValue("lifecycle_only").jsonPrimitive.boolean)
        assertEquals(JsonArray(emptyList()), row.getValue("tools"))
        assertEquals(JsonArray(emptyList()), row.getValue("resources"))
        val hooks = row.getValue("hooks").jsonArray.map { it.jsonObject }
        assertEquals(listOf("session_start"), hooks.map { it.getValue("moment").jsonPrimitive.content })

        val mcp = ModeMcp { modes }
        assertFalse("gather" in mcp.names("acme", "door"))
        assertFalse("gather" in mcp.names("acme", "head"))
        assertFalse("gather" in mcp.names("acme", "desktop"))
        assertNull(mcp.server("gather", "acme", "door"))

        val agentSession = AgentSession("s1", workspace.toString(), "acme", "m", "door")
        val offer = ModeTools(onlyGatherModes(state), "acme").offer(agentSession)
        assertTrue(offer.tools.isEmpty(), "gather must inject zero door tools")
        assertTrue(offer.prompts.isEmpty(), "gather must inject zero tool prompts")
    }

    @Test
    fun `gather runs session_start on turn 1, replays byte-identically on turn 2, and reports metadata`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val state = Files.createDirectories(tmp.resolve("state"))
        val workspace = sampleWorkspace(tmp)
        val gatherModes = onlyGatherModes(state)
        val capabilities = HeadCapabilities(
            capabilities = emptyList(),
            headsDir = state.resolve("heads"),
            tools = HeadAgentTools { null },
            hooks = HeadModeHooks { key -> ModeHooks(gatherModes, key) },
        )
        val harness = checkNotNull(capabilities.forHead("acme", LogSink { }))

        val prompt = "Inspect MainHandler in cmd/server"
        val turnBody = openingBody(prompt)
        val req1 = HarnessRequest(
            sessionId = "s1",
            agentId = null,
            client = "cli",
            shape = HarnessShape(streams = true, tools = true, answered = false, door = "door"),
            model = "demo-model",
            firstUser = JsonPrimitive(prompt),
        )
        val end1 = assertInstanceOf(HarnessEnd.Go::class.java, harness.around(req1, FakeTurn(turnBody, workspace)))
        assertNull(end1.sending, "no tool injection or body rewrite expected")
        assertNull(end1.rounds, "no round interceptor expected for session_start-only hook")
        val brief1 = end1.texts.single()
        assertTrue("Project: my-service" in brief1, brief1)
        assertTrue("go.mod: module=example.com/my-service" in brief1, brief1)
        assertTrue("cmd/server/MainHandler.go" in brief1, brief1)

        // Mutate workspace before Turn 2: Turn 2 replays Turn 1's exact bytes without re-running gather.
        Files.writeString(workspace.resolve("NEW_FILE.txt"), "added after turn 1\n")
        val req2 = req1.copy(shape = req1.shape.copy(answered = true))
        val end2 = assertInstanceOf(HarnessEnd.Go::class.java, harness.around(req2, FakeTurn(turnBody, workspace)))
        assertEquals(listOf(brief1), end2.texts, "Turn 2 must replay byte-identical context from Turn 1")
        assertFalse("NEW_FILE.txt" in end2.texts.single())

        // Compaction replaces the first user message hash and drops the old context cleanly.
        val compacted = req2.copy(firstUser = JsonPrimitive("Compacted summary of earlier conversation"))
        val end3 = assertInstanceOf(HarnessEnd.Go::class.java, harness.around(compacted, FakeTurn(turnBody, workspace)))
        assertEquals(emptyList<String>(), end3.texts)

        assertLastRoute(gatherModes, "s1", "my-service", brief1.toByteArray(Charsets.UTF_8).size)
    }

    private fun assertLastRoute(modes: DaemonModes, session: String, project: String, expectedBytes: Int) {
        val gatherMode = checkNotNull(modes.mode("gather"))
        val route = gatherMode.handler.routes.single { it.method == "GET" && it.path == "/api/modes/gather/last" }
        val req = ModeRequest(
            method = "GET",
            path = "/api/modes/gather/last",
            query = mapOf("session" to session),
            body = null,
            store = modes.store("gather"),
        )
        val reply = route.handler.handle(req)
        assertEquals(HttpStatus.OK, reply.status)
        val json = reply.body.jsonObject
        assertEquals(session, json.getValue("session").jsonPrimitive.content)
        assertEquals(project, json.getValue("project").jsonPrimitive.content)
        assertEquals(expectedBytes, json.getValue("brief_bytes").jsonPrimitive.int)
    }
}
