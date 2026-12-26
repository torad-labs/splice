// Encodes, decodes, and validates server-mode durable state snapshots (F14).
package splice.server.backup

import kotlinx.serialization.json.Json
import splice.core.util.SafeFailureText
import java.nio.file.Files
import java.nio.file.Path

internal class ServerSnapshotCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun decode(bytes: ByteArray): ServerSnapshot {
        val parsed = try {
            json.decodeFromString(ServerSnapshot.serializer(), String(bytes, Charsets.UTF_8))
        } catch (e: IllegalArgumentException) {
            error("refusing to start empty over a corrupt backup snapshot: ${SafeFailureText.render(e)}")
        }
        val allowed = snapshotStateFiles.toSet()
        val unknown = (parsed.files.keys + parsed.segments.keys).filterNot { it in allowed }
        if (unknown.isNotEmpty()) {
            error("refusing to restore backup snapshot containing unexpected file(s): ${unknown.joinToString(", ")}")
        }
        return parsed
    }

    fun encode(
        takenAt: String,
        files: Map<String, String>,
        segments: Map<String, List<String>> = emptyMap(),
    ): ByteArray = json.encodeToString(
        ServerSnapshot.serializer(),
        ServerSnapshot(BACKUP_SNAPSHOT_VERSION, takenAt, files, segments),
    ).toByteArray(Charsets.UTF_8)

    /** The text of each state file in [folder], a growing one's from its last segment in [journals] on. */
    fun readLocalFiles(folder: Path, journals: BackupJournals): Map<String, String> = buildMap {
        for (name in snapshotStateFiles) {
            val file = folder.resolve(name)
            if (!Files.isRegularFile(file)) continue
            put(name, if (name in journalStateFiles) journals.tail(name) else Files.readString(file, Charsets.UTF_8))
        }
    }
}
