package splice.codemode.bridge.callbacks

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import splice.codemode.bridge.CODE_MODE_CLIENT_ID_PREFIX
import splice.codemode.bridge.CodeModeLoadedTools
import splice.core.parse.AnthropicTurnBody
import splice.core.wire.ContentBlock
import splice.core.wire.DocumentBlock
import splice.core.wire.ImageBlock
import splice.core.wire.MediaSource
import splice.core.wire.RedactedThinkingBlock
import splice.core.wire.TextBlock
import splice.core.wire.ThinkingBlock
import splice.core.wire.ToolResultBlock
import splice.core.wire.ToolUseBlock
import splice.core.wire.UnknownBlock
import splice.dialect.responses.request.MediaDisposition
import splice.dialect.responses.request.ResponsesToolResultMedia
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeResultDisposition

/** Projects ordinary client callback values and media once, including the historical replay representation. */
internal class CodeModeClientResults(private val media: ResponsesToolResultMedia) {
    private val legacyMarkers = CodeModeLegacyMarkers()

    fun read(body: AnthropicTurnBody, loaded: CodeModeLoadedTools): List<CodeModeResult> =
        blocks(body).map { block -> value(block, loaded) }

    /** One answer as its script reads it. */
    fun value(block: ToolResultBlock, loaded: CodeModeLoadedTools? = null): CodeModeResult {
        val dispositions = media.followUps(block).dispositions.iterator()
        val output = block.content.joinToString("") { part -> resultText(loaded, block.toolUseId, part, dispositions) }
        val value = CodeModeClientToolValues.value(block)
        return CodeModeResult(
            id = block.toolUseId,
            output = output,
            isError = block.isError == true,
            disposition = CodeModeResultDisposition.TOOL_OUTPUT,
            payload = value?.takeUnless { it == output }?.let(::JsonPrimitive),
        )
    }

    fun media(body: AnthropicTurnBody): Map<String, List<JsonElement>> =
        blocks(body).associate { block -> block.toolUseId to media(block) }

    fun media(block: ToolResultBlock): List<JsonElement> = media.followUps(block).items

    fun legacy(body: AnthropicTurnBody): List<CodeModeResult> = blocks(body).map { block ->
        CodeModeResult(
            id = block.toolUseId,
            output = block.content.joinToString("") { part -> legacyMarkers.resultText(block.toolUseId, part) },
            isError = block.isError == true,
        )
    }

    fun blocks(body: AnthropicTurnBody): List<ToolResultBlock> = body.typed.messages
        .flatMap { it.content }
        .filterIsInstance<ToolResultBlock>()
        .filter { it.toolUseId.startsWith(CODE_MODE_CLIENT_ID_PREFIX) }

    /** Text remains text. Every other part keeps an explicit marker, including the renderer's actual verdict on an
     *  image or a document. A screenshot must never refuse every future replay or silently disappear from a script's result. */
    private fun resultText(
        loaded: CodeModeLoadedTools?,
        toolUseId: String,
        part: ContentBlock,
        dispositions: Iterator<MediaDisposition>,
    ): String = when (part) {
        is TextBlock -> part.text
        is ImageBlock -> mediaMarker("image", toolUseId, part.source, dispositions.next())
        is DocumentBlock -> mediaMarker("document", toolUseId, part.source, dispositions.next())
        is UnknownBlock -> loaded?.tool(part)?.text
            ?: omitted(toolUseId, "non-text content", null, NON_TEXT_REASON)
        is RedactedThinkingBlock, is ThinkingBlock, is ToolResultBlock, is ToolUseBlock ->
            omitted(toolUseId, "non-text content", null, NON_TEXT_REASON)
    }

    private fun mediaMarker(
        kind: String,
        toolUseId: String,
        source: MediaSource?,
        disposition: MediaDisposition,
    ): String = if (disposition.delivered) {
        "[$kind from tool_result $toolUseId: ${describe(kind, source)}, delivered to the model " +
            "beside this script's output; a splice_exec script itself reads tool results as text only]"
    } else {
        omitted(toolUseId, kind, source, disposition.reason.orEmpty())
    }

    private fun omitted(toolUseId: String, kind: String, source: MediaSource?, why: String): String =
        "[$kind omitted by splice code-mode from tool_result $toolUseId: ${describe(kind, source)} ($why); " +
            "a splice_exec script reads tool results as text only]"

    private fun describe(kind: String, source: MediaSource?): String {
        val media = source?.mediaType?.takeIf { it.isNotEmpty() } ?: kind
        val size = (source?.data?.length?.let { ", $it base64 chars" } ?: source?.url?.let { ", url $it" }).orEmpty()
        return "$media$size"
    }
}

/** A script reads text, and nothing carries an unknown block beside its output, so the marker names the omission. */
private const val NON_TEXT_REASON = "this content type cannot ride to the model on this path"
