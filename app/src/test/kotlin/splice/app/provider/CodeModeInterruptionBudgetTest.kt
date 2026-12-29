// When the client explicitly interrupts a script during its tool calls, GPT reads what it had done so far as
// the script's output: what it printed, each call that ran with its result, and the calls still open. That text has a
// bound, and it holds whatever the script printed, however long its results are and however many calls it made. What does
// not fit is cut or left out with a count that is true, and an emoji at the cut stays whole or goes whole.
//
// Driven the way Claude Code drives a codex head in code mode, through /v1/messages. What is checked is what GPT's
// backend received.
package splice.app.provider

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.codemode.bridge.CodeModeBridgeConfig
import splice.codemode.bridge.CodeModeScriptBounds
import splice.codemode.bridge.CodeModeStateLocation
import splice.codemode.bridge.CodexCodeModeBridge
import splice.codemode.bridge.CodexCodeModeWiring
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.ReasoningDisplay
import splice.core.util.JsonScalars
import splice.dialect.responses.ReasoningSettings
import splice.head.scripted.ScriptedHeads
import splice.head.scripted.withScriptedHeads
import splice.provider.codex.CodexProvider
import splice.provider.codex.CodexQuirks
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeStep
import java.nio.file.Path

private const val BUDGET = 4_000
private const val MODEL = "gpt-6.1-sol"
private const val WINDOW = 272_000L
private const val CALLS = 60
private const val INTERRUPTION = "[Request interrupted by user for tool use]"
private const val GOING_ON = "synthetic words after the script ended"

class CodeModeInterruptionBudgetTest {
    @Test
    fun `what a stopped script printed is cut to the bound and its one result stays whole`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val printed = "p".repeat(BUDGET - 100)
        val evidence = stopped(tmp, CodeModeStep.Calls(reads(1), output = printed), listOf("read"))

        assertCut(printed, JsonScalars.str(evidence, "scriptOutput").orEmpty())
        assertEquals("read", JsonScalars.str(evidence.getValue("results").jsonArray.single().jsonObject, "output"))
        assertEquals("additional client content arrived", JsonScalars.str(evidence, "detail"))
    }

    @Test
    fun `an emoji where a result is cut goes whole and the count of what went is true`(
        @TempDir tmp: Path,
    ) = runBlocking {
        // One length of cut falls inside an emoji in either the even or the odd results.
        val texts = List(6) { "x".repeat(it % 2) + "🚀".repeat(900) }
        val evidence = stopped(tmp, CodeModeStep.Calls(reads(texts.size)), texts)

        val sent = evidence.getValue("results").jsonArray.map { JsonScalars.str(it.jsonObject, "output").orEmpty() }
        assertEquals(texts.size, sent.size)
        texts.zip(sent).forEach { (whole, cut) -> assertCut(whole, cut) }
    }

    @ParameterizedTest(name = "{0} of the calls answered")
    @ValueSource(ints = [35, CALLS])
    fun `calls that do not fit are counted, answered or not`(answered: Int, @TempDir tmp: Path) = runBlocking {
        val evidence = stopped(tmp, CodeModeStep.Calls(reads(CALLS)), List(answered) { "ok" })

        val results = evidence.getValue("results").jsonArray.size
        val open = evidence.getValue("unresolved").jsonArray.size
        val left = listOf("resultsOmitted", "unresolvedOmitted").map { JsonScalars.int(evidence, it) ?: 0 }
        assertEquals(answered to CALLS - answered, results + left[0] to open + left[1])
        assertTrue(left.sum() > 0) { "$CALLS calls fit the bound, so this proves nothing: $evidence" }
    }

    /** [sent] is the start of [whole], cut on a whole character, and says exactly how much of it is gone. */
    private fun assertCut(whole: String, sent: String) {
        val kept = sent.substringBeforeLast(" [truncated ")
        assertTrue(kept.length < whole.length && whole.startsWith(kept)) { "not a clean cut: ${sent.takeLast(40)}" }
        assertEquals(" [truncated ${whole.length - kept.length} chars]", sent.removePrefix(kept))
    }

    private fun reads(count: Int) = List(count) { CodeModeCall("read-$it", "Read", JsonObject(emptyMap())) }

    /** Runs one script that takes [step], answers its first calls with [answers], and writes to GPT meanwhile. Returns
     *  what GPT was told of the script, once it was within the bound. */
    private suspend fun stopped(tmp: Path, step: CodeModeStep, answers: List<String>): JsonObject =
        withScriptedHeads(tmp) {
            val gpt = ScriptedGpt()
            val ledger = BackendLedger(this, gpt)
            val rig = rig(this, tmp, ledger, CodeModeStepRuntime(listOf(step)))
            val talk = CodeModeConversation("synthetic-stopped-script", "Start the synthetic task.")
            val ids = talk.answered(rig.turn(talk, gpt.exec("steps")))
            talk.results(*ids.zip(answers).toTypedArray())
            talk.user(INTERRUPTION)

            val answer = rig.turn(talk, gpt.answer(GOING_ON))
            assertEquals(GOING_ON, answer.text) { "${answer.describe()}\n${ledger.summary(rig)}" }
            val output = ledger.reads().last().input
                .single { JsonScalars.str(it, "type") == "custom_tool_call_output" }
                .let { JsonScalars.str(it, "output").orEmpty() }
            assertTrue(output.startsWith("Script terminated")) { output.take(BUDGET) }
            assertTrue(output.length <= BUDGET) { "GPT was sent ${output.length} chars past a bound of $BUDGET" }
            Json.parseToJsonElement(output.substringAfter("Output:\n")).jsonObject
        }

    /** [CodeModeRig.start]'s HTTP head, with a script output bound of [BUDGET]. */
    private suspend fun rig(heads: ScriptedHeads, tmp: Path, ledger: BackendLedger, runtime: CodeModeStepRuntime) =
        CodexCodeModeBridge(
            CodeModeBridgeConfig(
                runtimes = { runtime },
                state = CodeModeStateLocation(tmp.resolve("records"), tmp.resolve("legacy.json")),
                bounds = CodeModeScriptBounds(maxOutputChars = BUDGET),
            ),
        ).let { bridge ->
            var prefix = ""
            val head = heads.custom("codex") { tuning, log ->
                prefix = tuning.catalog.discoveryPrefix
                val models = listOf(ModelEntry(MODEL, label = "Scripted GPT", contextWindow = WINDOW))
                CodexProvider(
                    tuning.copy(
                        catalog = ModelCatalog(prefix, models, defaultContextWindow = WINDOW),
                        pinnedModel = MODEL,
                        locations = tuning.locations.copy(stateDir = tmp.resolve("state")),
                    ),
                    ReasoningSettings(ReasoningDisplay.OFF, true, "high", "detailed"),
                    CodexQuirks().defaultQuirks(),
                    log = log,
                    codeMode = CodexCodeModeWiring(bridge, listOf(MODEL)),
                )
            }
            CodeModeRig(head, ledger, "$prefix$MODEL", bridge.clientScripts)
        }
}
