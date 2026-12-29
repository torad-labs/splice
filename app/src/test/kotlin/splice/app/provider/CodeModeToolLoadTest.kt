// Goal: a tool Claude Code holds back is one GPT can find from a script and call from the next, as it can call a tool
// it was given at the start.
//
// Claude Code sends the schemas of most MCP tools only once its own ToolSearch has answered in the conversation. On
// Dec 22, 2026 a GPT session looked for one MCP server's tools from a script and could call none of them: the
// search ran inside the script, so Claude Code never sent the schemas. Of the 138 ranked searches GPT had made since
// Dec 8, 51 came back empty, because `tool_search` ranked only the tools the gateway already knew.
//
// These drive a codex head in code mode the way Claude Code does, on both of its paths: the client runs the script
// through Splice's mod, or the script's own calls reach the client as ordinary tool calls. They check what the client
// is asked for, what the script is given and what GPT reads.
package splice.app.provider

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.codemode.bridge.clientscripts.ClientScriptRequest
import splice.codemode.bridge.clientscripts.ClientScriptResult
import splice.core.util.JsonScalars
import splice.dialect.responses.ResponsesFunctionNamespace
import splice.dialect.responses.tools.ToolDeferralPolicy
import splice.head.scripted.ClientAnswer
import splice.head.scripted.ScriptedHeads
import splice.head.scripted.withScriptedHeads
import splice.provider.codex.CodexQuirks
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeOptions
import java.nio.file.Path

private const val SEARCH = "ToolSearch"
private const val HELD_BACK = "mcp__garden__measure"
private const val ALSO_HELD_BACK = "mcp__garden__report"
private const val SKILL = "Skill"
private const val CELL = "search-cell"
private const val PROPERTY = "sample"
private const val SUMMARY = "synthetic summary of the conversation"

/** The search that loads [HELD_BACK] and nothing else. */
private val HELD_BACK_QUERY = buildJsonObject {
    put("query", "select:$HELD_BACK")
    put("max_results", 1)
}

/** What the script tells GPT once its search has answered. */
private const val FOUND = "synthetic script output"

/** Claude Code's answer to a search that found nothing. */
private const val NO_MATCH = "No matching deferred tools found"

/** MCP tools offered from the start: enough that the head offers GPT its ranked search. */
private val KNOWN = (1..9).map { "mcp__desk__garden_note_$it" }

