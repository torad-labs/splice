// PORT-OF: server/src/codex/compact.mjs @ pre-public-port-baseline — invariants (the compaction doctrine):
// POSITIVE-marker detection ONLY, tools-agnostic (v29 rejected tooled bodies and could never
// match the real shape); the markers are Claude Code 2.1.207's VERBATIM summarizer
// instructions, checked in the system prompt OR the LAST user message only (a summary quoted
// in history must never re-trigger — the v13/v24 misfire class stays dead; size/content
// heuristics stay banned). The shadow classifier logs {has_marker, tool_count, sys_len} on
// EVERY request — the drift instrument. Stats JSONL is a contract file (HUD reads it).
// SEAM (recorded): the shadow log line is an injected writer (Node wrote stderr directly);
// stat appends are asynchronous best-effort on the bounded process-wide file lane.
package splice.head.compact

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import splice.core.util.Cancellables
import splice.core.util.DaemonLog
import splice.core.util.HandledFailures
import splice.core.util.JsonWire
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.WallClock
import splice.storage.io.AsyncFileIo
import splice.storage.io.JsonlSink
import java.nio.file.Files
import java.nio.file.Path

/** Every verbatim summarizer instruction Claude Code 2.1.207 emits (binary-traced).
 *  On drift: add the new verbatim sentence here + a fixture. The values are the ported contract;
 *  the identifier is camelCase per Kotlin convention (only the singular `const` stays UPPER_SNAKE). */
internal val compactMarkers: List<String> = listOf(
    "tasked with summarizing conversations",
    "your task is to create a detailed summary of this conversation",
    "your task is to create a detailed summary of the conversation",
    "your task is to create a detailed summary of the recent portion",
    "summarize this portion of a claude code session transcript",
)

// CompactProbe + CompactClassifier + ShadowClassifier live in CompactClassifier.kt
// (concentration, 2026-08-19 / 2026-08-20).

// Was CompactStats' companion `DEFAULT_TAIL`. RENAMED because ShadowClassifier's companion carried
// a DIFFERENT value under the same name, and one file scope cannot hold two `DEFAULT_TAIL`s.
private const val STATS_DEFAULT_TAIL = 50

// ~256 KiB of trailing JSONL is plenty for the HUD window and bounds parse cost.
private const val READ_TAIL_BYTES = 256 * 1024

// The span the console leads with: what the last week of compactions did, as opposed to the whole tail.
private const val RECENT_SPAN_MS = 7L * 24 * 60 * 60 * 1000

/** Typed compaction outcome recorded by [CompactStats] and projected by [CompactPayloads]. */
public data class CompactOutcome(
    val outcome: String,
    val elapsedMs: Long? = null,
    val chars: Int? = null,
    val error: String? = null,
    val instructionsSource: String? = null,
)

/** Single-sourced persisted wire keys shared by [CompactStats] and [CompactPayloads]. */
internal object CompactWire {
    const val COMPACT_TS = "ts"
    const val COMPACT_OUTCOME = "outcome"
    const val COMPACT_MS = "ms"
    const val COMPACT_CHARS = "chars"
    const val COMPACT_ERROR = "error"
    const val COMPACT_INSTRUCTIONS_SOURCE = "instructions_source"
    const val COMPACT_STATUS = "status"

    val numericFields: Set<String> = setOf(COMPACT_TS, COMPACT_CHARS, COMPACT_MS, COMPACT_STATUS)

    // CompactionInstructionsRoute permits metadata, never prompt text, including in historical rows.
    val pollFields: Set<String> = numericFields + setOf(COMPACT_OUTCOME, COMPACT_ERROR, COMPACT_INSTRUCTIONS_SOURCE)

    fun encode(ts: Long, record: CompactOutcome): String = JsonWire.string(
        buildJsonObject {
            put(COMPACT_TS, ts)
            put(COMPACT_OUTCOME, record.outcome)
            record.elapsedMs?.let { put(COMPACT_MS, it) }
            record.chars?.let { put(COMPACT_CHARS, it) }
            record.error?.let { put(COMPACT_ERROR, it) }
            record.instructionsSource?.let { put(COMPACT_INSTRUCTIONS_SOURCE, it) }
        },
    )
}

public data class CompactStatsSummary(
    val total: Int,
    val byOutcome: Map<String, Int>,
    val tail: List<JsonObject>,
    val span: CompactSpan? = null,
)

