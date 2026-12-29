// a screenshot inside a splice_exec-owned tool_result reaches the model — persisted on the
// record beside the script's bounded output, replayed from there, owned by exact bytes and position.
// Each arm here is one clause of splice-astra's contract (ledger row V4-179).
package splice.codemode.bridge

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.core.parse.AnthropicParse
import splice.core.turn.TurnOutcome
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeStep

class CodexCodeModeMediaTest : CodeModeBridgeTestSupport() {

    @Test
    fun `a posted script with its caption stuck to the image replays both in place across restarts`() = runTest {
        val data = DARK_PNG
        val caption = "caption:\n  detail\n".padEnd(641, 'y')
        val image = JsonObject(imagePart(data) + ("detail" to JsonPrimitive("low")))
        val poisoned = JsonObject(image + ("image_url" to JsonPrimitive("data:image/png;base64,$data\n$caption")))
        fun text(value: String) = buildJsonObject { put("type", "input_text"); put("text", value) }
        val saved = JsonArray(listOf(text("before"), poisoned, text("after")))
        val expected = JsonArray(listOf(text("before"), image, text(caption), text("after")))
        checkReplay(data, saved, expected)
    }

    @Test
    fun `a readable screenshot resumes the script and rides once after the custom output`() = runTest {
        val runtime = ScriptedRuntime(ArrayDeque(listOf(calls("r1"), CodeModeStep.Completed("done"))))
        val manager = bridge(runtime)
        val id = start(manager, runtime)
        val turn = turnWithResults(manager, id to IMAGE_A)

        var upstream = ""
        val outcome = manager.interceptor(turn, null, disableParallel = false)
            .intercept(history(turn, id to "shot"), RecordingSink()) {
                upstream = it
                RoundResult.Outcome(completedOutcome())
            }.turn()
        assertTrue(outcome is TurnOutcome.Success, outcome.toString())
        // The script RESUMED with the result (not interrupted), and read a marker that says where
        // the pixels went — never the base64.
        assertEquals(2, runtime.cell.advances)
        val scriptSaw = runtime.cell.results.last().single().output
        assertTrue(scriptSaw.contains("delivered to the model beside this script's output"), scriptSaw)
        assertFalse(scriptSaw.contains(IMAGE_A), "base64 must not enter the script's text")
        // On the wire: exactly one image message, immediately after the canonical custom output.
        val items = input(upstream)
        assertEquals(1, imageMessages(items).size, items.toString())
        val customOutput = items.indexOfFirst { it.jsonObject["type"] == JsonPrimitive("custom_tool_call_output") }
        assertTrue(customOutput >= 0)
        assertEquals(turn.rendering.media.getValue(id).single(), items[customOutput + 1])
        assertFalse(items[customOutput].jsonObject.getValue("output").jsonPrimitive.content.contains(IMAGE_A))
        // Persisted beside the output, not inside it.
        val result = savedResult(id)
        assertFalse(result.getValue("output").jsonPrimitive.content.contains(IMAGE_A))
        assertEquals(turn.rendering.media.getValue(id), result.getValue("media").jsonArray.toList())
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a PDF a parked script reads rides once after the custom output and stays on later requests`() = runTest {
        val runtime = ScriptedRuntime(ArrayDeque(listOf(calls("r1"), CodeModeStep.Completed("done"))))
        val manager = bridge(runtime)
        val id = start(manager, runtime)
        val turn = turnWithBlocks(manager, id to DOCUMENT)

        var live = ""
        manager.interceptor(turn, null, disableParallel = false)
            .intercept(history(turn, id to "doc"), RecordingSink()) {
                live = it
                RoundResult.Outcome(completedOutcome())
            }
        val scriptSaw = runtime.cell.results.last().single().output
        assertTrue(scriptSaw.startsWith("[document from tool_result $id: application/pdf"), scriptSaw)
        val liveItems = input(live)
        val customOutput = liveItems.indexOfFirst { it.jsonObject["type"] == JsonPrimitive("custom_tool_call_output") }
        val follow = liveItems[customOutput + 1].toString()
        assertTrue(""""file_data":"data:application/pdf;base64,AAAA"""" in follow, follow)

        var replay = ""
        bridge(ScriptedRuntime(ArrayDeque())).interceptor(turn, null, disableParallel = false)
            .intercept(history(turn, id to "doc", tail = ANSWER_AND_NEXT), RecordingSink()) {
                replay = it
                RoundResult.Outcome(completedOutcome())
            }
        assertEquals(liveItems, input(replay).take(liveItems.size), replay)
        assertEquals(liveItems.size + ANSWER_AND_NEXT.size, input(replay).size, replay)
    }

    @Test
    fun `live continuation and reloaded replay emit one identical follow-up sequence`() = runTest {
        val runtime = ScriptedRuntime(ArrayDeque(listOf(calls("r1"), CodeModeStep.Completed("done"))))
        val manager = bridge(runtime)
        val id = start(manager, runtime)
        val turn = turnWithResults(manager, id to IMAGE_A)
        var live = ""
        manager.interceptor(turn, null, disableParallel = false)
            .intercept(history(turn, id to "shot"), RecordingSink()) {
                live = it
                RoundResult.Outcome(completedOutcome())
            }

        // A fresh bridge over the same state file: the next turn carries the client's own history
        // (its tool_result images rendered by the ordinary walk) plus the assistant's answer.
        val reloaded = bridge(ScriptedRuntime(ArrayDeque()))
        var replay = ""
        val next = reloaded.interceptor(turn, null, disableParallel = false)
            .intercept(history(turn, id to "shot", tail = ANSWER_AND_NEXT), RecordingSink()) {
                replay = it
                RoundResult.Outcome(completedOutcome())
            }.turn()
        assertTrue(next is TurnOutcome.Success, next.toString())
        val liveItems = input(live)
        val replayItems = input(replay)
        assertEquals(1, imageMessages(replayItems).size, replayItems.toString())
        val liveTail = liveItems.dropWhile { it.jsonObject["type"] != JsonPrimitive("custom_tool_call") }
        val replayTail = replayItems.dropWhile { it.jsonObject["type"] != JsonPrimitive("custom_tool_call") }
        assertEquals(liveTail, replayTail.take(liveTail.size), "same canonical sequence on both paths")
        assertEquals(ANSWER_AND_NEXT.size, replayTail.size - liveTail.size)
        assertTrue(logLines.none { it.contains("history rewrite skipped") }, logLines.toString())
    }

    private suspend fun checkReplay(data: String, saved: JsonArray, expected: JsonElement) {
        val (manager, id) = completedWith(data)
        val turn = turnWithResults(manager, id to data)
        stateFiles.replaceExecOutput(saved)
        repeat(2) {
            val reloaded = bridge(ScriptedRuntime(ArrayDeque()))
            var replay = ""
            reloaded.interceptor(turn, null, disableParallel = false)
                .intercept(history(turn, id to "t", tail = ANSWER_AND_NEXT), RecordingSink()) {
                    replay = it
                    RoundResult.Outcome(completedOutcome())
                }
            val items = input(replay)
            val output = items.single { it.jsonObject["type"] == JsonPrimitive("custom_tool_call_output") }
            assertEquals(expected, output.jsonObject["output"])
            assertEquals(turn.rendering.media.getValue(id), imageMessages(items))
        }
    }

    @Test
    fun `several results keep their order across serialization`() = runTest {
        val runtime = ScriptedRuntime(ArrayDeque(listOf(calls("r1", "r2"), CodeModeStep.Completed("done"))))
        val manager = bridge(runtime)
        val sink = RecordingSink()
        manager.interceptor(turn(), outer(), disableParallel = false).intercept(BASE_REQUEST, sink) {
            RoundResult.Outcome(outerOutcome())
        }
        val (first, second) = sink.tools.map { it.id }
        val turn = turnWithResults(manager, first to IMAGE_A, second to IMAGE_B)
        manager.interceptor(turn, null, disableParallel = false)
            .intercept(history(turn, first to "one", second to "two"), RecordingSink()) {
                RoundResult.Outcome(completedOutcome())
            }

        val reloaded = bridge(ScriptedRuntime(ArrayDeque()))
        var replay = ""
        reloaded.interceptor(turn, null, disableParallel = false)
            .intercept(history(turn, first to "one", second to "two", tail = ANSWER_AND_NEXT), RecordingSink()) {
                replay = it
                RoundResult.Outcome(completedOutcome())
            }
        val images = imageMessages(input(replay))
        assertEquals(2, images.size)
        assertEquals(turn.rendering.media.getValue(first).single(), images[0])
        assertEquals(turn.rendering.media.getValue(second).single(), images[1])
        assertEquals(listOf(first, second), savedRecord().getValue("results").jsonObject.keys.toList())
    }

    @Test
    fun `changed media under an accepted id stays B-only upstream without advancing A`() = runTest {
        val runtime = ScriptedRuntime(ArrayDeque(listOf(calls("r1"), calls("r2"), CodeModeStep.Completed("done"))))
        val manager = bridge(runtime)
        val first = start(manager, runtime)
        val accepted = turnWithResults(manager, first to IMAGE_A)
        val sink = RecordingSink()
        manager.interceptor(accepted, null, disableParallel = false)
            .intercept(history(accepted, first to "shot"), sink) { error("script still running") }
        val second = sink.tools.single().id

        // Same id, same text, DIFFERENT pixels — plus the new result the script is waiting for.
        val replayed = turnWithResults(manager, first to IMAGE_B, second to null)
        val clientHistory = history(replayed, first to "shot", second to "next")
        var posted = ""
        val outcome = manager.interceptor(replayed, null, disableParallel = false)
            .intercept(clientHistory, RecordingSink()) {
                posted = it
                RoundResult.Outcome(completedOutcome())
            }.turn()
        assertTrue(outcome is TurnOutcome.Success, outcome.toString())
        assertTrue((outcome as TurnOutcome.Success).usage.origin.codeModeDiverged)
        assertEquals(input(clientHistory), input(posted), "B's result and pixels stay exactly B's")
        assertEquals(listOf(replayed.rendering.media.getValue(first).single()), imageMessages(input(posted)))
        assertEquals(0, input(posted).count { it.jsonObject["type"] == JsonPrimitive("custom_tool_call_output") })
        assertEquals(2, runtime.cell.advances, "the cell was not advanced on a divergent batch")
    }

    @Test
    fun `an unrelated user image is still additional content and interrupts`() = runTest {
        val runtime = ScriptedRuntime(ArrayDeque(listOf(calls("r1"), CodeModeStep.Completed("done"))))
        val manager = bridge(runtime)
        val id = start(manager, runtime)
        val turn = turnWithResults(manager, id to null)
        val stray = buildJsonObject {
            put("role", "user")
            put("content", buildJsonArray { add(imagePart(IMAGE_B)) })
        }
        var upstream = ""
        val outcome = manager.interceptor(turn, null, disableParallel = false)
            .intercept(history(turn, id to "text", tail = listOf(stray)), RecordingSink()) {
                upstream = it
                RoundResult.Outcome(completedOutcome())
            }.turn()
        assertTrue(outcome is TurnOutcome.Success, outcome.toString())
        assertEquals(1, runtime.cell.advances, "interrupted: the script did not resume")
        val items = input(upstream)
        assertEquals(listOf(stray), imageMessages(items), "the client's own image stays, once")
        val customOutput = items.single { it.jsonObject["type"] == JsonPrimitive("custom_tool_call_output") }
        assertTrue(customOutput.jsonObject.getValue("output").jsonPrimitive.content.contains("unresolved"))
    }

    @Test
    fun `a legacy v3 record without captured media leaves the client's image as ordinary history`() = runTest {
        val runtime = ScriptedRuntime(ArrayDeque(listOf(calls("r1"), CodeModeStep.Completed("done"))))
        val manager = bridge(runtime)
        val id = start(manager, runtime)
        val turn = turnWithResults(manager, id to IMAGE_A)
        manager.interceptor(turn, null, disableParallel = false)
            .intercept(history(turn, id to "shot"), RecordingSink()) { RoundResult.Outcome(completedOutcome()) }

        // The same file a v3 daemon would have written: no `media` key on any result. Nothing else moves.
        rewriteSavedResults { result -> JsonObject(result.filterKeys { it != "media" }) }

        val reloaded = bridge(ScriptedRuntime(ArrayDeque()))
        var replay = ""
        val next = reloaded.interceptor(turn, null, disableParallel = false)
            .intercept(history(turn, id to "shot", tail = ANSWER_AND_NEXT), RecordingSink()) {
                replay = it
                RoundResult.Outcome(completedOutcome())
            }.turn()
        assertTrue(next is TurnOutcome.Success, next.toString())
        val items = input(replay)
        // Placed (canonical pair present, no omission), and the image the client carries survives
        // exactly once as ordinary content — not claimed, not deleted, not duplicated.
        assertEquals(1, items.count { it.jsonObject["type"] == JsonPrimitive("custom_tool_call_output") })
        assertEquals(1, imageMessages(items).size, items.toString())
        assertTrue(logLines.none { it.contains("history rewrite skipped") }, logLines.toString())
        // And a v3 result is unchanged: no media entry is minted for it on reload.
        assertFalse(stateFiles.text().contains("\"media\""))
    }

