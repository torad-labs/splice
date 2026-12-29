package splice.desktop.steer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.config.UserHome
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.Utf8Digest
import splice.sessions.peerhost.owner.DesktopProjectChatLiveness
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.format.DateTimeParseException

internal enum class MailCommand { ABSENT, SUBMITTED, STARTED, REJECTED }

/** Follow one message, including starts written before the corresponding user row. Only complete lines count. */
internal class DesktopChatAuditCheck(
    private val mail: DesktopProjectMail,
    cwd: String?,
    recovering: Boolean,
    private val minTimestampMs: Long,
) {
    private val chat = cwd?.let(Path::of)?.let { if (it.fileName.toString() == "host-cwd") it.parent else it }
    private val log = DesktopAuditLines(chat?.resolve("audit.jsonl"), recovering)
    private val transcripts = transcriptFiles().associateWith { DesktopAuditLines(it, recovering) }.toMutableMap()
    private val eventMarkers = listOf("command_lifecycle", mail.id, "plugin_prompt", "queued_command")
    private var priorPrompts = 0
    private val seenPrompts = mutableSetOf<String>()
    private val commands = mutableSetOf<String>()
    private val started = mutableMapOf<String, Long?>()
    private val rejected = mutableSetOf<String>()
    private val leadingTags = Regex("^(?:<[a-z-]+>[\\s\\S]*?</[a-z-]+>\\s*)+")
    private val invisible = Regex("[\\s\\p{C}]+")
    private val link = Regex("""\[([^\]\s]+)]\((?:https?://|mailto:)\1/?\)""")
    private val expected = normalize(mail.formatted)
    private val nativeCommands = mutableSetOf<String>()
    private val main by lazy { DesktopProjectChatLiveness().thread(mail.peer, cwd)?.main }

    val hasNativeCommand: Boolean get() = nativeCommands.isNotEmpty()

    /** Read-only reconciliation of receipts left by older versions. Never submit a command. */
    fun deliveredWakeAt(): Long? = try {
        wakeFile()?.let { file ->
            val writtenAt = Files.getLastModifiedTime(file, NOFOLLOW_LINKS).toMillis()
            if (writtenAt < minTimestampMs) return@let null
            val row = JsonScalars.strictObjectOrNull(Json, Files.readString(file))
            val uuid = JsonScalars.str(row, "uuid")?.takeIf(String::isNotBlank) ?: return@let null
            if (mail.formats.none { Utf8Digest().of(it) == JsonScalars.str(row, "hash") }) return@let null
            when (JsonScalars.str(row, "status")) {
                "delivered" -> writtenAt
                "submitted" -> {
                    commands += uuid
                    check(null)
                    started[uuid]?.takeIf { it >= minTimestampMs }
                }
                else -> null
            }
        }
    } catch (failure: IOException) {
        HandledFailures.record("desktop.peer_direct.wake_state", failure)
        null
    }

    private fun wakeFile(): Path? {
        val dir = chat ?: return null
        val sessions = dir.parent?.parent?.parent?.takeIf { it.fileName.toString() == "local-agent-mode-sessions" }
            ?: return null
        val state = sessions.parent.resolve("splice-wake")
        if (!Files.isDirectory(state, NOFOLLOW_LINKS)) return null
        return Files.newDirectoryStream(dir.parent, "local_${dir.fileName}*.json").use { paths ->
            paths.mapNotNull { path ->
                val local = path.fileName.toString().removeSuffix(".json")
                val file = state.resolve(Utf8Digest().of("$local:${mail.id}"))
                file.takeIf { Files.isRegularFile(it, NOFOLLOW_LINKS) }
            }.singleOrNull()
        }
    }

    /** Look only in the selected chat's CLI projects, not nested subagent logs or another profile. */
    private fun transcriptFiles(): List<Path> {
        val root = chat?.resolve(UserHome.CLAUDE_DIR)?.resolve("projects") ?: return emptyList()
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return emptyList()
        return Files.walk(root, 2).use { paths ->
            paths.filter { it.fileName.toString().endsWith(".jsonl") && Files.isRegularFile(it, NOFOLLOW_LINKS) }
                .toList()
        }
    }

    fun check(handoff: ProjectSteerHandoff?): MailCommand {
        val acceptedText = handoff?.text
        priorPrompts = handoff?.priorPrompts ?: 0
        log.read { line ->
            if (eventMarkers.any { it in line }) {
                JsonScalars.strictObjectOrNull(Json, line)?.let { observe(it, acceptedText) }
            }
        }
        if (acceptedText != null && commands.isEmpty()) readQueuedCommands(acceptedText)
        return commandState()
    }

    /** When the newest command that carried the message started, or null while the chat's own files show no start. */
    fun startedAt(handoff: ProjectSteerHandoff?): Long? {
        check(handoff)
        // A verified native command is independent of the prior prompts counted for an untagged legacy steer.
        return (commands + nativeCommands).mapNotNull { started[it] }.maxOrNull()
    }

    private fun commandState(): MailCommand {
        return when {
            commands.any(started::containsKey) -> MailCommand.STARTED
            commands.isEmpty() -> MailCommand.ABSENT
            commands.all(rejected::contains) -> MailCommand.REJECTED
            else -> MailCommand.SUBMITTED
        }
    }

    /** A plugin turn need not have a non-replayed user row. Check the actual queued command. A transcript the chat
     *  started after this check was made is read from its first line. */
    private fun readQueuedCommands(acceptedText: String) {
        transcriptFiles().forEach { file ->
            transcripts.getOrPut(file) { DesktopAuditLines(file, recovering = true) }.read { line ->
                if ("queued_command" in line) {
                    JsonScalars.strictObjectOrNull(Json, line)?.let { observeAttachment(it, acceptedText) }
                }
            }
        }
    }

    private fun observe(row: JsonObject, acceptedText: String?) {
        when (JsonScalars.str(row, "type")) {
            "command_lifecycle" -> {
                val uuid = JsonScalars.str(row, "command_uuid") ?: return
                when (JsonScalars.str(row, "state")) {
                    "started" -> started[uuid] = timestamp(row)
                    "cancelled", "discarded", "refused" -> rejected += uuid
                }
            }
            "attachment" -> observeAttachment(row, acceptedText)
            "user" -> {
                val uuid = JsonScalars.str(row, "uuid")?.takeIf(String::isNotBlank) ?: return
                if (matches(row, acceptedText)) matchCommand(row, uuid)
            }
        }
    }

    private fun observeAttachment(row: JsonObject, acceptedText: String?) {
        if (JsonScalars.str(row, "type") != "attachment" || row["isSidechain"] == JsonPrimitive(true)) return
        val command = row["attachment"] as? JsonObject ?: return
        if (JsonScalars.str(command, "type") != "queued_command") return
        if (isSteerCommand(command, acceptedText)) {
            JsonScalars.str(command, "source_uuid")?.takeIf(String::isNotBlank)?.let { matchCommand(row, it) }
        }
    }

    private fun matchCommand(row: JsonObject, uuid: String) {
        if (!seenPrompts.add(uuid) || seenPrompts.size <= priorPrompts) return
        if (withinTimestamp(row)) commands += uuid
    }

    private fun isSteerCommand(command: JsonObject, acceptedText: String?): Boolean {
        val origin = command["origin"] as? JsonObject ?: return false
        if (JsonScalars.str(origin, "kind") != "plugin") return false
        if (JsonScalars.str(origin, "name") != "splice-steer") return false
        return acceptedText != null && JsonScalars.str(command, "prompt") == acceptedText.trim()
    }

    private fun matches(row: JsonObject, acceptedText: String?): Boolean {
        // Desktop logs $.prompt.submit as a wrapped replay. Bind its structured payload to our persisted
        // handoff. It is pending, never proof of delivery without a same-UUID lifecycle start or ENTERED.
        val prompt = row["plugin_prompt"] as? JsonObject
        if (prompt != null) {
            return acceptedText != null && JsonScalars.str(prompt, "name") == "splice-steer" &&
                JsonScalars.str(prompt, "text") == acceptedText.trim()
        }
        if (row["isReplay"] == JsonPrimitive(true)) return false
        return matchesBody(row)
    }

    private fun matchesBody(row: JsonObject): Boolean {
        val content = extractContent(row) ?: return false
        val origin = row["origin"] as? JsonObject
        if (JsonScalars.str(origin, "kind") == "peer") {
            if (!nativeMail(origin, content) || !withinTimestamp(row)) return false
            JsonScalars.str(row, "uuid")?.let(nativeCommands::add)
            return true
        }
        return normalize(content) == expected
    }

    private fun nativeMail(origin: JsonObject?, content: String): Boolean {
        val sender = main ?: return false
        if (JsonScalars.str(origin, "from") != sender) return false
        val prefix = "<cross-session-message from=\"$sender\">\n${mail.formatted}"
        if (!content.startsWith(prefix)) return false
        val rest = content.substring(prefix.length)
        // The host can append missing words or decisions from the main chat after the peer body.
        val suffix = "\n</cross-session-message>"
        if (!rest.endsWith(suffix)) return false
        return rest == suffix || rest.startsWith("\n\n<users_message ") || rest.startsWith("\n\n<users_choice ")
    }

    private fun withinTimestamp(row: JsonObject): Boolean =
        minTimestampMs == 0L || (timestamp(row) ?: minTimestampMs) >= minTimestampMs

    private fun timestamp(row: JsonObject): Long? {
        val raw = JsonScalars.str(row, "timestamp") ?: JsonScalars.str(row, "_audit_timestamp") ?: return null
        return try {
            Instant.parse(raw).toEpochMilli()
        } catch (failure: DateTimeParseException) {
            HandledFailures.record("desktop.peer_direct.audit_timestamp", failure)
            null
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

    private fun normalize(text: String): String =
        text.replace(leadingTags, "").replace(link, "$1").replace(invisible, "")
}

/** Audit files can be tens of MB. Decode each complete row once, keeping the byte offset for the next check. */
private class DesktopAuditLines(private val file: Path?, recovering: Boolean) {
    private var offset = if (recovering) 0L else size()

    fun interface DesktopAuditLine {
        operator fun invoke(line: String)
    }

    private fun size(): Long = try {
        if (file != null && Files.isRegularFile(file, NOFOLLOW_LINKS)) Files.size(file) else 0L
    } catch (failure: IOException) {
        HandledFailures.record("desktop.peer_direct.audit_size", failure)
        0L
    }

    fun read(visit: DesktopAuditLine) {
        val end = size()
        if (offset > end) offset = 0L
        if (file == null || end == offset) return
        try {
            Files.newByteChannel(file, StandardOpenOption.READ, NOFOLLOW_LINKS).use { channel ->
                channel.position(offset)
                val line = ByteArrayOutputStream()
                val buffer = ByteBuffer.allocate(DEFAULT_BUFFER_SIZE)
                while (channel.position() < end && channel.read(buffer) > 0) {
                    consume(buffer, line, visit)
                    buffer.clear()
                }
            }
        } catch (failure: IOException) {
            HandledFailures.record("desktop.peer_direct.audit_read", failure)
        }
    }

    private fun consume(buffer: ByteBuffer, line: ByteArrayOutputStream, visit: DesktopAuditLine) {
        val bytes = buffer.array()
        var start = 0
        for (i in 0 until buffer.position()) {
            if (bytes[i] == '\n'.code.toByte()) {
                line.write(bytes, start, i - start)
                visit(line.toString(Charsets.UTF_8))
                offset += line.size() + 1L
                line.reset()
                start = i + 1
            }
        }
        line.write(bytes, start, buffer.position() - start)
    }
}
