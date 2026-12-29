// An error a provider's server puts on its stream beside the usage it billed, as an OpenAI-style client that did not
// ask for usage gets it, over real HTTP on loopback.
package splice.server

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

internal class ServerOpenAiErrorFrameTest {
    @TempDir lateinit var state: Path

    private val box = ScriptedBox("box")
    private var opened: OpenAiRig? = null

    @AfterEach
    fun stop() {
        opened?.close()
        box.stop()
    }

    @Test
    fun `an error that comes with usage reaches the client without it, and a frame of usage alone does not`() {
        val rig = OpenAiRig(state, ChatDialectUpstreams(box)).also { opened = it }
        val failed = """data: {"error":{"message":"bad"},"usage":{"prompt_tokens":7}}"""
        box.events = listOf(failed, USAGE_EVENT, DONE_EVENT)

        val heard = rig.stream(rig.keyFor("ola@example.com"), STREAMED_CHAT).map { it.second }

        assertEquals(listOf("""data: {"error":{"message":"bad"}}""", DONE_EVENT), heard)
    }
}