class CodeModeToolLoadTest {
    @Test
    fun `a tool a script found is loaded by the client before GPT reads the script, and the next script has it`(
        @TempDir tmp: Path,
    ) = runBlocking {
        withScriptedHeads(tmp) {
            val session = LoadSession.start(this, tmp, search(SEARCH, "select:$HELD_BACK"))
            val load = session.searched(ClientScriptResult("find", loaded = listOf(HELD_BACK)))
            assertEquals(SEARCH, load.name)
            assertEquals(HELD_BACK_QUERY, load.input)

            session.talk.loaded(load.id, tool(HELD_BACK, PROPERTY))
            session.answer()
            assertTrue(FOUND in session.output())
            assertTrue("tools.$HELD_BACK" in session.told() && PROPERTY in session.told(), session.told())
            assertEquals(1, session.lastRead().count { PROPERTY in it.toString() }, "the tool is declared once")
            assertFalse("toolu_" in session.lastRead().toString(), "GPT made no such call: ${session.lastRead()}")
            assertFalse(TOOL_NOTE in session.lastRead().toString(), "nobody said that: ${session.lastRead()}")
            assertEquals(1, session.openings().size, "GPT's manual stayed as the conversation began")
            assertTrue(HELD_BACK in session.nextScriptTools())
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a widget found in a script gets its own Desktop call with the drawing intact`(@TempDir tmp: Path) =
        runBlocking {
            withScriptedHeads(tmp) {
                val name = "mcp__visual__show_widget"
                val initial = "mcp__visualize__show_widget"
                val session = LoadSession.start(this, tmp, search(SEARCH, "select:$name"), also = listOf(initial))
                val load = session.searched(ClientScriptResult("find", loaded = listOf(name)))
                assertEquals(SEARCH, load.name)
                assertEquals("select:$name", JsonScalars.str(load.input, "query"))
                session.talk.loaded(load.id, tool(name, "widget_code"))
                val drawn = session.draw(name)
                val declared = session.lastRead().any {
                    JsonScalars.str(it, "type") == "additional_tools" && name in it.toString() &&
                        "widget_code" in it.toString()
                }
                assertTrue(declared, "GPT received the widget schema")
                assertFalse(TOOL_NOTE in session.lastRead().toString())
                val first = session.openings().single().getValue("tools").jsonArray
                val offered = ResponsesFunctionNamespace().members(first).map { JsonScalars.str(it.jsonObject, "name") }
                assertTrue(initial in offered, "the initial widget stays beside scripts in a large catalog")
                assertFalse(name in offered, "the deferred widget leaves the original manual unchanged")
                assertEquals(name, drawn.name)
                assertEquals("<svg/>", JsonScalars.str(drawn.input, "widget_code"))
                session.talk.result(drawn.id, "Drawn")
                session.answer()
                session.assertPaired()
                assertFalse(name in session.nextScriptTools())
            }
        }

    @Test
    fun `a ranked search asks the client too, whatever the tools GPT was given match`(@TempDir tmp: Path) =
        runBlocking {
            withScriptedHeads(tmp) {
                val query = search("tool_search", "garden", limit = 4)
                val session = LoadSession.start(this, tmp, query)
                // The client ranks the tools it has loaded beside the ones it still holds back.
                val answer = ClientScriptResult("find", loaded = KNOWN.take(3) + HELD_BACK)
                val load = session.searched(answer) { asked ->
                    assertEquals("garden", JsonScalars.str(asked, "query"))
                    assertEquals("4", JsonScalars.str(asked, "max_results"))
                }
                assertEquals("select:$HELD_BACK", JsonScalars.str(load.input, "query"))
                assertEquals(listOf(HELD_BACK) + KNOWN.take(3), session.runtime.found(), "the server's own tool first")
            }
        }

    @Test
    fun `the client's matches cannot crowd out the tools GPT was given that match as well`(
        @TempDir tmp: Path,
    ) = runBlocking {
        withScriptedHeads(tmp) {
            val found = found(tmp, "garden", limit = 4, held = (1..4).map { "mcp__yard__garden_other_$it" })
            assertEquals(2, found.count { it in KNOWN }, found.toString())
            assertEquals(4, found.size)

            val (given, held) = (1..6).map { "mcp__front_desk__day_$it" }.chunked(3)
            val named = found(tmp, "front_desk garden", limit = 2, held = held, also = given)
            assertEquals(setOf(given.first(), held.first()), named.toSet())
        }
    }

    @Test
    fun `a search for one tool finds the one it names, wherever that is`(@TempDir tmp: Path) = runBlocking {
        withScriptedHeads(tmp) {
            // Words never find a tool the client sent at the start, so for one of those it answers with its next best.
            val view = "mcp__desk__3d_view"
            for ((query, tool) in listOf("garden_note_3" to KNOWN[2], "3d_view" to view)) {
                val also = listOf(view, "${view}_garden")
                val found = found(tmp, query, limit = 1, held = listOf(ALSO_HELD_BACK), also = also)
                assertEquals(listOf(tool), found, query)
            }
            for (query in listOf("select:${KNOWN[2]}", "Select:${KNOWN[2]}")) {
                assertEquals(listOf(KNOWN[2]), found(tmp, query, limit = 1, held = listOf(KNOWN[2])), query)
            }
            for (query in listOf("garden measure", "select:$HELD_BACK")) {
                assertEquals(listOf(HELD_BACK), found(tmp, query, limit = 1, held = listOf(HELD_BACK)), query)
            }
            // GPT writes a tool's name in either case, and Monitor is one Claude Code holds back.
            val also = listOf("mcp__desk__set_monitor")
            assertEquals(listOf("Monitor"), found(tmp, "monitor", limit = 1, held = listOf("Monitor"), also = also))
        }
    }

    @Test
    fun `a search for several tools finds each one it names, wherever they are`(@TempDir tmp: Path) = runBlocking {
        withScriptedHeads(tmp) {
            val mow = "mcp__yard__mow"
            val rake = "mcp__back_yard__rake"
            val yards = listOf(mow, "mcp__yard__rake", "mcp__back_yard__mow", rake)
            for (query in listOf("yard__mow garden__measure", "tools.$mow() || tools.$HELD_BACK()")) {
                val found = found(tmp, query, limit = 2, held = listOf(HELD_BACK), also = yards)
                assertEquals(setOf(mow, HELD_BACK), found.toSet(), query)
            }
            assertEquals(setOf(mow, rake), found(tmp, "yard__mow back_yard__rake", limit = 2, also = yards).toSet())

            val days = listOf("cancel_day", "day_status", "delete_day", "list_days", "stop_day")
            val also = days.map { "mcp__front_desk__$it" }
            val found = found(tmp, "list_days front-desk day_status", limit = 2, also = also)
            assertEquals(setOf(also[1], also[3]), found.toSet())
        }
    }

    @Test
    fun `a sentence that holds a server's and a tool's name by chance is ranked by its words`(
        @TempDir tmp: Path,
    ) = runBlocking {
        withScriptedHeads(tmp) {
            val (research, mow) = listOf("mcp__yard__research", "mcp__shed__mow_lawn")
            val sentence = "stop the research and mow the lawn behind the shed in the yard"
            assertEquals(listOf(mow), found(tmp, sentence, limit = 1, also = listOf(research, mow)))
        }
    }

    @Test
    fun `a search that no tool's name or description can match finds none`(@TempDir tmp: Path) = runBlocking {
        withScriptedHeads(tmp) {
            for (query in listOf("*", ",", "日本語")) assertEquals(emptyList<String>(), found(tmp, query), query)
        }
    }

    @Test
    fun `a server's name finds the tools GPT was given from it, and with a tool's name finds that one first`(
        @TempDir tmp: Path,
    ) = runBlocking {
        withScriptedHeads(tmp) {
            val status = "mcp__front_desk__desk_status"
            val given = listOf("mcp__front_desk__get_status", status)
            val also = given + "mcp__yard__desk_status"
            for (query in listOf("front_desk", "front-desk", "mcp__front_desk")) {
                assertEquals(given.toSet(), found(tmp, query, also = also).take(2).toSet(), query)
            }
            val both = found(tmp, "desk_status front_desk", also = also)
            assertEquals(status, both.first())
            assertTrue(both.containsAll(given), both.toString())
            assertEquals(status, found(tmp, "front_desk__desk_status", also = also).first())
        }
    }

    @Test
    fun `a tool's own name comes before names that only hold the word, and hides none of them`(
        @TempDir tmp: Path,
    ) = runBlocking {
        withScriptedHeads(tmp) {
            val yard = "mcp__yard__garden"
            val broad = found(tmp, "garden", limit = 3, held = listOf(HELD_BACK), also = listOf(yard))
            assertEquals(listOf(yard, HELD_BACK, KNOWN[0]), broad)

            val held = listOf(ALSO_HELD_BACK)
            assertEquals(held, found(tmp, "report", limit = 1, held = held, also = listOf("mcp__desk__set_report")))
        }
    }

    @Test
    fun `a search the client refused still finds the tools GPT was given`(@TempDir tmp: Path) = runBlocking {
        withScriptedHeads(tmp) {
            val session = LoadSession.start(this, tmp, search("tool_search", "garden", limit = 4))
            session.finishScript(ClientScriptResult("find", text = "Permission denied", isError = true))
            assertEquals(KNOWN.take(4), session.runtime.found())
            assertTrue("synthetic answer" in session.answer().text)
        }
    }

    @Test
    fun `a ranked search by name asks in the form the client can match`(@TempDir tmp: Path) = runBlocking {
        val forms = listOf(
            HELD_BACK to HELD_BACK,
            "$HELD_BACK, $ALSO_HELD_BACK" to "select:$HELD_BACK,$ALSO_HELD_BACK",
            "$HELD_BACK sample" to "garden measure sample",
            "tools.$HELD_BACK()" to HELD_BACK,
            "garden__measure" to HELD_BACK,
            "mcp__garden__*" to "garden",
            "select:$HELD_BACK,$ALSO_HELD_BACK" to "select:$HELD_BACK,$ALSO_HELD_BACK",
            "Select:Read,$HELD_BACK" to "select:Read,$HELD_BACK",
            "Select:garden__measure" to "select:$HELD_BACK",
            // The client may write that server `front-desk`.
            "mcp__front_desk__list_days" to "select:mcp__front_desk__list_days,mcp__front-desk__list_days",
        )
        withScriptedHeads(tmp) {
            forms.forEachIndexed { at, (query, sent) ->
                val session = LoadSession.start(this, tmp.resolve("$at"), search("tool_search", query))
                session.finishScript(ClientScriptResult("find", loaded = listOf(HELD_BACK))) { asked ->
                    assertEquals(sent, JsonScalars.str(asked, "query"))
                }
            }
        }
    }

    @Test
    fun `two scripts in one answer are followed by one search for what both found`(@TempDir tmp: Path) = runBlocking {
        withScriptedHeads(tmp) {
            val session = LoadSession.start(this, tmp, search(SEARCH, "garden"))
            val (first, second) = session.twoScripts()
            session.talk.results(
                first.id to session.ran(first, ClientScriptResult("find", loaded = listOf(HELD_BACK))),
                second.id to session.ran(second, ClientScriptResult("find", loaded = listOf(ALSO_HELD_BACK))),
            )
            val query = JsonScalars.str(session.load().input, "query")
            assertEquals("select:$HELD_BACK,$ALSO_HELD_BACK", query)
        }
    }

    @Test
    fun `a script that searches while GPT waits on it loads what it found too`(@TempDir tmp: Path) = runBlocking {
        withScriptedHeads(tmp) {
            val session = LoadSession.start(this, tmp, search(SEARCH, "garden"))
            val wait = session.waitedOn()
            session.talk.result(wait.id, session.ran(wait, ClientScriptResult("find", loaded = listOf(HELD_BACK))))
            assertEquals(HELD_BACK_QUERY, session.load().input)
        }
    }

    @Test
    fun `a restart between a script's end and the next request does not lose what it found`(
        @TempDir tmp: Path,
    ) = runBlocking {
        withScriptedHeads(tmp) {
            val session = LoadSession.start(this, tmp, search(SEARCH, "garden"))
            session.finishScript(ClientScriptResult("find", loaded = listOf(HELD_BACK)))
            assertEquals(HELD_BACK_QUERY, session.restarted(this, tmp).load().input)
        }
    }

    @Test
    fun `what GPT was told of a tool stays as it was when its server changes it`(@TempDir tmp: Path) = runBlocking {
        withScriptedHeads(tmp) {
            val session = LoadSession.start(this, tmp, search(SEARCH, "garden"))
            val load = session.searched(ClientScriptResult("find", loaded = listOf(HELD_BACK)))
            session.talk.loaded(load.id, tool(HELD_BACK, PROPERTY))
            session.answer()
            val before = session.lastRead()

            session.talk.changed(tool(HELD_BACK, "renamed"))
            val restarted = session.restarted(this, tmp)
            restarted.talk.user("Go on.")
            restarted.answer()
            assertEquals(before, restarted.lastRead().take(before.size), "GPT reads its history as before")
        }
    }

    @Test
    fun `the client still knows how large the conversation is while it loads a tool`(@TempDir tmp: Path) = runBlocking {
        withScriptedHeads(tmp) {
            val session = LoadSession.start(this, tmp, search(SEARCH, "garden"))
            session.searched(ClientScriptResult("find", loaded = listOf(HELD_BACK)))
            assertEquals(2, session.sizes.size)
            assertEquals(session.sizes.first(), session.sizes.last())
            assertTrue(session.sizes.first() > 0)
        }
    }

    @Test
    fun `a compaction is answered in words, not with a search`(@TempDir tmp: Path) = runBlocking {
        withScriptedHeads(tmp) {
            val session = LoadSession.start(this, tmp, search(SEARCH, "garden"))
            session.finishScript(ClientScriptResult("find", loaded = listOf(HELD_BACK)))
            session.talk.compact()
            assertTrue(SUMMARY in session.answer(SUMMARY).text)
        }
    }

    @Test
    fun `a tool that has gone since is reported to GPT and not searched for again`(@TempDir tmp: Path) = runBlocking {
        withScriptedHeads(tmp) {
            val session = LoadSession.start(this, tmp, search(SEARCH, "garden"))
            val load = session.searched(ClientScriptResult("find", loaded = listOf(HELD_BACK)))
            session.talk.result(load.id, NO_MATCH)
            session.answer()
            assertTrue(session.told().endsWith(NO_MATCH), session.told())
        }
    }

    @Test
    fun `a script that finds the skill tool is told that GPT calls it itself`(@TempDir tmp: Path) = runBlocking {
        withScriptedHeads(tmp) {
            for (search in listOf(search(SEARCH, "select:$SKILL"), search("tool_search", "skill"))) {
                val session = LoadSession.start(this, tmp.resolve(search.name), search, also = listOf(SKILL))
                session.finishScript(ClientScriptResult("find", loaded = listOf(SKILL)))
                session.assertSkillIsGpts()
            }
            val search = search(SEARCH, "select:$SKILL")
            val session =
                LoadSession.start(this, tmp.resolve("no mod"), search, scriptTool = false, also = listOf(SKILL))
            session.talk.loaded(session.call(session.script()).id, tool(SKILL))
            session.assertSkillIsGpts()
        }
    }

    @Test
    fun `a conversation that kept the search and dropped the script still reads whole`(
        @TempDir tmp: Path,
    ) = runBlocking {
        withScriptedHeads(tmp) {
            val session = LoadSession.start(this, tmp, search(SEARCH, "garden"))
            val load = session.searched(ClientScriptResult("find", loaded = listOf(HELD_BACK)))
            session.talk.loaded(load.id, tool(HELD_BACK, PROPERTY))
            // Claude Code's compaction keeps the newest messages, and its cut may fall between the two calls.
            repeat(2) { session.talk.messages.removeAt(1) }
            session.answer()
            session.assertPaired()
            assertTrue(PROPERTY in session.lastRead().last().toString(), session.lastRead().toString())
        }
    }

    @Test
    fun `a script whose calls are ordinary tool calls searches the client the same way, also past a restart`(
        @TempDir tmp: Path,
    ) = runBlocking {
        withScriptedHeads(tmp) {
            val query = search("tool_search", "garden", limit = 4)
            val session = LoadSession.start(this, tmp, query, scriptTool = false)
            val asked = session.call(session.script())
            assertEquals(SEARCH, asked.name)
            assertEquals("garden", JsonScalars.str(asked.input, "query"))
            assertEquals("4", JsonScalars.str(asked.input, "max_results"))

            // A search can name a tool the client had already sent, which stays in GPT's manual.
            session.talk.loaded(asked.id, tool("Read"), tool(HELD_BACK, PROPERTY))
            session.answer()
            assertEquals(listOf(HELD_BACK) + KNOWN.take(3), session.runtime.found())
            assertTrue(PROPERTY in session.runtime.given.single().output, "the script reads the tool's declaration")
            assertTrue(FOUND in session.output())
            assertEquals(1, session.openings().size, "GPT's manual stayed as the conversation began")

            val before = session.lastRead()
            val restarted = session.restarted(this, tmp)
            assertTrue(HELD_BACK in restarted.nextScriptTools())
            assertEquals(before, restarted.lastRead().take(before.size), "GPT reads its history as before")
        }
    }
}

/** What a ranked search for [query] tells the script, when the client finds [held] and GPT was given [also] from the
 *  start. */
private suspend fun ScriptedHeads.found(
    tmp: Path,
    query: String,
    limit: Int? = null,
    held: List<String> = emptyList(),
    also: List<String> = emptyList(),
): List<String> {
    val search = search("tool_search", query, limit)
    val session = LoadSession.start(this, tmp.resolve("search $query"), search, also = also)
    val answer = if (held.isEmpty()) NO_MATCH else ""
    session.finishScript(ClientScriptResult("find", text = answer, loaded = held))
    return session.runtime.found()
}

private fun search(name: String, query: String, limit: Int? = null) = CodeModeCall(
    "find",
    name,
    buildJsonObject {
        put("query", query)
        limit?.let { put("limit", it) }
    },
)

private fun tool(name: String, property: String = "text"): JsonObject = buildJsonObject {
    put("name", name)
    put("description", "What $name does for the garden")
    putJsonObject("input_schema") {
        put("type", "object")
        putJsonObject("properties") { putJsonObject(property) { put("type", "string") } }
    }
}

private fun conversationSize(answer: ClientAnswer): Int {
    val end = answer.events.map { Json.parseToJsonElement(it.data).jsonObject }
        .last { JsonScalars.str(it, "type") == "message_delta" }
    return listOf("input_tokens", "cache_read_input_tokens", "cache_creation_input_tokens")
        .sumOf { JsonScalars.str(end.getValue("usage").jsonObject, it)?.toInt() ?: 0 }
}

/** One conversation whose first script makes one search and then answers [FOUND]. */
private class LoadSession(
    private val rig: CodeModeRig,
    private val ledger: BackendLedger,
    private val gpt: ScriptedGpt,
    val runtime: SearchRuntime,
    val talk: CodeModeConversation,
) {
    /** The size of the conversation as each answer that asked for a tool gave it. Claude Code compacts by it. */
    val sizes = mutableListOf<Int>()

    suspend fun script(source: String = "search"): ClientAnswer = rig.turn(talk, gpt.exec(source))

    suspend fun draw(name: String): AskedTool = call(rig.turn(talk, gpt.call(name, """{"widget_code":"<svg/>"}""")))

    /** GPT writes two scripts in one answer. */
    suspend fun twoScripts(): List<AskedTool> = calls(rig.turn(talk, gpt.execTwice("search")))

    /** GPT's script yields before it searches, and GPT waits on it. */
    suspend fun waitedOn(): AskedTool {
        val script = call(script("yield, then search"))
        talk.result(script.id, checkNotNull(rig.clientScripts.step(run(script), ClientScriptRequest())?.done))
        return call(rig.turn(talk, gpt.waitOn(CELL)))
    }

    /** GPT answers [text], and the client keeps the answer. */
    suspend fun answer(text: String = "synthetic answer"): ClientAnswer {
        val answer = rig.turn(talk, gpt.answer(text))
        assertEquals(emptyList<String>(), talk.answered(answer)) { answer.describe() }
        assertNull(answer.error) { answer.describe() }
        assertTrue(text in answer.text) { answer.describe() }
        return answer
    }

    /** The one tool call [answer] asks for, kept in the conversation. */
    fun call(answer: ClientAnswer): AskedTool = calls(answer).single()

    private fun calls(answer: ClientAnswer): List<AskedTool> {
        sizes += conversationSize(answer)
        return talk.asked(answer)
    }

    /** The client runs GPT's script, whose one search answers [result], and keeps its answer. */
    suspend fun finishScript(result: ClientScriptResult, asked: (JsonObject) -> Unit = {}) {
        val script = call(script())
        talk.result(script.id, ran(script, result, asked))
    }

    /** What [script] answers once the client has run it as the mod does and its one search has answered [result]. */
    suspend fun ran(script: AskedTool, result: ClientScriptResult, asked: (JsonObject) -> Unit = {}): String {
        assertEquals(SCRIPT_TOOL, script.name)
        val run = run(script)
        val search = checkNotNull(rig.clientScripts.step(run, ClientScriptRequest())).calls.single()
        assertEquals(SEARCH, search.name)
        asked(search.input)
        rig.clientScripts.step(run, ClientScriptRequest(results = listOf(result)))
        return checkNotNull(rig.clientScripts.step(run, ClientScriptRequest())?.done)
    }

    /** [finishScript], then [load]. */
    suspend fun searched(result: ClientScriptResult, asked: (JsonObject) -> Unit = {}): AskedTool {
        finishScript(result, asked)
        return load()
    }

    /** What the head asks the client for once a script has ended, without a word to GPT. */
    suspend fun load(): AskedTool {
        val before = ledger.requestCount()
        val load = call(rig.turn(talk, gpt.answer("too early")))
        assertEquals(before, ledger.requestCount(), "nothing goes to GPT before the client has loaded the tool")
        return load
    }

    /** The script was told who calls the skill tool, and GPT goes on: the client has nothing to load. */
    suspend fun assertSkillIsGpts() {
        assertTrue("synthetic answer" in answer().text)
        val told = runtime.given.single().output
        assertTrue("functions.$SKILL" in told && "tools.$SKILL" !in told, told)
    }

    /** What GPT last read as its script's output. */
    fun output(): String = lastRead().single(::isOutput).toString()

    /** What GPT last read right after its script's output: what the client loaded for it. */
    fun told(): String {
        val read = lastRead()
        val output = read.indices.single { isOutput(read[it]) }
        return checkNotNull(JsonScalars.str(read[output + 1], "content")) { "no text after the script's output: $read" }
    }

    private fun isOutput(item: JsonObject): Boolean = JsonScalars.str(item, "type") == "custom_tool_call_output"

    /** Every call GPT was ever sent had its result, and every result its call. */
    fun assertPaired() = ledger.assertPaired("a script's search", rig)

    /** What GPT last read, all of it. */
    fun lastRead(): List<JsonObject> = ledger.reads().last().input

    /** Each different first item GPT was sent: the one that carries its manual. */
    fun openings(): Set<JsonObject> = ledger.reads().map { it.input.first() }.toSet()

    /** The tools GPT's next script can call. A script the client runs starts at the mod's first request. */
    suspend fun nextScriptTools(): Set<String> {
        talk.user("Go on.")
        val asked = call(script())
        if (asked.name == SCRIPT_TOOL) rig.clientScripts.step(run(asked), ClientScriptRequest())
        return runtime.tools
    }

    /** The same conversation on a new daemon over the same state. */
    suspend fun restarted(heads: ScriptedHeads, tmp: Path): LoadSession {
        rig.head.stop()
        val next = SearchRuntime(runtime.search)
        return LoadSession(startRig(heads, tmp, ledger, next), ledger, gpt, next, talk)
    }

    private fun run(script: AskedTool): String = JsonScalars.str(script.input, "run").orEmpty()

    companion object {
        suspend fun start(
            heads: ScriptedHeads,
            tmp: Path,
            search: CodeModeCall,
            scriptTool: Boolean = true,
            also: List<String> = emptyList(),
        ): LoadSession {
            val gpt = ScriptedGpt()
            val ledger = BackendLedger(heads, gpt)
            val runtime = SearchRuntime(search)
            val names = listOf("Read", SEARCH) + KNOWN + also + listOf(SCRIPT_TOOL).filter { scriptTool }
            val talk = CodeModeConversation("synthetic-tool-load", "Find a tool.", JsonArray(names.map { tool(it) }))
            return LoadSession(startRig(heads, tmp, ledger, runtime), ledger, gpt, runtime, talk)
        }

        private suspend fun startRig(heads: ScriptedHeads, tmp: Path, ledger: BackendLedger, runtime: SearchRuntime) =
            CodeModeRig.start(
                heads,
                tmp,
                ledger,
                CodeModeRigHead(
                    webSocket = false,
                    runtime = { runtime },
                    quirks = CodexQuirks().defaultQuirks().withToolSurfaceToml(ToolDeferralPolicy()),
                ),
            )
    }
}

/** Runs every script as one [search] and then [FOUND], and keeps what each was started with and given. A script whose
 *  source says so yields first. */
private class SearchRuntime(val search: CodeModeCall) : NativeCodeModeLifecycle {
    val given = mutableListOf<CodeModeResult>()
    var tools: Set<String> = emptySet()

