// NEW: the harness (docs/specs/harness.md, decisions 2 and 5). What splice knows of each thread for its capabilities:
// whether its first turn has been decided, the hash of its first user message as the client sent it, and each
// capability's state there with the text it placed. Every state is on disk before the turn it is decided for goes
// upstream, so a restarted daemon sends every live thread what it sent before. A thread no request has used for a month
// keeps only the mark that it was seen (RecordUpkeep).
package splice.harness.threads

import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.core.parse.lenientJson
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonWire
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.function.BiFunction

/** Where a thread's first turn stands. */
@Serializable
internal enum class FirstTurn {
    /** No request of the thread that streams and carries tools has been seen yet, or its first turn was refused. */
    UNDECIDED,

    /** Its first turn has come: the capabilities its rule named were called for it. */
    TAKEN,

    /** It was first seen mid-conversation, so it never has a first turn. */
    MIDWAY,
}

/** One capability's state in a thread: called and waiting, placed (with its text), failed, or never called. */
@Serializable
internal data class CapabilityState(val name: String, val state: String, val text: String? = null) {
    val placed: Boolean get() = state == PLACED
}

/** What one mode's session-start hook left in a thread: [name] is `mode:<mode>`, [state] is what it left (a context
 *  text, or a chosen model), and [text] is that text or model. */
@Serializable
internal data class HookState(val name: String, val state: String, val text: String? = null)

/** What one thread holds. [firstHash] is the hash of its first user message at the turn the capabilities were called
 *  for; a request whose first message hashes otherwise carries nothing (a compaction replaced it). */
@Serializable
internal data class ThreadRecord(
    val first: FirstTurn = FirstTurn.UNDECIDED,
    val firstHash: String? = null,
    val capabilities: List<CapabilityState> = emptyList(),
    val hooks: List<HookState> = emptyList(),
) {
    /** The texts placed in this thread, in the order the capabilities ran, for a first message that hashes [hash]. */
    fun placedFor(hash: String?): List<String> =
        if (hash == null || hash != firstHash) emptyList() else capabilities.filter { it.placed }.mapNotNull { it.text }

    /** The contexts the modes' session-start hooks placed, in their order, for a first message that hashes [hash]. */
    fun hookTextsFor(hash: String?): List<String> =
        if (hash == null || hash != firstHash) {
            emptyList()
        } else {
            hooks.filter { it.state == HOOK_CONTEXT }.mapNotNull { it.text }
        }

    /** The model a mode's session-start hook chose, for a first message that hashes [hash]. */
    fun hookModelFor(hash: String?): String? =
        if (hash == null || hash != firstHash) null else hooks.lastOrNull { it.state == HOOK_MODEL }?.text

    /** The thread after a refused first turn: its first turn not yet come, and what the modes and capabilities left
     *  for it as if they never ran. */
    fun undone(): ThreadRecord =
        copy(first = FirstTurn.UNDECIDED, firstHash = null, capabilities = emptyList(), hooks = emptyList())

    /** The mark that the thread was seen, which holds none of what was placed there: a request of it later is still not
     *  its first turn. */
    fun mark(): ThreadRecord = ThreadRecord(first = first)

    /** This record with [state]'s capability in that state, in its place, or after the others when it is new. */
    fun with(state: CapabilityState): ThreadRecord {
        val at = capabilities.indexOfFirst { it.name == state.name }
        val next = if (at < 0) capabilities + state else capabilities.toMutableList().also { it[at] = state }
        return copy(capabilities = next)
    }
}

/** What an update makes of a thread's record. */
internal fun interface RecordChange {
    operator fun invoke(record: ThreadRecord): ThreadRecord
}

/** Every thread's record, kept in memory and written under [dir] (one file a thread) when the daemon has one, as long
 *  as [upkeep] says. */
internal class ThreadRecords(private val dir: Path?, private val log: LogSink, private val upkeep: RecordUpkeep) {
    /** Each thread's record by the name of its file, which one change at a time reads and writes. */
    private val records = ConcurrentHashMap<String, Live>()

    /** The threads whose first turn is being decided. */
    private val deciding = ConcurrentHashMap.newKeySet<String>()

    fun of(thread: String): ThreadRecord {
        val record = live(digest(thread)) { _, held -> held }
        if (upkeep.due()) upkeep.scope.launch { clean() }
        return record
    }