    @Test
    fun `a second script in the same turn re-canonicalizes the posted body without doubling the image`() = runTest {
        val steps = listOf(calls("r1"), CodeModeStep.Completed("done"), CodeModeStep.Completed("b-done"))
        val runtime = ScriptedRuntime(ArrayDeque(steps))
        val manager = bridge(runtime)
        val id = start(manager, runtime)
        val turn = turnWithResults(manager, id to IMAGE_A)
        val posted = mutableListOf<String>()
        val outcome = manager.interceptor(turn, null, disableParallel = false)
            .intercept(history(turn, id to "shot"), RecordingSink()) { body ->
                posted += body
                // Upstream answers A's canonical history with a second script, B, at once.
                RoundResult.Outcome(if (posted.size == 1) outerOutcome("outer-2") else completedOutcome())
            }.turn()
        assertTrue(outcome is TurnOutcome.Success, outcome.toString())
        assertEquals(2, posted.size)
        val first = input(posted[0])
        val second = input(posted[1])
        // B's body is A's canonical body re-canonicalized: the durable image is still there ONCE,
        // still right after A's custom output, and B's own pair follows.
        assertEquals(1, imageMessages(second).size, second.toString())
        val aOutput = second.indexOfFirst {
            it.jsonObject["call_id"] == JsonPrimitive("outer-call") &&
                it.jsonObject["type"] == JsonPrimitive("custom_tool_call_output")
        }
        assertEquals(turn.rendering.media.getValue(id).single(), second[aOutput + 1])
        assertEquals(2, second.count { it.jsonObject["type"] == JsonPrimitive("custom_tool_call_output") })
        assertEquals(first, second.take(first.size), "A's canonical prefix is unchanged under B")
    }

