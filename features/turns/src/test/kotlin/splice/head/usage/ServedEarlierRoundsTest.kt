// A turn a listener relayed is recorded with the tokens it billed. A turn can ask its provider more than once, and one
// whose last answer named no tokens was recorded as if nothing was billed, although its own row held the tokens the
// earlier answer named.
package splice.head.usage

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.parse.AnthropicTurnBody
import splice.core.server.ServedTokens
import splice.core.server.ServedTurnBoard
import splice.core.server.TurnLoop
import splice.core.turn.ReasoningDisplay
import splice.core.turn.SERVED_TURN_HEADER
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.head.HeadDeps
import splice.head.HeadServer
import splice.head.SignedInAuth
import splice.head.TestResponsesProvider
import splice.head.awaitListening
import splice.head.headDeps
import splice.head.scripted.ClientReader
import splice.head.scripted.ClientRequest
import splice.head.scripted.ReplyScript
import splice.head.scripted.ScriptedProvider
import splice.head.scripted.VirtualTime
import splice.head.scripted.reply
import splice.upstream.BuiltTurn
import splice.upstream.Provider
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.RoundInterceptor
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

private const val RELAYED_TURN = "relayed-turn"
private const val RELAYED_MODEL = "relayed-model"
private const val NAMED_TOKENS = ",\"usage\":{\"input_tokens\":12}"

/** [base], asking it a second time in the same turn, as code mode does once a script it ran is answered. */
private class AskedTwice(private val base: Provider) : Provider by base {
    override fun buildTurn(body: AnthropicTurnBody, compact: Boolean, sessionId: String?): BuiltTurn =
        base.buildTurn(body, compact, sessionId).copy(
            roundInterceptor = RoundInterceptor { bodyJson, _, postRound ->
                val _ = postRound(bodyJson)
                postRound(bodyJson)
            },
        )
}

class ServedEarlierRoundsTest {
    private val time = VirtualTime(autoAdvance = true)
    private val provider = ScriptedProvider(time)
    private val board = ServedTurnBoard()

    @Test
    fun `a relayed turn is told the tokens of its first answer when the last one named none`(
        @TempDir tmp: Path,
    ) = runBlocking {
        provider.start()
        provider.script(reply { answer(NAMED_TOKENS) }, reply { answer("") })
        val ended = board.expect(RELAYED_TURN)
        val head = head(headDeps(tmp, seams = HeadDeps.HeadSeams(reports = HeadDeps.HeadReports(served = board))))
        try {
            head.start()
            awaitListening(head.port)
            ClientReader(head.port, "claude-relayed--$RELAYED_MODEL").use { client ->
                val answer = client.send(ClientRequest(headers = mapOf(SERVED_TURN_HEADER to RELAYED_TURN)))
                assertTrue(answer.completed, answer.describe())
            }
            val turn = ended.get(30, TimeUnit.SECONDS)
            assertEquals(2, provider.requests.size)
            assertEquals(ServedTokens(prompt = 12, cached = 0, completion = 0), turn.tokens)
        } finally {
            head.stop()
            provider.stop()
            time.close()
        }
    }

    @Test
    fun `a relayed turn that asked its provider twice is told both bills and that it was two rounds`(
        @TempDir tmp: Path,
    ) = runBlocking {
        provider.start()
        provider.script(reply { answer(NAMED_TOKENS) }, reply { answer(NAMED_TOKENS) })
        val ended = board.expect(RELAYED_TURN)
        val head = head(headDeps(tmp, seams = HeadDeps.HeadSeams(reports = HeadDeps.HeadReports(served = board))))
        try {
            head.start()
            awaitListening(head.port)
            ClientReader(head.port, "claude-relayed--$RELAYED_MODEL").use { client ->
                val answer = client.send(ClientRequest(headers = mapOf(SERVED_TURN_HEADER to RELAYED_TURN)))
                assertTrue(answer.completed, answer.describe())
            }
            val turn = ended.get(30, TimeUnit.SECONDS)
            assertEquals(ServedTokens(prompt = 24, cached = 0, completion = 0), turn.tokens)
            assertEquals(TurnLoop(rounds = 2), turn.loop)
        } finally {
            head.stop()
            provider.stop()
            time.close()
        }
    }

    /** A whole answer whose end carries [usage], the JSON that names its tokens, or nothing. */
    private fun ReplyScript.answer(usage: String) {
        responsesStart()
        responsesText("Done.")
        event("""{"type":"response.output_item.done","output_index":0}""")
        event(
            """{"type":"response.completed","response":""" +
                """{"id":"resp_scripted","status":"completed","output":[]$usage}}""",
        )
    }

    private fun head(deps: HeadDeps): HeadServer = HeadServer(
        provider = AskedTwice(
            TestResponsesProvider(
                tuning = ProviderTuning(
                    name = ProviderName(key = "relayed", label = "relayed"),
                    catalog = ModelCatalog(
                        discoveryPrefix = "claude-relayed--",
                        models = listOf(ModelEntry(RELAYED_MODEL, "Relayed", contextWindow = 200_000)),
                        defaultContextWindow = 200_000,
                    ),
                    pinnedModel = RELAYED_MODEL,
                    auth = SignedInAuth(),
                    locations = ProviderLocations(baseUrl = provider.baseUrl),
                    watchdog = WatchdogBudget(30.seconds, 30.seconds, 30.seconds),
                ),
                reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
            ),
        ),
        listenPort = 0,
        deps = deps,
    )
}
