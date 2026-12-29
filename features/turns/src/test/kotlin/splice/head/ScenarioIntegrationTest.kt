// PORT-OF: the streaming scenario assertions from server/test/codex-proxy.test.mjs @ pre-public-port-baseline,
// driven end-to-end over real HTTP: CIO client -> mock upstream -> sseJsonEvents -> machine.
// idle/prefill/drip/refresh scenarios are exercised with the watchdog/gate/auth wiring at
// P3-HEAD (they need the full turn pipeline); this suite pins the reader+machine composition.
package splice.head

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import splice.core.failure.ClientWire
import splice.core.failure.FailureCause
import splice.core.turn.ErrorType
import splice.core.turn.TurnOutcome
import splice.dialect.responses.responsesTestTranslator
import splice.upstream.sse.SseReader

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ScenarioIntegrationTest {

    private val mock = MockChatGptUpstream()
    private val client = HttpClient(CIO)

    @AfterAll
    fun tearDown() {
        client.close()
        mock.stop()
    }

    private fun translator(emit: Boolean = false) = responsesTestTranslator(
        emitEncryptedReasoning = emit,
        encode = { "env:${it["id"]?.jsonPrimitive?.content}" },
    )

    private fun drive(scenario: String, replay: Boolean = false): Pair<TurnOutcome, RecordingSink2> {
        var outcome: TurnOutcome? = null
        val sink = RecordingSink2()
        runTest {
            client.preparePost("${mock.baseUrl}/responses") {
                setBody("""{"model":"m","instructions":"You are a test. SCENARIO:$scenario","input":[]}""")
            }.execute { resp ->
                val events = SseReader().sseJsonEvents(resp.bodyAsChannel())
                outcome = translator(replay).driveTurn(events, sink)
            }
        }
        return outcome!! to sink
    }

    @Test
    fun `multipart - one thinking block, paragraph join, then text`() {
        val (outcome, sink) = drive("multipart")
        val s = outcome as TurnOutcome.Success
        assertEquals("Part one.\n\nPart two.", s.text.thinkingText)
        assertEquals("Answer text.", s.text.bodyText)
        assertEquals(1, sink.opens.count { it == "thinking" })
        assertEquals(1, sink.opens.count { it == "text" })
        assertEquals(10, s.usage.inputTokens)
    }

    @Test
    fun `toolcall - eager open, args assembled on one index`() {
        val (outcome, sink) = drive("toolcall")
        assertTrue((outcome as TurnOutcome.Success).hasToolUse)
        // The block opens before its first argument, and both arguments go to it.
        assertEquals(listOf("open get_thing" to 0, """{"a":""" to 0, "1}" to 0), sink.toolFrames)
    }

    @Test
    fun `failed - honest classified failure`() {
        val (outcome, _) = drive("failed")
        val f = outcome as TurnOutcome.Failure
        assertEquals(ErrorType.API_ERROR, ClientWire.ownType(f.cause))
        assertTrue(f.evidence.message.contains("boom upstream"))
    }

    // Failure-handling slice 3: the head's reader reads the overflow as the kind it is, and the line Claude Code
    // compacts on is written from that kind (ProviderSentences), where the shared classifier rewrote the evidence's
    // words to "prompt is too long". The evidence keeps the provider's own words, for the journal.
    @Test
    fun `overflow_sse - an in-stream overflow is a prompt that is too long`() {
        val (outcome, _) = drive("overflow_sse")
        val f = outcome as TurnOutcome.Failure
        assertInstanceOf(FailureCause.Provider.TooLong::class.java, f.cause, "${f.cause}")
        assertEquals(ErrorType.INVALID_REQUEST, ClientWire.ownType(f.cause))
        assertTrue(f.evidence.message.contains("exceeds the context window"), f.evidence.message)
    }

    @Test
    fun `truncated - overloaded failure, never a clean end`() {
        val (outcome, _) = drive("truncated")
        val f = outcome as TurnOutcome.Failure
        assertEquals(ErrorType.OVERLOADED, ClientWire.ownType(f.cause))
        assertTrue(f.evidence.message.contains("truncated"))
    }

    @Test
    fun `nonstream_tool - multibyte split inside the checkmark decodes intact via harvest`() {
        val (outcome, _) = drive("nonstream_tool")
        val s = outcome as TurnOutcome.Success
        assertEquals("héllo — ✓ done", s.text.bodyText)
        assertTrue(s.text.thinkingText.startsWith("Because reasons"))
    }

    @Test
    fun `compactish - thinking-only turn leaves text empty for the promote step`() {
        val (outcome, _) = drive("compactish")
        val s = outcome as TurnOutcome.Success
        assertTrue(s.text.thinkingText.contains("Goal: port the proxy"))
        assertEquals("", s.text.bodyText)
        assertEquals(false, s.text.emittedText)
    }

    @Test
    fun `replaystream - readable reasoning stays visible without opaque carriers`() {
        val (outcome, sink) = drive("replaystream", replay = true)
        val success = outcome as TurnOutcome.Success
        assertEquals("Long enough reasoning summary to mirror into text.", success.text.thinkingText)
        assertEquals("answer", success.text.bodyText)
        assertTrue(sink.redacted.isEmpty())
        assertEquals(listOf("thinking", "text"), sink.opens)
    }

    @Test
    fun `replaystream - opaque carriers stay hidden with legacy emission disabled`() {
        val (outcome, sink) = drive("replaystream", replay = false)
        assertTrue(outcome is TurnOutcome.Success)
        assertTrue(sink.redacted.isEmpty())
    }

    @Test
    fun `bigout - usage rides through for the clamp step`() {
        val (outcome, _) = drive("bigout")
        assertEquals(200_000, (outcome as TurnOutcome.Success).usage.outputTokens)
    }
}

class RecordingSink2 : splice.upstream.sse.WireSink {
    val opens = mutableListOf<String>()
    val jsonDeltas = mutableListOf<String>()
    val redacted = mutableListOf<String>()

    /** Each tool block's opening and argument fragments, in the order sent, with the index of the block they went to. */
    val toolFrames = mutableListOf<Pair<String, Int>>()
    private var next = 0

    override suspend fun openText(): splice.core.index.WireBlockIndex {
        opens.add("text")
        return splice.core.index.WireBlockIndex(next++)
    }

    override suspend fun openThinking(): splice.core.index.WireBlockIndex {
        opens.add("thinking")
        return splice.core.index.WireBlockIndex(next++)
    }

    override suspend fun openTool(id: String, name: String): splice.core.index.WireBlockIndex {
        opens.add("tool:$name")
        toolFrames.add("open $name" to next)
        return splice.core.index.WireBlockIndex(next++)
    }

    override suspend fun textDelta(index: splice.core.index.WireBlockIndex, text: String) = Unit

    override suspend fun thinkingDelta(index: splice.core.index.WireBlockIndex, thinking: String) = Unit

    override suspend fun inputJsonDelta(index: splice.core.index.WireBlockIndex, partialJson: String) {
        jsonDeltas.add(partialJson)
        toolFrames.add(partialJson to index.value)
    }

    override suspend fun closeBlock(index: splice.core.index.WireBlockIndex) = Unit

    override suspend fun closeAll() = Unit

    override suspend fun addTextBlock(text: String) = Unit

    override suspend fun addRedactedThinking(data: String) {
        redacted.add(data)
    }
}