    @ParameterizedTest
    @ValueSource(strings = ["image", "document"])
    fun `a media result the previous daemon accepted still matches after the upgrade`(kind: String) = runTest {
        val block = if (kind == "image") imageBlock(IMAGE_A) else DOCUMENT
        val saved = if (kind == "image") ::savedImageText else ::savedDocumentText
        val (reloaded, first, second) = parkedByPreviousDaemon(block, saved)
        val replay = turnWithBlocks(reloaded, first to block, second to TEXT_ONLY)
        var posted = ""
        val outcome = reloaded.interceptor(replay, null, disableParallel = false)
            .intercept(history(replay, first to "one", second to "next"), RecordingSink()) {
                posted = it
                RoundResult.Outcome(completedOutcome())
            }.turn()
        assertTrue(outcome is TurnOutcome.Success, outcome.toString())
        assertFalse((outcome as TurnOutcome.Success).usage.origin.codeModeDiverged, "the replay is the saved result")
        val items = input(posted).map { it.jsonObject }
        val output = items.single { it["type"] == JsonPrimitive("custom_tool_call_output") }
        assertEquals(JsonPrimitive("outer-call"), output["call_id"])
        val results = terminatedEvidence(output.getValue("output").jsonPrimitive.content).getValue("results").jsonArray
        assertEquals(
            listOf(first to saved(first), second to "t"),
            results.map { it.jsonObject }.map { result ->
                result.getValue("id").jsonPrimitive.content to result.getValue("output").jsonPrimitive.content
            },
        )
        assertEquals(0, items.count { it["type"] == JsonPrimitive("function_call_output") }, "no raw client history")
    }

