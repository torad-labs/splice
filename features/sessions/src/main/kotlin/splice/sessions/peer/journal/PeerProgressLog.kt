package splice.sessions.peer.journal

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import splice.core.util.HandledFailures
import splice.storage.io.JsonlSink
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path

// why: two small generations bound the work of reading a digest even for a noisy producer.
private const val PROGRESS_BYTES = 262_144L
internal const val PROGRESS_LOG = "progress.jsonl"

/** Progress has no delivery cursor, webhook or inbox notification. The regular mailbox purge removes it. */
internal class PeerProgressLog(private val dir: Path) {
    private val files = PeerJournalFiles(dir)
    private val live = dir.resolve(PROGRESS_LOG)
    private val rolled = dir.resolve("$PROGRESS_LOG.1")

    fun append(record: JsonObject) {
        files.prepare()
        files.rejectSymlinkFile(rolled)
        files.append(live, record.toString(), PROGRESS_BYTES)
    }

    fun records(): List<JsonObject> {
        if (Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        files.prepare()
        return read(rolled) + read(live)
    }

    private fun read(path: Path): List<JsonObject> {
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        files.rejectSymlinkFile(path)
        return try {
            JsonlSink.readTail(path, PROGRESS_BYTES.toInt()).mapNotNull(::decode)
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("peer_progress.roll", failure)
            emptyList()
        }
    }

    private fun decode(line: String): JsonObject? = try {
        JournalRecords.codec.parseToJsonElement(line) as? JsonObject
    } catch (failure: SerializationException) {
        HandledFailures.record("peer_progress.decode", failure)
        null
    }
}
