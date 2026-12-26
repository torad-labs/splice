package splice.codemode.bridge.history.durable

import splice.codemode.bridge.CodeModeStorageException
import splice.codemode.bridge.CodeModeStorageProblem
import splice.codemode.bridge.history.CodeModeLedgerEntry
import splice.codemode.bridge.stream.CodeModeFunctionOutput
import splice.core.memory.HeapReservations
import splice.storage.memory.HeapText

/** Revisions form an acyclic persistent graph; completed output updates a post without changing its stable id. */
internal class CodeModeHistoryReplay(private val key: String, private val heap: HeapReservations) {
    private val revisions = mutableMapOf<Long, CodeModeLedgerEntry>()
    private val posts = mutableMapOf<Long, CodeModeLedgerEntry>()
    private var revision = 0L
    private var nextId = 1L
    private var memoryBytes = 0L
    var lastDigest: String? = null
        private set
    var committedBytes = 0L
        private set

    fun accept(delta: CodeModeHistoryDelta, stage: HeapText) {
        val identity = delta.version == 1 && delta.key == key && delta.revision == revision + 1L
        val post = delta.post
        val monotonic = post.id > 0 && delta.nextId > post.id && delta.nextId >= nextId
        if (!identity || !monotonic) throw CodeModeStorageException.Invalid(CodeModeStorageProblem.REVISION_IDENTITY)
        val parent = post.base?.let {
            revisions[it] ?: throw CodeModeStorageException.Invalid(CodeModeStorageProblem.MISSING_PARENT)
        }
        // Rejected posts are saved before the response arrives. Repair only their sent suffix, never the
        // client's covered history or the digest of the original journal line.
        val sent = post.sent.copy(items = post.sent.items.map(CodeModeFunctionOutput::replay))
        val restored = delta.copy(post = post.copy(sent = sent))
        val entry = CodeModeHistoryDeltas.apply(restored, parent)
        CodeModeHistoryDeltas.own(CodeModeHistoryPrepared(restored, entry), heap)
        revisions[delta.revision] = entry
        posts[entry.id] = entry
        revision = delta.revision
        nextId = delta.nextId
        memoryBytes += CodeModeHistoryDeltas.weight(restored)
        lastDigest = splice.core.perf.InputDigest.hex(stage.text)
        committedBytes += splice.codemode.bridge.state.CodeModeStateText(stage.text).bytes + 1L
    }

    fun finish(): CodeModeHistoryState = CodeModeHistoryState(
        key,
        posts.values.sortedByDescending { it.id },
        nextId,
        revision = revision,
        memoryBytes = memoryBytes,
    )
}

// Reserve encoded text and decoded JSON expansion together before serialization.
internal const val HISTORY_DECODE_FACTOR = 16L
