// Parses Desktop Messages requests for the native agy ACP session.
package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.client.ClientNotes
import splice.core.prompt.ParagraphStrip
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
    val latestUserContent: JsonElement,
    val besideResults: List<JsonObject> = emptyList(),
    val clientSession: String? = null,
    val textOnlySummary: Boolean = false,
    val adoptedSummary: String? = null,
) {
    val turnRoot: String get() = transcript.turnRoot

    fun summaryOwner(client: String? = clientSession): SummaryOwner? =
        client?.let { SummaryOwner(it, model, effort, tools) }

    /** Opening history is text on the hook. Carry its user images as ACP blocks alongside
     * the new input. The active history excludes both the archive and the current user message. */
    fun withHistoryImages(): DoorAgyAsk {
        val reader = DoorToolResults()
        val images = transcript.earlier.filter { JsonScalars.str(it, ASK_ROLE) == ASK_USER }
            .flatMap { reader.images(it[ASK_CONTENT]) }
        if (images.isEmpty()) return this
        val input = when (val content = latestUserContent) {
            is JsonArray -> content
            is JsonObject -> listOf(content)
            is JsonPrimitive -> listOf(DoorToolRpc.text(content.content))
        }
        return copy(latestUserContent = JsonArray(images + input))
    }

    /** A repeated callback cannot answer an already settled call. */
    fun pendingResults(ids: Set<String>): List<BridgedToolResult> =
        trailingToolResults.distinctBy { it.toolUseId }.filter { it.toolUseId in ids }
}

internal object DoorAgyRequestParser {
    private val clientNotes = ClientNotes()
    private val digests = DoorDigests()
    private val annotations = DoorNotes()
    private val toolResults = DoorToolResults()
    private val handoff = DoorOpeningHandoff()
    private val reader = DoorConversationReader()
    private val summary = DoorSummary()

    fun parse(
        request: JsonObject,
        upstreamModel: String,
        turn: DoorTurnScope = DoorTurnScope(),
        systemStrip: ParagraphStrip? = null,
    ): DoorAgyAsk = requireNotNull(read(request, upstreamModel, turn, systemStrip))

    fun read(
        request: JsonObject,
        upstreamModel: String,
        turn: DoorTurnScope,
        systemStrip: ParagraphStrip? = null,
    ): DoorAgyAsk? {
        val conversation = reader.from(handoff.active(request)) ?: return null
        val messages = conversation.dialogue
        val content = conversation.input
        val activeStrip = systemStrip?.takeUnless { turn.compaction || turn.auxiliary }
        val systemPrompt = parseSystemPrompt(request["system"], activeStrip)
        val results = extractToolResults(content)
        val speech = messages.map(digests::message)
        val notesByTurn = if (turn.sessionHint.isNullOrBlank()) emptyMap() else annotations.of(messages)
        val notes = conversation.context.mapNotNull(::parseSystemPrompt)
        return DoorAgyAsk(
            model = upstreamModel,
            effort = parseEffort(request),
            tools = parseTools(request["tools"] as? JsonArray, turn.localTools),
            transcript = DoorAgyTranscript(
                systemOnlyPrefix = handoff.systemPrefix(systemPrompt),
                history = handoff.history(conversation.history.mapNotNull { formatMessage(it) }),
                earlier = conversation.history,
                notes = notesByTurn,
                turnRoot = digests.of(listOf(systemPrompt.orEmpty()) + speech.take(conversation.turnLength)),
                turnContext = notes.joinToString("\n\n").ifEmpty { null },
                continuation = conversation.continuation,
                said = listOf(digests.of(listOf(systemPrompt.orEmpty()))) + speech,
            ),
            conversationKey = deriveConversationKey(messages, turn.sessionHint, notesByTurn),
            trailingToolResults = results,
            besideResults = if (results.isEmpty()) emptyList() else extractBeside(content),
            textOnlySummary = summary.matches(turn, conversation),
            adoptedSummary = if (turn.desktopInput) summary.adopted(messages.firstOrNull()) else null,
            latestUserContent = freshPromptContent(content, messages),
            clientSession = turn.sessionHint?.takeIf { turn.desktopInput && !turn.compaction && !turn.auxiliary },
        )
    }

    // Exclude Claude Code's request attribution from both the instructions and their continuity digest.
    private fun instructions(text: String, systemStrip: ParagraphStrip? = null): String {
        val trimmed = clientNotes.withoutAttribution(text.trim()).trim()
        return if (trimmed.isEmpty() || systemStrip == null) trimmed else systemStrip.strip(trimmed).text.trim()
    }

