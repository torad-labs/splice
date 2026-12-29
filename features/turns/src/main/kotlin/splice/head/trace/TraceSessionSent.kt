// NEW: the body Claude Code sent on a session's newest captured turn, for Sessions' transcript fallback (gap 423,
// web-console.md:557: capture feeds the transcript view). A session whose transcript file is gone still has its
// conversation in the request the trace kept, and that request carries the whole of it up to that turn.
package splice.head.trace

import kotlinx.serialization.json.JsonObject
import splice.core.json.SpliceJson
import splice.core.memory.HeapReadView
import splice.core.memory.HeapReservations
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.storage.DayFiles
import splice.upstream.memory.JvmHeap
import java.io.Reader
import java.nio.file.Path

/** One captured request: the turn it was sent on and the body exactly as the client sent it. */
public data class CapturedSent(val turnId: String, val body: String)

/** Close every opened reader before this source. Each pass verifies the exact stored chunks it consumes. */
public class CapturedSentReader internal constructor(
    private val source: TraceCaptureRead,
    private val share: HeapReadView,
) : AutoCloseable {
    public val turnId: String get() = checkNotNull(source.turnId)
    public val heap: HeapReservations get() = share

    public fun open(): Reader = checkNotNull(source.open()) { "captured trace body is no longer available" }

    override fun close() {
        Cancellables.withCleanup({ share.close() }) { source.close() }
    }
}

/** Reads [dir]'s trace synchronously, off the transcript route's own read; null wherever the trace holds nothing.
 *  A session is named by its whole id: one whose id only starts with it is another session's conversation. */
public class TraceSessionSent(private val dir: TraceDirPort) {
    private val rows = TraceRows()

    /** A repeatable, read-scoped literal source for paging, without materializing any complete packed body. */
    public fun open(head: String, session: String): CapturedSentReader? {
        val traceDir = dir() ?: return null
        val ask = TraceAsk(1, session = session, exactSession = true)
        return newestKeys(traceDir, head, ask).firstNotNullOfOrNull { openOne(traceDir, it, ask) }
    }

    private fun openOne(traceDir: Path, head: String, ask: TraceAsk): CapturedSentReader? {
        val share = JvmHeap.budget.readShare()
        var sourceReady = false
        val source = Cancellables.withCleanup({ if (!sourceReady) share.close() }) {
            TraceCaptureRead(ask, share).also { sourceReady = true }
        }
        var readerReady = false
        val reader: CapturedSentReader = Cancellables.withCleanup({
            if (!readerReady) Cancellables.withCleanup({ share.close() }) { source.close() }
        }) {
            CapturedSentReader(source, share).also { readerReady = true }
        }
        var retained = false
        return Cancellables.withCleanup({ if (!retained) reader.close() }) {
            DayFiles(traceDir, head).newestFirst(source)
            if (!source.available) {
                null
            } else {
                reader.also { retained = true }
            }
        }
    }

    /** The client body of [session]'s newest captured turn under [head], or null when the trace keeps none. */
    public fun newest(head: String, session: String): CapturedSent? {
        val traceDir = dir() ?: return null
        val ask = TraceAsk(1, session = session, exactSession = true)
        return Cancellables.runCatchingBestEffort {
            newestKeys(traceDir, head, ask).firstNotNullOfOrNull { key ->
                val turn = rows.turns(traceDir, key, ask).lastOrNull() ?: return@firstNotNullOfOrNull null
                val body = turn.turn?.let(::client) ?: turn.attempts.firstNotNullOfOrNull(::client)
                body?.let { CapturedSent(turn.id, it) }
            }
        }.onFailure { HandledFailures.record("trace_session_sent.newest", it) }.getOrNull()
    }

    private fun client(record: JsonObject): String? = JsonScalars.str(record["client"] as? JsonObject, "body")

    /** Rank only stamps, so a split never holds two hydrated conversations or two open readers. */
    private fun newestKeys(traceDir: Path, head: String, ask: TraceAsk): List<String> {
        val keys = dir.keysFor(head)
        if (keys.size < 2) return keys
        return rows.withRead { share ->
            val stamps = TraceStamps(SpliceJson.ignoreUnknown, share)
            keys.mapNotNull { key ->
                var newest: Long? = null
                DayFiles(traceDir, key).newestFirst { line ->
                    val stamp = stamps.of(line)
                    val id = stamp?.placedId
                    if (id != null && ask.admits(id, JsonScalars.str(stamp.session))) newest = stamp.at ?: 0L
                    newest == null
                }
                newest?.let { key to it }
            }.sortedByDescending { it.second }.map { it.first }
        }
    }
}
