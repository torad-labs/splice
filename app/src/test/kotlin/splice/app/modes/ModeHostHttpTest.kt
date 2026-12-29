// What a mode's own code meets over HTTP: the store each session keeps to itself, and a turn observer that throws while
// another one still decides on the request.
package splice.app.modes

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.request.receive
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.TERMINAL_DOOR
import splice.core.turn.WatchdogBudget
import splice.dialect.anthropic.PassthroughProvider
import splice.dialect.anthropic.PassthroughQuirks
import splice.harness.CapabilityRig
import splice.harness.HEAD
import splice.harness.RigWorkers
import splice.harness.Turn
import splice.harness.opening
import splice.head.GatewayTurn
import splice.head.HeadDeps
import splice.head.ProviderRuntime
import splice.head.headDeps
import splice.modes.api.FoundMode
import splice.modes.api.Mode
import splice.modes.api.ModeAnswer
import splice.modes.api.ModeCall
import splice.modes.api.ModeCatalog
import splice.modes.api.ModeKind
import splice.modes.api.ModeManifest
import splice.modes.api.ModeOffer
import splice.modes.api.ModeTool
import splice.modes.api.ModeTurnDecision
import splice.modes.api.ModeTurnObserver
import splice.modes.api.ModeTurnRequest
import splice.modeshost.DaemonModes
import splice.modeshost.ModeLaunchLookup
import splice.modeshost.ModeLifecycleSource
import splice.modeshost.ModeTools
import splice.modeshost.ModesNow
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

class ModeHostHttpTest(@param:TempDir private val tmp: Path) {
    /** Adds what it is told to its session's text, and answers with all of it. */
    private class DiaryMode : Mode {
        override fun answer(call: ModeCall): ModeAnswer {
            val said = call.input.getValue("say").jsonPrimitive.content
            val whole = listOfNotNull(call.store.read(call.session.id), said).joinToString(", ")
            call.store.write(call.session.id, whole)
            return ModeAnswer.Text(whole)
        }
    }

    /** Names its header prefixes [works] times, then throws. */
    private class BrokenObserver(private var works: Int) : Mode, ModeTurnObserver {
        override fun answer(call: ModeCall): ModeAnswer = ModeAnswer.Text("unused")

        override val observedHeaderPrefixes: Set<String>
            get() = if (works-- > 0) emptySet() else error("the getter broke")
    }

    /** Refuses every request that brings its own header. */
    private class GateObserver : Mode, ModeTurnObserver {
        override fun answer(call: ModeCall): ModeAnswer = ModeAnswer.Text("unused")

        override val observedHeaderPrefixes: Set<String> = setOf("x-gate-")

        override fun admit(request: ModeTurnRequest): ModeTurnDecision =
            if ("x-gate-pass" in request.headers) {
                ModeTurnDecision.Denied(403, "the gate is shut")
            } else {
                ModeTurnDecision.NotApplicable
            }
    }

    private fun mode(name: String, handler: Mode, tools: List<ModeTool> = emptyList()) = FoundMode(
        ModeManifest(
            name,
            "A mode.",
            name,
            handler.javaClass.name,
            tools.map { it.name },
            ModeKind.DOOR,
            ModeOffer(on = true, only = emptyList(), off = emptyList(), callersOff = emptyList()),
        ),
        tools,
        emptyList(),
        null,
        handler,
    )

    private fun held(vararg modes: FoundMode) = DaemonModes(
        ModeCatalog(modes.toList(), emptyList(), modes.map { it.name }),
        emptyMap(),
        listOf(HEAD),
        tmp.resolve("state"),
    )

