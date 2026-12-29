// NEW: WHO GETS ITS EARLIER REASONING BACK, decided at the assembly point (2026-10-23: reasoning is passed back for
// self-served heads such as glm and qwen).
//
// A self-served head is a local runtime (llama-server here): its chat template renders each earlier assistant turn's
// reasoning_content inside that turn's think block, so sending it back is how the model reads the history it wrote.
// A hosted vendor on this dialect keeps its request unchanged, because some refuse reasoning_content in input
// messages. `local` is the topology's own reading (LocalProviderRule plus the local= override).
package splice.app.provider

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.topology.QuirksConfig

class LocalReasoningReplayTest {

    private fun replays(
        baseUrl: String,
        local: Boolean? = null,
        replayReasoning: Boolean? = null,
    ): Boolean = chatQuirksOf(
        baseUrl,
        "api-key",
        local,
        QuirksConfig(replayReasoning = replayReasoning),
    ).reasoning.replayReasoning

    @Test
    fun `a self-served runtime gets its earlier reasoning back`() {
        assertEquals(true, replays("http://127.0.0.1:8102/v1"))
        assertEquals(true, replays("http://localhost:11434/v1"))
    }

    @Test
    fun `the explicit replay setting wins over the runtime's location`() {
        assertEquals(false, replays("http://127.0.0.1:8102/v1", replayReasoning = false))
        assertEquals(true, replays("https://api.example.com/v1", replayReasoning = true))
    }

    @Test
    fun `the provider's own local flag decides, not the shape of its base_url`() {
        assertEquals(false, replays("http://127.0.0.1:8102/v1", local = false))
        assertEquals(true, replays("http://192.168.1.50:8000/v1", local = true))
    }
}
