// NEW: desktop-antigravity (door chat). Which conversation a pooled agy session holds. Desktop Chat resends the whole
// conversation with every message, and agy keeps its own copy, so a session may answer a request only when the
// request says exactly what that session already heard and answered, plus one new message. Two chats that open with
// the same words, or one chat taken up again on an earlier branch, differ here and get a session of their own.
package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import java.security.MessageDigest

/** The conversation a request carries: the opening prompt prefix (system/Project instructions + prior history), its
 *  system part alone ([systemOnlyPrefix]), and [said], a digest of the system prompt and of each message in turn
 *  ([DoorDigests]). */
internal data class DoorAgyTranscript(
    val systemOnlyPrefix: String?,
    val said: List<String>,
    val history: String?,
    val earlier: List<JsonObject>,
    val turnRoot: String,
    val turnContext: String?,
    val continuation: Boolean,
    val notes: Map<Int, DoorNote> = emptyMap(),
) {
    // The same history feeds sizing, direct prompts, resumed turns and the long-message bridge.
    val openingPrefix: String? = listOfNotNull(systemOnlyPrefix, history)
        .takeIf { it.isNotEmpty() }?.joinToString("\n\n")

    /** True when the last message is all of it that a session which has [heard] this much has not seen. */
    fun continues(heard: List<String>, previous: Map<Int, DoorNote> = emptyMap()): Boolean =
        said.size == heard.size + 1 && startsWith(heard, previous)

    /** Only previously delivered notes on the same words may change. A new report or edited message
     * stays distinct. Disk resume, durable receipts and the input sent to agy always use exact content. */
    fun startsWith(prefix: List<String>, previous: Map<Int, DoorNote>): Boolean =
        said.size >= prefix.size && prefix.indices.all { at ->
            prefix[at] == said[at] || notes[at]?.matches(previous[at], prefix[at]) == true
        }
}

/** Digests what was said, so that the same words give the same digest however the client wraps them: as a string or as
 *  text blocks, with its thinking kept or dropped, and wherever it puts its cache marks. */
internal class DoorDigests {
    fun message(message: JsonObject): String {
        val content = message[ASK_CONTENT]
        val blocks = (content as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .filterNot { JsonScalars.str(it, ASK_TYPE) in thinkingBlocks }
        val role = JsonScalars.str(message, ASK_ROLE).orEmpty()
        val parts = mutableListOf(role)
        val text = StringBuilder(JsonScalars.str(content).orEmpty())
        fun flushText() {
            if (text.isNotEmpty()) {
                val value = text.toString()
                parts += "text:" + if (role == ASK_ASSISTANT) spaced(value) else value
                text.clear()
            }
        }
        for (block in blocks) {
            if (JsonScalars.str(block, ASK_TYPE) == ASK_TEXT) {
                text.append(JsonScalars.str(block, ASK_TEXT).orEmpty())
            } else {
                flushText()
                parts += JsonWire.string(JsonObject(block - "cache_control"))
            }
        }
        flushText()
        return of(parts)
    }

    /** The message in which the client sends agy's own answer [text] back. */
    fun answer(text: String): String =
        of(listOfNotNull(ASK_ASSISTANT, text.takeIf { it.isNotEmpty() }?.let { "text:" + spaced(it) }))

    fun of(parts: List<String>): String {
        val framed = parts.joinToString("") { "${it.length}:$it" }
        return MessageDigest.getInstance("SHA-256").digest(framed.toByteArray(Charsets.UTF_8))
            .take(KEY_HASH_BYTES).joinToString("") { "%02x".format(it) }
    }

    /** [text] with every run of white space as one space: a client may trim or rejoin the text it was streamed. */
    private fun spaced(text: String): String = text.trim().replace(whiteSpace, " ")

    private val whiteSpace = Regex("""\s+""")
    private val thinkingBlocks = setOf("thinking", "redacted_thinking")
}

// why: 128-bit prefix of SHA-256 matches prompt_cache_key's 32-hex-char conversation key width.
private const val KEY_HASH_BYTES = 16
