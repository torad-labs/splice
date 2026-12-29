// When a model first spoke, as the ledger row of an OpenAI-style client's completion says it (`ttft_ms`), over real
// HTTP on loopback with the chat dialect itself reading the answer.
package splice.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

internal class ServerOpenAiFirstWordTest {
    @TempDir lateinit var state: Path

    private val box = ScriptedBox("box")
    private var opened: OpenAiRig? = null

    @AfterEach
    fun stop() {
        opened?.close()
        box.stop()
    }

    private fun serve(): OpenAiRig = OpenAiRig(state, ChatDialectUpstreams(box)).also { opened = it }

    /** Whether each of the ledger's rows says when the model first spoke, once it holds [count]; it writes each a moment
     *  after its answer ends, with a null for a model that said nothing. */
    private fun heard(rig: OpenAiRig, count: Int): List<Boolean> {
        val ledger = state.resolve("server").resolve("ledger.jsonl")
        fun written() = if (Files.exists(ledger)) Files.readAllLines(ledger).filter(String::isNotBlank) else emptyList()
        rig.await("the completions' rows") { written().size == count }
        return written().map { Json.parseToJsonElement(it).jsonObject.getValue("ttft_ms") != JsonNull }
    }

    @Test
    fun `a whole answer beside a null delta is heard`() {
        val rig = serve()
        box.response = """{"choices":[{"delta":null,"message":{"content":"ok"}}],"usage":{"prompt_tokens":7}}"""

        assertEquals(200, rig.chat(rig.keyFor("ola@example.com"), CHAT).statusCode())

        assertEquals(listOf(true), heard(rig, count = 1))
    }

    @Test
    fun `reasoning is the model speaking under every name the head reads it by, and a silent answer is not`() {
        val rig = serve()
        val key = rig.keyFor("ola@example.com")
        for (field in listOf("reasoning_content", "reasoning", "thinking", "reasoning_text", "role")) {
            box.events = listOf("""data: {"choices":[{"index":0,"delta":{"$field":"plan"}}]}""", DONE_EVENT)
            assertEquals(box.events, rig.stream(key, STREAMED_CHAT).map { it.second })
        }

        assertEquals(listOf(true, true, true, true, false), heard(rig, count = 5))
    }
}
