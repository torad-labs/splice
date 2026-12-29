// PORT-OF: server/src/config.mjs getConfig's returned view @ pre-public-port-baseline — the TYPED
// ACCESSOR surface over the merged+normalized knob map. Almost all of it is one repetition: read a
// Knob key, widen to the declared type. One member is NOT an accessor and carries real policy, so
// it must travel with the table rather than being "simplified" into it (the fold's comma-split model
// set was the other, until its knobs retired in 0.4.0 and the list became codex's own, CodexReplies):
//   · [statuslineGitRoots] — the colon-split TRUST BOUNDARY: relative segments are DROPPED, so a
//     roots list can never walk out of an absolute path.
// The constructor stays `internal`: ConfigService is the only thing allowed to mint one, because
// only a KnobValues snapshot has normalized every value against its declared rule.
package splice.core.config

import splice.core.memory.HeapCategory
import splice.core.memory.HeapObservation
import splice.core.memory.HeapOwnerState
import splice.core.memory.HeapOwners
import splice.core.memory.HeapReservations
import splice.core.perf.HISTORY_DEFAULT_DAYS
import splice.core.perf.HistoryWindow
import splice.core.perf.HistoryWindowWords
import splice.core.turn.ReasoningDisplay
import splice.core.turn.ReasoningDisplayParser

/** The largest request body the gateway will decode, in bytes (knob `maxRequestBytes`), ASKED FOR AT EVERY REQUEST
 *  and never captured at construction: an operator who raises the cap while the daemon runs is obeyed by the next
 *  request. It lives in core because TWO layers enforce the one knob — the head path and the ingress guard in front
 *  of it — and a cap that is live in one of them and stale in the other is worse than one that needs a restart. */
public fun interface RequestByteCap {
    public operator fun invoke(): Int
}

/** How long a request body may sit silent after its headers (knob `ingressReadIdleMs`), ASKED FOR AT EVERY CHUNK: a
 *  stalled body costs the listener its ingress charge until this passes, so an operator who tightens it is obeyed by
 *  the next chunk. It lives in core beside [RequestByteCap] because the knob and the guard that reads it are in
 *  different modules. */
public fun interface IngressReadIdleMs {
    public operator fun invoke(): Long
}

/** Whether the status line rides the heartbeat of a quiet turn (knob `progressLine`), ASKED FOR AT EVERY HEARTBEAT: an
 *  operator who turns the line off while a turn is waiting stops it on the next tick instead of at the next restart. */
public fun interface ProgressLineOn {
    public operator fun invoke(): Boolean
}

/** Where a turn whose request carries a field splice does not know is refused instead of run without it (knob
 *  `leaveOutUnknownFields`), null while such a turn runs. ASKED FOR AT EVERY REQUEST: a person refused for one who
 *  turns the setting on is served on the next send. */
public fun interface UnknownFieldsOff {
    public operator fun invoke(): SettingPlace?
}

/** Where a person changes a setting for the route it applied to: the splice.toml [table] of its own that decides it, or
 *  with none, the value every route shares. */
public data class SettingPlace(val table: String?)

