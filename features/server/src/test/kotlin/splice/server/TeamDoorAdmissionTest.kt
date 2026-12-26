// Regression tests for TeamDoorRoute capacity-before-parse admission: over-capacity requests to `/door/v1/messages`
// must be refused with 429/503 before reading or parsing the request body, and rejected/malformed bodies must release
// their pre-acquired capacity slots cleanly.
package splice.server

import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.client.SPLICE_CLIENT_HEADER
import splice.core.topology.ServerClient
import splice.core.topology.ServerLimits
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.http.RefusalVoice
import splice.server.caller.ON_BEHALF_OF_HEADER
import splice.server.ledger.LedgerRow
import splice.server.profile.ServerMode
import splice.server.relay.ProviderFilter
import splice.server.relay.RoutedTeamTurn
import splice.server.relay.TeamGateway
import splice.server.relay.TeamTurnMeta
import splice.server.routes.ServerAnswer
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

internal class TeamDoorAdmissionTest {
    @TempDir
    lateinit var state: Path

    private val http = HttpClient.newHttpClient()
    private val held = Semaphore(0)
    private val release = CountDownLatch(1)
    private val gateway = ParsingDoorStandIn(held, release)
    private val rig = ServerRig(gateway = gateway)

    @AfterEach
    fun tearDown() {
        release.countDown()
        http.close()
        rig.close()
    }

    private fun request(key: String, body: String, target: String? = null, version: String? = null): HttpRequest =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}/door/v1/messages"))
            .header("Content-Type", "application/json")
            .header("x-api-key", key)
            .apply {
                target?.let { header(ON_BEHALF_OF_HEADER, it) }
                version?.let { header(SPLICE_CLIENT_HEADER, it) }
            }
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()

    private fun turn(key: String, body: String = VALID_BODY): HttpResponse<String> =
        http.send(request(key, body), HttpResponse.BodyHandlers.ofString())

    private fun turnAsync(key: String, body: String): CompletableFuture<HttpResponse<String>> =
        http.sendAsync(request(key, body), HttpResponse.BodyHandlers.ofString())

    private fun stalledUpload(key: String): String? = Socket("127.0.0.1", rig.port).use { socket ->
        val head = "POST /door/v1/messages HTTP/1.1\r\nHost: 127.0.0.1:${rig.port}\r\n" +
            "x-api-key: $key\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${VALID_BODY.length}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write((head + VALID_BODY.take(1)).encodeToByteArray())
            flush()
        }
        socket.soTimeout = IMMEDIATE_REFUSAL_MS
        try {
            socket.getInputStream().bufferedReader().readLine()
        } catch (failure: SocketTimeoutException) {
            HandledFailures.record("team_door_admission_test.stalled_upload_timeout", failure)
            null
        }
    }

    @Test
    fun `over-capacity door requests are refused before reading or parsing the body`() {
        rig.open(state, emptyList(), rig.config.copy(limits = ServerLimits(inflightTotal = 1)))
        val ada = rig.keyFor("ada@team.example")
        val bo = rig.keyFor("bo@team.example")

        val active = turnAsync(ada, HELD_BODY)
        assertTrue(held.tryAcquire(1, 10, TimeUnit.SECONDS), "first door turn never reached serve")

        // If the route parsed the body first, invalid JSON would return 400 and a stalled upload would time out.
        val malformed = turn(bo, "{not-valid-json")
        assertEquals(429, malformed.statusCode(), malformed.body())
        assertTrue("inflight_total = 1" in malformed.body(), malformed.body())

        val immediate = stalledUpload(bo)
        assertTrue(immediate?.contains(" 429 ") == true, "expected immediate 429 on stalled upload, got $immediate")

        release.countDown()
        assertEquals(200, active.get(10, TimeUnit.SECONDS).statusCode())
        assertEquals(400, turn(bo, "{not-valid-json").statusCode(), "invalid JSON returns 400 once capacity opens")
        assertEquals(200, turn(bo, VALID_BODY).statusCode(), "invalid JSON must release the capacity slot")
    }

    @Test
    fun `a delegated pre-parse refusal is audited and counted against the target without usage`() {
        val mode = rig.open(state, emptyList(), rig.config.copy(limits = ServerLimits(inflightTotal = 1)))
        val caller = rig.keyFor("caller")
        val _ = rig.keyFor("target")
        val service = serviceKey(mode)
        val active = turnAsync(caller, HELD_BODY)
        assertTrue(held.tryAcquire(1, 10, TimeUnit.SECONDS), "first door turn never reached serve")

        val refused = http.send(request(service, "not-json", target = "target"), HttpResponse.BodyHandlers.ofString())
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, refused.statusCode(), refused.body())
        release.countDown()
        assertEquals(HttpStatus.OK, active.get(10, TimeUnit.SECONDS).statusCode())
        rig.close()

        val rows = Files.readAllLines(state.resolve("server/ledger.jsonl")).map { Json.decodeFromString<LedgerRow>(it) }
        val row = rows.single { it.person == "target" }
        assertEquals("door", row.command)
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, row.status)
        assertEquals(0L, row.promptTokens + row.completionTokens)
        assertEquals(null, row.costUsd)

        val delegated = Files.readAllLines(state.resolve("server/delegated-turns.jsonl"))
        val event = Json.parseToJsonElement(delegated.single()).jsonObject
        assertEquals("turn.delegate", event["action"]?.jsonPrimitive?.content)
        assertEquals("target", event["target"]?.jsonPrimitive?.content)
        assertEquals("door", event["details"]?.jsonObject?.get("command")?.jsonPrimitive?.content)
    }

    @Test
    fun `an outdated client receives its upgrade notice while the server is at capacity`() {
        val config = rig.config.copy(limits = ServerLimits(inflightTotal = 1), client = ServerClient("1.2.0"))
        rig.open(state, emptyList(), config)
        val caller = rig.keyFor("caller")
        val outdated = rig.keyFor("outdated")
        val active = turnAsync(caller, HELD_BODY)
        assertTrue(held.tryAcquire(1, 10, TimeUnit.SECONDS), "first door turn never reached serve")

        val request = request(outdated, VALID_BODY, version = "1.1.0")
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(HttpStatus.OK, response.statusCode(), response.body())
        assertTrue("splice upgrade" in response.body(), response.body())
        assertTrue("1.2.0" in response.body(), response.body())
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, turn(outdated).statusCode())

        release.countDown()
        assertEquals(HttpStatus.OK, active.get(10, TimeUnit.SECONDS).statusCode())
    }

    private fun serviceKey(mode: ServerMode): String {
        val body = """{"person":"agent","kind":"service","allowed_targets":["target"]}"""
        val created = runBlocking { mode.keyApi.create(Json.parseToJsonElement(body).jsonObject) }
        return assertInstanceOf(ServerAnswer.Done::class.java, created).body.getValue("key").jsonPrimitive.content
    }

    @Test
    fun `a person-capped door request refuses before reading the body and leaves the server slot for others`() {
        rig.open(state, emptyList(), rig.config.copy(limits = ServerLimits(inflightTotal = 2, inflightPerPerson = 1)))
        val ada = rig.keyFor("ada@team.example")
        val bo = rig.keyFor("bo@team.example")

        val active = turnAsync(ada, HELD_BODY)
        assertTrue(held.tryAcquire(1, 10, TimeUnit.SECONDS), "first door turn never reached serve")

        val immediate = stalledUpload(ada)
        assertTrue(immediate?.contains(" 429 ") == true, "expected immediate 429 for capped person, got $immediate")

        val refused = turn(ada, "{not-valid-json")
        assertEquals(429, refused.statusCode(), refused.body())
        assertTrue("inflight_per_person = 1" in refused.body(), refused.body())

        val other = turn(bo, VALID_BODY)
        assertEquals(200, other.statusCode(), "other person must still be admitted: ${other.body()}")

        release.countDown()
        assertEquals(200, active.get(10, TimeUnit.SECONDS).statusCode())
    }
}

