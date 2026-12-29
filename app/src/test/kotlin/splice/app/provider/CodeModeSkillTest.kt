// Goal: GPT reads the instructions of every skill it loads.
//
// Claude Code answers a Skill call with a line such as "Launching skill: drill", and writes the skill's instructions
// beside that answer as a text of their own. A script reads answers and nothing else. Until Dec 23, 2026 GPT could load
// a skill only from a script. A client that runs the scripts itself then dropped the instructions, so GPT never read
// them. From any other client they reached GPT but ended the script, as the person's own words do.
//
// These drive a codex head in code mode the way Claude Code does, on both of its paths: the client runs the script
// through Splice's mod, or the script's own calls reach the client as ordinary tool calls. They check what GPT is
// offered and what it reads.
package splice.app.provider

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.codemode.bridge.clientscripts.ClientScriptRequest
import splice.codemode.bridge.clientscripts.ClientScriptResult
import splice.core.util.JsonScalars
import splice.dialect.responses.ResponsesFunctionNamespace
import splice.head.scripted.ScriptedHeads
import splice.head.scripted.withScriptedHeads
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeOptions
import java.nio.file.Files
import java.nio.file.Path

private const val SKILL = "Skill"
private val DRAWINGS = listOf(
    "mcp__visual__show_widget",
    "mcp__visualize__show_widget",
    "mcp__visual__html_render",
    "mcp__tableapp__render_table",
    "mcp__templateapp__show_note",
)
private const val FILE = "synthetic file contents"

/** A skill Claude Code runs in an agent of its own, whose answer is the call's result. */
private const val FORKED = "deep-drill"
private const val FORKED_ANSWER = "the deep drill is done"

class CodeModeSkillTest {
    @Test
    fun `GPT loads a skill itself and reads its instructions, also while a script runs`(
        @TempDir tmp: Path,
    ) = onEveryPath(tmp) { session ->
        val gpt = session.gpt
        session.play(
            gpt.call(SKILL, """{"skill":"drill"}"""),
            gpt.exec("cell:c1 read"),
            gpt.call(SKILL, """{"skill":"$FORKED"}"""),
            gpt.exec("cell:c2 yield read"),
            gpt.call(SKILL, """{"skill":"late-drill"}"""),
            gpt.waitOn("c2"),
            gpt.answer("synthetic answer"),
        )
        val read = listOf(
            listOf(SKILL, "Launching skill: drill", "Instructions of drill."),
            listOf("exec", "finished c1"),
            listOf(SKILL, FORKED_ANSWER),
            listOf("exec", "started c2"),
            listOf(SKILL, "Launching skill: late-drill", "Instructions of late-drill."),
            listOf("wait", "finished c2"),
        )
        assertEquals(read.flatten(), session.read())
    }

    @Test
    fun `GPT calls skills and Desktop drawing tools directly alongside its scripts`(
        @TempDir tmp: Path,
    ) = onEveryPath(tmp) { session ->
        val gpt = session.gpt
        session.play(
            gpt.exec("cell:c1 read"),
            gpt.call(DRAWINGS[0], """{"widget_code":"<svg/>"}"""),
            gpt.call(DRAWINGS[1], """{"widget_code":"<div/>"}"""),
            gpt.answer("synthetic answer"),
        )
        assertEquals(DRAWINGS.take(2), session.drawings.map { it.name })
        assertEquals(listOf("<svg/>", "<div/>"), session.drawings.map { JsonScalars.str(it.input, "widget_code") })
        val offered = session.offered().map { JsonScalars.str(it, "name") }
        assertEquals(listOf("exec", "wait", SKILL), offered.filterNot { it in DRAWINGS })
        assertEquals(DRAWINGS.toSet(), offered.filter { it in DRAWINGS }.toSet())
        assertFalse(SKILL in JsonScalars.str(session.offered().first(), "description").orEmpty())
        assertEquals(setOf("Read"), session.runtime.tools)
    }

    /** On both transports, with and without Splice's mod in the client. */
    private fun onEveryPath(tmp: Path, story: suspend (SkillSession) -> Unit) = runBlocking {
        for (webSocket in listOf(false, true)) {
            for (scriptTool in listOf(true, false)) {
                val home = Files.createDirectory(tmp.resolve("$webSocket-$scriptTool"))
                withScriptedHeads(home) {
                    val session = SkillSession.start(this, home, webSocket, scriptTool)
                    story(session)
                    session.assertPaired()
                }
            }
        }
    }
}

