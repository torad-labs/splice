// Which weights answered, on a real daemon (docs/specs/server-mode.md, "Named weights"). Two model servers offer one
// name with different weights, and a call names the weights it needs. It is asked both ways a caller reaches them: a
// chat completion the listener sends to the server itself, and a Claude Code turn relayed to the command's head, which
// translates the answer. The digests and words are invented.
package splice.app.server

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.io.TempDir
import splice.core.testing.TestPorts
import splice.core.util.LogSink
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.LockSupport

private val D = "a".repeat(64)
private val E = "b".repeat(64)

/** The ways a call reaches a model server: its path, and whether it asks for a stream. */
private enum class Way(val path: String, val streamed: Boolean) {
    CHAT("chat/completions", false),
    CHAT_STREAM("chat/completions", true),
    TURN("messages", false),
    TURN_STREAM("messages", true),
    ;

    val turn: Boolean get() = path == "messages"
}

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NamedWeightsDaemonTest {
    private val control = TestPorts.reserve()
    private val listen = TestPorts.reserve()
    private val http = HttpClient.newHttpClient()
    private val log = CopyOnWriteArrayList<String>()
    private var a = StampServer("gpu-a", TestPorts.reserve(), D)
    private val b = StampServer("gpu-b", TestPorts.reserve(), E)
    private lateinit var daemon: ServerModeDaemon
    private lateinit var key: String

    private fun toml(keyFile: Path) = """
        [daemon]
        control_port = $control

        [server]
        listen = "127.0.0.1:$listen"
        commands = ["claude-team", "claude-plain"]
        keepalive_seconds = 1

        [providers.box]
        dialect = "openai-chat"
        local = false
        model_stamp = true
        health_seconds = 1
        auth = { kind = "api-key", file = "$keyFile" }

        [[providers.box.models]]
        id = "$SHARED_ALIAS"
        context_window = 131072

        [[providers.box.upstreams]]
        name = "gpu-a"
        url = "http://127.0.0.1:${a.port}/v1"

        [[providers.box.upstreams]]
        name = "gpu-b"
        url = "http://127.0.0.1:${b.port}/v1"

        [heads.box]
        provider = "box"
        port = ${TestPorts.reserve()}
        discovery_prefix = "claude-box--"
        pinned_model = "$SHARED_ALIAS"
        [heads.box.claude]
        command = "claude-team"

        [providers.plain]
        dialect = "openai-chat"
        local = false
        base_url = "http://127.0.0.1:${a.port}/v1"
        auth = { kind = "api-key", file = "$keyFile" }

        [[providers.plain.models]]
        id = "$SHARED_ALIAS"
        context_window = 131072

        [heads.plain]
        provider = "plain"
        port = ${TestPorts.reserve()}
        discovery_prefix = "claude-plain--"
        pinned_model = "$SHARED_ALIAS"
        [heads.plain.claude]
        command = "claude-plain"
    """.trimIndent() + "\n"

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        val keyFile = Files.writeString(tmp.resolve("box.key"), "box-key")
        daemon = ServerModeDaemon(tmp, toml(keyFile), control, listen, log = LogSink { log += it })
        runBlocking { daemon.start() }
        key = daemon.command("key", "create", "--person", PERSON)
        await("the pool serves") { ask(Way.CHAT).statusCode() == 200 }
    }

    @AfterAll
    fun tearDown() {
        runBlocking { daemon.stop() }
        a.stop()
        b.stop()
        // A failed test may leave a stream unread, which close() would wait on without end.
        http.shutdownNow()
    }

    @BeforeEach
    fun fresh() {
        a.reset(D)
        b.reset(E)
        prefer(a)
    }

    private fun prefer(server: StampServer) {
        daemon.command("person", "set", PERSON, "--upstream", server.name)
    }

    private fun request(way: Way, pins: List<String>, command: String, session: String?): HttpRequest {
        val words = """"stream":${way.streamed},"messages":[{"role":"user","content":"hi"}]"""
        val body = """{"model":"$SHARED_ALIAS",${if (way.turn) "\"max_tokens\":64," else ""}$words}"""
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:$listen/$command/v1/${way.path}"))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $key")
            .header("X-Request-Id", "same-for-every-call")
            .apply { pins.forEach { header(PIN_HEADER, it) } }
            .apply { session?.let { header("x-claude-code-session-id", it) } }
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
    }

    private fun later(
        way: Way,
        vararg pins: String,
        command: String = "claude-team",
        session: String? = null,
    ): CompletableFuture<HttpResponse<String>> =
        http.sendAsync(request(way, pins.toList(), command, session), HttpResponse.BodyHandlers.ofString())

    private fun ask(way: Way, vararg pins: String, command: String = "claude-team", session: String? = null) =
        later(way, *pins, command = command, session = session).get(30, TimeUnit.SECONDS)

    /** Waits until [met], looking again every few milliseconds, for what a test just set in motion. */
    private fun await(what: String, met: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!met()) {
            check(System.nanoTime() < deadline) { "never happened: $what" }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20))
        }
    }

    private fun served(answer: HttpResponse<*>): List<String> = answer.headers().allValues(SERVED_HEADER)

    private fun assertWithheld(answer: HttpResponse<String>, code: String, served: String, about: String) {
        assertEquals(502, answer.statusCode(), "$about: ${answer.body()}")
        assertEquals(listOf(served), served(answer), about)
        assertTrue(code in answer.body(), "$about: ${answer.body()}")
        assertFalse(SECRET_WORD in answer.body() || "choices" in answer.body(), "$about: ${answer.body()}")
    }

    private fun each(ways: List<Way> = Way.entries, check: (Way) -> Unit) =
        assertAll(ways.map { way -> { fresh(); check(way) } })

    @Test
    fun `the weights a call names answer it, and the server is sent the digest and the model's name`() = each { way ->
        val answer = ask(way, D)
        assertEquals(200, answer.statusCode(), "$way: ${answer.body()}")
        assertEquals(listOf(D), served(answer), "$way")
        assertTrue(SECRET_WORD in answer.body(), "$way: ${answer.body()}")
        val asked = a.asked.single()
        assertEquals(listOf(D), asked.pins, "$way")
        assertEquals("\"$SHARED_ALIAS\"", Json.parseToJsonElement(asked.body).jsonObject["model"].toString())
        if (!way.turn) assertTrue(a.stamp!! in answer.body(), "the stamp goes on unchanged: ${answer.body()}")
    }

    @Test
    fun `other weights under the same name are a mismatch, also right after a match`() = each { way ->
        assertEquals(200, ask(way, D, session = "s-$way").statusCode(), "$way")
        prefer(b)
        assertWithheld(ask(way, D, session = "t-$way"), "model_mismatch", E, "$way")
        assertEquals(listOf(D), b.asked.single().pins, "$way: asked once, for D, with no retry")
        assertTrue(log.any { "requested=$D served=$E outcome=model_mismatch instance=gpu-b generation=3" in it })
    }

    @Test
    fun `new weights behind the same address are a mismatch`() = each { way ->
        assertEquals(200, ask(way, D, session = "r-$way").statusCode(), "$way")
        a.stop()
        a = StampServer("gpu-a", a.port, E)
        await("gpu-a answers again") { ask(Way.CHAT).statusCode() == 200 && a.asked.isNotEmpty() }
        assertWithheld(ask(way, D, session = "r-$way"), "model_mismatch", E, "$way")
    }

    @Test
    fun `no readable stamp is unknown, whatever the name, the request or a header says`() {
        val stamp = stampOf(D, "gpu-a")
        val unreadable = listOf(
            null,
            "null",
            "\"$D\"",
            stamp.replace("\"$D\"", "null"),
            stamp.replace(D, D.uppercase()),
            stamp.replace(D, D.dropLast(1)),
            stamp.replace("\"generation\":3,", ""),
            stamp.replace("\"generation\":3", "\"generation\":\"3\""),
            stamp.replace("rehearsal", "practice"),
            stamp.dropLast(1) + ",\"note\":1}",
            stamp.replace("\"model\":\"$D\"", "\"model\":\"$E\",\"model\":\"$D\""),
            "$stamp,\"stamp\":$stamp",
        )
        each { way ->
            unreadable.forEach { bad ->
                a.stamp = bad
                assertWithheld(ask(way, D), "model_unknown", "unknown", "$way with $bad")
            }
        }
    }

    @Test
    fun `a call that names no weights is answered as before, and told what the server reported`() = each { way ->
        val reported = ask(way)
        assertEquals(200, reported.statusCode(), "$way")
        assertEquals(listOf(D), served(reported), "$way")
        a.stamp = null
        val silent = ask(way)
        assertEquals(200, silent.statusCode(), "$way")
        assertEquals(listOf("unknown"), served(silent), "$way")
        assertTrue(SECRET_WORD in silent.body(), "$way")
        assertTrue(a.asked.all { it.pins.isEmpty() }, "$way")
    }

    @Test
    fun `a digest that is none, or sent twice, is refused before anything is sent`() = each { way ->
        listOf(listOf(D.uppercase()), listOf("a"), listOf("sha256:$D"), listOf(D, D), listOf("$D,$D")).forEach { pins ->
            val answer = ask(way, *pins.toTypedArray())
            assertEquals(400, answer.statusCode(), "$way $pins: ${answer.body()}")
        }
        assertTrue(a.asked.isEmpty() && b.asked.isEmpty(), "$way")
    }

    @Test
    fun `a provider that does not declare stamps is never sent a call that names its weights`() = each { way ->
        val answer = ask(way, D, command = "claude-plain")
        assertEquals(400, answer.statusCode(), "$way: ${answer.body()}")
        assertTrue(a.asked.isEmpty(), "$way")
        val plain = ask(way, command = "claude-plain")
        assertEquals(200, plain.statusCode(), "$way: ${plain.body()}")
        assertEquals(emptyList<String>(), served(plain), "$way")
    }

    @Test
    fun `a refusal by the server stays its refusal, with the weights unknown`() = each { way ->
        a.refuses = 404 to """{"error":{"message":"No such version.","type":"NotFoundError","code":404}}"""
        val plain = ask(way)
        val named = ask(way, D)
        assertEquals(plain.statusCode(), named.statusCode(), "$way: ${named.body()}")
        assertEquals(listOf("unknown"), served(named), "$way")
        assertFalse("model_unknown" in named.body(), "$way: ${named.body()}")
        if (!way.turn) {
            assertEquals(404, named.statusCode())
            assertEquals(a.refuses!!.second, named.body())
        }
    }

    @Test
    fun `comments and split pieces before the stamp are read through`() = each(STREAMS) { way ->
        val first = a.first()
        a.pieces = listOf(": hello\n\n", first.take(40), first.substring(40, 90), first.drop(90), WORD_PIECE, END_PIECE)
        val answer = ask(way, D)
        assertEquals(200, answer.statusCode(), "$way: ${answer.body()}")
        assertTrue(SECRET_WORD in answer.body(), "$way")
    }

    @Test
    fun `a stream whose first event proves nothing, or that ends before one, is unknown`() = each(STREAMS) { way ->
        val late = a.first()
        val streams = listOf(
            listOf("data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\"}\n\n", late, WORD_PIECE, END_PIECE),
            listOf("data: not json\n\n", late, WORD_PIECE, END_PIECE),
            listOf(WORD_PIECE, late, END_PIECE),
            listOf("data: [DONE]\n\n"),
            listOf(": only a comment\n\n"),
            emptyList(),
        )
        streams.forEach { pieces ->
            a.pieces = pieces
            assertWithheld(ask(way, D), "model_unknown", "unknown", "$way with $pieces")
        }
    }

    @Test
    fun `a stream that takes its word back ends with an error and no ending of its own`() = each(STREAMS) { way ->
        listOf(stampOf(E, "gpu-a") to "model_mismatch", "null" to "model_unknown").forEach { (stamp, code) ->
            val changed = """data: {"stamp":$stamp,"choices":[{"index":0,"delta":{"content":"after"}}]}""" + "\n\n"
            a.pieces = listOf(a.first(), WORD_PIECE, changed, END_PIECE)
            val answer = ask(way, D)
            assertEquals(200, answer.statusCode(), "$way")
            assertTrue(code in answer.body(), "$way: ${answer.body()}")
            val ended = listOf("[DONE]", "message_stop", "after").filter { it in answer.body() }
            assertEquals(emptyList<String>(), ended, "$way: ${answer.body()}")
        }
    }

    @Test
    fun `nothing goes out while the weights are unproved, not even a keepalive`() = each(STREAMS) { way ->
        val gate = CountDownLatch(1).also { a.gate = it }
        a.stamp = stampOf(E, "gpu-a")
        a.pieces = listOf(": waiting\n\n", a.first(), WORD_PIECE, END_PIECE)
        val headers = http.sendAsync(
            request(way, listOf(D), "claude-team", null),
            HttpResponse.BodyHandlers.ofInputStream(),
        )
        // Longer than the second a silent stream is opened after, and than the keepalive's interval.
        assertThrows(TimeoutException::class.java, { headers.get(3, TimeUnit.SECONDS) }, "$way")
        gate.countDown()
        assertEquals(502, headers.get(20, TimeUnit.SECONDS).statusCode(), "$way")
    }

    @Test
    fun `calls that run together keep their own evidence, though they share a request id`() = each(STREAMS) { way ->
        val gate = CountDownLatch(1).also { a.gate = it }
        a.pieces = listOf(": waiting\n\n", a.first(), WORD_PIECE, END_PIECE)
        val right = later(way, D)
        await("the first call arrives") { a.asked.isNotEmpty() }
        val wrong = later(way, E)
        await("the second call arrives") { a.asked.size == 2 }
        gate.countDown()
        assertEquals(200, right.get(20, TimeUnit.SECONDS).statusCode(), "$way")
        assertWithheld(wrong.get(20, TimeUnit.SECONDS), "model_mismatch", D, "$way")
    }

    @Test
    fun `a count of tokens, which splice makes itself, is refused to a call that names its weights`() {
        val body = """{"model":"$SHARED_ALIAS","messages":[{"role":"user","content":"hi"}]}"""
        val count = HttpRequest.newBuilder(
            URI.create("http://127.0.0.1:$listen/claude-team/v1/messages/count_tokens"),
        ).header("Authorization", "Bearer $key").header("Content-Type", "application/json").header(PIN_HEADER, D)
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        assertEquals(400, http.send(count, HttpResponse.BodyHandlers.ofString()).statusCode())
    }
}

private val STREAMS = listOf(Way.CHAT_STREAM, Way.TURN_STREAM)
private const val PERSON = "ola@example.com"
