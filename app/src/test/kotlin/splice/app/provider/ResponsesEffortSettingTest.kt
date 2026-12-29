// Oct 28: summary is detailed and effort high by default, both configurable by users in the console and in the toml
// file, and Claude Code's own picks count for all heads and all adapters, always: both, not one or the other. So a Responses head sends the effort Claude
// Code picked when its request names one (/effort, --effort, its settings), and only a request that names none falls
// to the setting in splice.toml (or the console, which writes the same layers), else high. Summary is detailed unless
// a setting says otherwise.
//
// These build the hand-written API-key OpenAI Responses head from splice.toml the way the daemon builds it, its knobs
// read through the same layers (TopologyKnobLayer for [defaults], [heads.<key>.overrides] per head), point it at a
// scripted backend, and send it a request the way Claude Code does, with or without an effort of its own.
package splice.app.provider

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

private const val HEAD_MEDIUM = "[heads.$SETTING_HEAD.overrides]\neffort = \"medium\""
private const val DEFAULTS_LOW_CONCISE = "[defaults]\neffort = \"low\"\nsummary = \"concise\""

class ResponsesEffortSettingTest {

    @Test
    fun `a Responses head sends the effort Claude Code picked, over the head's own setting`(@TempDir root: Path) =
        runBlocking {
            val reasoning = EffortRig.reasoningSent(root, HEAD_MEDIUM, picked = "low")
            assertEquals("low", reasoning?.str("effort"), "Claude Code's own pick rides over splice.toml's")
        }

    @Test
    fun `a Responses head with no setting sends high effort and a detailed summary when Claude Code picked none`(
        @TempDir root: Path,
    ) = runBlocking {
        val reasoning = EffortRig.reasoningSent(root, "", picked = null)
        assertEquals("high", reasoning?.str("effort"), "splice's default effort is high")
        assertEquals("detailed", reasoning?.str("summary"), "splice's default summary is detailed")
    }

    @Test
    fun `a Responses head sends the effort its own overrides set when Claude Code picked none`(@TempDir root: Path) =
        runBlocking {
            val reasoning = EffortRig.reasoningSent(root, HEAD_MEDIUM, picked = null)
            assertEquals("medium", reasoning?.str("effort"), "the head's own effort rides")
        }

    @Test
    fun `a Responses head sends the effort and summary splice toml's defaults set when Claude Code picked none`(
        @TempDir root: Path,
    ) = runBlocking {
        val reasoning = EffortRig.reasoningSent(root, DEFAULTS_LOW_CONCISE, picked = null)
        assertEquals("low", reasoning?.str("effort"), "[defaults] effort reaches a head with none of its own")
        assertEquals("concise", reasoning?.str("summary"), "[defaults] summary reaches every head")
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.content
}

private object EffortRig {
    /** The reasoning block the head's one request carried, with [settings] written into its splice.toml and Claude
     *  Code's own effort [picked], or none. */
    suspend fun reasoningSent(root: Path, settings: String, picked: String?): JsonObject? {
        val outputConfig = picked?.let { """"output_config":{"effort":"$it"},""" }.orEmpty()
        val body = ResponsesSettingRig.requestSent(
            root,
            settings,
            """{"model":"claude-synthetic--gpt-synthetic","stream":true,"max_tokens":1024,""" +
                """"thinking":{"type":"adaptive","display":"summarized"},""" + outputConfig +
                """"messages":[{"role":"user","content":"Send the synthetic effort probe."}]}""",
        )
        return body["reasoning"] as? JsonObject
    }
}
