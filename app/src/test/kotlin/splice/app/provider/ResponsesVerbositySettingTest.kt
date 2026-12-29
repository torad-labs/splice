// Fix 5 (Oct 27, artifacts/responses-gaps-2026-10-27/goals.md): a person sets the verbosity of any Responses head in
// splice.toml, as Codex's model_verbosity, and a head with no setting sends what it sends today. Codex sends the
// setting as the request's text.verbosity (codex-rs core/src/client.rs, model_verbosity before the model's default).
//
// These build the hand-written API-key OpenAI Responses head from splice.toml the way the daemon builds it, its knobs
// read through the same layers (TopologyKnobLayer for [defaults], [heads.<key>.overrides] per head), point it at a
// scripted backend, and send it a request the way Claude Code does.
package splice.app.provider

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ResponsesVerbositySettingTest {

    @Test
    fun `the API-key OpenAI Responses head sends the verbosity its own overrides set`(@TempDir root: Path) =
        runBlocking {
            val sent = VerbosityRig.verbositySent(root, "[heads.$SETTING_HEAD.overrides]\nverbosity = \"high\"")
            assertEquals("high", sent, "the head's [heads.$SETTING_HEAD.overrides] verbosity rides its request")
        }

    @Test
    fun `an API-key OpenAI Responses head with no setting sends no verbosity, as it does today`(@TempDir root: Path) =
        runBlocking {
            assertNull(VerbosityRig.verbositySent(root, ""), "no setting, no text.verbosity")
        }
}

private object VerbosityRig {
    /** The text.verbosity the head's one request carried, with [settings] written into its splice.toml. */
    suspend fun verbositySent(root: Path, settings: String): String? {
        val body = ResponsesSettingRig.requestSent(
            root,
            settings,
            """{"model":"claude-synthetic--gpt-synthetic","stream":true,"max_tokens":1024,""" +
                """"messages":[{"role":"user","content":"Send the synthetic verbosity probe."}]}""",
        )
        return ((body["text"] as? JsonObject)?.get("verbosity") as? JsonPrimitive)?.content
    }
}
