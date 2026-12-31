package splice.desktop.steer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.util.JsonScalars
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime

private const val ASK_DECISION = "mcp__session_info__ask_decision"
private const val REQUEST_DECISION = "mcp__session_info__request_decision"
private const val DECISION_BUFFER_BYTES = 64 * 1024

internal data class DecisionStamp(val key: String, val size: Long, val modified: FileTime)

/** One append cursor per physical log. Hold an unfinished JSONL row until its newline, including split UTF-8. */
internal class DecisionLog(private val path: Path, private val target: String) {
    private var stamp: DecisionStamp? = null
    private var offset = 0L
    private var fragment = ByteArrayOutputStream()
    var facts = DecisionFacts(target)
        private set

    fun attributes(): DecisionStamp? {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        val attrs = Files.readAttributes(path, "fileKey,creationTime,size,lastModifiedTime", NOFOLLOW_LINKS)
        return DecisionStamp(
            (attrs["fileKey"] ?: attrs.getValue("creationTime")).toString(),
            attrs.getValue("size") as Long,
            attrs.getValue("lastModifiedTime") as FileTime,
        )
    }

    fun needsScan(next: DecisionStamp?): Boolean {
        val previous = stamp ?: return next != null
        if (next == null || previous.key != next.key) return true
        if (next.size == offset) return previous.modified != next.modified
        return next.size < offset
    }

    fun update(next: DecisionStamp?, other: DecisionFacts) {
        if (needsScan(next)) {
            facts = DecisionFacts(target)
            fragment = ByteArrayOutputStream()
            offset = 0
        }
        stamp = next
        if (next != null && offset < next.size) append(next.size, other)
    }

    private fun append(end: Long, other: DecisionFacts) {
        Files.newByteChannel(path, StandardOpenOption.READ, NOFOLLOW_LINKS).use { channel ->
            channel.position(offset)
            val buffer = ByteBuffer.allocate(DECISION_BUFFER_BYTES)
            while (offset < end) {
                buffer.clear().limit(minOf(end - offset, buffer.capacity().toLong()).toInt())
                val count = channel.read(buffer)
                if (count < 0) throw EOFException("Project decision log was truncated")
                consume(buffer.array(), count, other)
                offset += count
            }
        }
    }

    private fun consume(bytes: ByteArray, count: Int, other: DecisionFacts) {
        var start = 0
        for (i in 0 until count) {
            if (bytes[i] != '\n'.code.toByte()) continue
            if (fragment.size() == 0) {
                facts.read(String(bytes, start, i - start, Charsets.UTF_8), other)
            } else {
                fragment.write(bytes, start, i - start)
                facts.read(fragment.toString(Charsets.UTF_8), other)
                fragment.reset()
            }
            start = i + 1
        }
        fragment.write(bytes, start, count - start)
    }
}

/** Only the decision tool arguments and the IDs that can settle them survive this scan. */
internal class DecisionFacts(private val target: String) {
    val questions = mutableMapOf<String, JsonObject>()
    val closes = mutableMapOf<String, Pair<String, CardState>>()
    val successful = mutableSetOf<String>()
    val pressed = mutableSetOf<String>()
    private val buttons = mutableSetOf<String>()

    fun read(line: String, other: DecisionFacts) {
        if (!relevant(line, other)) return
        val row = JsonScalars.strictObjectOrNull(Json, line) ?: return
        val role = JsonScalars.str(row, "type")
        if (role == "user" && row["notSent"] != JsonPrimitive(true)) press(row, other)
        val body = row["message"] as? JsonObject ?: return
        val content = body["content"] as? JsonArray ?: return
        observeBlocks(content, role, other)
    }

    private fun observeBlocks(content: JsonArray, role: String?, other: DecisionFacts) {
        for (block in content.filterIsInstance<JsonObject>()) {
            when (JsonScalars.str(block, "type")) {
                "tool_use" -> if (role == "assistant") tool(block)
                "tool_result" -> if (role == "user") result(block, other)
            }
        }
    }

    private fun relevant(line: String, other: DecisionFacts): Boolean {
        if ("\"tool_use\"" in line && decisionTool(line)) return true
        if (empty() && other.empty()) return false
        if (hasKnownId(line, "\"tool_use_id\"", other) || hasKnownId(line, "\"uuid\"", other)) return true
        return "\"mergedSendUuids\"" in line && (buttons + other.buttons).any(line::contains)
    }

    // The native IDs are ASCII. Match the field, not an arbitrary mention in a very large tool result.
    private fun hasKnownId(line: String, field: String, other: DecisionFacts): Boolean {
        var at = line.indexOf(field)
        while (at >= 0) {
            val begin = line.indexOf('"', at + field.length) + 1
            val end = line.indexOf('"', begin)
            if (begin == 0 || end < 0) break
            val id = line.substring(begin, end)
            if (known(id) || other.known(id)) return true
            at = line.indexOf(field, end + 1)
        }
        return false
    }

    private fun decisionTool(line: String): Boolean =
        ASK_DECISION in line || REQUEST_DECISION in line || CLOSE_DECISION in line

    private fun empty(): Boolean = buttons.isEmpty() && closes.isEmpty()

    private fun known(id: String): Boolean = id in questions || id in closes || id in buttons

    private fun press(row: JsonObject, other: DecisionFacts) {
        val merged = row["mergedSendUuids"] as? JsonArray ?: emptyList()
        for (value in merged + row["uuid"]) {
            val id = (value as? JsonPrimitive)?.content ?: continue
            if (id in buttons || id in other.buttons) pressed.add(id)
        }
    }

    private fun tool(block: JsonObject) {
        val id = JsonScalars.str(block, "id") ?: return
        val input = block["input"] as? JsonObject ?: return
        when (JsonScalars.str(block, "name")) {
            ASK_DECISION, REQUEST_DECISION -> {
                questions[id] = input
                buttons.add(DesktopPress().id(target, id))
            }
            CLOSE_DECISION -> {
                val card = JsonScalars.str(input, "message_id") ?: return
                closes[id] = card to if ("chose" in input) CardState.ANSWERED else CardState.WITHDRAWN
            }
        }
    }

    private fun result(block: JsonObject, other: DecisionFacts) {
        val id = JsonScalars.str(block, "tool_use_id") ?: return
        if (block["is_error"] == JsonPrimitive(true)) return
        if (known(id) || other.known(id)) successful.add(id)
    }
}
