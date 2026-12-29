// Parses Desktop Messages requests for the native agy ACP session.
package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import java.util.UUID

/** Parsed view of an Anthropic `/v1/messages` request handled by [AntigravityDoorEngine]. [trailingToolResults] are the
 *  last user message's. Keep adjacent user blocks independent until the mailbox selects the actual deliveries. */
internal data class DoorAgyAsk(
    val model: String,
    val effort: String?,
    val tools: List<AnthropicToolDef>,
    val transcript: DoorAgyTranscript,
    val conversationKey: String,
    val trailingToolResults: List<BridgedToolResult>,
    val latestUserContent: JsonElement?,
    val turnRoot: String = "",
    val besideResults: List<JsonObject> = emptyList(),
) {
    /** The last raw result may be a repeat. Attach the correction once to a result agy will actually get. */
    fun pendingResults(ids: Set<String>): List<BridgedToolResult> {
        val pending = trailingToolResults.distinctBy { it.toolUseId }.filter { it.toolUseId in ids }
        val last = pending.lastOrNull() ?: return pending
        if (besideResults.isEmpty()) return pending
        val beside = listOf(DoorToolRpc.text(CAME_BESIDE)) + DoorToolResults().items(JsonArray(besideResults))
        return pending.dropLast(1) + last.copy(content = last.content + beside)
    }
}

internal object DoorAgyRequestParser {
    private val attribution = Regex(
        """^x-anthropic-billing-header: cc_version=[^;\s]+; cc_entrypoint=[^;\s]+;""" +
            """(?: [a-z_]+=[^;\s]+;)*[ \t]*(?:\r?\n|$)""",
    )
    private val digests = DoorDigests()
    private val toolResults = DoorToolResults()
    private val handoff = DoorOpeningHandoff()

