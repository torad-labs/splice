// CREDENTIAL-WRITE-EXEMPT[2026-10-24]: private canonical model-history journal, never a credential;
// owner-only atomic creation protects conversation history before forced append-only revisions.
package splice.codemode.bridge.history.durable

import kotlinx.serialization.json.Json
import splice.codemode.bridge.CodeModeStorageException
import splice.codemode.bridge.CodeModeStorageProblem
import splice.codemode.bridge.state.CodeModeStateJournal
import splice.codemode.bridge.state.CodeModeStateText
import splice.core.memory.HeapCapacityException
import splice.core.memory.HeapReservations
import splice.core.util.LogSink
import splice.storage.io.JsonlSink
import splice.storage.io.SecureFile
import splice.storage.memory.HeapLines
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** Forced suffix-only appends. Only an uncommitted final fragment can be ignored, then trimmed before retry. */
internal class CodeModeHistoryJournal(
    private val json: Json,
    private val heap: HeapReservations,
    private val maxBytes: Long,
    private val log: LogSink,
) {
    fun read(file: Path, key: String): CodeModeHistoryReplay {
        val bytes = Files.size(file)
        if (bytes > maxBytes) throw CodeModeStorageException.Limit(bytes, maxBytes)
        val complete = CodeModeStateJournal.endsWithNewline(file)
        val replay = CodeModeHistoryReplay(key, heap)
        HeapLines(file, heap).use { lines -> readLines(lines, complete, replay) }
        checkTail(file, complete, replay)
        return replay
    }

    private fun readLines(lines: HeapLines, complete: Boolean, replay: CodeModeHistoryReplay) {
        while (lines.hasNext()) {
            lines.next().use { stage ->
                if (lines.hasNext() || complete) {
                    replay.accept(json.decodeFromString<CodeModeHistoryDelta>(stage.text), stage)
                }
            }
        }
    }

    private fun checkTail(file: Path, complete: Boolean, replay: CodeModeHistoryReplay) {
        val fragment = !complete && Files.size(file) > 0
        if (fragment && replay.committedBytes == 0L) {
            throw CodeModeStorageException.Invalid(CodeModeStorageProblem.NO_INITIAL_REVISION)
        }
        if (fragment) log("[code-mode] authoritative history ignored an uncommitted final fragment")
    }

    /** Null, with nothing written, when [file] holds less than [committedBytes]: something removed or cut it under
     *  the head (a Settings clear, a sweep), and a suffix appended there would be a journal without its parents. */
    fun append(file: Path, delta: CodeModeHistoryDelta, committedBytes: Long): CodeModeHistoryCommitted? {
        val weight = CodeModeHistoryDeltas.weight(delta) * HISTORY_DECODE_FACTOR
        val stage = heap.reserve(weight) ?: throw HeapCapacityException()
        return stage.use {
            val text = json.encodeToString(CodeModeHistoryDelta.serializer(), delta)
            val next = committedBytes + CodeModeStateText(text).bytes + 1L
            if (next > maxBytes) throw CodeModeStorageException.Limit(next, maxBytes)
            if (!holds(file, committedBytes)) return@use null
            JsonlSink.appendLine(
                file,
                text,
                maxBytes = Long.MAX_VALUE,
                archive = JsonlSink.NO_ARCHIVE,
            )
            FileChannel.open(file.parent, StandardOpenOption.READ).use { channel -> channel.force(true) }
            CodeModeHistoryCommitted(next, splice.core.perf.InputDigest.hex(text))
        }
    }

    /** Whether [file] still holds the [committedBytes] its writer last committed, cutting any torn tail past them.
     *  False when it lost them (removed or cut short under a running head): the writer rewrites it whole. */
    private fun holds(file: Path, committedBytes: Long): Boolean {
        if (committedBytes > 0L && Files.notExists(file)) return false
        secure(file)
        return FileChannel.open(file, StandardOpenOption.WRITE).use { channel ->
            val size = channel.size()
            if (size > committedBytes) channel.truncate(committedBytes)
            size >= committedBytes
        }
    }

    fun digest(delta: CodeModeHistoryDelta): String {
        val stage = heap.reserve(CodeModeHistoryDeltas.weight(delta) * HISTORY_DECODE_FACTOR)
            ?: throw HeapCapacityException()
        return stage.use {
            splice.core.perf.InputDigest.hex(
                json.encodeToString(CodeModeHistoryDelta.serializer(), delta),
            )
        }
    }

    private fun secure(file: Path) {
        val open = SecureFile.ownerOnlyDirectory(file.parent)
        if (open != null) throw CodeModeStorageException.Access()
        if (Files.notExists(file)) SecureFile.writeAtomic0600(file, "")
    }
}

internal data class CodeModeHistoryCommitted(val bytes: Long, val digest: String)