    @Test
    fun `a legacy result with different text stays ordinary upstream without replaying the worker`() = runTest {
        val (reloaded, first, second) = parkedByPreviousDaemon(imageBlock(IMAGE_A), ::savedImageText)
        val changed = """{"type":"text","text":"changed"},${imageBlock(IMAGE_A)}"""
        val replay = turnWithBlocks(reloaded, first to changed, second to TEXT_ONLY)
        val clientHistory = history(replay, first to "shot", second to "next")
        val saved = savedRecord()
        var posted = ""
        val outcome = reloaded.interceptor(replay, null, disableParallel = false)
            .intercept(clientHistory, RecordingSink()) {
                posted = it
                RoundResult.Outcome(completedOutcome())
            }.turn()
        assertTrue(outcome is TurnOutcome.Success, outcome.toString())
        assertTrue((outcome as TurnOutcome.Success).usage.origin.codeModeDiverged)
        assertEquals(input(clientHistory), input(posted), "changed legacy text and its media stay client-owned")
        assertEquals(0, input(posted).count { it.jsonObject["type"] == JsonPrimitive("custom_tool_call_output") })
        assertEquals(saved, savedRecord(), "a lost legacy worker must not accept the changed result")
    }

    @Test
    fun `a completed record replayed with different media is omitted, not mixed with the captured image`() = runTest {
        val (manager, id) = completedWith(IMAGE_A)
        // Same id, same text, equal-length base64 (the marker text is identical too): B is keyed to r1
        // from inside the same tool_result, so this is not a user image — it is a different result.
        val replay = turnWithResults(manager, id to IMAGE_B)
        var posted = ""
        val outcome = manager.interceptor(replay, null, disableParallel = false)
            .intercept(history(replay, id to "shot", tail = ANSWER_AND_NEXT), RecordingSink()) {
                posted = it
                RoundResult.Outcome(completedOutcome())
            }.turn()
        assertTrue(outcome is TurnOutcome.Success, outcome.toString())
        assertTrue((outcome as TurnOutcome.Success).usage.origin.codeModeDiverged)
        val items = input(posted)
        assertEquals(input(history(replay, id to "shot", tail = ANSWER_AND_NEXT)), items)
        // Coherent fallback: the record is omitted (no canonical pair, no captured A), and the client's
        // ordinary callback with B rides exactly as the client sent it.
        assertEquals(0, items.count { it.jsonObject["type"] == JsonPrimitive("custom_tool_call_output") })
        assertEquals(listOf(replay.rendering.media.getValue(id).single()), imageMessages(items))
        assertEquals(1, items.count { it.jsonObject["type"] == JsonPrimitive("function_call_output") })
        assertTrue(logLines.any { it.contains("observable-divergence") }, logLines.toString())
    }

