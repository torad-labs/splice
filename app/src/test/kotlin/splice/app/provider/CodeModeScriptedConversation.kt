// A codex head in code mode, driven the way Claude Code drives it, in front of a scripted Responses backend that
// streams as GPT does (each reasoning item with the stream's empty content, a script that yields, a wait on it, a
// script that asks the client for a tool call) and a scripted code-mode runtime. Shared by the code-mode route tests:
// the conversation as the client keeps and sends it, GPT's scripted answers, what the backend read for every request,
// and the rig that starts the head. Everything between the client and the backend is the head's own.
package splice.app.provider

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import splice.codemode.bridge.CodeModeBridgeConfig
import splice.codemode.bridge.CodeModeStateLocation
import splice.codemode.bridge.CodexCodeModeBridge
import splice.codemode.bridge.CodexCodeModeWiring
import splice.codemode.bridge.clientscripts.ClientScripts
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.ReasoningDisplay
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.dialect.responses.ReasoningSettings
import splice.dialect.responses.ResponsesQuirks
import splice.head.scripted.ClientAnswer
import splice.head.scripted.ClientRequest
import splice.head.scripted.ClientStream
import splice.head.scripted.ReplyScript
import splice.head.scripted.ScriptedHead
import splice.head.scripted.ScriptedHeads
import splice.head.scripted.ScriptedReply
import splice.head.scripted.Transport
import splice.head.scripted.reply
import splice.provider.codex.CodexProvider
import splice.provider.codex.CodexQuirks
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeOptions
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** A responses-lite model, the only kind code mode runs on, as the codex profile reads model ids. */
private const val CODE_MODE_MODEL = "gpt-6.1-sol"
private const val CONTEXT_WINDOW = 272_000L

/** Claude Code's summarizer prompt and instruction, which mark a request as a compaction. */
private const val SUMMARIZER = "You are a helpful AI assistant tasked with summarizing conversations."
internal const val SUMMARY_ASK =
    "Your task is to create a detailed summary of the conversation so far, paying close attention to the requests."

/** What Claude Code writes beside a result that loaded a tool, in the person's place. */
internal const val TOOL_NOTE = "Tool loaded."

/** The tool Splice's mod adds to the client, which then runs GPT's scripts itself. */
internal const val SCRIPT_TOOL = "mcp__splice-scripts__run"

/** Codex's result for a call that never ran (codex-rs context_manager/normalize.rs). */
private const val ABORTED = "aborted"

/** The websocket close a backend sends when it fails a round before any output. */
private const val SERVER_ERROR_CLOSE = 1011
private const val LOG_LINES = 40

/** How long, in real time, a scripted turn may take before the test gives up on the head; a healthy one takes well
 *  under a second of it, since the head runs on virtual time. */
private const val TURN_LIMIT_MS = 60_000L

/** The call kinds a Responses input pairs with a result, and the result kind that answers each. */
private val ANSWERS = mapOf(
    "function_call" to "function_call_output",
    "local_shell_call" to "function_call_output",
    "custom_tool_call" to "custom_tool_call_output",
    "tool_search_call" to "tool_search_output",
)

/** The ids GPT's numbered responses give their reasoning, scripts and own calls; the number names the response. */
private val AUTHORED = Regex("(rs_synthetic|call_[A-Za-z]+)_\\d+")

private val TOOLS = buildJsonArray {
    addJsonObject {
        put("name", "Read")
        put("description", "Read a synthetic file")
        putJsonObject("input_schema") { put("type", "object") }
    }
}

/** A tool call the head asked the client for. */
internal data class AskedTool(val id: String, val name: String, val input: JsonObject)

