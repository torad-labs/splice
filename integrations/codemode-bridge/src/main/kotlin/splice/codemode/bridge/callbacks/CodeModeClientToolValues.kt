package splice.codemode.bridge.callbacks

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.wire.DocumentBlock
import splice.core.wire.ImageBlock
import splice.core.wire.RedactedThinkingBlock
import splice.core.wire.TextBlock
import splice.core.wire.ThinkingBlock
import splice.core.wire.ToolResultBlock
import splice.core.wire.ToolUseBlock
import splice.core.wire.UnknownBlock
import splice.dialect.responses.media.ResponsesImages
import splice.upstream.codemode.CodeModeToolOutputs

/**
 * Generic function outputs use Codex's content-item value projection; unsupported client forms retain their
 * explicit markers.
 */
internal object CodeModeClientToolValues {
    fun value(result: ToolResultBlock): String? {
        if (result.content.any { it !is TextBlock && it !is ImageBlock }) return null
        val items = result.content.map { part ->
            when (part) {
                is TextBlock -> buildJsonObject { put("type", "input_text"); put("text", part.text) }
                is ImageBlock -> ResponsesImages.part(part.source)
                is DocumentBlock, is RedactedThinkingBlock, is ThinkingBlock,
                is ToolResultBlock, is ToolUseBlock, is UnknownBlock,
                -> null
            }
        }
        return if (items.any { it == null }) null else CodeModeToolOutputs.content(items.filterNotNull())
    }
}
