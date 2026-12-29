// A person's commands while the operator changes their team and their own commands in one request
// (docs/specs/server-mode.md, F12): each turn meets the settings before the change or after it, never some of each.
package splice.server.routes

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.ServerTeams
import splice.server.ServerRig
import splice.server.StandInHead
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal class CommandAccessSnapshotTest {
    @TempDir lateinit var state: Path

    private val http = HttpClient.newHttpClient()
    private val rig = ServerRig()
    private val operator = Executors.newSingleThreadExecutor()

    private val head = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val answer = """{"type":"message","content":[{"type":"text","text":"from the box"}]}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }
        start()
    }

    @AfterEach
    fun stop() {
        operator.shutdownNow()
        rig.close()
        head.stop(0)
    }

    private fun turn(command: String, key: String): Int {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}/$command/v1/messages"))
            .header("Content-Type", "application/json")
            .header("x-api-key", key)
            .POST(HttpRequest.BodyPublishers.ofString(TURN_BODY))
            .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()
    }

    // Team core may use `claude-team` alone, and team open has no setting. Eve is on core by her domain with no commands
    // of her own, or on open with `claude-team` alone as her own: `claude-own` is refused her either way. Only her old
    // commands (none) read with her new team (open) would let her use it.
    @Test
    fun `a person moved to another team with commands of their own never uses what neither setting allows`() {
        val mode = rig.open(
            state,
            listOf(StandInHead(head.address.port), StandInHead(head.address.port, key = "own", command = OWN)),
            rig.config.copy(commands = listOf(TEAM, OWN), teams = ServerTeams(mapOf("team.example" to "core"))),
        )
        val core = Json.parseToJsonElement("""{"commands":["$TEAM"]}""").jsonObject
        assertInstanceOf(ServerAnswer.Done::class.java, runBlocking { mode.teamApi.set("core", core) })
        val eve = rig.keyFor(EVE)
        val moved = Json.parseToJsonElement("""{"team":"open","commands":["$TEAM"]}""").jsonObject
        val back = Json.parseToJsonElement("""{"team":null,"commands":null}""").jsonObject
        val done = AtomicBoolean(false)
        val changes = operator.submit {
            while (!done.get()) {
                runBlocking {
                    assertInstanceOf(ServerAnswer.Done::class.java, mode.personApi.set(EVE, moved))
                    assertInstanceOf(ServerAnswer.Done::class.java, mode.personApi.set(EVE, back))
                }
            }
        }

        try {
            repeat(TURNS) { assertEquals(403, turn(OWN, eve), "turn $it") }
        } finally {
            done.set(true)
        }
        changes.get()
    }
}

private const val EVE = "eve@team.example"
private const val TEAM = "claude-team"
private const val OWN = "claude-own"
private const val TURN_BODY = """{"model":"team-model","max_tokens":8,"messages":[{"role":"user","content":"hi"}]}"""

// Enough turns to cross many of the operator's changes; each is a loopback request refused before any head.
private const val TURNS = 300
