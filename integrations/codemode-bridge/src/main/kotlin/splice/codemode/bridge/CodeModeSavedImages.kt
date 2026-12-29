// NEW: a script output saved before Oct 26, 2026 can carry images admission cut at 64 KiB; its replay puts them back.
package splice.codemode.bridge

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars
import splice.dialect.responses.media.ResponsesImages
import splice.upstream.codemode.NativeCodeModeOutput

/**
 * Before Oct 26, 2026 admission cut a tool value whole like text, its data URLs included, so a script that passed an
 * image to `image()` saved a data URL cut at 64 KiB with ` [truncated N chars]` on its end. No provider reads that
 * image, and the record replays the script's output on every later turn, so every later request in the conversation
 * failed. The result's media follow-up was saved whole, so the replay puts each such image back from it: the one data
 * URL that starts with the prefix admission kept and is longer than it by no more than the N chars it cut. When two
 * different images fit, neither is put back: nothing tells which one the script passed.
 */
internal object CodeModeSavedImages {
    /**
     * A script can pass the whole newline-joined CodeModeToolOutputs.content value to image(). Only complete
     * image lines belong in image_url. Keep intervening text intact, discarding just the joining line feeds.
     * Fresh outputs and saved posts must produce the same items even when the original cell is gone.
     */
    fun separate(items: JsonArray): JsonArray {
        var changed: MutableList<JsonElement>? = null
        for ((index, item) in items.withIndex()) {
            val parts = split(item)
            if (parts == null) {
                changed?.add(item)
            } else {
                if (changed == null) changed = items.subList(0, index).toMutableList()
                changed.addAll(parts)
            }
        }
        return changed?.let(::JsonArray) ?: items
    }

    private fun split(item: JsonElement): List<JsonObject>? {
        val image = (item as? JsonObject)?.takeIf { JsonScalars.str(it, KEY_TYPE) == TYPE_INPUT_IMAGE } ?: return null
        val value = JsonScalars.str(image, FIELD_IMAGE_URL) ?: return null
        return if ('\n' in value) lines(image, value) else single(value)
    }

    private fun lines(image: JsonObject, value: String): List<JsonObject>? {
        val parts = mutableListOf<JsonObject>()
        var from = 0
        for (line in imageLine.findAll(value)) {
            val url = line.value.removeSuffix("\r")
            val broken = !ResponsesImages.usable(url)
            val start = line.range.first
            if (start - 1 > from) parts.add(NativeCodeModeOutput.textItem(value.substring(from, start - 1)))
            val part = if (broken) {
                ResponsesImages.omitted
            } else {
                JsonObject(image + (FIELD_IMAGE_URL to JsonPrimitive(url)))
            }
            parts.add(part)
            from = line.range.last + 2
        }
        if (from > 0 && from < value.length) parts.add(NativeCodeModeOutput.textItem(value.substring(from)))
        return parts.takeIf { it.isNotEmpty() } ?: single(value)
    }

    private fun single(value: String): List<JsonObject>? = when {
        ResponsesImages.usable(value) -> null
        ResponsesImages.NOTICE in value -> listOf(NativeCodeModeOutput.textItem(value))
        else -> listOf(ResponsesImages.omitted)
    }

    private val imageLine = Regex("""(?dim)^data:image/[\w.+-]++;base64,[^\n]*+""")

    /** [output], a saved native script output, with each cut image whole again where [record]'s media holds it. */
    fun whole(output: JsonElement, record: CodeModeRecordSnapshot): JsonElement {
        val items = output as? JsonArray ?: return output
        if (items.none { cut(it) != null }) return output
        val urls = record.results.values.flatMap { it.media.orEmpty() }.flatMap(::imageUrls)
        return JsonArray(items.map { item -> restored(item, urls) })
    }

    private fun restored(item: JsonElement, urls: List<String>): JsonElement {
        val cut = cut(item) ?: return item
        val url = urls.filter { it.startsWith(cut.kept) && it.length - cut.kept.length in 1..cut.gone }
            .distinct().singleOrNull() ?: return item
        return JsonObject(cut.image + (FIELD_IMAGE_URL to JsonPrimitive(url)))
    }

    /** [item] when it is an image whose data URL admission cut, with the prefix it kept and the count of chars it
     *  cut from the whole tool value. */
    private fun cut(item: JsonElement): CutImage? {
        val image = (item as? JsonObject)?.takeIf { JsonScalars.str(it, KEY_TYPE) == TYPE_INPUT_IMAGE } ?: return null
        val url = JsonScalars.str(image, FIELD_IMAGE_URL)
            ?.takeIf { it.startsWith(DATA_URL_SCHEME) && it.endsWith(MARKER_END) }
        val start = url?.lastIndexOf(MARKER_START) ?: -1
        val gone = url?.takeIf { start >= 0 }?.substring(start + MARKER_START.length)?.removeSuffix(MARKER_END)
            ?.toIntOrNull()
        val kept = url?.takeIf { start >= 0 }?.substring(0, start)?.takeIf { BASE64_MARK in it }
        return if (kept == null || gone == null) null else CutImage(image, kept, gone)
    }

    private fun imageUrls(element: JsonElement): List<String> = when (element) {
        is JsonObject -> {
            val own = JsonScalars.str(element, FIELD_IMAGE_URL)
                ?.takeIf { JsonScalars.str(element, KEY_TYPE) == TYPE_INPUT_IMAGE }
            listOfNotNull(own) + element.values.flatMap(::imageUrls)
        }
        is JsonArray -> element.flatMap(::imageUrls)
        is JsonPrimitive -> emptyList()
    }

    private data class CutImage(val image: JsonObject, val kept: String, val gone: Int)
}

private const val FIELD_IMAGE_URL = "image_url"
private const val KEY_TYPE = "type"
private const val TYPE_INPUT_IMAGE = "input_image"
private const val DATA_URL_SCHEME = "data:"
private const val BASE64_MARK = ";base64,"

// why: the marker CodeModeLimits.boundedText writes after what it cut: " [truncated N chars]".
private const val MARKER_START = " [truncated "
private const val MARKER_END = " chars]"
