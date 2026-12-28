package splice.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.pool.UpstreamPool
import splice.core.server.UpstreamSignal
import splice.core.server.UpstreamState
import splice.core.server.UpstreamStateReading
import splice.core.topology.ServerLimits
import splice.core.topology.ServerState
import splice.core.topology.UpstreamConfig
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.server.pool.PoolMemberObservation
import splice.server.pool.PoolModelRow
import splice.server.pool.PoolObservation
import splice.server.relay.ChatAsk
import splice.server.relay.ChatBodyLimits
import splice.server.relay.ChatEndpoint
import splice.server.relay.ChatServer
import splice.server.relay.HeadUpstreams
import splice.server.relay.ProviderChat
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch

internal class ServerOpenAiAdmissionTest {
    @TempDir
    lateinit var state: Path

    private val wire = ObservedChatWire()
    private val rig = ServerRig(upstreams = wire, gateway = CatalogStandIn())
    private val http = HttpClient.newHttpClient()
    private lateinit var key: String

    @AfterEach
    fun stop() {
        http.close()
        rig.close()
        wire.box.stop()
    }

    @Test
    fun `all down returns the pool diagnostic and retry time before body or roster checks`() {
        start()
        wire.health(false)
        for (reply in listOf(chat(), chat(OVERSIZED), ask("models"), ask("models/team-model"))) {
            assertRetry(reply, RETRY_SECONDS, "gpu-a", "gpu-b")
        }
    }

    @Test
    fun `external starting takes precedence over a down pool and an oversized request`() {
        start(external = ServerState(file = "state", retryAfterStarting = STARTING_SECONDS))
        wire.health(false)
        wire.signal = UpstreamStateReading(UpstreamSignal(UpstreamState.Starting, "Loading the box"))
        assertRetry(chat(), STARTING_SECONDS, "Loading the box")
        assertRetry(chat(OVERSIZED), STARTING_SECONDS, "Loading the box")
    }

    @Test
    fun `an unwritable ledger refuses a pooled turn before using its body or roster`() {
        start()
        wire.health(true)
        val ledger = Files.writeString(state.resolve("server/ledger.jsonl"), "")
        val original = Files.getPosixFilePermissions(ledger)
        Files.setPosixFilePermissions(ledger, PosixFilePermissions.fromString("r--r--r--"))
        try {
            val refused = chat(OVERSIZED)
            assertEquals(500, refused.statusCode(), refused.body())
            assertTrue("ledger" in refused.body(), refused.body())
        } finally {
            Files.setPosixFilePermissions(ledger, original)
        }
    }

    @Test
    fun `partial coverage is retryable but a known empty pool does not serve the requested model`() {
        start()
        wire.health(true)
        wire.rows = mapOf("gpu-a" to emptyList())
        assertRetry(chat(), RETRY_SECONDS, "model availability")
        assertRetry(ask("models/team-model"), RETRY_SECONDS, "model availability")

        wire.rows = mapOf("gpu-a" to emptyList(), "gpu-b" to emptyList())
        val empty = ask("models")
        assertEquals(200, empty.statusCode(), empty.body())
        val listed = Json.parseToJsonElement(empty.body()).jsonObject
        assertEquals("list", listed.getValue("object").jsonPrimitive.content)
        assertEquals(emptyList<JsonElement>(), listed.getValue("data").jsonArray)
        assertEquals(404, chat().statusCode())
        assertEquals(404, ask("models/team-model").statusCode())

        // The list holds the catalog's models a member lists now, and each is one a completion runs on.
        wire.rows = mapOf("gpu-a" to listOf(MODEL), "gpu-b" to emptyList())
        val rows = Json.parseToJsonElement(ask("models").body()).jsonObject.getValue("data").jsonArray
        assertEquals(listOf(catalogRows.first()), rows.map { it.jsonObject })
        assertEquals(200, ask("models/team-model").statusCode())
        assertEquals(404, ask("models/team%2Fcoder-32b").statusCode())
        assertEquals(200, chat().statusCode())
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `the total cap refuses a new body while an admitted native stream finishes whole`() {
        val release = CountDownLatch(1)
        wire.box.afterFirst = release
        start(limits = ServerLimits(inflightTotal = 1))
        wire.health(true)
        wire.rows = mapOf("gpu-a" to listOf(MODEL))
        val active = http.send(request("chat/completions", STREAMED_CHAT), HttpResponse.BodyHandlers.ofInputStream())
        active.body().use { stream ->
            try {
                assertEquals(200, active.statusCode())
                val refused = chat(OVERSIZED)
                assertEquals(429, refused.statusCode(), refused.body())
                assertTrue("inflight_total" in refused.body(), refused.body())
            } finally {
                release.countDown()
            }
            assertTrue(stream.readAllBytes().decodeToString().trimEnd().endsWith("data: [DONE]"))
        }
        assertEquals(413, chat(OVERSIZED).statusCode())
        assertEquals(200, chat().statusCode())
    }

    @Test
    fun `a capped person's stalled upload does not occupy another person's place`() {
        val release = CountDownLatch(1)
        wire.box.afterFirst = release
        start(limits = ServerLimits(inflightTotal = 2, inflightPerPerson = 1))
        wire.health(true)
        wire.rows = mapOf("gpu-a" to listOf(MODEL))
        val otherKey = rig.keyFor("another")
        val active = http.send(request("chat/completions", STREAMED_CHAT), HttpResponse.BodyHandlers.ofInputStream())
        active.body().use { stream ->
            try {
                assertEquals(200, active.statusCode())
                val oversized = chat(OVERSIZED)
                Socket("127.0.0.1", rig.port).use { upload ->
                    val immediate = stalledUpload(upload)
                    val request = request("chat/completions", CHAT, otherKey)
                    val other = http.send(request, HttpResponse.BodyHandlers.ofString())
                    assertEquals(200, other.statusCode(), other.body())
                    assertTrue(immediate?.contains(" 429 ") == true, "expected immediate 429, got $immediate")
                }
                assertEquals(429, oversized.statusCode(), oversized.body())
                assertTrue("inflight_per_person" in oversized.body(), oversized.body())
            } finally {
                release.countDown()
            }
            assertTrue(stream.readAllBytes().decodeToString().trimEnd().endsWith("data: [DONE]"))
        }
    }

    @Test
    fun `unplaceable and malformed turns return both places without spending a request`() {
        start(limits = ServerLimits(inflightTotal = 1, inflightPerPerson = 1, rpmPerPerson = 1))
        wire.health(true)
        wire.rows = mapOf("gpu-a" to listOf(MODEL), "gpu-b" to emptyList())
        assertEquals(404, chat(CHAT.replace("team-model", "unlisted")).statusCode())
        assertEquals(400, chat("{").statusCode())
        assertEquals(200, chat().statusCode())
        val spent = chat()
        assertEquals(429, spent.statusCode(), spent.body())
        assertTrue("rpm_per_person" in spent.body(), spent.body())
    }

    private fun stalledUpload(socket: Socket): String? {
        val head = "POST /box/v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1\r\n" +
            "Authorization: Bearer $key\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${CHAT.length}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write((head + CHAT.take(1)).encodeToByteArray())
            flush()
        }
        socket.soTimeout = IMMEDIATE_REFUSAL_MS
        return try {
            socket.getInputStream().bufferedReader().readLine()
        } catch (failure: SocketTimeoutException) {
            HandledFailures.record("server_openai_admission_test.stalled_upload_timeout", failure)
            null
        }
    }