/** One Claude Code conversation: its messages so far, as the client keeps and sends them. */
internal class CodeModeConversation(
    val session: String,
    opening: String,
    private var tools: JsonArray = TOOLS,
) {
    val messages = mutableListOf(message("user", JsonPrimitive(opening)))
    private var system: String? = null

    fun body(): JsonObject = buildJsonObject {
        put("messages", JsonArray(messages))
        put("tools", tools)
        system?.let { put("system", it) }
    }

    /** Keeps the assistant's answer as the client does, and returns the ids of the tools it asks for. */
    fun answered(answer: ClientAnswer): List<String> = asked(answer).map { it.id }

    /** [answered], with each call's tool and input. */
    fun asked(answer: ClientAnswer): List<AskedTool> {
        val content = content(answer)
        messages += message("assistant", content)
        return content.map { it.jsonObject }.filter { JsonScalars.str(it, "type") == "tool_use" }.map { use ->
            AskedTool(
                JsonScalars.str(use, "id").orEmpty(),
                JsonScalars.str(use, "name").orEmpty(),
                use.getValue("input").jsonObject,
            )
        }
    }

    /** The client answers tool call [id], and writes [beside] for the model next to the result. */
    fun result(id: String, text: String, vararg beside: String) =
        answer(toolResult(id, JsonPrimitive(text)), beside.asList())

    /** The client answers every tool call of one message together: each call's id and its result's text. */
    fun results(vararg answers: Pair<String, String>) {
        messages += message("user", JsonArray(answers.map { (id, text) -> toolResult(id, JsonPrimitive(text)) }))
    }

    /** The client's ToolSearch call [id] found [found]: its result names them, with what Claude Code writes beside such
     *  a result, and every request from now on declares those it had held back, marked as it marks them. */
    fun loaded(id: String, vararg found: JsonObject) {
        val references = found.map { tool ->
            buildJsonObject {
                put("type", "tool_reference")
                put("tool_name", checkNotNull(tool["name"]))
            }
        }
        val names = tools.map { it.jsonObject["name"] }
        val (sent, heldBack) = found.partition { it["name"] in names }
        val notes = if (sent.isEmpty()) {
            listOf(TOOL_NOTE)
        } else {
            val known = sent.joinToString(", ") { JsonScalars.str(it, "name").orEmpty() }
            val reminder = "Already available in this conversation: $known. Call it directly."
            listOf("$TOOL_NOTE\n", "<system-reminder>\n$reminder\n</system-reminder>")
        }
        answer(toolResult(id, JsonArray(references)), notes)
        tools = JsonArray(tools + heldBack.map(::heldBack))
    }

    private fun answer(result: JsonObject, beside: List<String>) {
        val texts = beside.map { text ->
            buildJsonObject {
                put("type", "text")
                put("text", text)
            }
        }
        messages += message("user", JsonArray(listOf(result) + texts))
    }

    /** The server of the held-back tool [tool] now describes it this way. */
    fun changed(tool: JsonObject) {
        tools = JsonArray(tools.map { if (it.jsonObject["name"] == tool["name"]) heldBack(tool) else it })
    }

    private fun heldBack(tool: JsonObject) = JsonObject(tool + ("defer_loading" to JsonPrimitive(true)))

    private fun toolResult(id: String, content: JsonElement): JsonObject = buildJsonObject {
        put("type", "tool_result")
        put("tool_use_id", id)
        put("content", content)
    }

    fun user(text: String) {
        messages += message("user", JsonPrimitive(text))
    }

    /** The client sends tool call [id]'s result as [text] from now on, a part of its history it changed itself. */
    fun changeResult(id: String, text: String) {
        val at = messages.indexOfFirst { message -> results(message).any { JsonScalars.str(it, "tool_use_id") == id } }
        check(at >= 0) { "the conversation holds no result for $id" }
        val content = JsonArray(
            checkNotNull(messages[at]["content"] as? JsonArray).map { block ->
                val result = block as? JsonObject
                if (result != null && JsonScalars.str(result, "tool_use_id") == id) {
                    JsonObject(result + ("content" to JsonPrimitive(text)))
                } else {
                    block
                }
            },
        )
        messages[at] = message("user", content)
    }

    private fun results(message: JsonObject): List<JsonObject> =
        (message["content"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .filter { JsonScalars.str(it, "type") == "tool_result" }

    /** Forgets the last answer and the tool result sent for it, as a compaction between the two does. */
    fun dropLastToolTurn() {
        repeat(2) { messages.removeAt(messages.lastIndex) }
    }

    /** Claude Code's compaction: the previous request again, with the summarizer prompt and its instruction. */
    fun compact() {
        system = SUMMARIZER
        user(SUMMARY_ASK)
    }

    private fun message(role: String, content: JsonElement): JsonObject = buildJsonObject {
        put("role", role)
        put("content", content)
    }

    companion object {
        fun toolUses(content: JsonArray): List<String> = content.mapNotNull { block ->
            (block as? JsonObject)?.takeIf { JsonScalars.str(it, "type") == "tool_use" }
                ?.let { JsonScalars.str(it, "id") }
        }

        /** The assistant content the client assembles from the answer's stream, or reads from its JSON body. */
        fun content(answer: ClientAnswer): JsonArray {
            if (answer.events.isEmpty()) return body(answer)
            val blocks = sortedMapOf<Int, MutableMap<String, JsonElement>>()
            val inputs = HashMap<Int, StringBuilder>()
            answer.events.mapNotNull { event ->
                runCatching { Json.parseToJsonElement(event.data).jsonObject }
                    .onFailure { HandledFailures.record("test.codemode.parse_sse_event", it) }
                    .getOrNull()
            }.forEach { data ->
                val index = JsonScalars.int(data, "index")
                if (index != null) assemble(blocks, inputs, data, index)
            }
            inputs.forEach { (index, text) ->
                if (text.isNotBlank()) blocks[index]?.put("input", Json.parseToJsonElement(text.toString()))
            }
            return JsonArray(blocks.values.map { JsonObject(it) })
        }

        private fun body(answer: ClientAnswer): JsonArray =
            runCatching { Json.parseToJsonElement(answer.body).jsonObject["content"]?.jsonArray }
                .onFailure { HandledFailures.record("test.codemode.parse_body_content", it) }
                .getOrNull() ?: JsonArray(emptyList())

        /** One stream event folded into the block it names: a start opens it, a delta grows its text or its input. */
        private fun assemble(
            blocks: MutableMap<Int, MutableMap<String, JsonElement>>,
            inputs: MutableMap<Int, StringBuilder>,
            data: JsonObject,
            index: Int,
        ) {
            when (JsonScalars.str(data, "type")) {
                "content_block_start" ->
                    (data["content_block"] as? JsonObject)?.let { blocks[index] = it.toMutableMap() }
                "content_block_delta" -> {
                    val block = blocks[index]
                    val delta = data["delta"] as? JsonObject
                    if (block != null && delta != null) grow(block, inputs, delta, index)
                }
            }
        }

        private fun grow(
            block: MutableMap<String, JsonElement>,
            inputs: MutableMap<Int, StringBuilder>,
            delta: JsonObject,
            index: Int,
        ) {
            when (JsonScalars.str(delta, "type")) {
                "text_delta" -> append(block, "text", JsonScalars.str(delta, "text"))
                "thinking_delta" -> append(block, "thinking", JsonScalars.str(delta, "thinking"))
                "signature_delta" -> append(block, "signature", JsonScalars.str(delta, "signature"))
                "input_json_delta" ->
                    inputs.getOrPut(index) { StringBuilder() }
                        .append(JsonScalars.str(delta, "partial_json").orEmpty())
            }
        }

        private fun append(block: MutableMap<String, JsonElement>, field: String, text: String?) {
            block[field] = JsonPrimitive(JsonScalars.str(block[field]).orEmpty() + text.orEmpty())
        }
    }
}

/** A scripted answer of GPT's, and the response id the backend keeps its output under (none when it gave none). */
internal data class GptAnswer(val reply: ScriptedReply, val id: String?, val delivery: GptDelivery? = null)

/** The exact partial text the real client must receive before this particular reply may cut its connection. */
internal data class GptDelivery(val text: String, val observed: CompletableDeferred<Unit> = CompletableDeferred())

/** GPT as the backend streams it: each answer its own response, whose output the backend keeps by id. Reasoning items
 *  carry the stream's empty content, as the backend sends them. */
internal class ScriptedGpt {
    /** Each response's output as the backend holds it, by response id. */
    val outputs = ConcurrentHashMap<String, List<JsonObject>>()
    private var serial = 0

    /** Reasoning, then [source] written for exec. The runtime reads its cell, whether it yields and whether it asks
     *  the client to Read from the source's words. */
    fun exec(source: String): GptAnswer = respond { n -> listOf(reasoning(n), execCall(n, source)) }

    /** Reasoning, then [source] written for exec twice, the second script under the next number. */
    fun execTwice(source: String): GptAnswer =
        respond { n -> listOf(reasoning(n), execCall(n, source), execCall(++serial, source)) }

    fun waitOn(cell: String): GptAnswer = call("wait", """{"cell_id":"$cell","yield_time_ms":1000}""")

    /** Reasoning, then a call of [tool] that GPT makes itself, not from a script. */
    fun call(tool: String, arguments: String): GptAnswer =
        respond { n -> listOf(reasoning(n), ownCall(n, tool, arguments)) }

    /** Reasoning, then the script [pieces] spell, written for exec one piece a delta, as GPT streams a long script.
     *  Before piece [holdAfter] the backend waits for [gate], as GPT pauses mid-file. */
    fun execInPieces(
        pieces: List<String>,
        holdAfter: Int,
        gate: Deferred<Unit>,
        afterSummary: Deferred<Unit>? = null,
    ): GptAnswer {
        val n = ++serial
        val id = "resp_synthetic_$n"
        val exec = buildJsonObject {
            put("type", "custom_tool_call")
            put("id", "ctc_synthetic_$n")
            put("call_id", "call_exec_$n")
            put("name", "exec")
            put("input", pieces.joinToString(""))
        }
        val output = listOf(reasoning(n), exec)
        outputs[id] = output
        return GptAnswer(
            reply {
                event(created(id))
                if (afterSummary == null) {
                    stream(this, 0, output.first(), done = true)
                } else {
                    event(itemEvent("response.output_item.added", 0, JsonObject(output.first() - "encrypted_content")))
                    summaryPart(this, n, 0, "**Checking files**")
                    // The client must be able to finish the heading while the reasoning item is still in flight.
                    awaitSignal(afterSummary)
                    event(itemEvent("response.output_item.done", 0, output.first()))
                }
                event(itemEvent("response.output_item.added", 1, JsonObject(exec + ("input" to JsonPrimitive("")))))
                pieces.forEachIndexed { at, piece ->
                    if (at == holdAfter) awaitSignal(gate)
                    event(
                        buildJsonObject {
                            put("type", "response.custom_tool_call_input.delta")
                            put("output_index", 1)
                            put("item_id", "ctc_synthetic_$n")
                            put("delta", piece)
                        }.toString(),
                    )
                }
                event(itemEvent("response.output_item.done", 1, exec))
                event(completed(id, output))
            },
            id,
        )
    }

    fun answer(text: String): GptAnswer = respond { n -> listOf(reasoning(n), message(n, text)) }

    /** Reasoning and the first words of an answer, then the backend overloads before the answer completes. */
    fun overloadAfterText(text: String): GptAnswer = fail { n -> listOf(reasoning(n), message(n, text)) to 1 }

    /** Reasoning, then the backend overloads before anything else. */
    fun overloadAfterReasoning(): GptAnswer = fail { n -> listOf(reasoning(n)) to 1 }

    /** Reasoning, the words GPT writes before a script when [preface] is given, and the start of the script, then
     *  the backend overloads while the script is still being written. */
    fun overloadMidScript(source: String, preface: String? = null): GptAnswer =
        fail { n -> listOfNotNull(reasoning(n), preface?.let { message(n, it) }, execCall(n, source)) to 1 }

    /** The backend overloads before any output. */
    fun overloadBeforeOutput(): GptAnswer = fail { _ -> emptyList<JsonObject>() to 0 }

    /** A websocket round the backend closes before any output; the head answers it again over HTTP. */
    fun closeBeforeOutput(): GptAnswer = GptAnswer(reply { close(SERVER_ERROR_CLOSE, "synthetic server error") }, null)

    /** Reasoning and the first words of an answer, then the connection drops with no close frame before the answer
     *  completes, as the 23:23 compaction's websocket did after its stream had begun. */
    fun cutMidAnswer(text: String): GptAnswer {
        val n = ++serial
        val id = "resp_synthetic_$n"
        val output = listOf(reasoning(n), message(n, text))
        outputs[id] = output.take(1)
        val delivery = GptDelivery(text)
        return GptAnswer(
            reply {
                event(created(id))
                output.forEachIndexed { at, item -> stream(this, at, item, done = at == 0) }
                awaitSignal(delivery.observed)
                cut()
            },
            id,
            delivery,
        )
    }

    /** The Nov 9 23:22 CT shape: reasoning whose [summaries] stream as parts, then the final answer, one delta per
     *  piece of [pieces], then the backend closes the websocket with [code] before the answer completes, as its 1012
     *  (service restart) close did 51 s into an answer. On HTTP the answer ends there with no terminal. */
    fun closeMidAnswer(pieces: List<String>, code: Int, summaries: List<String> = emptyList()): GptAnswer {
        val n = ++serial
        val id = "resp_synthetic_$n"
        val summary = buildJsonArray {
            summaries.forEach { text ->
                addJsonObject {
                    put("type", "summary_text")
                    put("text", text)
                }
            }
        }
        val reasoning = JsonObject(reasoning(n) + ("summary" to summary))
        val opened = JsonObject(reasoning - "encrypted_content" - "summary")
        outputs[id] = listOf(reasoning)
        val messageId = "msg_synthetic_$n"
        val delivery = GptDelivery(pieces.joinToString(""))
        return GptAnswer(
            reply {
                event(created(id))
                event(itemEvent("response.output_item.added", 0, opened))
                summaries.forEachIndexed { part, text -> summaryPart(this, n, part, text) }
                event(itemEvent("response.output_item.done", 0, reasoning))
                val begun = buildJsonObject {
                    put("type", "message")
                    put("id", messageId)
                    put("role", "assistant")
                    put("status", "in_progress")
                    put("phase", "final_answer")
                    putJsonArray("content") {}
                }
                event(itemEvent("response.output_item.added", 1, begun))
                pieces.forEach { piece ->
                    event(
                        buildJsonObject {
                            put("type", "response.output_text.delta")
                            put("output_index", 1)
                            put("content_index", 0)
                            put("item_id", messageId)
                            put("delta", piece)
                        }.toString(),
                    )
                }
                awaitSignal(delivery.observed)
                close(code)
            },
            id,
            delivery,
        )
    }

    /** One reasoning summary part as the backend streams it: added empty, its text in one delta, then done. */
    private fun summaryPart(script: ReplyScript, n: Int, part: Int, text: String) {
        fun summaryEvent(type: String, fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = script.event(
            buildJsonObject {
                put("type", type)
                put("item_id", "rs_synthetic_$n")
                put("output_index", 0)
                put("summary_index", part)
                fields()
            }.toString(),
        )
        fun summaryText(text: String) = buildJsonObject {
            put("type", "summary_text")
            put("text", text)
        }
        summaryEvent("response.reasoning_summary_part.added") { put("part", summaryText("")) }
        summaryEvent("response.reasoning_summary_text.delta") { put("delta", text) }
        summaryEvent("response.reasoning_summary_text.done") { put("text", text) }
        summaryEvent("response.reasoning_summary_part.done") { put("part", summaryText(text)) }
    }

    private fun respond(items: (Int) -> List<JsonObject>): GptAnswer {
        val n = ++serial
        val id = "resp_synthetic_$n"
        val output = items(n)
        outputs[id] = output
        return GptAnswer(
            reply {
                event(created(id))
                output.forEachIndexed { at, item -> stream(this, at, item, done = true) }
                event(completed(id, output))
            },
            id,
        )
    }

    /** A response whose items before the last [open] complete, whose last [open] items only begin, and which then
     *  fails as an overload. */
    private fun fail(items: (Int) -> Pair<List<JsonObject>, Int>): GptAnswer {
        val n = ++serial
        val id = "resp_synthetic_$n"
        val (output, open) = items(n)
        val done = output.dropLast(open)
        outputs[id] = done
        return GptAnswer(
            reply {
                event(created(id))
                output.forEachIndexed { at, item -> stream(this, at, item, done = at < done.size) }
                event(
                    buildJsonObject {
                        put("type", "response.failed")
                        putJsonObject("response") {
                            put("id", id)
                            put("status", "failed")
                            put("output", JsonArray(done))
                            putJsonObject("error") {
                                put("code", "server_is_overloaded")
                                put("message", "Our servers are currently overloaded. Please try again later.")
                            }
                        }
                    }.toString(),
                )
            },
            id,
        )
    }

    /** One output item as the backend streams it: added, its text or source in one delta, and done when [done]. */
    private fun stream(script: ReplyScript, at: Int, item: JsonObject, done: Boolean) {
        val type = JsonScalars.str(item, "type")
        val begun = when (type) {
            "message" -> JsonObject(item + ("content" to JsonArray(emptyList())))
            "custom_tool_call" -> JsonObject(item + ("input" to JsonPrimitive("")))
            "reasoning" -> JsonObject(item - "encrypted_content" - "content")
            else -> item
        }
        script.event(itemEvent("response.output_item.added", at, begun))
        when (type) {
            "message" -> script.event(
                buildJsonObject {
                    put("type", "response.output_text.delta")
                    put("output_index", at)
                    put("content_index", 0)
                    put("item_id", checkNotNull(JsonScalars.str(item, "id")))
                    put("delta", text(item))
                }.toString(),
            )
            "custom_tool_call" -> script.event(
                buildJsonObject {
                    put("type", "response.custom_tool_call_input.delta")
                    put("output_index", at)
                    put("item_id", checkNotNull(JsonScalars.str(item, "id")))
                    put("delta", if (done) JsonScalars.str(item, "input").orEmpty() else "// the script was cut")
                }.toString(),
            )
        }
        if (done) script.event(itemEvent("response.output_item.done", at, item))
    }

    private fun text(item: JsonObject): String =
        (item["content"] as? JsonArray)?.joinToString("") { JsonScalars.str(it as? JsonObject, "text").orEmpty() }
            .orEmpty()

    private fun itemEvent(type: String, at: Int, item: JsonObject): String = buildJsonObject {
        put("type", type)
        put("output_index", at)
        put("item", item)
    }.toString()

    private fun completed(id: String, output: List<JsonObject>): String = buildJsonObject {
        put("type", "response.completed")
        putJsonObject("response") {
            put("id", id)
            put("status", "completed")
            put("output", JsonArray(output))
            putJsonObject("usage") {
                put("input_tokens", 11)
                put("output_tokens", 3)
            }
        }
    }.toString()

    private fun created(id: String): String = buildJsonObject {
        put("type", "response.created")
        putJsonObject("response") {
            put("id", id)
            put("status", "in_progress")
            putJsonArray("output") {}
        }
    }.toString()

    private fun reasoning(n: Int): JsonObject = buildJsonObject {
        put("type", "reasoning")
        put("id", "rs_synthetic_$n")
        putJsonArray("summary") {}
        putJsonArray("content") {}
        put("encrypted_content", "synthetic-encrypted-$n")
    }

    private fun execCall(n: Int, source: String): JsonObject = buildJsonObject {
        put("type", "custom_tool_call")
        put("id", "ctc_synthetic_$n")
        put("call_id", "call_exec_$n")
        put("name", "exec")
        put("input", "// $source\nconst file = await tools.Read({});\ntext(file);")
    }

    private fun ownCall(n: Int, tool: String, arguments: String): JsonObject = buildJsonObject {
        put("type", "function_call")
        put("id", "fc_synthetic_$n")
        put("call_id", "call_${tool}_$n")
        put("name", tool)
        put("arguments", arguments)
    }

    private fun message(n: Int, text: String): JsonObject = buildJsonObject {
        put("type", "message")
        put("id", "msg_synthetic_$n")
        put("role", "assistant")
        put("status", "completed")
        putJsonArray("content") {
            addJsonObject {
                put("type", "output_text")
                put("text", text)
                putJsonArray("annotations") {}
            }
        }
    }
}

/** What the backend read for one request: its whole input, and the body as it arrived. */
internal data class BackendRead(val at: Int, val transport: Transport, val input: List<JsonObject>, val body: String)

/** Every request the backend received, and the response that answered each, so a chained frame reads whole. */
internal class BackendLedger(private val heads: ScriptedHeads, private val gpt: ScriptedGpt) {
    private val answeredBy = mutableListOf<String?>()

    fun script(answers: List<GptAnswer>) {
        heads.provider.script(*answers.map { it.reply }.toTypedArray())
    }

    /** Notes which answer each request since [before] took: the next in order, the last one repeating. */
    fun took(before: Int, answers: List<GptAnswer>) {
        val after = heads.provider.requests.size
        while (answeredBy.size < before) answeredBy += null
        (before until after).forEach { at -> answeredBy += answers[minOf(at - before, answers.lastIndex)].id }
    }

    fun requestCount(): Int = heads.provider.requests.size

    /** Keeps [answer] in [talk] and returns the one tool call it asks the client for. */
    fun toolCall(talk: CodeModeConversation, answer: ClientAnswer, rig: CodeModeRig): String =
        checkNotNull(talk.answered(answer).singleOrNull()) {
            "the head asked the client for no single tool: ${answer.describe()}\n${summary(rig)}"
        }

    /** What the backend read for each request, in arrival order. */
    fun reads(): List<BackendRead> {
        val held = HashMap<String, List<JsonObject>>()
        return heads.provider.requests.mapIndexed { at, request ->
            val parsed = Json.parseToJsonElement(request.body).jsonObject
            val body = parsed["response"] as? JsonObject ?: parsed
            val own = (body["input"] as? JsonArray).orEmpty().map { it.jsonObject }
            val previous = JsonScalars.str(body, "previous_response_id")
            val whole = if (previous == null) {
                own
            } else {
                checkNotNull(held[previous]) { "request $at continues $previous, which the backend never answered" } +
                    own
            }
            answeredBy.getOrNull(at)?.let { id -> held[id] = whole + gpt.outputs[id].orEmpty() }
            BackendRead(at, request.transport, whole, request.body)
        }
    }

    /** Each request sends every call once with a result after it, sends no result without its call, carries each
     *  reasoning id once, keeps GPT's reasoning and calls in the order GPT wrote them, and never answers with a
     *  stand-in a call whose result was sent before. */
    fun assertPaired(context: String, vararg rigs: CodeModeRig) {
        val sent = HashSet<String>()
        val written = buildMap { answeredBy.forEachIndexed { at, id -> if (id != null) putIfAbsent(id, at) } }
        val problems = reads().mapNotNull { read ->
            (problems(read, sent) + orderProblems(read.input, written)).takeIf { it.isNotEmpty() }
                ?.let { "request ${read.at} (${read.transport}): ${it.joinToString("; ")}\n  ${shape(read.input)}" }
        }
        assertTrue(problems.isEmpty()) {
            "$context\n${problems.joinToString("\n")}\n${rigs.joinToString("\n") { summary(it) }}"
        }
    }

    /** Fails unless the head logged [words], so a test that names a shape knows the shape happened. */
    fun assertLogged(rig: CodeModeRig, words: String, context: String) {
        assertTrue(rig.head.log.any { words in it }) { "$context: the head never logged \"$words\"\n${summary(rig)}" }
    }

    fun summary(rig: CodeModeRig): String {
        val requests = reads().joinToString("\n") { "  ${it.at} ${it.transport}: ${shape(it.input)}" }
        val lines = rig.head.log.takeLast(LOG_LINES).joinToString("") { "  log: ${it.trimEnd()}\n" }
        return "requests:\n$requests\n$lines"
    }

    private fun problems(read: BackendRead, sent: MutableSet<String>): List<String> {
        val items = read.input
        val problems = callProblems(items, sent) + resultProblems(items) + reasoningProblems(items)
        items.filter { type(it) in ANSWERS.values && it["output"] != JsonPrimitive(ABORTED) }
            .mapNotNullTo(sent) { callId(it) }
        return problems
    }

    /** Each call once, with a result after it, and never a stand-in where its result was sent before. */
    private fun callProblems(items: List<JsonObject>, sent: Set<String>): List<String> {
        val calls = items.withIndex().filter { ANSWERS.containsKey(type(it.value)) }
        val copies = calls.groupBy { type(it.value) to callId(it.value) }.filterValues { it.size > 1 }
            .map { (key, seen) -> "call ${key.second} goes out ${seen.size} times" }
        return copies + calls.mapNotNull { (at, call) -> answerProblem(items, at, call, sent) }
    }

    private fun answerProblem(items: List<JsonObject>, at: Int, call: JsonObject, sent: Set<String>): String? {
        val kind = ANSWERS.getValue(checkNotNull(type(call)))
        val id = callId(call)
        val result = items.drop(at + 1).firstOrNull { type(it) == kind && callId(it) == id }
            ?: return "call $id goes out with no result after it"
        return "call $id goes out with a stand-in where its result was sent before"
            .takeIf { result["output"] == JsonPrimitive(ABORTED) && id in sent }
    }

    /** No result goes out whose call the request does not carry, a server-side tool search aside. */
    private fun resultProblems(items: List<JsonObject>): List<String> =
        items.filter { type(it) in ANSWERS.values && !serverSearch(it) }.mapNotNull { result ->
            val owner = items.any { ANSWERS[type(it)] == type(result) && callId(it) == callId(result) }
            "result ${callId(result)} goes out without its call".takeUnless { owner }
        }

    /** GPT's reasoning and calls go out in the order GPT wrote them: [written] is when the backend first gave each
     *  response, so an item may not follow one from a response GPT wrote after its own. */
    private fun orderProblems(items: List<JsonObject>, written: Map<String, Int>): List<String> {
        var latest: Pair<String, Int>? = null
        return items.mapNotNull { item ->
            val id = authored(item) ?: return@mapNotNull null
            val at = written["resp_synthetic_${id.substringAfterLast('_')}"] ?: return@mapNotNull null
            val before = latest
            if (before != null && at < before.second) {
                "$id goes out after ${before.first}, which GPT wrote later"
            } else {
                latest = id to at
                null
            }
        }
    }

    /** The id of an item GPT wrote in one of its numbered responses: its reasoning, its script or its wait. */
    private fun authored(item: JsonObject): String? = when (type(item)) {
        "reasoning" -> JsonScalars.str(item, "id")
        "function_call", "custom_tool_call" -> callId(item)
        else -> null
    }?.takeIf { AUTHORED.matches(it) }

    private fun reasoningProblems(items: List<JsonObject>): List<String> =
        items.filter { type(it) == "reasoning" }.mapNotNull { JsonScalars.str(it, "id") }
            .groupingBy { it }.eachCount().filterValues { it > 1 }
            .map { (id, count) -> "reasoning $id goes out $count times" }

    /** The input as one line: each item's kind and the id that pairs or names it. */
    private fun shape(items: List<JsonObject>): String = items.joinToString(" ", transform = ::label)

    private fun label(item: JsonObject): String {
        val type = type(item) ?: return message(item)
        val aborted = if (item["output"] == JsonPrimitive(ABORTED)) "[aborted]" else ""
        return when {
            type == "reasoning" -> "R:${JsonScalars.str(item, "id")}"
            type in ANSWERS -> "${JsonScalars.str(item, "name") ?: type}(${callId(item)})"
            type in ANSWERS.values -> "=>${callId(item)}$aborted"
            type == "message" -> message(item)
            else -> type
        }
    }

    private fun message(item: JsonObject): String = "${JsonScalars.str(item, "role") ?: "?"}-msg"

    private fun type(item: JsonObject): String? = JsonScalars.str(item, "type")

    private fun callId(item: JsonObject): String? = JsonScalars.str(item, "call_id")

    private fun serverSearch(item: JsonObject): Boolean =
        type(item) == "tool_search_output" && JsonScalars.str(item, "execution") == "server"
}

/** A codex head in code mode over the scripted backend, with a scripted runtime under it. */
internal class CodeModeRig(
    val head: ScriptedHead,
    private val ledger: BackendLedger,
    private val model: String,
    /** The scripts the client runs itself, as the mod's requests reach them. */
    val clientScripts: ClientScripts,
) {

    /** One request of [talk], answered by [answers] in order, the last repeating. A head that never answers fails
     *  the test with what the backend read and what the head logged, rather than holding the run. */
    suspend fun turn(talk: CodeModeConversation, vararg answers: GptAnswer): ClientAnswer {
        val before = ledger.requestCount()
        ledger.script(answers.toList())
        val body = JsonObject(talk.body() + ("model" to JsonPrimitive(model)))
        val request = ClientRequest(text = "", stream = true, session = talk.session, extra = body)
        val answer = withTimeoutOrNull(TURN_LIMIT_MS) {
            val stream = head.client.open(request)
            val deliveries = answers.mapNotNull { it.delivery }
            require(deliveries.size <= 1) { "One client observation may release at most one truncated reply" }
            val delivery = deliveries.singleOrNull()
            try {
                delivery?.let {
                    val seen = stream.awaitText(it.text)
                    assertTrue(
                        it.text in seen.text,
                    ) { "The intended partial output never reached the client: ${seen.describe()}" }
                    it.observed.complete(Unit)
                }
                stream.finish()
            } finally {
                delivery?.observed?.complete(Unit)
                if (!stream.finished) stream.hangUp()
            }
        }
        ledger.took(before, answers.toList())
        return answer ?: fail("the head never answered within ${TURN_LIMIT_MS / 1000} s\n${ledger.summary(this)}")
    }

    /** One request of [talk] as [turn] makes it, with [watch] reading the answer while it still arrives. */
    suspend fun watch(
        talk: CodeModeConversation,
        vararg answers: GptAnswer,
        watch: suspend (ClientStream) -> Unit,
    ): ClientAnswer {
        val before = ledger.requestCount()
        ledger.script(answers.toList())
        val body = JsonObject(talk.body() + ("model" to JsonPrimitive(model)))
        val request = ClientRequest(text = "", stream = true, session = talk.session, extra = body)
        val answer = withTimeoutOrNull(TURN_LIMIT_MS) {
            val stream = head.client.open(request)
            try {
                watch(stream)
                stream.finish()
            } finally {
                if (!stream.finished) stream.hangUp()
            }
        }
        ledger.took(before, answers.toList())
        return answer ?: fail("the head never answered within ${TURN_LIMIT_MS / 1000} s\n${ledger.summary(this)}")
    }

    companion object {
        /** A head on [model], a responses-lite one: [CODE_MODE_MODEL] unless a test names a model the backend cuts,
         *  whose turns the head runs round by round (the fold). */
        suspend fun start(
            heads: ScriptedHeads,
            tmp: Path,
            ledger: BackendLedger,
            webSocket: Boolean,
            model: String = CODE_MODE_MODEL,
        ): CodeModeRig = start(heads, tmp, ledger, CodeModeRigHead(webSocket, model))

        /** A head as [head] describes it, its runtime included. */
        suspend fun start(heads: ScriptedHeads, tmp: Path, ledger: BackendLedger, head: CodeModeRigHead): CodeModeRig {
            val (webSocket, model, runtime) = head
            val kind = if (webSocket) "codex-ws" else "codex"
            var prefix = ""
            lateinit var bridge: CodexCodeModeBridge
            val scripted = heads.custom(kind) { tuning, log ->
                prefix = tuning.catalog.discoveryPrefix
                bridge = CodexCodeModeBridge(
                    CodeModeBridgeConfig(
                        runtimes = runtime,
                        state = CodeModeStateLocation(tmp.resolve("records-$kind"), tmp.resolve("legacy-$kind.json")),
                        log = log,
                    ),
                )
                val quirks = head.quirks.let {
                    if (webSocket) it.withWebSocketToml(true).withWebSocketPrefillToml(head.prefill) else it
                }
                val catalog = ModelCatalog(
                    tuning.catalog.discoveryPrefix,
                    listOf(ModelEntry(model, label = "Scripted GPT", contextWindow = CONTEXT_WINDOW)),
                    defaultContextWindow = CONTEXT_WINDOW,
                )
                CodexProvider(
                    tuning.copy(
                        catalog = catalog,
                        pinnedModel = model,
                        locations = tuning.locations.copy(stateDir = tmp.resolve("state-$kind")),
                    ),
                    ReasoningSettings(head.display, true, "high", "detailed"),
                    quirks,
                    log = log,
                    codeMode = CodexCodeModeWiring(bridge, listOf(model)),
                )
            }
            return CodeModeRig(scripted, ledger, "$prefix$model", bridge.clientScripts)
        }
    }
}

/** The head a rig starts: its transport, the model it pins, and the runtime its scripts run on. */
internal data class CodeModeRigHead(
    val webSocket: Boolean,
    val model: String = CODE_MODE_MODEL,
    val runtime: () -> NativeCodeModeLifecycle = { ScriptedCodeModeRuntime() },
    /** How the head shows GPT's reasoning; this machine's claudex shows it as thinking. */
    val display: ReasoningDisplay = ReasoningDisplay.OFF,
    /** Whether a websocket round is prefilled before its full send, as this machine's claudex does. */
    val prefill: Boolean = false,
    val quirks: ResponsesQuirks = CodexQuirks().defaultQuirks(),
)

/** The code-mode runtime: a script's source names its cell, and says whether it yields before it asks the client to
 *  Read. A yielded script finishes once the client's result arrives. */
internal class ScriptedCodeModeRuntime : NativeCodeModeLifecycle {
    override suspend fun startNativeSession(
        sessionKey: String,
        source: String,
        tools: Set<String>,
        descriptions: Map<String, String>,
        options: NativeCodeModeOptions,
    ): NativeCodeModeCell {
        val cell = Regex("cell:(\\S+)").find(source)?.groupValues?.get(1) ?: "cell"
        val steps = buildList {
            if ("yield" in source) add(CodeModeStep.Yielded(cell, "started $cell"))
            if ("read" in source) {
                add(CodeModeStep.Calls(listOf(CodeModeCall("$cell-read", "Read", JsonObject(emptyMap())))))
            }
            add(CodeModeStep.Completed("finished $cell"))
        }
        return ScriptedCodeModeCell(cell, ArrayDeque(steps))
    }

    override fun close() = Unit
}

internal class ScriptedCodeModeCell(override val cellId: String, private val steps: ArrayDeque<CodeModeStep>) :
    NativeCodeModeCell {
    override suspend fun submitResults(results: List<CodeModeResult>) = Unit

    override suspend fun advance(results: List<CodeModeResult>): CodeModeStep = next()

    override suspend fun observe(yieldTimeMs: Long): CodeModeStep = next()

    override suspend fun terminate(): CodeModeStep = CodeModeStep.Completed("", terminated = true)

    override fun close() = Unit

    private fun next(): CodeModeStep = synchronized(steps) { steps.removeFirstOrNull() } ?: CodeModeStep.Completed("")
}