    fun parse(
        request: JsonObject,
        upstreamModel: String,
        turn: DoorTurnScope = DoorTurnScope(),
    ): DoorAgyAsk {
        val messages = (handoff.active(request)["messages"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val systemPrompt = parseSystemPrompt(request["system"])
        val tools = parseTools(request["tools"] as? JsonArray, turn.localTools)
        val effort = parseEffort(request)
        val last = messages.lastOrNull()
        val lastIsUser = JsonScalars.str(last, ASK_ROLE) == ASK_USER
        val content = last?.get(ASK_CONTENT).takeIf { lastIsUser }
        val trailingToolResults = extractToolResults(content)
        val latestUserContent = if (lastIsUser) freshPromptContent(last?.get(ASK_CONTENT), messages) else null
        val conversationKey = deriveConversationKey(messages, turn.sessionHint)
        val earlier = messages.dropLast(1)
        return DoorAgyAsk(
            model = upstreamModel,
            effort = effort,
            tools = tools,
            transcript = DoorAgyTranscript(
                systemOnlyPrefix = handoff.systemPrefix(systemPrompt),
                history = handoff.history(earlier.mapNotNull { formatMessage(it) }),
                earlier = earlier,
                said = listOf(digests.of(listOf(systemPrompt.orEmpty()))) + messages.map(digests::message),
            ),
            conversationKey = conversationKey,
            trailingToolResults = trailingToolResults,
            besideResults = if (trailingToolResults.isEmpty()) emptyList() else extractBeside(content),
            latestUserContent = latestUserContent,
            turnRoot = turnRoot(messages, systemPrompt),
        )
    }

    /** A client tool callback is still part of the preceding user turn. */
    private fun turnRoot(messages: List<JsonObject>, system: String?): String {
        val last = messages.indexOfLast {
            JsonScalars.str(it, ASK_ROLE) == ASK_USER && extractToolResults(it[ASK_CONTENT]).isEmpty()
        }
        val prefix = if (last < 0) messages else messages.take(last + 1)
        return digests.of(listOf(system.orEmpty()) + prefix.map(digests::message))
    }

    // Exclude Claude Code's request attribution from both the instructions and their continuity digest.
    private fun instructions(text: String): String = text.trim().replaceFirst(attribution, "").trim()

    private fun parseSystemPrompt(raw: JsonElement?): String? = when (raw) {
        is JsonPrimitive -> JsonScalars.str(raw)?.let(::instructions)?.takeIf { it.isNotEmpty() }
        is JsonArray -> raw.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            if (JsonScalars.str(obj, ASK_TYPE) != ASK_TEXT) return@mapNotNull null
            JsonScalars.str(obj, ASK_TEXT)?.let(::instructions)
        }.filter { it.isNotEmpty() }.joinToString("\n\n").takeIf { it.isNotEmpty() }
        null, is JsonObject -> null
    }

    internal fun formatMessage(message: JsonObject, records: DoorHistoryRecords? = null): String? {
        val role = JsonScalars.str(message, ASK_ROLE) ?: return null
        val isUser = role != ASK_ASSISTANT
        val label = if (role == ASK_ASSISTANT) "Assistant" else "User"
        val body = formatContent(message[ASK_CONTENT], records, isUser)
        return body.takeIf { it.isNotEmpty() }?.let { "$label: $it" }
    }

    private fun parseTools(
        raw: JsonArray?,
        localTools: Set<String>,
    ): List<AnthropicToolDef> = raw.orEmpty().mapNotNull { entry ->
        val obj = entry as? JsonObject ?: return@mapNotNull null
        val name = JsonScalars.str(obj, ASK_NAME)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val schema = obj["input_schema"] as? JsonObject ?: return@mapNotNull null
        val description = JsonScalars.str(obj, "description").orEmpty()
        AnthropicToolDef(name, description, orderedObject(schema), local = name in localTools)
    }.sortedBy { it.name }

    internal fun orderedObject(schema: JsonObject): JsonObject =
        JsonObject(schema.toSortedMap().mapValues { ordered(it.value) })

    private fun ordered(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> orderedObject(element)
        is JsonArray -> JsonArray(element.map(::ordered))
        is JsonPrimitive -> element
    }

    private fun parseEffort(request: JsonObject): String? {
        val explicit = JsonScalars.str(request["output_config"] as? JsonObject, "effort")
            ?: JsonScalars.str(request, "effort")
        if (!explicit.isNullOrBlank()) return normalizeEffort(explicit)
        val budget = JsonScalars.long(request["thinking"] as? JsonObject, "budget_tokens") ?: return null
        return when {
            budget <= LOW_BUDGET_MAX -> "low"
            budget <= MEDIUM_BUDGET_MAX -> "medium"
            budget <= HIGH_BUDGET_MAX -> "high"
            else -> "xhigh"
        }
    }

    private fun normalizeEffort(raw: String): String = when (raw.lowercase()) {
        "max" -> "xhigh"
        else -> raw.lowercase()
    }

    private fun extractToolResults(content: JsonElement?): List<BridgedToolResult> {
        return (content as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { block ->
            if (JsonScalars.str(block, ASK_TYPE) != BLOCK_TOOL_RESULT) return@mapNotNull null
            val id = JsonScalars.str(block, "tool_use_id") ?: return@mapNotNull null
            val isError = JsonScalars.str(block, "is_error") == "true"
            BridgedToolResult(id, toolResults.items(block[ASK_CONTENT]), isError)
        }
    }

    private fun extractBeside(content: JsonElement?): List<JsonObject> {
        return (content as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .filterNot { JsonScalars.str(it, ASK_TYPE) == BLOCK_TOOL_RESULT }
    }

    /** Prepares the latest user message's [content] for a fresh ACP prompt (initial turn or post-eviction/restart),
     *  rendering `tool_result` blocks as text in place, each followed by its images, so trailing tool results survive
     *  restart/eviction in exact order beside any text or image blocks. */
    private fun freshPromptContent(content: JsonElement?, messages: List<JsonObject>): JsonElement? = when (content) {
        null -> null
        is JsonPrimitive -> cleanLatestPrimitive(content)
        is JsonArray -> {
            val names by lazy { toolNamesById(messages) }
            val mapped = content.flatMap { item -> mapFreshBlock(item, names) }
            if (mapped.isEmpty()) content else buildJsonArray { mapped.forEach(::add) }
        }
        is JsonObject -> content
    }

    private fun cleanLatestPrimitive(content: JsonPrimitive): JsonPrimitive {
        val raw = JsonScalars.str(content) ?: return content
        val cleaned = handoff.cleanUserText(raw)
        return if (cleaned.isNotEmpty()) JsonPrimitive(cleaned) else content
    }

    private fun mapFreshBlock(item: JsonElement, names: Map<String, String>): List<JsonElement> {
        val obj = item as? JsonObject ?: return listOf(item)
        return when (JsonScalars.str(obj, ASK_TYPE)) {
            BLOCK_TOOL_RESULT -> {
                val said = buildJsonObject {
                    put(ASK_TYPE, ASK_TEXT)
                    put(ASK_TEXT, formatFreshToolResult(obj, names))
                }
                listOf(said) + toolResults.images(obj[ASK_CONTENT])
            }
            ASK_TEXT -> {
                val cleaned = handoff.cleanUserText(JsonScalars.str(obj, ASK_TEXT).orEmpty())
                if (cleaned.isEmpty()) {
                    emptyList()
                } else {
                    listOf(
                        buildJsonObject {
                            put(ASK_TYPE, ASK_TEXT)
                            put(ASK_TEXT, cleaned)
                        },
                    )
                }
            }
            else -> listOf(item)
        }
    }

    private fun toolNamesById(messages: List<JsonObject>): Map<String, String> = messages.asSequence()
        .flatMap { (it[ASK_CONTENT] as? JsonArray).orEmpty() }
        .filterIsInstance<JsonObject>()
        .filter { JsonScalars.str(it, ASK_TYPE) == BLOCK_TOOL_USE }
        .mapNotNull { block ->
            val id = JsonScalars.str(block, "id") ?: return@mapNotNull null
            JsonScalars.str(block, ASK_NAME)?.let { id to it }
        }.toMap()

    private fun formatFreshToolResult(block: JsonObject, names: Map<String, String>): String {
        val id = JsonScalars.str(block, "tool_use_id")
        val isError = JsonScalars.str(block, "is_error") == "true"
        val label = if (isError) "Tool error" else "Tool result"
        val idSuffix = id?.let { " ($it)" }.orEmpty()
        val text = toolResults.text(block[ASK_CONTENT])
        val name = names[id]
        val target = if (name == null) idSuffix else " for $name$idSuffix"
        return "[$label$target: ${text.ifEmpty { "(empty)" }}]"
    }

    private fun formatContent(
        content: JsonElement?,
        records: DoorHistoryRecords? = null,
        isUser: Boolean = false,
    ): String = when (content) {
        null -> ""
        is JsonPrimitive -> {
            val raw = JsonScalars.str(content).orEmpty()
            if (isUser) handoff.cleanUserText(raw) else raw.trim()
        }
        is JsonArray -> content.mapNotNull { item ->
            val block = item as? JsonObject ?: return@mapNotNull null
            formatBlock(block, records, isUser)
        }.joinToString("\n")
        is JsonObject -> ""
    }

    private fun formatBlock(block: JsonObject, records: DoorHistoryRecords?, isUser: Boolean): String? {
        return when (JsonScalars.str(block, ASK_TYPE)) {
            ASK_TEXT -> {
                val raw = JsonScalars.str(block, ASK_TEXT).orEmpty()
                val text = if (isUser) handoff.cleanUserText(raw) else raw.trim()
                text.takeIf { it.isNotEmpty() }
            }
            BLOCK_TOOL_USE -> historicalCall(block, records)
            BLOCK_TOOL_RESULT -> {
                val label = if (JsonScalars.str(block, "is_error") == "true") "Tool error" else "Tool result"
                val text = toolResults.text(block[ASK_CONTENT]).ifEmpty { "(empty)" }
                historicalTool(label, JsonScalars.str(block, "tool_use_id"), text, records)
            }
            BLOCK_IMAGE -> "[image]"
            BLOCK_DOCUMENT -> formatHistoricalDocument(block, records)
            else -> null
        }
    }

    private fun historicalCall(block: JsonObject, records: DoorHistoryRecords?): String? {
        val name = JsonScalars.str(block, ASK_NAME)?.takeIf { it.isNotEmpty() } ?: return null
        val input = (block["input"] as? JsonObject)?.let(JsonWire::string) ?: "{}"
        return historicalTool("Tool $name", JsonScalars.str(block, "id"), input, records)
    }

    private fun historicalTool(label: String, id: String?, body: String, records: DoorHistoryRecords?): String {
        val target = if (id.isNullOrEmpty()) label else "$label ($id)"
        val text = "[$target: $body]"
        return records?.reference(target, text) ?: text
    }

    private fun formatHistoricalDocument(block: JsonObject, records: DoorHistoryRecords?): String {
        val source = block["source"] as? JsonObject
        val title = JsonScalars.str(block, "title")?.takeIf(String::isNotBlank)
        if (JsonScalars.str(source, ASK_TYPE) == ASK_TEXT) {
            val data = JsonScalars.str(source, "data")?.trim().orEmpty()
            val label = title?.let { "Document $it" } ?: "Document"
            if (data.isEmpty()) return "[$label: (empty)]"
            val text = "[$label: $data]"
            return records?.reference(label, text) ?: text
        }
        return title?.let { "[document: $it]" } ?: "[document]"
    }

    private fun deriveConversationKey(messages: List<JsonObject>, sessionHint: String?): String {
        val firstUser = messages.firstOrNull { JsonScalars.str(it, ASK_ROLE) == ASK_USER }
        val seed = firstUser?.let { formatContent(it[ASK_CONTENT], isUser = true) }.orEmpty()
        val combined = listOfNotNull(sessionHint?.takeIf { it.isNotBlank() }, seed.takeIf { it.isNotBlank() })
            .joinToString("|")
        if (combined.isEmpty()) return "ephemeral-${UUID.randomUUID()}"
        return digests.of(listOf(combined))
    }
}

internal const val ASK_ROLE: String = "role"
internal const val ASK_CONTENT: String = "content"
internal const val ASK_TYPE: String = "type"
private const val ASK_NAME = "name"
private const val ASK_USER = "user"
internal const val ASK_ASSISTANT: String = "assistant"
internal const val ASK_TEXT: String = "text"
private const val CAME_BESIDE = "[Not from the tool. The person or their app sent the following with this result:]"
private const val BLOCK_TOOL_USE = "tool_use"
private const val BLOCK_TOOL_RESULT = "tool_result"
private const val BLOCK_IMAGE = "image"
private const val BLOCK_DOCUMENT = "document"

// why: Anthropic thinking budget_tokens thresholds mapping Desktop's thinking picker to agy effort levels.
private const val LOW_BUDGET_MAX = 4_096L

// why: medium thinking budget upper bound before escalating agy effort to high.
private const val MEDIUM_BUDGET_MAX = 16_384L

// why: high thinking budget upper bound before escalating agy effort to xhigh.
private const val HIGH_BUDGET_MAX = 32_768L