    @Test
    fun `a captured-empty result replayed with an image is omitted the same way`() = runTest {
        val (manager, id) = completedWith(null)
        val replay = turnWithResults(manager, id to IMAGE_B)
        var posted = ""
        manager.interceptor(replay, null, disableParallel = false)
            .intercept(history(replay, id to "t", tail = ANSWER_AND_NEXT), RecordingSink()) {
                posted = it
                RoundResult.Outcome(completedOutcome())
            }
        val items = input(posted)
        assertEquals(0, items.count { it.jsonObject["type"] == JsonPrimitive("custom_tool_call_output") })
        assertEquals(listOf(replay.rendering.media.getValue(id).single()), imageMessages(items))
    }

    // ---- harness ----

    /** One script that accepted r1 ([image] or text-only) and completed. Returns the bridge and r1's id. */
    private suspend fun completedWith(image: String?): Pair<CodexCodeModeBridge, String> {
        val runtime = ScriptedRuntime(ArrayDeque(listOf(calls("r1"), CodeModeStep.Completed("done"))))
        val manager = bridge(runtime)
        val id = start(manager, runtime)
        val turn = turnWithResults(manager, id to image)
        val outcome = manager.interceptor(turn, null, disableParallel = false)
            .intercept(history(turn, id to "t"), RecordingSink()) { RoundResult.Outcome(completedOutcome()) }.turn()
        assertTrue(outcome is TurnOutcome.Success, outcome.toString())
        return manager to id
    }

