package splice.server

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.pool.PREFERRED_UPSTREAM_HEADER
import splice.core.pool.UpstreamPool
import splice.core.server.ServedTokens
import splice.core.topology.UpstreamConfig
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import splice.server.ledger.LedgerRow
import splice.server.profile.ServerMode
import splice.server.relay.ChatBodyLimits
import splice.server.relay.ChatEndpoint
import splice.server.relay.HeadUpstreams
import splice.server.relay.ProviderChat
import splice.server.routes.ServerAnswer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path

internal class ServerDelegatedRoutesTest {
    @TempDir
    lateinit var state: Path

    private val http = HttpClient.newHttpClient()
    private val box = ScriptedBox("delegated fixture")
    private val door = DoorStandIn()
    private val upstreams = object : HeadUpstreams {
        private val preferences = UpstreamPool(
            "fixture",
            listOf(UpstreamConfig("actor-node", box.base), UpstreamConfig("target-node", box.base)),
            LogSink {},
        )

        override fun all(): List<UpstreamPool> = listOf(preferences)

        override fun providerChat(provider: String): ProviderChat? = ProviderChat(
            ChatEndpoint(BoxServer(box.base), forwarded("team")) { ChatBodyLimits(1024, 5_000) },
            setOf(NATIVE),
        ).takeIf { provider == NATIVE }

        override fun forwarded(head: String): List<String> = listOf(SCOPE.lowercase(), EXTRA_KEY)
    }
    private val rig = ServerRig(clock = SetClock(), upstreams = upstreams, gateway = door)

    @AfterEach
    fun stop() {
        rig.close()
        box.stop()
        http.close()
    }

    @Test
    fun `canonical native head and door turns use the target and reserve the delegation header`() {
        val mode = open()
        val admin = rig.keyFor(ACTOR)
        rig.keyFor(TARGET)
        val service = issue(admin)
        setPerson(mode, ACTOR, """{"commands":["unrelated"],"upstream":"actor-node"}""")
        setPerson(mode, TARGET, """{"team":"docs","upstream":"target-node"}""")

        val native = turn("/v1/chat/completions", service, """{"model":"m","stream":true}""")
        assertEquals(HttpStatus.OK, native.statusCode(), native.body())
        assertTrue("data: [DONE]" in native.body(), native.body())
        assertTrue(native.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"))
        assertEquals(HttpStatus.OK, turn("/claude-team/v1/%6dessages", service).statusCode())
        assertEquals(DOOR_ANSWER, turn(DOOR_MESSAGES, service).body())

        val egress = box.asked.associateBy { it.path }
        assertEquals(setOf("/v1/chat/completions", "/v1/messages"), egress.keys)
        egress.values.forEach { ask ->
            assertFalse(SCOPE.lowercase() in ask.headers)
            assertFalse(EXTRA_KEY in ask.headers)
            assertFalse(ask.headers.values.any { service in it })
        }
        assertEquals("target-node", egress.getValue("/v1/messages").headers[PREFERRED_UPSTREAM_HEADER.lowercase()])
        val doorWire = door.said.single()
        assertEquals("target-node", doorWire.preferredUpstream)
        assertTrue(SCOPE.lowercase() in doorWire.withheldHeaders)
        assertTrue(EXTRA_KEY in doorWire.withheldHeaders)

        rig.close()
        val rows = ledger()
        assertEquals(3, rows.size)
        assertTrue(rows.all { it.person == TARGET && it.team == "docs" && it.device == "delegated" })
        val billed = rows.single { it.costUsd != null }
        assertEquals(0.5, billed.costUsd)
        assertEquals(11L, billed.promptTokens)
        assertEquals(3L, billed.completionTokens)
        val audits = delegations()
        assertEquals(3, audits.size)
        audits.forEach {
            assertEquals(ACTOR, it.getValue("actor").jsonPrimitive.content)
            assertEquals("service", it.getValue("actor_kind").jsonPrimitive.content)
            assertEquals(TARGET, it.getValue("target").jsonPrimitive.content)
            assertFalse(service in it.toString())
        }
    }

    @Test
    fun `denied delegation never exposes non-turn routes or bills either owner`() {
        val mode = open()
        val admin = rig.keyFor(ACTOR)
        val ordinary = rig.keyFor(TARGET)
        rig.keyFor("other")
        val service = issue(admin)

        mapOf(
            "/" to null,
            "/server/api/keys" to null,
            "/server/mod/fixture/model" to "{}",
            "/server/profile" to null,
            "/server/forward-auth" to null,
            "/server/readiness" to null,
            "/server/people/$TARGET/status" to null,
            "/door/v1/models" to null,
            "/door/v1/messages/count_tokens" to "{}",
            "/native/v1/messages" to "{}",
            "/unknown/v1/messages" to "{}",
            "/claude-team/v1/messages" to null,
        ).forEach { (path, body) ->
            assertEquals(HttpStatus.FORBIDDEN, ask(path, service, body, listOf(TARGET)).statusCode(), path)
        }

        val path = "/native/v1/chat/completions"
        assertEquals(HttpStatus.UNAUTHORIZED, ask(path, service, "{}").statusCode())
        assertEquals(HttpStatus.UNAUTHORIZED, turn(path, "unknown").statusCode())
        assertEquals(HttpStatus.FORBIDDEN, turn(path, ordinary).statusCode())
        assertEquals(HttpStatus.FORBIDDEN, ask(path, service, "{}", listOf("other")).statusCode())
        assertEquals(HttpStatus.BAD_REQUEST, ask(path, service, "{}", listOf(TARGET, TARGET)).statusCode())
        assertEquals(HttpStatus.BAD_REQUEST, ask(path, service, "{}", listOf("$TARGET,other")).statusCode())
        setPerson(mode, TARGET, """{"commands":["claude-team"]}""")
        assertEquals(HttpStatus.FORBIDDEN, turn(path, service).statusCode())

        rig.close()
        assertTrue(box.asked.isEmpty())
        assertTrue(door.said.isEmpty())
        // Only the turn its owner's commands refused was a turn at all, and it left its row, charged nothing.
        val denied = ledger().single()
        assertEquals(TARGET, denied.person)
        assertEquals(NATIVE, denied.command)
        assertEquals(HttpStatus.FORBIDDEN, denied.status)
        assertTrue(denied.promptTokens == 0L && denied.completionTokens == 0L && denied.costUsd == null)
        assertTrue(delegations().isEmpty())
    }

    @Test
    fun `delegated and ordinary turns share the target budget and refusals add no spend`() {
        val mode = open()
        val admin = rig.keyFor(ACTOR)
        val target = rig.keyFor(TARGET)
        val service = issue(admin)
        val budget = buildJsonObject {
            put("scope", "person")
            put("name", TARGET)
            put("daily_usd", 0.25)
        }
        assertInstanceOf(ServerAnswer.Done::class.java, runBlocking { mode.books.budgetApi.set(budget) })
        assertEquals(HttpStatus.OK, turn(DOOR_MESSAGES, service).statusCode())
        val refused = ask(DOOR_MESSAGES, target, MESSAGE_BODY)
        assertEquals(HttpStatus.BAD_REQUEST, refused.statusCode(), refused.body())
        assertTrue("daily budget of $TARGET is spent" in refused.body(), refused.body())

        rig.close()
        assertEquals(0.5, ledger().sumOf { it.costUsd ?: 0.0 })
        assertTrue(ledger().none { it.person == ACTOR })
    }

    @Test
    fun `delegated turns use the target rate limit even when the actor has no ordinary capacity left`() {
        val mode = open()
        val actor = rig.keyFor(ACTOR)
        val target = rig.keyFor(TARGET)
        val service = issue(actor)
        setPerson(mode, ACTOR, """{"rpm":1}""")
        setPerson(mode, TARGET, """{"rpm":1}""")

        assertEquals(HttpStatus.OK, ask(DOOR_MESSAGES, actor, MESSAGE_BODY).statusCode())
        assertEquals(HttpStatus.OK, turn(DOOR_MESSAGES, service).statusCode())
        val refused = ask(DOOR_MESSAGES, target, MESSAGE_BODY)
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, refused.statusCode(), refused.body())
        assertTrue(refused.headers().firstValue("Retry-After").isPresent)

        rig.close()
        val charged = ledger().filter { it.costUsd != null }
        assertEquals(listOf(TARGET, ACTOR).sorted(), charged.map { it.person }.sorted())
    }