    /** Whether [thread]'s first turn is [turn], decided once: at the thread's first request that streams and carries
     *  tools. One that already holds an answer marks the thread as first seen mid-conversation, which never has one. A
     *  first turn is its caller's alone until [decided]: a request that comes meanwhile is a later one. */
    fun firstTurn(thread: String, turn: Boolean, answered: Boolean): Boolean {
        if (!turn || !deciding.add(thread)) return false
        var first = false
        try {
            if (of(thread).first == FirstTurn.UNDECIDED) {
                if (answered) update(thread) { it.copy(first = FirstTurn.MIDWAY) } else first = true
            }
        } finally {
            if (!first) decided(thread)
        }
        return first
    }

    /** The request [firstTurn] named as [thread]'s first turn has been taken or refused. */
    fun decided(thread: String) {
        deciding.remove(thread)
    }

    /** Replaces [thread]'s record with what [change] makes of it, on disk before it returns. */
    fun update(thread: String, change: RecordChange): ThreadRecord = live(digest(thread)) { name, record ->
        change(record).also { next -> file(name)?.let { write(it, next) } }
    }

    /** The record called [name] as [step] leaves it, read from its file where memory holds none. */
    private fun live(name: String, step: BiFunction<String, ThreadRecord, ThreadRecord>): ThreadRecord {
        val live = records.compute(name) { key, prior ->
            Live(step.apply(key, prior?.record ?: loaded(key) ?: ThreadRecord()), upkeep.nowMs())
        }
        return checkNotNull(live).record
    }

    /** Lets go of the threads gone quiet, dates the files of the rest, which memory answers for, and lets go of what
     *  the ones unused for a month hold on disk, all but their mark. */
    private fun clean() {
        val folder = dir ?: return
        records.values.removeIf { upkeep.idle(it.usedMs) }
        val cleaned = Cancellables.runCatchingCancellable {
            records.keys.mapNotNull(::file).forEach(upkeep::used)
            upkeep.unusedIn(folder).forEach(::forget)
        }
        HandledFailures.recordResult(cleaned, "harness.thread_records.clean", log)
    }

    /** Keeps only the mark of the record at [path], unless a request has used it since it was listed. One that cannot
     *  be read stays as it is: nothing else says whether its first turn came. */
    private fun forget(path: Path) {
        records.compute(path.fileName.toString().removeSuffix(RECORD_SUFFIX)) { _, live ->
            if (live == null && upkeep.unused(path)) read(path)?.let { write(path, it.mark()) }
            live
        }
    }

    private fun file(name: String): Path? = dir?.resolve("$name$RECORD_SUFFIX")

    private fun loaded(name: String): ThreadRecord? {
        val path = file(name)?.takeIf(Files::isRegularFile) ?: return null
        upkeep.used(path)
        return read(path)
    }

    private fun read(path: Path): ThreadRecord? = Cancellables.runCatchingCancellable {
        lenientJson.decodeFromString(ThreadRecord.serializer(), Files.readString(path))
    }.onFailure {
        log("[harness] a thread's record could not be read: ${SafeFailureText.render(it)}\n")
    }.getOrNull()

    private fun write(path: Path, record: ThreadRecord) {
        SecureFile.writeAtomic0600(path, lenientJson.encodeToString(ThreadRecord.serializer(), record))
    }

    /** The hash a thread's first user message is known by. Claude Code writes one message in two ways: with its
     *  `cache_control` mark on a block while the message is the newest, and later without it, a lone text then as a
     *  bare string. So the marks are left out, and a lone text is read as its bare string. */
    fun hashOf(content: JsonElement?): String? = content?.let { digest(JsonWire.string(settled(it))) }

    private fun settled(content: JsonElement): JsonElement {
        if (content !is JsonArray) return content
        val blocks = content.map { block -> (block as? JsonObject)?.let { JsonObject(it - MARK) } ?: block }
        return (blocks.singleOrNull() as? JsonObject)?.get("text") ?: JsonArray(blocks)
    }

    private fun digest(text: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

    /** One thread's record as memory holds it, and when it was last used. */
    private data class Live(val record: ThreadRecord, val usedMs: Long)
}

internal const val WAITING = "waiting"
internal const val PLACED = "placed"
internal const val FAILED = "failed"
internal const val NEVER_CALLED = "never"

/** What a mode's session-start hook left in a thread: a context text, or the model it chose. */
internal const val HOOK_CONTEXT = "hook-context"
internal const val HOOK_MODEL = "hook-model"
