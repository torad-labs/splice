// V4-179: one renderer for tool-result follow-ups used by text-only output profiles and Codex code mode.
//
// Public Responses profiles with structured tool output emit ordered parts directly. A profile without
// that capability keeps function_call_output textual and uses follow-up user items for supported images;
// code-mode script results are text-only too, so their images and documents both ride as follow-ups.
// Unsupported and below-floor media receive explicit markers.
// Codex persists these items and recognizes replayed history by byte equality with its prior output.
// This stays pure: a ToolResultBlock in, ordered items and media dispositions out.
//
// PUBLIC for :providers-codex.
package splice.dialect.responses.request

import kotlinx.serialization.json.JsonObject
import splice.core.wire.DocumentBlock
import splice.core.wire.ImageBlock
import splice.core.wire.RedactedThinkingBlock
import splice.core.wire.TextBlock
import splice.core.wire.ThinkingBlock
import splice.core.wire.ToolResultBlock
import splice.core.wire.ToolUseBlock
import splice.core.wire.UnknownBlock
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.media.ResponsesImages

public class ResponsesToolResultMedia(private val quirks: ResponsesQuirks) {

    private val parts = ResponsesInputParts(quirks.request.minImageEdgePx)

    private val documents = ResponsesDocumentParts(quirks)

    /** The follow-up items for [block]'s media when tool output must stay textual: readable,
     *  above-floor images ride in an image message, unsupported-source or floor markers name
     *  omissions, and each document rides in a message of its own, rendered as inside a tool output.
     *  [ToolResultFollowUps.dispositions] preserves one verdict per image and document in content order. */
    public fun followUps(block: ToolResultBlock): ToolResultFollowUps {
        val imageParts = mutableListOf<JsonObject>()
        val documentMessages = mutableListOf<JsonObject>()
        val images = mutableListOf<MediaDisposition>()
        val dispositions = block.content.mapNotNull { content ->
            when (content) {
                is ImageBlock -> render(content, imageParts).also(images::add)
                is DocumentBlock -> render(content, block.toolUseId, documentMessages)
                is TextBlock, is UnknownBlock, is ThinkingBlock, is RedactedThinkingBlock,
                is ToolUseBlock, is ToolResultBlock,
                -> null
            }
        }
        val unreadable = images.count { it.reason == UNSUPPORTED_SOURCE }
        val undersized = images.mapNotNull { it.reason }
            .filterNot { it == UNSUPPORTED_SOURCE || it == ResponsesImages.NOTICE }
        val items = buildList {
            if (imageParts.isNotEmpty()) add(parts.toolResultMessage("images", block.toolUseId, imageParts))
            // Unreadable first, then the floor — the same order the chat sibling's markerFold emits
            // them in, so a tool_result carrying one of each tells the same story in both dialects.
            if (unreadable > 0) add(omission(block.toolUseId, unreadable, UNSUPPORTED_SOURCE))
            // DR-155: an undersized image read perfectly and the backend simply refuses images that
            // small, so it is never relabelled "unsupported source" — its own count, its own reason.
            undersized.firstOrNull()?.let { add(omission(block.toolUseId, undersized.size, it)) }
            addAll(documentMessages)
        }
        return ToolResultFollowUps(items, dispositions)
    }

    private fun render(
        document: DocumentBlock,
        toolUseId: String,
        output: MutableList<JsonObject>,
    ): MediaDisposition {
        val rendered = documents.toolResult(document, toolUseId)
        output.add(parts.toolResultMessage("document", toolUseId, rendered.parts))
        return MediaDisposition(delivered = rendered.refused == null, reason = rendered.refused)
    }

    private fun render(image: ImageBlock, output: MutableList<JsonObject>): MediaDisposition {
        val floor = parts.belowFloor(image.source)
        if (floor != null) return MediaDisposition(delivered = false, reason = parts.floorReason(floor))
        val part = parts.imagePart(image.source) ?: return MediaDisposition(false, UNSUPPORTED_SOURCE)
        output.add(part)
        return if (part === ResponsesImages.omitted) {
            MediaDisposition(delivered = false, reason = ResponsesImages.NOTICE)
        } else {
            MediaDisposition(delivered = true, reason = null)
        }
    }

    private fun omission(toolUseId: String, count: Int, why: String): JsonObject = parts.roleText(
        "user",
        "[$count image(s) from tool_result $toolUseId omitted by ${quirks.providerTag} proxy: $why]",
    )
}

/** What [ResponsesToolResultMedia.followUps] rendered: the wire items, and one disposition per image and document. */
public data class ToolResultFollowUps(
    val items: List<JsonObject>,
    val dispositions: List<MediaDisposition>,
)

/** One image's or document's fate: delivered in a follow-up, or omitted for [reason] (the marker's words). */
public data class MediaDisposition(val delivered: Boolean, val reason: String?)
