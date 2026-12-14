package splice.dialect.responses.media

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.wire.MediaSource
import splice.upstream.codemode.NativeCodeModeOutput
import java.util.Collections
import java.util.WeakHashMap

/** Shared image serialization for client blocks, tool values and native Responses output. Never fetch a URL. */
public object ResponsesImages {
    public const val NOTICE: String = "[Image omitted: incomplete or invalid image data. Read the original file.]"
    public val omitted: JsonObject = NativeCodeModeOutput.textItem(NOTICE)

    // The same immutable URL can occur in the message walk, a callback and its native output. Reuse its
    // verdict while the request holds it; neither encoded nor decoded pictures are retained by this map.
    private val verdicts = Collections.synchronizedMap(WeakHashMap<String, Boolean>())

    public fun usable(url: String): Boolean = when {
        url.startsWith("https://", true) || url.startsWith("http://", true) -> true
        url.startsWith("data:", true) -> verdicts.getOrPut(url) { ResponsesImageData.complete(url) }
        else -> false
    }

    /** Null is an unsupported source shape; a supported shape with missing bytes carries an explicit notice. */
    public fun part(source: MediaSource?): JsonObject? {
        val url = when (source?.type) {
            "base64" -> {
                val mime = source.mediaType?.takeIf(String::isNotBlank) ?: "image/png"
                "data:$mime;base64,${source.data.orEmpty()}"
            }
            "url" -> source.url.orEmpty()
            else -> return null
        }
        return if (usable(url)) {
            buildJsonObject {
                put("type", "input_image")
                put("image_url", url)
            }
        } else {
            omitted
        }
    }
}