    /** The names the search told the script, in order. */
    fun found(): List<String> = Json.parseToJsonElement(given.single().output).jsonObject.getValue("tools").jsonArray
        .map { JsonScalars.str(it.jsonObject, "name").orEmpty() }

    override suspend fun startNativeSession(
        sessionKey: String,
        source: String,
        tools: Set<String>,
        descriptions: Map<String, String>,
        options: NativeCodeModeOptions,
    ): NativeCodeModeCell {
        this.tools = tools
        return SearchCell(this, yields = "yield" in source)
    }

    override fun close() = Unit
}

private class SearchCell(private val runtime: SearchRuntime, private var yields: Boolean) : NativeCodeModeCell {
    private var answered = false
    override val cellId = CELL

    override suspend fun submitResults(results: List<CodeModeResult>) {
        runtime.given += results
        answered = answered || results.isNotEmpty()
    }

    override suspend fun advance(results: List<CodeModeResult>): CodeModeStep {
        submitResults(results)
        return observe(0)
    }

    override suspend fun observe(yieldTimeMs: Long): CodeModeStep = when {
        yields -> CodeModeStep.Yielded(cellId, "synthetic progress").also { yields = false }
        answered -> CodeModeStep.Completed(FOUND)
        else -> CodeModeStep.Calls(listOf(runtime.search))
    }

    override suspend fun terminate(): CodeModeStep = CodeModeStep.Completed("", terminated = true)

    override fun close() = Unit
}
