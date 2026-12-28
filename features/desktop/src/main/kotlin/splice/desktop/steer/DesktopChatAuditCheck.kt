package splice.desktop.steer

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.format.DateTimeParseException

private const val AUDIT_JSONL: String = "audit.jsonl"
private const val HOST_CWD: String = "host-cwd"

/**
 * Checks a Desktop project chat's `audit.jsonl` to see whether a formatted peer message has already landed,
 * preventing duplicate sends across wake retries or daemon restarts.
 */
internal class DesktopChatAuditCheck {
    private val leadingTags = Regex("^(?:<[a-z-]+>[\\s\\S]*?</[a-z-]+>\\s*)+")
    private val invisible = Regex("[\u00a0\u200b-\u200d\ufeff]")
    private val spaces = Regex("[ \\t]+")

    fun currentOffset(cwd: String?): Long {
        val file = auditFile(cwd) ?: return 0L
        return try {
            if (Files.isRegularFile(file, NOFOLLOW_LINKS)) Files.size(file) else 0L
        } catch (failure: IOException) {
            HandledFailures.record("desktop.peer_direct.audit_size", failure)
            0L
        }
    }

    fun containsMessage(
        cwd: String?,
        formattedText: String,
        minOffset: Long = 0L,
        minTimestampMs: Long = 0L,
    ): Boolean {
        val file = auditFile(cwd) ?: return false
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return false
        val expected = normalize(formattedText)
        val lines = readLinesFrom(file, minOffset)
        return lines.any { line -> matchesRow(line, expected, minTimestampMs) }
    }

    private fun auditFile(cwd: String?): Path? {
        if (cwd.isNullOrBlank()) return null
        val path = Path.of(cwd)
        val chatDir = if (path.fileName?.toString() == HOST_CWD) path.parent else path
        return chatDir?.resolve(AUDIT_JSONL)
    }

    private fun readLinesFrom(file: Path, minOffset: Long): List<String> = try {
        Files.newByteChannel(file, StandardOpenOption.READ).use { channel ->
            val len = channel.size()
            val start = if (minOffset in 1L..len) minOffset else 0L
            channel.position(start)
            val remaining = (len - start).toInt()
            if (remaining <= 0) return emptyList()
            val buffer = ByteBuffer.allocate(remaining)
            while (buffer.hasRemaining() && channel.read(buffer) > 0) {
                // drain remaining bytes
            }
            String(buffer.array(), 0, buffer.position(), Charsets.UTF_8)
                .lineSequence()
                .filter(String::isNotBlank)
                .toList()
        }
    } catch (failure: IOException) {
        HandledFailures.record("desktop.peer_direct.audit_read", failure)
        emptyList()
    }

    private fun matchesRow(line: String, expected: String, minTimestampMs: Long): Boolean {
        val row = parseRow(line) ?: return false
        if (JsonScalars.str(row, "type") != "user" || row["isReplay"] == JsonPrimitive(true)) return false
        if (minTimestampMs > 0L && !withinTimestamp(row, minTimestampMs)) return false
        val content = extractContent(row) ?: return false
        return normalize(content) == expected
    }

    private fun withinTimestamp(row: JsonObject, minTimestampMs: Long): Boolean {
        val raw = JsonScalars.str(row, "timestamp") ?: return true
        return try {
            Instant.parse(raw).toEpochMilli() >= minTimestampMs
        } catch (failure: DateTimeParseException) {
            HandledFailures.record("desktop.peer_direct.audit_timestamp", failure)
            true
        }
    }

    private fun extractContent(row: JsonObject): String? {
        val message = row["message"] as? JsonObject ?: return null
        return when (val content = message["content"]) {
            is JsonPrimitive -> content.takeIf { it.isString }?.content
            is JsonArray -> content.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                if (JsonScalars.str(obj, "type") == "text") JsonScalars.str(obj, "text") else null
            }.joinToString("")
            is JsonObject, null -> null
        }
    }

    private fun normalize(text: String): String = text
        .replace("\r\n", "\n")
        .replace(leadingTags, "")
        .replace(invisible, " ")
        .lines()
        .joinToString("\n") { it.replace(spaces, " ").trim() }
        .trim()

    private fun parseRow(line: String): JsonObject? = try {
        Json.parseToJsonElement(line).jsonObject
    } catch (failure: SerializationException) {
        HandledFailures.record("desktop.peer_direct.audit_parse", failure)
        null
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("desktop.peer_direct.audit_shape", failure)
        null
    }
}