    private fun start(external: ServerState? = null, limits: ServerLimits = ServerLimits()) {
        rig.open(state, emptyList(), rig.config.copy(commands = listOf("box"), state = external, limits = limits))
        key = rig.keyFor("someone")
    }

    private fun chat(body: String = CHAT): HttpResponse<String> = ask("chat/completions", body)

    private fun ask(path: String, body: String? = null): HttpResponse<String> =
        http.send(request(path, body), HttpResponse.BodyHandlers.ofString())

    private fun request(path: String, body: String?, callerKey: String = key): HttpRequest {
        val publisher = body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}/box/v1/$path"))
            .method(if (body == null) "GET" else "POST", publisher)
            .header("Authorization", "Bearer $callerKey")
            .header("Content-Type", "application/json")
            .build()
    }

    private fun assertRetry(reply: HttpResponse<String>, seconds: Int, vararg words: String) {
        assertEquals(503, reply.statusCode(), reply.body())
        assertEquals(seconds.toString(), reply.headers().firstValue("Retry-After").orElse(null), reply.body())
        assertTrue(words.all { it in reply.body() }, reply.body())
    }
}

private class ObservedChatWire : HeadUpstreams {
    val box = ScriptedBox("box")
    private val pool = UpstreamPool(
        "box",
        listOf(UpstreamConfig("gpu-a", box.base), UpstreamConfig("gpu-b", box.base)),
        LogSink { },
        recheckSeconds = RETRY_SECONDS.toLong(),
    )
    private val chat = object : ChatServer by BoxServer(box.base) {
        override fun chat(sent: ByteArray): ChatAsk {
            val parsed = JsonScalars.objectOrNull(Json, sent.decodeToString())
            return ChatAsk(
                sent,
                UsageHidden().takeIf { parsed?.get("stream")?.toString() == "true" },
                model = parsed?.get("model")?.jsonPrimitive?.content,
            )
        }
    }

    @Volatile
    var rows: Map<String, List<PoolModelRow>> = emptyMap()

    @Volatile
    var signal = UpstreamStateReading()

    fun health(up: Boolean) {
        pool.probeStates.forEach { pool.checked(it.identity, healthy = up, said = "test health") }
    }

    override fun ofProvider(provider: String): UpstreamPool? = pool.takeIf { provider == "box" }

    override fun availability(): UpstreamStateReading = signal

    override fun modelSnapshot(provider: String): PoolObservation? = ofProvider(provider)?.let {
        val current = rows
        PoolObservation(
            provider,
            it.probeStates.map { item -> PoolMemberObservation(item, current[item.identity.config.name]) },
        )
    }

    override fun providerChat(provider: String): ProviderChat? = if (provider == "box") {
        ProviderChat(ChatEndpoint(chat, emptyList()) { ChatBodyLimits(BODY_CAP, 5_000) }, setOf("box"))
    } else {
        null
    }
}

private const val IMMEDIATE_REFUSAL_MS = 1_000
private const val STARTING_SECONDS = 29
private const val RETRY_SECONDS = 17
private const val BODY_CAP = 512
private val OVERSIZED = "x".repeat(BODY_CAP + 1)
private val MODEL = PoolModelRow("team-model")
