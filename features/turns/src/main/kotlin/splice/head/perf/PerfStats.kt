package splice.head.perf

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.perf.HISTORY_DEFAULT_DAYS
import splice.core.perf.HistoryWindow
import splice.core.perf.KeptHistory
import splice.core.perf.PerfArchiveName
import splice.core.perf.PerfKeys
import splice.core.perf.PerfRowWire
import splice.core.perf.PerfRowWire.Flag
import splice.core.perf.PerfRowWire.Text
import splice.core.perf.PerfSessionTail
import splice.core.perf.PerfSnapshot
import splice.core.perf.UpstreamMilestones
import splice.core.util.Cancellables
import splice.core.util.DaemonLog
import splice.core.util.HandledFailures
import splice.core.util.JsonWire
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.storage.io.AsyncFileIo
import splice.storage.io.FileIoSink
import splice.storage.io.FileIoTask
import splice.storage.io.FileIoWrite
import splice.storage.io.JsonlSink
import splice.storage.io.RotationArchive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val DEFAULT_TAIL = 200

// ~256 KiB of trailing JSONL bounds parse cost regardless of file age.
private const val READ_TAIL_BYTES = 256 * 1024

public class PerfStats(
    file: Path,
    /** Internal for the turn whose row waits on a streaming round: that row keeps the time its turn ended. */
    internal val clock: WallClock = WallClock(System::currentTimeMillis),
    log: LogSink = LogSink(DaemonLog::write),
    /** V4-133: where rolled-out generations are archived before JsonlSink overwrites them. Null
     *  (every construction site before this row, and every one this row did not touch) is today's
     *  exact behaviour — one generation, then discard. */
    archiveDir: Path? = null,
    /** How far back this install keeps its history, the person's one setting (Settings > Your
     *  data): the same window the hourly totals are kept over, because they are the same days read
     *  from two files. Defaults to what a fresh install writes. */
    kept: KeptHistory = KeptHistory { HistoryWindow(HISTORY_DEFAULT_DAYS) },
    /** V4-133: the rotate threshold [record] appends against — JsonlSink's own default for every
     *  construction site this row did not touch, injectable so a test can force a rotation (and
     *  therefore the archive hook) without writing 64 MB of turns. */
    maxBytes: Long = JsonlSink.DEFAULT_MAX_BYTES,
    /** V4-244: each session's running total, fed by [record] with the row it appends and by nothing
     *  else, so a total is the sum of its session's rows. Null (every construction site but the
     *  managed head's) keeps none, and the status line reads the tail. Public for its readers (the
     *  status line's source, and the head's stop flush): a property read costs this class none of
     *  detekt's 15 functions, which a wrapper for each would. */
    public val totals: SessionTotals? = null,
) {
    /** Each session's newest ending, noted by [record] as the row is appended (SessionEndings): how Sessions
     *  and Teams learn a request was turned away at a limit or for want of a credential. Memory, seeded at boot from
     *  the file's tail so a restart does not turn a session at its limit into an idle one. */
    public val endings: SessionEndings = SessionEndings()

    /** #523: where a retiring head leaves each row it still records, for the next daemon to count, and the one
     *  switch that says this process has stopped counting. Beside the request log, under the same name. */
    internal val retired: RetiredRows =
        RetiredRows(file.resolveSibling("${file.fileName.toString().removeSuffix(".jsonl")}-retired"), log)

    private val history = PerfTailReader(file, log, READ_TAIL_BYTES)
    private val archive = archiveDir?.let { PerfRotation(file, it, kept, clock) } ?: JsonlSink.NO_ARCHIVE
    private val appendDrops = PerfAppendDrops(log)
    public val sink: FileIoSink = FileIoSink("raw_rows", clock)
    private val lane = PerfLineAppend(file, maxBytes, archive, appendDrops, sink)

    /** Rows dropped by the tail reader since this instance was built, for a caller that renders cost and
     *  must say when that number is short. Monotonic: a healthy read does not reset it, because the
     *  rows it counted are still missing from every figure summed afterwards. */
    public fun skippedRowCount(): Long = history.skipped

    internal val measuredInputs = MeasuredInputs()

    // append is best-effort by design: the turn builds an immutable row and the bounded file lane
    // owns filesystem latency.
    //
    // V4-134: RETURNS the row's `ts`, the only key the row has — /api/perf/turns reports each row
    // under it (PerfRoutes), so it is what the console's turn.end carries to join the stream to the
    // poll. Two rows of one head stamped in the same millisecond share it; that is the route's
    // existing key, and a new id here would be one the route could not look up.
    public fun record(
        meta: PerfRowMeta,
        snap: PerfSnapshot,
        request: JsonObject? = null,
        at: Long = clock(),
        whole: FileIoTask = FileIoTask { },
    ): Long {
        measuredInputs.remember(meta, snap, request)
        // A row held for a streaming round is appended late with the time its turn ended, so a row can follow
        // newer ones in the file: a reader that wants the newest rows orders them by ts, not by position.
        val ts = at
        val row = JsonWire.string(
            buildJsonObject {
                put(PerfRowWire.TS, ts)
                meta.model?.let { Text.MODEL.put(this, it) }
                Text.OUTCOME.put(this, meta.outcome)
                Flag.COMPACT.put(this, meta.compact)
                meta.session?.let { Text.SESSION.put(this, it) }
                meta.putTranscriptFacts(this)
                meta.putFailureFacts(this)
                meta.putHeldFacts(this)
                meta.account.label?.let { account ->
                    Text.ACCOUNT.put(this, account)
                    Flag.CACHE_COLD.put(this, meta.account.cacheCold)
                }
                TransportTimings.putTransportTimings(this, snap)
                put(PerfKeys.RETRIES, snap.counters.getOrDefault(PerfKeys.RETRIES, 0L))
                (snap.marks.asSequence() + snap.counters.asSequence()).forEach { (k, v) -> put(k, v) }
                snap.upstreamGapEnd?.let { put(PerfKeys.UP_GAP_END, it.wire) }
            },
        )
        // #523: a serving head counts the row here; a retired head leaves it for the next daemon and counts nothing.
        val counted = retired.settle(row, whole) {
            // Kept under the full id: sessions that share a tag must not read each other's cost or ending.
            (meta.transcript.sessionId ?: meta.session)?.let { session ->
                endings.note(
                    session,
                    SessionEnding(
                        meta.outcome,
                        meta.account.label,
                        resetEpochSeconds = snap.counters[PerfKeys.EARLIEST_RESET_EPOCH_SECONDS],
                        ts,
                        meta.model,
                        retries = snap.counters.getOrDefault(PerfKeys.RETRIES, 0L),
                        SessionEndingRecovery(resumeEpochSeconds = snap.counters[PerfKeys.RESUME_AT_EPOCH_SECONDS]),
                    ),
                )
                HandledFailures.recordResult(
                    Cancellables.runCatchingCancellable {
                        meta.model?.let { totals?.add(session, it, snap.counters, ts, meta.account.price) }
                    },
                    "perf_stats.session_totals",
                )
            }
        }
        lane.append(row, counted)
        return ts
    }

    /** Every row declares both transport pairs; unobserved boundaries are explicit JSON null. */
    private object TransportTimings {
        fun putTransportTimings(row: JsonObjectBuilder, snap: PerfSnapshot) {
            for (milestones in UpstreamMilestones.entries) {
                row.put(milestones.arrival, snap.counters[milestones.arrival])
                row.put(milestones.wait, snap.counters[milestones.wait])
            }
        }
    }

    /** Numeric fields of the last [tailN] committed rows, newest last. */
    public fun tailNumeric(tailN: Int = DEFAULT_TAIL): List<Map<String, Long>> = history.numeric(tailN)

    /** Every matching turn in the byte-bounded tail, including its model for session pricing. */
    public fun sessionTail(sessionId: String): PerfSessionTail = history.sessionTail(sessionId)

    /** One request-log line onto the file lane. */
    private class PerfLineAppend(
        private val file: Path,
        private val maxBytes: Long,
        private val archive: RotationArchive,
        private val appendDrops: PerfAppendDrops,
        private val sink: FileIoSink,
    ) {
        /** [whole] runs after the line is on disk, or at once when the lane refused the row. */
        fun append(row: String, whole: FileIoTask) {
            val accepted = AsyncFileIo.submitFor(
                file,
                sink,
                FileIoWrite {
                    Cancellables.runCatchingCancellable {
                        Files.createDirectories(file.parent)
                        JsonlSink.appendLine(
                            file,
                            row,
                            maxBytes = maxBytes,
                            archive = archive,
                            force = JsonlSink.PAGE_CACHE_FORCE,
                        )
                        // The next successful row ends a prior explicit deletion, on the same file lane.
                        Files.deleteIfExists(file.parent.resolve(TURN_STATS_DELETED_MARKER))
                        appendDrops.written()
                    }.onFailure { failure ->
                        HandledFailures.record("perf_stats.append_line", failure, LogSink {})
                        appendDrops.writeFailed()
                    }.also { whole() }.isSuccess
                },
            )
            appendDrops.accepted(accepted)
            if (!accepted) whole()
        }
    }

    /** A perf-specific loss counter, separate from the lane's all-task drop count. */
    private class PerfAppendDrops(private val log: LogSink) {
        private val lost = AtomicLong()

        /** Each kind of loss is said once per streak. The lane taking a row ends the refusals, and only a row on disk
         *  ends the failed writes: a full disk refuses every row the lane has taken. */
        private val refusing = AtomicBoolean(false)
        private val failing = AtomicBoolean(false)

        fun accepted(yes: Boolean) {
            if (yes) {
                refusing.set(false)
                return
            }
            val total = lost.incrementAndGet()
            if (refusing.compareAndSet(false, true)) {
                report("[perf] file lane rejected a turn row ($total dropped so far); perf totals may read low\n")
            }
        }

        fun written() {
            failing.set(false)
        }

        fun writeFailed() {
            if (failing.compareAndSet(false, true)) {
                report("[perf] file lane failed to write a turn row; perf totals may read low\n")
            }
        }

        private fun report(message: String) {
            HandledFailures.recordResult(
                Cancellables.runCatchingBestEffort { log(message) },
                "perf_stats.report_drop",
                LogSink {},
            )
        }
    }

    init {
        endings.restore(history.rows())
    }
}

/** JsonlSink invokes this on the append lane before replacing a rolled generation. A failed copy must
 *  propagate to the sink, which then keeps the rolled generation and appends without rotating. */
private class PerfRotation(
    file: Path,
    private val dir: Path,
    private val kept: KeptHistory,
    private val clock: WallClock,
) : RotationArchive {
    private val archiveName = PerfArchiveName(file.fileName.toString())

    override fun beforeReplace(rolled: Path) {
        Files.createDirectories(dir)
        Files.copy(rolled, dir.resolve(archiveName.of(clock())), StandardCopyOption.REPLACE_EXISTING)
        sweepArchive()
    }

    /** File time dates the copy. Sweep only this head's generations and never sweep an unlimited window. */
    private fun sweepArchive() {
        val oldest = kept.now().cutoffMs(clock()) ?: return
        Files.newDirectoryStream(dir).use { entries ->
            entries.filter { entry -> archiveName.rotatedAt(entry.fileName.toString()) != null }
                .forEach { entry ->
                    if (Files.getLastModifiedTime(entry).toMillis() < oldest) Files.deleteIfExists(entry)
                }
        }
    }
}
