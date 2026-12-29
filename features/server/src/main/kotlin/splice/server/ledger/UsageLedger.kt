// NEW: server mode (docs/specs/server-mode.md, F5, ledger-rows). The server's usage ledger: one JSON line per request
// in `<state>/server/ledger.jsonl`, appended as each request ends and never rotated. The current worker folds the
// durable journal by byte position, including rows appended by workers still finishing their last answers, and holds
// the last days' rows (LedgerIndex); an older window is read back from the journal.
//
// A row the file would not take (a full disk, a folder made read-only) is kept and written ahead of the next one, and
// until the file takes rows again the listener serves no turn (F5: splice's own failure is answered 500).
package splice.server.ledger

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.server.state.JournalSpan
import splice.server.state.PendingUsageRow
import splice.server.state.UsageJournal
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/** What hears of each row, in the order they were written. */
internal fun interface RowWatch {
    fun counted(row: LedgerRow)
}

internal class UsageLedger(
    /** `<state>/server/ledger.jsonl`. */
    private val file: Path,
    private val io: CoroutineDispatcher,
    /** What is told of every row: those read at boot here, then each one as it is written. */
    private val watch: RowWatch = RowWatch {},
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val journal = UsageJournal(file)
    private val state = Any()
    private val index = LedgerIndex()
    private val unwritten = ArrayDeque<PendingUsageRow>()
    private var retired = false

    init {
        refresh()
    }

    /** Writes [row] after every row before it; throws when the file will not take it, and keeps it to write later. */
    suspend fun add(row: LedgerRow): Unit = withContext(io) {
        synchronized(state) {
            unwritten.addLast(PendingUsageRow(line(row)))
            try {
                flush()
                fold()
            } finally {
                // A ledger broken past the bound keeps its newest rows.
                while (unwritten.size > UNWRITTEN_KEPT) unwritten.removeFirst()
            }
        }
    }

    /** Why the ledger cannot take rows now, or null when it can: the rows it kept are written first, then the file is
     *  checked writable (its folder, before the first row). */
    suspend fun unwritable(): String? = withContext(io) {
        synchronized(state) {
            try {
                flush()
                fold()
                probe()
                null
            } catch (e: IOException) {
                SafeFailureText.render(e)
            }
        }
    }

    /** After handover this worker only appends; the current writer owns the live usage views. */
    suspend fun retire(): Unit = withContext(io) {
        synchronized(state) {
            flush()
            retired = true
        }
    }

    fun refresh(): Unit = synchronized(state) { fold() }

    /** Include predecessor rows written while local completed turns were settling. */
    suspend fun refreshForEligibility(): Unit = withContext(io) { refresh() }

    private fun flush() {
        while (unwritten.isNotEmpty()) {
            journal.write(unwritten.first())
            unwritten.removeFirst()
        }
    }

    private fun fold() {
        if (retired) return
        journal.follow { line, span ->
            decode(line)?.let { row ->
                watch.counted(row)
                index.add(row, span)
            }
        }
    }

    /** Throws when the file, or before its first row its folder, refuses to be written; writes nothing. */
    private fun probe() {
        val target = if (Files.exists(file)) file else file.toAbsolutePath().parent
        if (!Files.isWritable(target)) throw AccessDeniedException(target.toString(), null, "not writable")
    }

    /** Every row that arrived in [from, to), in the order written, only [person]'s when one is named. */
    suspend fun between(from: Instant, to: Instant, person: String? = null): List<LedgerRow> = withContext(io) {
        val (held, span) = synchronized(state) {
            fold()
            val rows = index.held(from, to)
            rows to if (rows == null) index.span(from, to) else null
        }
        val rows = held ?: span?.let { reread(it) }.orEmpty().filter { Instant.parse(it.at) in from..<to }
        rows.filter { row -> person == null || row.person == person }
    }

    private fun reread(span: JournalSpan): List<LedgerRow> = buildList {
        journal.read(span) { line, _ -> decode(line)?.let { add(it) } }
    }

    /** [row] as one line of the ledger, and of an export: the same JSON either way. */
    fun line(row: LedgerRow): String = json.encodeToString(LedgerRow.serializer(), row)

    /** How many rows arrived in each UTC hour, by the hour's start. */
    suspend fun hours(): Map<Instant, Int> = withContext(io) {
        synchronized(state) {
            fold()
            index.counts()
        }
    }

    private fun decode(line: String): LedgerRow? = try {
        json.decodeFromString(LedgerRow.serializer(), line)
    } catch (failure: IllegalArgumentException) {
        // A fragment left by a crash is skipped; the rows after it are still read.
        HandledFailures.record("usage_ledger.decode_row", failure)
        null
    }
}

// why: the rows kept while the file refuses them are those of turns already under way when it stopped taking rows
// (none is served after); this many is far past that, and bounds what a ledger broken for days holds in memory.
private const val UNWRITTEN_KEPT = 10_000