/** Compact outcome stats — the JSONL contract file the HUD and dashboard read. */
public class CompactStats(
    private val file: Path,
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    private val log: LogSink = LogSink(DaemonLog::write),
) {

    private val unreadableLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    // V4-151: a skipped row is said ONCE per instance — PerfStats.noteSkippedRow's trade. readTail
    // already drops the partial head and the trailing tear, so a line that still fails to parse is
    // corruption, and the totals below are LOW by it.
    private val skippedLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    private val json = Json { ignoreUnknownKeys = true }

    // One line per append-failure STREAK (UsageRingFile's latch): a full disk must not firehose the log, and an
    // append that lands ends the streak so the next one is said again.
    private val appendFailureLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    // append is best-effort by design: the turn builds an immutable row and the bounded file lane
    // owns filesystem latency. A row the saturated lane refuses is counted and logged by the lane itself
    // (AsyncFileIo's drop episode); a row whose append fails leaves its trace here.
    public fun record(outcome: CompactOutcome) {
        val row = CompactWire.encode(clock(), outcome)
        AsyncFileIo.submit(owner = file) {
            Cancellables.runCatchingCancellable {
                Files.createDirectories(file.parent)
                JsonlSink.appendLine(file, row, force = JsonlSink.PAGE_CACHE_FORCE)
            }.fold(
                onSuccess = { appendFailureLogged.set(false) },
                onFailure = { failure ->
                    AsyncFileIo.reportWriteFailure()
                    if (appendFailureLogged.compareAndSet(false, true)) {
                        log(
                            "[compact] $file append FAILED (${SafeFailureText.render(failure)}); compaction " +
                                "outcomes are not recorded until a later append lands\n",
                        )
                    }
                },
            )
        }
    }

    // read is best-effort by design: a missing/corrupt file yields an empty summary, and a single
    // unparseable line is skipped — cancellation still propagates via runCatchingCancellable.
    // Large files are tail-read (last READ_TAIL_BYTES) so a multi-MB JSONL never becomes a full
    // heap load just to render the HUD; total/byOutcome then reflect the tailed window, not the
    // full history (acceptable for a drift instrument — the file itself is still append-only).
    public fun read(tailN: Int = STATS_DEFAULT_TAIL): CompactStatsSummary {
        // Poll the last committed tail; pending telemetry must never hold a control read on the write lane.
        // DR-60 (class law): only PROVEN absence — NoSuch with no NOFOLLOW entry — is the quiet
        // zero-stats empty; an inaccessible file degrades the same but leaves a trace (the old
        // exists() pre-gate blanked the drift instrument silently through a denied parent).
        val rows = Cancellables.runCatchingCancellable {
            JsonlSink.readTail(file, READ_TAIL_BYTES).mapNotNull { line ->
                Cancellables.runCatchingCancellable { json.parseToJsonElement(line).jsonObject }
                    .onFailure { failure ->
                        HandledFailures.record("compact_stats.parse_row", failure, LogSink {})
                        if (skippedLogged.compareAndSet(false, true)) {
                            log("[compact] $file has unreadable rows; stats totals are LOW by those rows\n")
                        }
                    }.getOrNull()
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
                log("[compact] $file unreadable (${SafeFailureText.render(failure)}); stats rendered empty\n")
            }
            if (genuinelyAbsent) unreadableLogged.set(false)
            emptyList()
        }
        val byOutcome = rows.groupingBy(::outcomeOf).eachCount()
        return CompactStatsSummary(rows.size, byOutcome, rows.takeLast(tailN), span(rows))
    }

    /** The time the counted rows cover and the last seven days among them ([CompactSpan]); null when no
     *  row carries a timestamp, since there is then no span to claim. */
    private fun span(rows: List<JsonObject>): CompactSpan? {
        val stamped = rows.mapNotNull { row ->
            (row[CompactWire.COMPACT_TS] as? JsonPrimitive)?.longOrNull?.let { it to row }
        }
        if (stamped.isEmpty()) return null
        val since = clock() - RECENT_SPAN_MS
        val recent = stamped.filter { (ts, _) -> ts >= since }.groupingBy { (_, row) -> outcomeOf(row) }.eachCount()
        return CompactSpan(stamped.minOf { it.first }, stamped.maxOf { it.first }, recent)
    }

    private fun outcomeOf(row: JsonObject): String =
        (row[CompactWire.COMPACT_OUTCOME] as? JsonPrimitive)?.content ?: "unknown"
}
