// NEW: the agent's call (docs/specs/harness.md, decision 12, Kept). The client never saw the calls the model made of a
// capability, so its history holds one assistant message where the provider produced several. splice keeps what the
// provider produced, keyed by the content of the client's copy, on disk before the answer reaches the client, so every
// later request of the session, after a restart too, puts it back byte for byte. Two daemons write here while one hands
// over to the next, so a write adds to what the file holds then, under a lock, and a read follows the other's writes.
// The calls of a session no request has used for a month are removed (RecordUpkeep).
package splice.harness.threads

import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import splice.core.parse.lenientJson
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.io.SecureFile
import splice.storage.io.TopologyFileLock
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

/** What the provider produced where the client holds one assistant message, keyed by [key], the content of the
 *  client's copy. [messages] go in its place, in order. [tools] are the capabilities' tools the calls were made of,
 *  which a request that carries them carries too. [beside] is the calls of the last message made beside the client's
 *  own (decision 12, Beside the client's calls), whose results go into the next user message beside the client's;
 *  [leftOut] is a call left out, whose message goes upstream as the client holds it. [worker] is the daemon that works
 *  the calls made beside the client's. */
@Serializable
internal data class KeptCall(
    val key: String,
    val messages: List<JsonObject>,
    val tools: List<JsonObject>,
    val beside: List<KeptResult> = emptyList(),
    val leftOut: Boolean = false,
    val worker: CallOwner? = null,
) {
    /** Whether a result beside the client's has not come yet. */
    val waiting: Boolean get() = beside.any { it.block == null }
}

/** One call made beside the client's: its id, its capability, and its result once it came. */
@Serializable
internal data class KeptResult(val id: String, val capability: String, val block: JsonObject? = null)

/** Every call one session keeps. */
@Serializable
internal data class SessionCalls(val calls: List<KeptCall> = emptyList()) {
    /** These with [call], in place of one of the same key. */
    fun with(call: KeptCall): SessionCalls = SessionCalls(calls.filter { it.key != call.key } + call)
}

/** Each session's kept calls, in memory and written under [dir] (one file a session) when the daemon has one, as long
 *  as [upkeep] says. */
internal class AgentRecords(private val dir: Path?, private val log: LogSink, private val upkeep: RecordUpkeep) {
    private val sessions = ConcurrentHashMap<String, Held>()

    /** Session [session]'s calls, by key. */
    fun of(session: String): Map<String, KeptCall> {
        val calls = try {
            current(session).calls
        } catch (failure: IOException) {
            log("[harness] a session's kept calls could not be read: ${SafeFailureText.render(failure)}\n")
            emptyList()
        }
        if (upkeep.due()) upkeep.scope.launch { clean() }
        return calls.associateBy { it.key }
    }

    /** Keeps [call] for [session], in place of one of the same key: on disk before it returns. Throws where the calls
     *  kept before cannot be read, rather than write this one over them. */
    fun put(session: String, call: KeptCall) {
        val path = file(session)
        if (path == null) {
            sessions.compute(session) { _, prior ->
                Held((prior?.calls ?: SessionCalls()).with(call), null, upkeep.nowMs())
            }
            return
        }
        Files.createDirectories(path.parent)
        TopologyFileLock.held(path.resolveSibling(LOCKED)) {
            val next = current(session).with(call)
            SecureFile.writeAtomic0600(path, lenientJson.encodeToString(SessionCalls.serializer(), next))
            sessions[session] = Held(next, stamp(path), upkeep.nowMs())
        }
    }

    /** Lets go of the sessions gone quiet, dates the files of the rest, which memory answers for, and removes the files
     *  of the ones unused for a month. */
    private fun clean() {
        val folder = dir ?: return
        sessions.values.removeIf { upkeep.idle(it.usedMs) }
        if (!Files.isDirectory(folder)) return
        val cleaned = Cancellables.runCatchingCancellable {
            TopologyFileLock.held(folder.resolve(LOCKED)) {
                sessions.keys.mapNotNull(::file).forEach(upkeep::used)
                upkeep.unusedIn(folder).forEach { Files.deleteIfExists(it) }
            }
        }
        HandledFailures.recordResult(cleaned, "harness.agent_records.clean", log)
    }

    /** What the session keeps now: as this daemon last read or wrote it, unless the file has changed since. */
    private fun current(session: String): SessionCalls {
        val held = sessions[session]
        val path = file(session) ?: return held?.calls ?: SessionCalls()
        if (held == null) upkeep.used(path)
        val stamp = stamp(path)
        val calls = when {
            held != null && held.stamp == stamp -> held.calls
            stamp == null -> SessionCalls()
            else -> read(path)
        }
        sessions[session] = Held(calls, stamp, upkeep.nowMs())
        return calls
    }

    private fun file(session: String): Path? = dir?.resolve("${digest(session)}$RECORD_SUFFIX")

    /** Every write puts a new file in place, so its identity changes with its content; null when there is none. */
    private fun stamp(path: Path): String? {
        if (!Files.exists(path)) return null
        return try {
            Files.readAttributes(path, "fileKey,lastModifiedTime,size").toSortedMap().toString()
        } catch (removed: NoSuchFileException) {
            HandledFailures.record("harness.records.stamp", removed, log)
            null
        }
    }

    /** What the file at [path] holds: nothing where its text is no record, which is damage no later read repairs. */
    private fun read(path: Path): SessionCalls {
        val text = Files.readString(path)
        return try {
            lenientJson.decodeFromString(SessionCalls.serializer(), text)
        } catch (failure: SerializationException) {
            log("[harness] a session's kept calls are damaged: ${SafeFailureText.render(failure)}\n")
            SessionCalls()
        }
    }

    private fun digest(text: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

    /** One session's calls as last read or written, the file they were then, and when they were last used. */
    private data class Held(val calls: SessionCalls, val stamp: String?, val usedMs: Long)
}

/** why: one lock for the folder, beside its files: a write takes milliseconds, and a lock a session would double them. */
private const val LOCKED = "agent-calls"