private class ParsingDoorStandIn(
    private val held: Semaphore,
    private val release: CountDownLatch,
) : TeamGateway {
    override suspend fun routed(
        call: ApplicationCall,
        voice: RefusalVoice,
        counting: Boolean,
        serves: ProviderFilter,
        mayInspectPending: ProviderFilter,
    ): RoutedTeamTurn? {
        val raw = call.receiveText()
        val parsed = JsonScalars.objectOrNull(Json, raw)
        if (parsed == null) {
            voice.refuse(call, HttpStatus.BAD_REQUEST, "the request body is not a JSON object")
            return null
        }
        val holdThis = parsed["hold"]?.jsonPrimitive?.content == "true"
        return object : RoutedTeamTurn {
            override val provider: String = "box"
            override val names: Set<String> = setOf("box", "claude-team")

            override suspend fun serve(meta: TeamTurnMeta) {
                if (holdThis) {
                    held.release()
                    withContext(Dispatchers.IO) { release.await() }
                }
                call.respondText(meta.notice ?: DOOR_ANSWER, ContentType.Application.Json)
            }
        }
    }

    override suspend fun models(call: ApplicationCall, voice: RefusalVoice, serves: ProviderFilter) {
        call.respondText("""{"data":[]}""", ContentType.Application.Json)
    }
}

private const val IMMEDIATE_REFUSAL_MS = 1_000
private const val VALID_BODY = """{"model":"box-model","max_tokens":8,"messages":[{"role":"user","content":"hi"}]}"""
private const val HELD_BODY =
    """{"model":"box-model","hold":"true","max_tokens":8,"messages":[{"role":"user","content":"hold"}]}"""