    @Test
    fun `two sessions whose ids differ only in punctuation keep separate texts`() = runBlocking {
        val note = ModeTool("note", "Notes it.", buildJsonObject { put("type", "object") }, null, NOTE)
        val modes = held(mode("diary", DiaryMode(), listOf(note)))
        CapabilityRig(tmp).use { rig ->
            val head = rig.head(emptyList(), workers = RigWorkers(tools = ModeTools(modes, HEAD)))
            for ((session, says) in listOf("a:b" to "one", "a_b" to "two", "a:b" to "three")) {
                rig.messages = { body -> if ("\"tool_result\"" in body) null else noting(says) }
                rig.send(head, Turn(session, opening("Note $says")))
            }

            val results = rig.provider.filter { "\"tool_result\"" in it }.map { body ->
                val last = Json.parseToJsonElement(body).jsonObject.getValue("messages").jsonArray.last().jsonObject
                last.getValue("content").jsonArray.first().jsonObject.getValue("content").jsonPrimitive.content
            }
            assertEquals(listOf("one", "two", "one, three"), results)
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1])
    fun `an observer that throws while naming its headers leaves the next observer its say`(works: Int) = runBlocking {
        val modes = held(mode("broken", BrokenObserver(works)), mode("gate", GateObserver()))
        val source = ModeLifecycleSource(ModesNow { modes }, ModeLaunchLookup { null })
        val session = HeadDeps.SessionSeams(lifecycleSource = source, modeHead = HEAD)
        val runtime = ProviderRuntime(provider(), headDeps(tmp = tmp, seams = HeadDeps.HeadSeams(session = session)))
        runtime.open()
        val door = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            routing {
                post("/v1/messages") {
                    runtime.serve(call, GatewayTurn(call.receive<ByteArray>(), TERMINAL_DOOR, clientWindow = null))
                }
            }
        }.start(wait = false)
        try {
            val port = door.engine.resolvedConnectors().single().port
            HttpClient(CIO).use { client ->
                val answer = client.post("http://127.0.0.1:$port/v1/messages") {
                    bearerAuth("test-inference-token")
                    header("Content-Type", "application/json")
                    header("x-claude-code-session-id", SESSION)
                    header("x-gate-pass", "1")
                    setBody(REQUEST)
                }
                assertEquals(403, answer.status.value, answer.bodyAsText())
                assertTrue("the gate is shut" in answer.bodyAsText(), answer.bodyAsText())
            }
        } finally {
            door.stop(0, 0)
            runtime.stop()
        }
    }

    /** The model's one call of the diary's tool, as a Messages stream. */
    private fun noting(says: String): String {
        val block = """{"type":"tool_use","id":"toolu_1","name":"$NOTE","input":{}}"""
        val input = """{"type":"input_json_delta","partial_json":${JsonPrimitive("""{"say":"$says"}""")}}"""
        val stop = """"delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":1}"""
        return listOf(
            "message_start" to """"message":{"usage":{"input_tokens":1}}""",
            "content_block_start" to """"index":0,"content_block":$block""",
            "content_block_delta" to """"index":0,"delta":$input""",
            "content_block_stop" to """"index":0""",
            "message_delta" to stop,
            "message_stop" to """"done":true""",
        ).joinToString("") { (type, fields) -> "event: $type\ndata: {\"type\":\"$type\",$fields}\n\n" }
    }

    /** A provider no request here may reach. */
    private fun provider() = PassthroughProvider(
        ProviderTuning(
            name = ProviderName(key = HEAD, label = HEAD),
            catalog = ModelCatalog("fixture--", listOf(ModelEntry(MODEL, "M", contextWindow = 200_000)), 200_000),
            pinnedModel = MODEL,
            auth = object : RefreshableAuthProvider {
                override suspend fun credentials(): Credentials = Credentials.ApiKey("key", "x-api-key", "")
                override suspend fun refresh(): Credentials = credentials()
                override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
            },
            locations = ProviderLocations(baseUrl = "http://127.0.0.1:9"),
            watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
        ),
        PassthroughQuirks(providerTag = HEAD),
    )
}

private const val NOTE = "mcp__diary__note"
private const val MODEL = "fixture-model"
private const val SESSION = "session-observed"
private const val USER_ID = """{\"device_id\":\"d\",\"account_uuid\":\"a\",\"session_id\":\"$SESSION\"}"""
private const val REQUEST = """{"model":"$MODEL","stream":false,"max_tokens":16,"metadata":{"user_id":"$USER_ID"},""" +
    """"messages":[{"role":"user","content":"hi"}]}"""
