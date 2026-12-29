// The transcript route's capture fallback through a real ControlServer, over HTTP with the mgmt key. A session whose
// transcript file is gone reads the request the trace kept for that session. `splice trace --session` takes a
// prefix, and the fallback once read through the same match, so the session `abc` was shown the newer conversation
// of `abc2`: another session's words under this session's name.
package splice.app.control.mount

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.ControlAuth
import splice.app.control.ControlRuntime
import splice.app.control.controlServerFor
import splice.app.control.fixture
import splice.core.perf.PerfSnapshot
import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.turn.TurnScope
import splice.core.util.WallClock
import splice.head.syntheticTraceStore
import splice.head.wire.ClientInbound
import splice.head.wire.TurnIdMint
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.storage.ActivityDays
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.io.AsyncFileIo
import java.nio.file.Files
import java.nio.file.Path

private const val CAPTURED_AT = 1_789_725_600_000L // 2026-09-18T10:00Z
private const val HEAD = "openrouter"
private const val ASKED = "capture-identity-session"
private const val LONGER = "$ASKED-2"
private const val TIMEOUT_MS = 10_000L

class SessionCaptureIdentityTest {
    @TempDir
    lateinit var tmp: Path

    private val traceDir: Path get() = tmp.resolve("trace")

    /** One finished turn of [session] in the head's trace, [after] ms into the day, whose request said [said]. */
    private fun capture(session: String, after: Long, said: String) {
        val clock = WallClock { CAPTURED_AT + after }
        val store = syntheticTraceStore(
            ActivityDays(traceDir, HEAD, 7, clock, true),
            HEAD,
            maxBodyChars = 1 shl 20,
            now = clock,
            ids = TurnIdMint { "turn-of-$session" },
        )
        val meta = TurnMeta(
            compact = false,
            reasoning = TurnReasoning(
                showReasoning = ReasoningDisplay.TEXT,
                effort = "medium",
                summary = null,
                budgetTokens = null,
            ),
            route = TurnRoute(
                stream = true,
                originalModel = "claude-$HEAD--m1",
                upstreamModel = "m1",
                clientMaxTokens = 8000,
            ),
            scope = TurnScope(sessionId = session),
        )
        val body = """{"model":"m1","messages":[{"role":"user","content":"$said"}]}"""
        store.begin(meta, ClientInbound("POST", "/v1/messages", emptyMap(), body))
            .finish("ok", PerfSnapshot(emptyMap(), emptyMap()))
        assertTrue(AsyncFileIo.drain(), "the file lane drained")
    }

    /** GET [ASKED]'s transcript from a real control plane whose registry holds [ASKED] on [HEAD], with no
     *  transcript file anywhere: the route has only the trace to read. The status and the body it answered. */
    private fun transcriptOfAsked(): Pair<Int, String> {
        val sessions = Files.createDirectories(tmp.resolve("sessions"))
        Files.writeString(sessions.resolve("1.json"), """{"pid":1,"sessionId":"$ASKED","updatedAt":$CAPTURED_AT}""")
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val mgmt = MgmtKey(paths)
        val control = controlServerFor(
            port = 0,
            heads = emptyMap(),
            config = ConfigService(paths),
            runtime = ControlRuntime(
                sessions = SessionRegistry(
                    sessionsDir = sessions,
                    routeOf = { SessionRoute.Head(HEAD) },
                    pidAlive = { true },
                    clock = { CAPTURED_AT },
                ),
            ),
            auth = ControlAuth(mgmtKey = mgmt, log = { }),
        )
        control.fixture.traceDir = traceDir
        runBlocking { control.start() }
        val client = HttpClient(CIO) { expectSuccess = false }
        try {
            return runBlocking {
                withTimeout(TIMEOUT_MS) {
                    val reply = client.get("http://127.0.0.1:${control.listeningPort}/api/sessions/$ASKED/transcript") {
                        header("Authorization", "Bearer ${mgmt.get()}")
                    }
                    reply.status.value to reply.bodyAsText()
                }
            }
        } finally {
            client.close()
            control.stop()
        }
    }

    private fun texts(body: String): List<String> =
        Json.parseToJsonElement(body).jsonObject.getValue("messages").jsonArray
            .map { it.jsonObject.getValue("text").jsonPrimitive.content }

    @Test
    fun `a session reads the request the trace kept for it, not the newer one of a longer session id`() {
        capture(ASKED, after = 0, said = "what the asked session said")
        capture(LONGER, after = 1_000, said = "what the longer session said")

        val (status, body) = transcriptOfAsked()

        assertEquals(200, status, body)
        assertEquals(listOf("what the asked session said"), texts(body))
    }

    @Test
    fun `a session the trace kept nothing for is not shown the request of a longer session id`() {
        capture(LONGER, after = 0, said = "what the longer session said")

        val (status, body) = transcriptOfAsked()

        assertEquals(404, status, body)
        assertEquals(
            Json.parseToJsonElement("""{"error":"no transcript for this session id"}"""),
            Json.parseToJsonElement(body),
        )
    }
}
