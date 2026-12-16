package splice.dialect.responses.request

import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.wire.AnthropicMessage
import splice.core.wire.ContentBlock
import splice.core.wire.DocumentBlock
import splice.core.wire.ImageBlock
import splice.core.wire.RedactedThinkingBlock
import splice.core.wire.TextBlock
import splice.core.wire.ThinkingBlock
import splice.core.wire.ToolDefinition
import splice.core.wire.ToolResultBlock
import splice.core.wire.ToolUseBlock
import splice.core.wire.UnknownBlock
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.reasoning.ReasoningTextEmitter
import splice.dialect.responses.reasoning.ResponsesHistoryInput
import splice.dialect.responses.reasoning.ResponsesReasoningInject
import splice.dialect.responses.tools.HistoryTools
import splice.upstream.ToolNameShortener

internal class ResponsesInputBuilder(
    private val quirks: ResponsesQuirks,
    loopGuardDirectives: Map<String, String>,
    names: ToolNameShortener,
    private val historyTools: HistoryTools,
    knownTools: MutableMap<String, ToolDefinition>,
    private val inject: ResponsesReasoningInject,
    private val lite: Boolean,
) {

    private val parts = ResponsesInputParts(quirks.request.minImageEdgePx)
    private val documents = ResponsesDocumentParts(quirks)
    private val tools = ResponsesInputTools(
        quirks,
        loopGuardDirectives,
        names,
        knownTools,
        historyTools.listed,
        historyTools.policy,
    )

    internal fun appendMessage(
        sink: JsonArrayBuilder,
        msg: AnthropicMessage,
        commentaryEnd: Int,
        history: ResponsesHistoryInput? = null,
    ) {
        val context = msg.role == ResponsesContextMessage.CLIENT_ROLE && lite
        val explicit = msg.phase?.let { name -> AssistantPhase.entries.firstOrNull { it.wire == name } }
        msg.content.forEachIndexed { at, block ->
            if (block is TextBlock) {
                val emit = ReasoningTextEmitter { text ->
                    sink.add(
                        if (context) {
                            ResponsesContextMessage.item(text)
                        } else {
                            parts.roleText(msg.role, text, phaseOf(msg.role, explicit, at < commentaryEnd))
                        },
                    )
                }
                if (history == null) emit(block.text) else history.text(sink, msg.role, block.text, emit)
            } else {
                appendBlock(sink, msg.role, block)
                history?.cursor?.append(msg.role, block)
            }
            history?.inject(sink)
        }
    }

    /** Preserve an original assistant phase. Only infer it for clients that discarded it. */
    private fun phaseOf(role: String, explicit: AssistantPhase?, beforeCall: Boolean): AssistantPhase? = when {
        role != ROLE_ASSISTANT -> null
        explicit != null -> explicit
        beforeCall -> AssistantPhase.COMMENTARY
        else -> AssistantPhase.FINAL_ANSWER
    }

    private fun appendBlock(
        sink: JsonArrayBuilder,
        role: String,
        block: ContentBlock,
    ) {
        when (block) {
            is TextBlock -> Unit // appendMessage writes text, with its phase
            is ImageBlock -> appendImage(sink, block)
            is DocumentBlock -> appendDocument(sink, block)
            is RedactedThinkingBlock -> inject.appendRedactedThinking(sink, block)
            is ToolUseBlock -> tools.appendToolUse(sink, block, inject, historyTools.declareByName)
            is ToolResultBlock -> appendToolResult(sink, block)
            is ThinkingBlock -> Unit // visible thinking never rides back upstream
            is UnknownBlock -> appendUnknown(sink, role, block)
        }
    }

    private fun appendToolResult(sink: JsonArrayBuilder, block: ToolResultBlock) {
        tools.appendToolResult(sink, block)
        // A source tool search loads its referenced schema only after this result. Lite's
        // outer executor owns its nested catalog, so it must not receive a direct function.
        if (!lite) {
            block.content.filterIsInstance<UnknownBlock>().forEach { loaded ->
                tools.appendLoadedTool(sink, loaded)
            }
        }
    }

    /** A block kind splice does not enumerate (search results, server tool results from a session that began on
     *  another head) cannot ride this wire; it leaves an honest marker, except source removals. A head with a caller
     *  tells a removal in words where it happened. On any other, the current callable surface rides the request's
     *  tool list, or its allowed_tools on a head that takes changes inline, and nothing is written here. */
    private fun appendUnknown(
        sink: JsonArrayBuilder,
        role: String,
        block: UnknownBlock,
    ) {
        when {
            role == ResponsesContextMessage.CLIENT_ROLE && block.type == SOURCE_TOOL_ADDITION ->
                tools.appendToolAddition(sink, block)
            role == ResponsesContextMessage.CLIENT_ROLE && block.type == SOURCE_TOOL_REMOVAL ->
                tools.appendToolRemoval(sink, block)
            else -> sink.add(parts.roleText("user", tools.omission(block)))
        }
    }

    private fun appendDocument(sink: JsonArrayBuilder, block: DocumentBlock) {
        val content = documents.message(block)
        if (content == null) {
            sink.add(
                parts.roleText(
                    "user",
                    "[document omitted by ${quirks.providerTag} proxy: " +
                        "${block.source?.mediaType ?: "unknown type"}]",
                ),
            )
        } else if (content.isNotEmpty()) {
            sink.add(
                buildJsonObject {
                    put("role", "user")
                    put(FIELD_CONTENT, buildJsonArray { content.forEach { add(it) } })
                },
            )
        }
    }

    private fun appendImage(sink: JsonArrayBuilder, block: ImageBlock) {
        // DR-155: an undersized image gets its OWN sentence. Falling through to the marker below
        // would print "unsupported source", which is false and undebuggable — the source is
        // perfectly supported and read cleanly; the BACKEND refuses images that small, and only
        // saying so tells the operator (and the model) what actually happened.
        parts.belowFloor(block.source)?.let { min ->
            val why = parts.floorReason(min)
            sink.add(parts.roleText("user", "[image omitted by ${quirks.providerTag} proxy: $why]"))
            return
        }
        val part = parts.imagePart(block.source)
        if (part != null) {
            sink.add(
                buildJsonObject {
                    put("role", "user")
                    put(FIELD_CONTENT, buildJsonArray { add(part) })
                },
            )
        } else {
            sink.add(parts.roleText("user", "[image omitted by ${quirks.providerTag} proxy: unsupported source]"))
        }
    }
}

// FIELD_CONTENT is deliberately private-per-file, matching ResponsesInputParts.kt's own copy — see
// that file's note on the pre-existing ResponsesHarvest.kt / ResponsesToolSearchPolicy.kt collision.
private const val FIELD_CONTENT = "content"
