package splice.head.perf

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.core.perf.LivenessProbe
import splice.core.perf.PerfRowWire
import splice.core.perf.PerfRowWire.Text
import splice.core.perf.PerfSessionTail
import splice.core.perf.PerfSessionTurn
import splice.core.util.Cancellables
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.io.JsonlSink
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** The status line and boot-time session restore both read only committed rows from the same bounded tail. */
internal class PerfTailReader(private val file: Path, private val log: LogSink, private val byteLimit: Int) {
    private val unreadableLogged = AtomicBoolean(false)
    private val skippedRows = AtomicLong()
    private val skippedLogged = AtomicBoolean(false)

    val skipped: Long get() = skippedRows.get()

    fun numeric(tailN: Int): List<Map<String, Long>> = rows().takeLast(tailN).map(PerfRowWire::numbers)

    /** Include the model for per-turn pricing and the oldest held time only if older rows might be missing. */
    fun sessionTail(sessionId: String): PerfSessionTail {
        if (sessionId.isEmpty()) return PerfSessionTail(emptyList(), null)
        val rows = rows()
        val turns = rows.filter { row -> belongsTo(row, sessionId) }
            .map { row -> PerfSessionTurn(modelOf(row), PerfRowWire.numbers(row), tsOf(row)) }
        val tailStart = if (historyBeyondTail()) rows.mapNotNull { tsOf(it) }.minOrNull() else null
        return PerfSessionTail(turns, tailStart)
    }

    /** Whether the perf history holds rows [rows] cannot reach: the file is past the byte bound,
     *  or a rolled generation keeps older ones. Without it the tail's start would be reported for a
     *  file read whole, and every fresh session, which always begins before its first row is written,
     *  would read as cut. Taken after the committed-tail read, without settling pending appends. A size
     *  `File.length` cannot stat is 0, so an unknown size claims no cut; an unreadable file is
     *  already said by [rows]. */
    private fun historyBeyondTail(): Boolean =
        Files.exists(file.resolveSibling("${file.fileName}.1")) || file.toFile().length() > byteLimit

    private fun tsOf(row: JsonObject): Long? = PerfRowWire.legacyNumber(row[PerfRowWire.TS])

    private fun modelOf(row: JsonObject): String? = Text.MODEL.string(row)?.takeIf { it.isNotBlank() }

    /** A row that names its session's full id belongs to that id alone. Its tag, a prefix of the id that sessions can
     *  share, decides only for an older row that names nothing else and for a caller that asks by the tag itself. An
     *  empty tag must never select every turn. */
    private fun belongsTo(row: JsonObject, sessionId: String): Boolean {
        val tag = Text.SESSION.string(row)?.takeIf { it.isNotEmpty() }
        val rowId = Text.SESSION_ID.string(row)
        return if (rowId == null || sessionId == tag) tag != null && sessionId.startsWith(tag) else sessionId == rowId
    }

    // read is best-effort by design: a missing/corrupt file yields empty; a bad line is skipped.
    fun rows(): List<JsonObject> {
        // Polled readers use only committed rows; the writer reports failures without a read barrier.
        // DR-60 (class law): only PROVEN absence — NoSuch with no NOFOLLOW entry — is the quiet
        // empty; an inaccessible perf log degrades the same but leaves a trace instead of a
        // silently-blank instrument.
        val rows = Cancellables.runCatchingCancellable {
            JsonlSink.readTail(file, byteLimit).mapNotNull { line ->
                val row = JsonScalars.objectOrNull(Json, line)
                if (row == null) noteSkippedRow()
                row?.takeUnless(LivenessProbe::legacyRow)
            }
        }.onSuccess {
            // ANY healthy read — an empty or all-skipped tail included — closes the unreadable
            // episode so the next one logs again; guarded on isNotEmpty, a recovered-but-empty
            // file kept the latch armed and the second episode silent (sweep 2026-08-31).
            unreadableLogged.set(false)
        }.getOrElse { failure ->
            val genuinelyAbsent = failure is java.nio.file.NoSuchFileException &&
                !Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            if (!genuinelyAbsent && unreadableLogged.compareAndSet(false, true)) {
                log("[perf] $file unreadable (${SafeFailureText.render(failure)}); stats rendered empty\n")
            }
            if (genuinelyAbsent) unreadableLogged.set(false)
            emptyList()
        }
        return rows
    }

    /** Count a dropped row, and say so ONCE per episode. Once rather than per row because a badly
     *  torn file can drop thousands and a line each would bury the signal — the COUNT carries the
     *  magnitude and [skipped] hands it to whoever renders cost. The latch is keyed on the
     *  instance, not on the file, so a long-lived head logs at most one line however many holes it
     *  accumulates; that is the same trade the unreadable-file latch above already makes. */
    private fun noteSkippedRow() {
        val total = skippedRows.incrementAndGet()
        if (skippedLogged.compareAndSet(false, true)) {
            log(
                "[perf] $file has unreadable rows (first skip at this read, $total so far); " +
                    "any figure summed from this file is LOW by those turns\n",
            )
        }
    }
}