    private suspend fun start(manager: CodexCodeModeBridge, runtime: ScriptedRuntime): String {
        val sink = RecordingSink()
        manager.interceptor(turn(), outer(), disableParallel = false).intercept(BASE_REQUEST, sink) {
            RoundResult.Outcome(outerOutcome())
        }
        assertEquals(1, runtime.starts)
        return sink.tools.single().id
    }

    private fun calls(vararg ids: String) = CodeModeStep.Calls(ids.map { call(it, "Read") })

    /** The Turn production would build: results AND media from the client's Anthropic body, through
     *  the same builder and the same renderer. [image] null means a text-only result. */
    private fun turnWithResults(
        manager: CodexCodeModeBridge,
        vararg results: Pair<String, String?>,
    ): CodexCodeModeBridge.Turn = turnWithBlocks(
        manager,
        *results.map { (id, image) -> id to (TEXT_ONLY + image?.let { "," + imageBlock(it) }.orEmpty()) }
            .toTypedArray(),
    )

    /** [blocks]: each result id to the raw Anthropic content parts of its tool_result. */
    private fun turnWithBlocks(
        manager: CodexCodeModeBridge,
        vararg blocks: Pair<String, String>,
    ): CodexCodeModeBridge.Turn {
        val results = blocks.joinToString(",") { (id, parts) ->
            """{"type":"tool_result","tool_use_id":"$id","content":[$parts]}"""
        }
        val body = AnthropicParse.parseAnthropicBody(
            """{"model":"gpt-6-astra","max_tokens":100,"tools":[{"name":"Read","input_schema":{"type":"object"}}],""" +
                """"messages":[{"role":"user","content":[$results]}]}""",
        )
        val builder = CodexCodeModeTurnBuilder(manager, media(), codeModeOnly = backendCodeModeOnly)
        return turn(results = builder.toolResults(body))
            .copy(rendering = CodeModeResultRendering(builder.toolMedia(body), builder.legacyResults(body)))
    }

    /** A script parked by the daemon BEFORE V4-179: its first result, the content [block], was accepted
     *  and persisted as the text [saved] writes for that result's id, the script then asked for a second
     *  call, and the daemon restarted (the record reloads LOST).
     *  Returns the reloaded bridge and the two client ids. */
    private suspend fun parkedByPreviousDaemon(
        block: String,
        saved: (String) -> String,
    ): Triple<CodexCodeModeBridge, String, String> {
        val runtime = ScriptedRuntime(ArrayDeque(listOf(calls("r1"), calls("r2"))))
        val manager = bridge(runtime)
        val first = start(manager, runtime)
        val accepted = turnWithBlocks(manager, first to block)
        val sink = RecordingSink()
        manager.interceptor(accepted, null, disableParallel = false)
            .intercept(history(accepted, first to "one"), sink) { error("script still running") }
        val second = sink.tools.single().id
        // That daemon wrote a result's text and error flag, and no other key.
        rewriteSavedResults { result ->
            JsonObject(result.filterKeys { it == "isError" } + ("output" to JsonPrimitive(saved(first))))
        }
        return Triple(bridge(ScriptedRuntime(ArrayDeque())), first, second)
    }

