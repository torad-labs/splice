// NEW: a Codex model the BACKEND marks `tool_mode = "code_mode_only"` runs on the one-`exec` surface
// without being named in a list. gpt-6.1-sol shipped on 2026-09-29 marked so and would have run with direct
// tools (2026-09-28's break: 98% direct calls, 1.6% exec) but for a hand edit of `code_mode_models`; the list
// is now an addition to what the backend says, and the backend's flag is asked at TURN time (the port), so a
// roster refreshed while the daemon runs reaches the next turn.
package splice.codemode.bridge

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.model.DiscoveredModel
import splice.core.model.ModelRuntimeMetadata
import splice.upstream.BuiltTurn

class BackendCodeModeOnlyTest : CodeModeBridgeTestSupport() {

    /** Rows as the backend's catalog marked them on 2026-09-29: gpt-5.5 has no mark. */
    private val backend = listOf(
        DiscoveredModel("gpt-6.1-sol", runtimeMetadata = ModelRuntimeMetadata(toolMode = "code_mode_only")),
        DiscoveredModel("gpt-6-luna", runtimeMetadata = ModelRuntimeMetadata(toolMode = "code_mode_only")),
        DiscoveredModel("gpt-5.6-terra", runtimeMetadata = ModelRuntimeMetadata(toolMode = "code_mode_only")),
        DiscoveredModel("gpt-5.5"),
    )

    @Volatile
    private var roster: List<DiscoveredModel> = backend

    private val port = CodeModeOnlyModels {
        roster.filter { it.codeModeOnly }.flatMap { it.spellings }
    }

    private fun builder(operator: List<String>? = null) =
        CodexCodeModeTurnBuilder(bridge(ScriptedRuntime(ArrayDeque())), media(), operator, port)

    /** True when the turn on [model] was armed: marked as code mode, with exec and wait as its only tools. A turn
     *  that is not eligible comes back as the very object it went in as. */
    private fun offered(builder: CodexCodeModeTurnBuilder, model: String): Boolean {
        val original = built(model, lite = true)
        val prepared = builder.prepare(toolBody(), "session", original)
        if (prepared === original) return false
        assertTrue(prepared.meta.tools.codeMode, "a rebuilt turn on $model runs code mode")
        assertEquals(listOf("exec", "wait"), declared(prepared))
        return true
    }

    /** The names in the one namespace that holds everything the lite turn declares. */
    private fun declared(turn: BuiltTurn): List<String> {
        val declaration = turn.requestBody.getValue("input").jsonArray.first().jsonObject
        val namespace = declaration.getValue("tools").jsonArray.single().jsonObject
        return namespace.getValue("tools").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
    }

    @Test
    fun `and with a list that omits it`() {
        assertEquals(true, offered(builder(listOf("gpt-6-astra")), "gpt-6.1-sol"))
    }

    @Test
    fun `a model the backend does not mark does not get it`() {
        assertEquals(false, offered(builder(), "gpt-5.5"))
        assertEquals(false, offered(builder(), "a-model-nobody-listed"))
    }

    @Test
    fun `a model the list names but the backend does not mark still does`() {
        assertEquals(true, offered(builder(listOf(" GPT-5.5 ")), "gpt-5.5"))
    }

    @Test
    fun `the context suffix and the case of the id are ignored, as they were for the list`() {
        assertEquals(true, offered(builder(), "GPT-6.1-Sol[1m]"))
        assertEquals(true, offered(builder(), " GPT-6.1-Sol[256K] "))
        assertEquals(false, offered(builder(), "GPT-6.1-Sol[preview]"))
        assertEquals(false, offered(builder(), "GPT-6.1-Sol[1m]-preview"))
    }

    @Test
    fun `the port is read each turn, so a refreshed roster reaches the next turn of a builder already built`() {
        roster = listOf(DiscoveredModel("gpt-5.5"))
        val builder = builder()
        assertEquals(false, offered(builder, "gpt-5.5"), "not marked when the builder was made")
        roster = listOf(DiscoveredModel("gpt-5.5", runtimeMetadata = ModelRuntimeMetadata(toolMode = "code_mode_only")))
        assertEquals(true, offered(builder, "gpt-5.5"), "the backend marked it since: the next turn follows")
        roster = emptyList()
        assertEquals(false, offered(builder, "gpt-5.5"), "and unmarked again")
    }
}