/** One conversation, with Claude Code's part played: it runs GPT's scripts and answers every call. */
private class SkillSession(
    private val rig: CodeModeRig,
    private val ledger: BackendLedger,
    val gpt: ScriptedGpt,
    val runtime: WatchedRuntime,
    private val talk: CodeModeConversation,
    private val path: String,
) {
    val drawings = mutableListOf<AskedTool>()

    /** GPT gives [answers] in turn, and the client answers each call they make. */
    suspend fun play(vararg answers: GptAnswer) {
        var left = answers.asList()
        while (left.isNotEmpty()) {
            val before = ledger.requestCount()
            val answer = rig.turn(talk, *left.toTypedArray())
            val asked = talk.asked(answer).singleOrNull()
            val read = ledger.requestCount() - before
            // A request the head answers by itself asks the client for a tool; any other is answered by GPT.
            assertTrue(read > 0 || asked != null) {
                "the turn reached neither GPT nor a tool: ${answer.describe()}\n${ledger.summary(rig)}"
            }
            left = left.drop(read)
            asked?.let { answer(it) }
        }
    }

    private suspend fun answer(asked: AskedTool) {
        if (asked.name in DRAWINGS) drawings += asked
        val skill = JsonScalars.str(asked.input, "skill")
        when {
            asked.name == SCRIPT_TOOL -> talk.result(asked.id, ran(asked))
            skill == null -> talk.result(asked.id, FILE)
            skill == FORKED -> talk.result(asked.id, FORKED_ANSWER)
            else -> talk.result(asked.id, "Launching skill: $skill", "Instructions of $skill.\n")
        }
    }

    /** What a script answers once the client has run it as the mod does. */
    private suspend fun ran(script: AskedTool): String {
        val run = JsonScalars.str(script.input, "run").orEmpty()
        while (true) {
            val step = checkNotNull(rig.clientScripts.step(run, ClientScriptRequest()))
            step.done?.let { return it }
            val results = step.calls.map { ClientScriptResult(it.id, FILE) }
            rig.clientScripts.step(run, ClientScriptRequest(results = results))
        }
    }

    /** The tools GPT can call itself. */
    fun offered(): List<JsonObject> = ResponsesFunctionNamespace()
        .members(ledger.reads().last().input.first().getValue("tools").jsonArray).map { it.jsonObject }

    /** What GPT last read after the prompt: the tool of each call, and the last line of every answer and text. */
    fun read(): List<String> = ledger.reads().last().input.dropWhile { it["call_id"] == null }
        .filter { JsonScalars.str(it, "type") != "reasoning" }
        .map { item -> JsonScalars.str(item, "name") ?: lastLine(item["output"] ?: item["content"]) }

    private fun lastLine(content: JsonElement?): String {
        val last = (content as? JsonArray)?.last()?.let { JsonScalars.str(it as? JsonObject, "text") }
        return (last ?: JsonScalars.str(content).orEmpty()).trimEnd().substringAfterLast('\n')
    }

    fun assertPaired() = ledger.assertPaired(path, rig)

    companion object {
        suspend fun start(heads: ScriptedHeads, tmp: Path, webSocket: Boolean, scriptTool: Boolean): SkillSession {
            val gpt = ScriptedGpt()
            val ledger = BackendLedger(heads, gpt)
            val runtime = WatchedRuntime()
            val rig = CodeModeRig.start(heads, tmp, ledger, CodeModeRigHead(webSocket, runtime = { runtime }))
            val names = listOf("Read", SKILL) + DRAWINGS + listOf(SCRIPT_TOOL).filter { scriptTool }
            val talk = CodeModeConversation("synthetic-skills", "Run the drill.", JsonArray(names.map(::declared)))
            return SkillSession(rig, ledger, gpt, runtime, talk, "webSocket=$webSocket scriptTool=$scriptTool")
        }

        private fun declared(name: String): JsonObject = buildJsonObject {
            put("name", name)
            put("description", "What $name does")
            putJsonObject("input_schema") { put("type", "object") }
        }
    }
}

/** The scripted runtime, and the tools its scripts were given. */
private class WatchedRuntime : NativeCodeModeLifecycle {
    private val scripts = ScriptedCodeModeRuntime()
    val tools = mutableSetOf<String>()

    override suspend fun startNativeSession(
        sessionKey: String,
        source: String,
        tools: Set<String>,
        descriptions: Map<String, String>,
        options: NativeCodeModeOptions,
    ): NativeCodeModeCell {
        this.tools += tools
        return scripts.startNativeSession(sessionKey, source, tools, descriptions, options)
    }

    override fun close() = Unit
}