    private fun parseSystemPrompt(raw: JsonElement?, systemStrip: ParagraphStrip? = null): String? = when (raw) {
        is JsonPrimitive -> JsonScalars.str(raw)?.let { instructions(it, systemStrip) }?.takeIf { it.isNotEmpty() }
        is JsonArray -> raw.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            if (JsonScalars.str(obj, ASK_TYPE) != ASK_TEXT) return@mapNotNull null
            JsonScalars.str(obj, ASK_TEXT)?.let { instructions(it, systemStrip) }
        }.filter { it.isNotEmpty() }.joinToString("\n\n").takeIf { it.isNotEmpty() }
        null, is JsonObject -> null
    }

    internal fun formatMessage(message: JsonObject, records: DoorHistoryRecords? = null): String? {
        val role = JsonScalars.str(message, ASK_ROLE) ?: return null
        val label = when (role) {
            ASK_ASSISTANT -> "Assistant"
            ASK_USER -> "User"
            else -> "System"
        }
        val body = formatContent(message[ASK_CONTENT], records)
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
    private fun freshPromptContent(content: JsonElement, messages: List<JsonObject>): JsonElement = when (content) {
        is JsonPrimitive -> content
        is JsonArray -> {
            val names by lazy { toolNamesById(messages) }
            val mapped = content.flatMap { item ->
                val obj = item as? JsonObject
                if (obj != null && JsonScalars.str(obj, ASK_TYPE) == BLOCK_TOOL_RESULT) {
                    val said = buildJsonObject {
                        put(ASK_TYPE, ASK_TEXT)
                        put(ASK_TEXT, formatFreshToolResult(obj, names))
                    }
                    listOf(said) + toolResults.images(obj[ASK_CONTENT])
                } else {
                    listOf(item)
                }
            }
            JsonArray(mapped)
        }
        is JsonObject -> content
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

    private fun formatContent(content: JsonElement?, records: DoorHistoryRecords? = null): String = when (content) {
        null -> ""
        is JsonPrimitive -> JsonScalars.str(content).orEmpty()
        is JsonArray -> content.mapNotNull { item ->
            val block = item as? JsonObject ?: return@mapNotNull null
            formatBlock(block, records)
        }.joinToString("\n")
        is JsonObject -> ""
    }

    private fun formatBlock(block: JsonObject, records: DoorHistoryRecords?): String? {
        return when (JsonScalars.str(block, ASK_TYPE)) {
            ASK_TEXT -> JsonScalars.str(block, ASK_TEXT)?.takeIf { it.isNotEmpty() }
            BLOCK_TOOL_USE -> historicalCall(block, records)
            BLOCK_TOOL_RESULT -> {
                val label = if (JsonScalars.str(block, "is_error") == "true") "Tool error" else "Tool result"
                val text = toolResults.text(block[ASK_CONTENT]).ifEmpty { "(empty)" }
                historicalTool(label, JsonScalars.str(block, "tool_use_id"), text, records)
            }
            BLOCK_IMAGE -> "[image]"
            BLOCK_DOCUMENT -> formatHistoricalDocument(block)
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

    private fun formatHistoricalDocument(block: JsonObject): String {
        val source = block["source"] as? JsonObject
        val title = JsonScalars.str(block, "title")?.takeIf(String::isNotBlank)
        if (JsonScalars.str(source, ASK_TYPE) == ASK_TEXT) {
            val data = JsonScalars.str(source, "data")?.trim().orEmpty()
            val prefix = title?.let { "Document $it: " } ?: "Document: "
            return if (data.isEmpty()) "[$prefix(empty)]" else "[$prefix$data]"
        }
        return title?.let { "[document: $it]" } ?: "[document]"
    }

    private fun deriveConversationKey(
        messages: List<JsonObject>,
        sessionHint: String?,
        notes: Map<Int, DoorNote>,
    ): String {
        val first = messages.indexOfFirst { JsonScalars.str(it, ASK_ROLE) == ASK_USER }
        val seed = notes[first + 1]?.anchor
            ?: messages.getOrNull(first)?.let { formatContent(it[ASK_CONTENT]) }.orEmpty()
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
internal const val ASK_USER = "user"
internal const val ASK_ASSISTANT: String = "assistant"
internal const val ASK_TEXT: String = "text"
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