/** Typed view over the merged+normalized map. */
public class SpliceConfig(
    private val values: KnobValues,
    private val fresh: FreshConfig,
    private val retainedBytes: Long = ConfigSnapshotSizes.normalized(values.scalars),
) {
    /** This view's own effective config read again now: a value a change must reach without a restart is read
     *  through it, where the view held at boot keeps the answer it had. */
    public fun current(): SpliceConfig = fresh.read()

    /** Reuse immutable values without retaining an unconfigured head in the service's cache. */
    public fun following(reader: FreshConfig): SpliceConfig = SpliceConfig(values, reader, retainedBytes)

    public fun observeHeap(heap: HeapReservations): HeapObservation =
        // Bind the shared normalized map, not a wrapper that following() can outlive.
        HeapOwners.observe(
            values.scalars,
            heap,
            retainedBytes,
            HeapCategory.CONFIG_SNAPSHOT,
            HeapOwnerState.AWAITING_COLLECTION,
        )

    public val port: Int get() = long(Knob.PORT).toInt()
    public val chatgptApiBase: String get() = values.text(Knob.CHATGPT_API_BASE).orEmpty()
    public val pinnedModel: String get() = values.text(Knob.PINNED_MODEL).orEmpty()
    public val effort: String? get() = values.text(Knob.EFFORT)
    public val verbosity: String? get() = values.text(Knob.VERBOSITY)
    public val summary: String? get() = values.text(Knob.SUMMARY)
    public val showReasoning: ReasoningDisplay get() = ReasoningDisplayParser.from(values.text(Knob.SHOW_REASONING))
    public val replayReasoning: Boolean get() = values.flag(Knob.REPLAY_REASONING)
    public val mirrorReasoning: Boolean get() = values.flag(Knob.MIRROR_REASONING)
    public val progressLine: Boolean get() = values.flag(Knob.PROGRESS_LINE)
    public val leaveOutUnknownFields: Boolean get() = values.flag(Knob.LEAVE_OUT_UNKNOWN_FIELDS)

    public val maxInflight: Int get() = long(Knob.MAX_INFLIGHT).toInt()
    public val maxQueued: Int get() = long(Knob.MAX_QUEUED).toInt()

    /** How long one client request body read may take. Read LIVE, per read, through the head's RequestReadBudgetMs,
     *  so a PATCH moves the ceiling of the next read and no restart is named for it. */
    public val requestReadTimeoutMs: Long get() = long(Knob.REQUEST_READ_TIMEOUT_MS)

    /** How long the control listener lets a request body sit silent before it closes the connection. Read LIVE, at
     *  every chunk, through an [IngressReadIdleMs]. */
    public val ingressReadIdleMs: Long get() = long(Knob.INGRESS_READ_IDLE_MS)

    /** The largest request body this gateway will decode; past it the client is answered 413. Read LIVE, per
     *  request, through a [RequestByteCap] — by the head path and by the ingress guard in front of it, which is why
     *  the reader's type lives here in core rather than beside either of them. Clamped before it narrows: a value
     *  past Int.MAX_VALUE wrapped to a negative or zero cap that answered 413 to every request, the PATCH that would
     *  fix it included. */
    public val maxRequestBytes: Int get() = long(Knob.MAX_REQUEST_BYTES).toInt()

    /** The heap bytes one request's materialized tree may spend, 0 meaning "derive from spare JVM heap". Read LIVE,
     *  per admission, through a [MaterializationBudgetBytes]; the coercion floors a set budget at the materialized
     *  weight of [maxRequestBytes], so moving either knob leaves the pair consistent. */
    public val materializationHeapBytes: Long get() = long(Knob.MATERIALIZATION_HEAP_BYTES)

    /** How long a quota poller waits between looks at an account's usage endpoint. Read LIVE, per wait, through the
     *  poller's QuotaIntervalMs; the coercion floors it at 30 s, so a too-fast value cannot hammer the provider. */
    public val quotaPollIntervalMs: Long get() = long(Knob.QUOTA_POLL_INTERVAL_MS)

    /** Live console switch for reading Claude Code's already-written redacted transcript (V4-354). */
    public val transcriptView: Boolean get() = values.flag(Knob.TRANSCRIPT_VIEW)

    /** What becomes of a session a plan limit stopped, one of [KnobWords.SESSION_WAKE]. Read LIVE, per wake. */
    public val sessionWake: String get() = values.text(Knob.SESSION_WAKE).orEmpty()

    /** Whether a transcript's original is copied before a move to another model rewrites it. Read LIVE, per move. */
    public val keepTranscriptCopies: Boolean get() = values.flag(Knob.KEEP_TRANSCRIPT_COPIES)

    /** How many days a transcript copy is kept, at least one; read each time a copy is made. */
    public val transcriptCopyDays: Int
        get() = long(Knob.TRANSCRIPT_COPY_DAYS).toInt()

    /** Whether a compaction's answer is parked for Claude Code's retry. Read LIVE, per save. */
    public val keepCompactionSummaries: Boolean get() = values.flag(Knob.KEEP_COMPACTION_SUMMARIES)

    /** Whether code mode's journal reaches the disk. Off keeps it in memory only. Read LIVE, per save. */
    public val keepCodeModeWork: Boolean get() = values.flag(Knob.KEEP_CODE_MODE_WORK)

    /** Foreground exec observation budget, overridden by an individual exec pragma. */
    public val codeModeDefaultExecYieldTimeMs: Long get() = long(Knob.CODE_MODE_DEFAULT_EXEC_YIELD_TIME_MS)

    /** Whether descriptions precede namespace guidance in Code Mode's tool catalog. */
    public val codeModeToolDescriptionFirst: Boolean get() = values.flag(Knob.CODE_MODE_TOOL_DESCRIPTION_FIRST)

    /** Whether Code Mode headers include handler, host and overhead timing. */
    public val codeModeShowCellOverhead: Boolean get() = values.flag(Knob.CODE_MODE_SHOW_CELL_OVERHEAD)

    /** Optional larger schema declaration budget; absent retains the source default. */
    public val codeModeToolInputSchemaMaxBytes: Long?
        get() = values.count(Knob.CODE_MODE_TOOL_INPUT_SCHEMA_MAX_BYTES)

    /** Whether the selected model's unified image budget replaces legacy detail guidance. */
    public val codeModeUnifiedImageBudget: Boolean get() = values.flag(Knob.CODE_MODE_UNIFIED_IMAGE_BUDGET)

    public val upstreamTimeoutMs: Long get() = long(Knob.UPSTREAM_TIMEOUT_MS)
    public val firstByteTimeoutMs: Long get() = long(Knob.FIRST_BYTE_TIMEOUT_MS)

    /** How long a pooled Responses websocket may sit idle before the pool closes it. */
    public val wsIdleCloseMs: Long get() = long(Knob.WS_IDLE_CLOSE_MS)

    /** How old an idle pooled Responses websocket may grow before the pool retires it. */
    public val wsMaxAgeMs: Long get() = long(Knob.WS_MAX_AGE_MS)
    public val streamIdleMs: Long get() = long(Knob.STREAM_IDLE_MS)
    public val stallReanchorMs: Long get() = long(Knob.STALL_REANCHOR_MS)
    public val authCacheMs: Long get() = long(Knob.AUTH_CACHE_MS)
    public val debug: Boolean get() = values.flag(Knob.DEBUG)
    public val contextWindowOverride: Long? get() = values.count(Knob.CONTEXT_WINDOW_OVERRIDE)
    public val grokPort: Int get() = long(Knob.GROK_PORT).toInt()
    public val grokModel: String get() = values.text(Knob.GROK_MODEL).orEmpty()
    public val xaiApiBase: String get() = values.text(Knob.XAI_API_BASE).orEmpty()
    public val controlPort: Int get() = long(Knob.CONTROL_PORT).toInt()
    public val usageWarnPct: Int get() = long(Knob.USAGE_WARN_PCT).toInt()
    public val usageWarnTokens5h: Long get() = long(Knob.USAGE_WARN_TOKENS_5H)
    public val toolSurfaceOff: Boolean get() = values.text(Knob.TOOL_SURFACE) == "off"
    public val quotaPollOff: Boolean get() = values.text(Knob.QUOTA_POLL) == "off"

    /** V4-173: how many upstream request bodies this head keeps in memory; 0 (the default) keeps none. */
    public val wireTap: Int get() = long(Knob.WIRE_TAP).toInt()

    /** V4-174: whether this head writes its full request/response trace; on unless the head opted out. */
    public val trace: Boolean get() = values.flag(Knob.TRACE)

    /** V4-174: how many UTC days of trace files a traced head keeps; at least one. */
    public val traceRetentionDays: Int
        get() = long(Knob.TRACE_RETENTION_DAYS).toInt()

    /**
     * How far back this install keeps its history: the hourly totals AND the request records, as
     * the one setting a person sets on Settings > Your data.
     *
     * WHERE THE ANSWER COMES FROM, and why in this order:
     *  1. `historyRetentionDays`, when the person has set it. A bad word never reaches here —
     *     ConfigCoercion refuses it by name and the knob stays absent, so a typo reads as "unset"
     *     rather than as a short window that would delete history.
     *  2. otherwise the WIDEST of the windows this one setting replaced, never the narrowest: the
     *     records window the install already had (`perfArchiveRetentionDays`, 90 by default) and
     *     the 35 days the hourly totals always kept (V4-122's fixed economics window, now
     *     [HISTORY_DEFAULT_DAYS]). An upgrade never shortens history on its own (Oct 10,
     *     2026), and it has to hold for BOTH files: an install that had set a one-day archive
     *     window would otherwise have 34 days of spending deleted the first time this daemon ran,
     *     because splice learned a new name for the question. Taking the wider one keeps records
     *     the person may not want any more, which they can shorten here in one place and see
     *     counted before it happens; taking the narrower one deletes what nobody can bring back.
     *     The legacy 0, "keep no retired generations", falls out of the same rule as 35.
     *
     * A fresh install never reaches 2: its starter splice.toml carries the default in writing.
     */
    public val historyWindow: HistoryWindow
        get() = values.text(Knob.HISTORY_RETENTION_DAYS)?.let(HistoryWindowWords::of)
            ?: HistoryWindow(
                long(Knob.PERF_ARCHIVE_RETENTION_DAYS)
                    .coerceIn(HISTORY_DEFAULT_DAYS.toLong(), Int.MAX_VALUE.toLong())
                    .toInt(),
            )

    /**
     * How many UTC days of saved prompts and answers this head keeps NOW, read through [current] by whoever
     * must follow a change without a restart. "Keep prompts and answers for" governs when someone set it, shorter
     * or longer than the history window (Oct 12). Unset, they follow the one history window, which
     * keeps both of the Oct 10 reasons: Requests reads this same number, so it never says "Older than 7
     * days" while Settings says forever, and an upgrade shortens nothing an install never chose. Forever keeps
     * every day; a window of zero keeps the day that is running.
     */
    public val traceKeptDays: Int
        get() = traceRetentionDays.takeIf { source(Knob.TRACE_RETENTION_DAYS) != KnobSource.DEFAULT }
            ?: (historyWindow.days ?: return Int.MAX_VALUE).coerceAtLeast(1)

    /** How many UTC days of message edges are kept, at least one; read at every write and sweep of the edge store. */
    public val activityRetentionDays: Int
        get() = long(Knob.ACTIVITY_RETENTION_DAYS).toInt()

    /** Whether a new message edge is saved; read at every write. */
    public val messageEdges: Boolean get() = values.flag(Knob.MESSAGE_EDGES)

    /** V4-174: the longest body a trace record keeps whole, in characters; at least one. */
    public val traceMaxBodyChars: Int
        get() = long(Knob.TRACE_MAX_BODY_CHARS).toInt()

    /** V4-176: the systemd user unit that supervises this install, and the slice hosted MCP servers
     *  are spawned into. splice owns NEITHER — it reads these names, asks systemd about them, and
     *  says so when the answer is that they are not there. */
    public val supervisorUnit: String get() = values.text(Knob.SUPERVISOR_UNIT).orEmpty()
    public val mcpSlice: String get() = values.text(Knob.MCP_SLICE).orEmpty()

    // Colon-separated absolute paths → list; relative segments are dropped (trust boundary).
    public val statuslineGitRoots: List<String>
        get() = values.text(Knob.STATUSLINE_GIT_ROOTS).orEmpty()
            .split(':').map { it.trim() }.filter { it.startsWith("/") }

    // Colon-separated absolute paths, or from the home as ~/..., spelled as saved; a relative segment is dropped here and named by the boot finding.
    public val projectsFolders: List<String>
        get() = values.text(Knob.PROJECTS_FOLDERS).orEmpty()
            .split(':').map { it.trim() }.filter(UserHome::rooted)

    public val perfCollectionEnabled: Boolean get() = values.flag(Knob.PERF_COLLECTION_ENABLED)
    public val telemetryPrometheusEnabled: Boolean get() = values.flag(Knob.TELEMETRY_PROMETHEUS_ENABLED)
    public val telemetryOtlpEndpoint: String get() = values.text(Knob.TELEMETRY_OTLP_ENDPOINT).orEmpty()
    public val telemetryOtlpProtocol: String get() = values.text(Knob.TELEMETRY_OTLP_PROTOCOL).orEmpty()
    public val telemetryOtlpHeaders: String get() = values.text(Knob.TELEMETRY_OTLP_HEADERS).orEmpty()
    public val telemetryOtlpSignals: String get() = values.text(Knob.TELEMETRY_OTLP_SIGNALS).orEmpty()

    public fun asMap(): Map<String, Any?> = values.scalars

    /** Provenance and dynamic limits belong to this revision, not a second read of the layers. */
    public fun source(knob: Knob): KnobSource = values.source(knob)
    public fun environmentName(knob: Knob): String? = values.envName(knob)
    public fun minimum(knob: Knob): Long? = values.minimum(knob)

    private fun long(k: Knob): Long = checkNotNull(values.count(k))
}

/** What a [SpliceConfig] reads itself again through: the one service that minted it. */
public fun interface FreshConfig {
    public fun read(): SpliceConfig
}