    /** The V4-178 daemon's text for an image, spelled out because records on disk hold it, whatever today's code
     *  writes. */
    private fun savedImageText(id: String): String =
        "[image omitted by splice code-mode from tool_result $id: image/png, ${IMAGE_A.length} base64 chars. A " +
            "splice_exec script reads tool results as text only; call the tool outside code mode to see it]"

    /** [savedImageText] for the PDF in [DOCUMENT]. */
    private fun savedDocumentText(id: String): String =
        "[document omitted by splice code-mode from tool_result $id: application/pdf, 4 base64 chars. A " +
            "splice_exec script reads tool results as text only; call the tool outside code mode to see it]"

    private fun rewriteSavedResults(rewrite: (JsonObject) -> JsonObject) = stateFiles.rewriteRecords { record ->
        val results = record.getValue("results").jsonObject.mapValues { (_, r) -> rewrite(r.jsonObject) }
        JsonObject(record + ("results" to JsonObject(results)))
    }

    private fun savedResult(id: String): JsonObject =
        savedRecord().getValue("results").jsonObject.getValue(id).jsonObject

    private fun imageBlock(data: String): String =
        """{"type":"image","source":{"type":"base64","media_type":"image/png","data":"$data"}}"""

    /** The Responses input the ordinary walk renders for that history: each pair, then the images
     *  the walk rides after its function_call_output — the very items the turn's media holds. */
    private fun history(
        turn: CodexCodeModeBridge.Turn,
        vararg outputs: Pair<String, String>,
        tail: List<JsonElement> = emptyList(),
    ): String {
        val items = buildList {
            add(roleText("developer", "s"))
            outputs.forEach { (id, output) ->
                add(
                    buildJsonObject {
                        put("type", "function_call")
                        put("call_id", id)
                        put("name", "Read")
                        put("arguments", "{}")
                    },
                )
                add(
                    buildJsonObject {
                        put("type", "function_call_output")
                        put("call_id", id)
                        put("output", output)
                    },
                )
                addAll(turn.rendering.media[id].orEmpty())
            }
            addAll(tail)
        }
        return buildJsonObject { put("input", JsonArray(items)) }.toString()
    }

    private fun input(body: String): List<JsonElement> =
        Json.parseToJsonElement(body).jsonObject.getValue("input").jsonArray.toList()

    private fun savedRecord(): JsonObject = stateFiles.records().single()
}

private fun imageMessages(items: List<JsonElement>): List<JsonElement> = items.filter { item ->
    val content = item.jsonObject["content"] as? JsonArray ?: return@filter false
    content.any { it.jsonObject["type"] == JsonPrimitive("input_image") }
}

private fun imagePart(data: String): JsonObject = buildJsonObject {
    put("type", "input_image")
    put("image_url", "data:image/png;base64,$data")
}

private const val IMAGE_A = DARK_PNG
private const val IMAGE_B = LIGHT_PNG
private const val TEXT_ONLY = """{"type":"text","text":"t"}"""
private const val DOCUMENT = """{"type":"document","source":{"type":"base64",""" +
    """"media_type":"application/pdf","data":"AAAA"}}"""
private fun roleText(role: String, text: String): JsonObject = buildJsonObject {
    put("role", role)
    put("content", text)
}

private val ANSWER_AND_NEXT: List<JsonElement> = listOf(roleText("assistant", "done"), roleText("user", "next"))
