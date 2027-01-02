// What the console reads as a WebSocket turn's silence: every event the provider sends ends it, also one its dialect says
// nothing about to the client.
package splice.head.turn

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.Credentials
import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.core.turn.WatchdogBudget
import splice.core.util.ElapsedClock
import splice.dialect.responses.ReasoningSettings
import splice.head.HeadDeps
import splice.head.HeadServer
import splice.head.SignedInAuth
import splice.head.TestResponsesProvider
import splice.head.awaitListening
import splice.head.codexLiveRoutes
import splice.head.headDeps
import splice.head.sessionClient
import splice.head.solCatalog
import splice.upstream.Provider
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.WsRound
import splice.upstream.WsRoundAbort
import splice.upstream.WsRoundRunner
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

private val ANSWER = listOf(
    """{"type":"response.created","response":{"id":"r1"}}""",
    """{"type":"response.output_item.added","output_index":0,"item":{"type":"message","role":"assistant"}}""",
    """{"type":"response.content_part.added","output_index":0,"content_index":0,""" +
        """"part":{"type":"output_text","text":""}}""",
    """{"type":"response.output_text.delta","output_index":0,"content_index":0,"delta":"after the pulses"}""",
    """{"type":"response.completed","response":{"status":"completed",""" +
        """"usage":{"input_tokens":1,"output_tokens":1}}}""",
)

class LiveTurnWebSocketIdleTest {
    /** Every round's socket sends [events]. */
    private class PulsingRunner(private val events: Flow<JsonObject>) : WsRoundRunner {
        override suspend fun attempt(
            bodyJson: String,
            meta: TurnMeta,
            turnHeaders: Map<String, String>,
            creds: Credentials,
        ): WsRound = WsRound(events, WsRoundAbort { })

        override fun isFailureTerminal(event: JsonObject): Boolean = false
        override fun roundEnded(meta: TurnMeta, ok: Boolean) = Unit
        override fun roundBypassed(meta: TurnMeta) = Unit
    }

    private class PulsingProvider(private val inner: Provider, override val wsRunner: WsRoundRunner) :
        Provider by inner

    private fun provider(events: Flow<JsonObject>): Provider = PulsingProvider(
        TestResponsesProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = "codex", label = "claudex"),
                catalog = solCatalog(),
                pinnedModel = "gpt-5.6-sol",
                auth = SignedInAuth(),
                locations = ProviderLocations(baseUrl = "http://127.0.0.1:9"),
                watchdog = WatchdogBudget(30.seconds, 30.seconds, 60.seconds),
            ),
            reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
        ),
        PulsingRunner(events),
    )

    @Test
    fun `each event a socket sends ends the turn's silence, also one the client never hears of`(@TempDir tmp: Path) =
        runBlocking {
            val now = AtomicLong(1_000L)
            val clock = ElapsedClock(now::get)
            val turns = LiveTurns(clock)
            val routes = codexLiveRoutes(turns)
            fun idle(): Long = Json.parseToJsonElement(routes.live("codex").body)
                .jsonObject.getValue("turns").jsonArray.single().jsonObject.getValue("idle_ms").jsonPrimitive.long
            val silences = CopyOnWriteArrayList<Long>()
            val events = flow {
                repeat(2) {
                    now.addAndGet(500L)
                    emit(Json.parseToJsonElement("""{"type":"provider.pulse"}""").jsonObject)
                    silences += idle()
                }
                now.addAndGet(25L)
                silences += idle()
                ANSWER.forEach { emit(Json.parseToJsonElement(it).jsonObject) }
            }
            val deps = headDeps(tmp, seams = HeadDeps.HeadSeams(clock = clock))
            val head = HeadServer(
                provider(events),
                listenPort = 0,
                deps = deps.copy(traffic = deps.traffic.copy(liveTurns = turns)),
            )
            head.start()
            try {
                awaitListening(head.port)
                val answer = sessionClient().use { client ->
                    client.post("http://127.0.0.1:${head.port}/v1/messages") {
                        setBody(
                            """{"model":"claude-codex--gpt-5.6-sol","stream":true,"max_tokens":100,""" +
                                """"messages":[{"role":"user","content":"hi"}]}""",
                        )
                    }.bodyAsText()
                }

                assertTrue("after the pulses" in answer, answer)
                assertEquals(listOf(0L, 0L, 25L), silences, "each pulse ended it, and it runs on after the last")
            } finally {
                head.stop()
            }
        }
}