    private fun open(): ServerMode {
        door.board = rig.board
        door.billed = ServedTokens(prompt = 11, cached = 0, completion = 3) to 0.5
        val head = StandInHead(URI.create(box.base).port)
        val config = rig.config.copy(
            admins = listOf(ACTOR),
            commands = rig.config.commands + listOf(NATIVE, "unrelated"),
            aliases = mapOf("/v1" to NATIVE),
        )
        return rig.open(state, listOf(head), config)
    }

    private fun issue(admin: String): String {
        val body = """{"person":"$ACTOR","kind":"service","allowed_targets":["$TARGET"]}"""
        val reply = ask("/server/api/keys", admin, body)
        assertEquals(201, reply.statusCode(), reply.body())
        return Json.parseToJsonElement(reply.body()).jsonObject.getValue("key").jsonPrimitive.content
    }

    private fun setPerson(mode: ServerMode, person: String, settings: String) {
        val patch = Json.parseToJsonElement(settings).jsonObject
        assertInstanceOf(ServerAnswer.Done::class.java, runBlocking { mode.personApi.set(person, patch) })
    }

    private fun ledger(): List<LedgerRow> = recorded("ledger.jsonl").map { Json.decodeFromString(it) }

    private fun delegations(): List<JsonObject> =
        recorded("delegated-turns.jsonl").map { Json.parseToJsonElement(it).jsonObject }

    private fun recorded(file: String): List<String> =
        state.resolve("server").resolve(file).let { if (Files.exists(it)) Files.readAllLines(it) else emptyList() }

    private fun turn(path: String, key: String, body: String = MESSAGE_BODY): HttpResponse<String> =
        ask(path, key, body, listOf(TARGET))

    private fun ask(
        path: String,
        key: String,
        body: String?,
        targets: List<String> = emptyList(),
    ): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}$path"))
            .header("Authorization", "Bearer $key")
            .header(EXTRA_KEY, key)
        targets.forEach { request.header(SCOPE, it) }
        if (body != null) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }
}

private const val NATIVE = "native"
private const val ACTOR = "control"
private const val TARGET = "alice"
private const val SCOPE = "X-SpLiCe-On-BeHaLf-Of"
private const val EXTRA_KEY = "x-fixture-key"
private const val DOOR_MESSAGES = "/door/v1/messages"
private const val MESSAGE_BODY = """{"model":"m"}"""
