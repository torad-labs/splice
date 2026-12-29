package splice.core.config

/**
 * Settings as consumed by every layer, the control plane and topology migration. The first nonempty alias wins.
 * A setting is live only if its consumer re-reads it at the point of use; a value captured at startup needs a
 * restart. Manual edits to splice.toml are read at startup regardless of the setting's disposition.
 */
public enum class Knob(
    public val key: String,
    public val envNames: List<String>,
    private val typedDefault: KnobDefault,
    public val restartRequired: Boolean = false,
    public val scope: KnobScope = KnobScope.SHARED,
    internal val rule: KnobRule = typedDefault.rule,
    public val legacyOwner: LegacyKnobOwner? = null,
) {
    PORT(
        "port",
        listOf("CODEX_PROXY_PORT"),
        KnobDefault.Count(3099L),
        restartRequired = true,
        rule = CountRule.PORT,
        legacyOwner = LegacyKnobOwner.CHATGPT,
    ),
    CHATGPT_API_BASE(
        "chatgptApiBase",
        listOf("CHATGPT_API_BASE"),
        KnobDefault.Text("https://chatgpt.com/backend-api/codex"),
        rule = TextRule.BASE_URL,
        legacyOwner = LegacyKnobOwner.CHATGPT,
        restartRequired = true,
    ),
    PINNED_MODEL(
        "pinnedModel",
        listOf("CLAUDEX_PINNED_MODEL", "CLAUDEX_MODEL"),
        KnobDefault.Text("gpt-6-sol"),
        legacyOwner = LegacyKnobOwner.CHATGPT,
        restartRequired = true,
    ),

    // (COMPACT_MODEL removed 2026-07-20: it was dead — never wired to the request builder — AND a
    //  footgun against the cache law: compaction MUST run on the session's own model+effort or the
    //  warm prompt-cache prefix is invalidated ("compaction ate my subscription"). Pinned by test.)
    EFFORT(
        "effort",
        listOf("CLAUDEX_REASONING_EFFORT", "CODEX_REASONING_EFFORT"),
        KnobDefault.None,
        rule = TextRule.EFFORT,
        restartRequired = true,
    ),

    // How long a Responses head's answers run, sent as text.verbosity on each of its turns, as Codex's model_verbosity
    // (fix 5 of the Oct 27 Responses fixes). Unset keeps what each head sent before: low on a ChatGPT lite turn,
    // nothing elsewhere. Read as the head's quirks are built, like effort, so it takes a restart.
    VERBOSITY(
        "verbosity",
        listOf(),
        KnobDefault.None,
        rule = TextRule.VERBOSITY,
        restartRequired = true,
    ),

    // Default detailed: the fullest public reasoning text the Responses backends expose.
    SUMMARY(
        "summary",
        listOf("CLAUDEX_REASONING_SUMMARY", "CODEX_REASONING_SUMMARY"),
        KnobDefault.Text("detailed"),
        rule = TextRule.SUMMARY,
    ),
    SHOW_REASONING(
        "showReasoning",
        listOf("CLAUDEX_SHOW_REASONING", "CODEX_SHOW_REASONING"),
        KnobDefault.Text("text"),
        rule = TextRule.REASONING,
    ),

    // ON for every head (Oct 22: off is a big defect and must not be the default). Off, splice
    // dropped every reasoning item before the last real prompt: 26% of earlier tool steps reached claudex's model
    // with their reasoning, against about 90% in Codex's own requests, which keep it until compaction (Oct 22
    // claudex-vs-Codex comparison). The July note that replay thins fresh reasoning (~4x) stays on record;
    // CLAUDEX_REPLAY_REASONING=0 or replay_reasoning = false turns it off.
    REPLAY_REASONING(
        "replayReasoning",
        listOf("CLAUDEX_REPLAY_REASONING", "CODEX_REPLAY_REASONING"),
        KnobDefault.Flag(true),
    ),

    // Per-head Code Mode controls are read when the provider is built, like the source session configuration.
    CODE_MODE_DEFAULT_EXEC_YIELD_TIME_MS(
        "codeModeDefaultExecYieldTimeMs",
        listOf(), // head-only: no env alias
        // Codex's configured foreground exec budget (codex-rs/core/src/config/mod.rs:1314 at rust-v0.179.0); the
        // protocol's own fallback in code-mode-protocol/src/runtime.rs stays ten seconds.
        KnobDefault.Count(30_000L),
        rule = CountRule.STRICT_COUNT,
        restartRequired = true,
        scope = KnobScope.ROUTE_ONLY,
    ),
    CODE_MODE_TOOL_DESCRIPTION_FIRST(
        "codeModeToolDescriptionFirst",
        listOf(), // head-only: no env alias
        // Codex rust-v0.179.0 dropped its setting and always writes a tool's own instructions first.
        KnobDefault.Flag(true),
        restartRequired = true,
        scope = KnobScope.ROUTE_ONLY,
    ),
    CODE_MODE_SHOW_CELL_OVERHEAD(
        "codeModeShowCellOverhead",
        listOf(), // head-only: no env alias
        KnobDefault.Flag(false),
        restartRequired = true,
        scope = KnobScope.ROUTE_ONLY,
    ),
    CODE_MODE_TOOL_INPUT_SCHEMA_MAX_BYTES(
        "codeModeToolInputSchemaMaxBytes",
        listOf(), // head-only: no env alias
        KnobDefault.NoCount,
        restartRequired = true,
        scope = KnobScope.ROUTE_ONLY,
        rule = CountRule.STRICT_COUNT,
    ),
    CODE_MODE_UNIFIED_IMAGE_BUDGET(
        "codeModeUnifiedImageBudget",
        listOf(), // head-only: no env alias
        KnobDefault.Flag(false),
        restartRequired = true,
        scope = KnobScope.ROUTE_ONLY,
    ),

    // The transcript mirror ("[reasoning summary]" text block, L2) is operator-locked OFF.
    // Provider-native reasoning still displays as thinking blocks, but splice never authors a
    // summary into the transcript or sends that synthetic block back upstream.
    MIRROR_REASONING(
        "mirrorReasoning",
        listOf("CLAUDEX_MIRROR_REASONING"),
        KnobDefault.Flag(false),
        rule = FlagRule.PINNED_OFF,
        restartRequired = true,
    ),

    // splice's status line on a turn that has gone quiet: "holding this turn open. 4m20s into the
    // turn, no answer from gpt-6-astra yet." A row served buffered end to end (gpt-6-astra, probed
    // 2026-09-06) shows the user a blank spinner for 5-12 minutes with nothing to distinguish a
    // working turn from a hung one; this is the proxy answering that, and it is NOT the mirror
    // above — no reasoning summary, no claim about the model's thinking, only about the wait.
    PROGRESS_LINE(
        "progressLine",
        listOf("CLAUDEX_PROGRESS_LINE", "SPLICE_PROGRESS_LINE"),
        KnobDefault.Flag(true),
    ),

    // A turn whose request carries a field splice does not know runs without it, and the session, `splice doctor` and
    // the console name the field. Off refuses such a turn instead, for a person who would rather stop than have a
    // control silently missing. A field splice knows is outside it: openai-responses refuses one it cannot carry
    // (top_k) either way, and openai-chat ignores it either way.
    LEAVE_OUT_UNKNOWN_FIELDS(
        "leaveOutUnknownFields",
        listOf(),
        KnobDefault.Flag(true),
    ),

    // Tool-surface kill switch. ONE-WAY OFF ONLY: "off" forces the selected provider back to the
    // full eager tool array without editing TOML; any other value honours each provider's own
    // [providers.*.quirks.tool_surface] table. It can never turn the feature ON — forcing it on
    // globally would arm tool_search for grok/openai heads whose backends do not serve it.
    TOOL_SURFACE(
        "toolSurface",
        listOf("CLAUDEX_TOOL_SURFACE"),
        KnobDefault.Text("auto"),
        rule = TextRule.TOOL_SURFACE,
        restartRequired = true,
    ),

    // Plan-usage poll switch, shared by commands on a provider. Subscription heads
    // (ChatGPT, Kimi, SuperGrok) poll their provider's usage endpoint every five minutes with the
    // operator's own bearer so the status line's 5h/7d bars are right from the first tick. "off"
    // stops the poller; the bars then draw only from the rate-limit headers each round already carries.
    QUOTA_POLL(
        "quotaPoll",
        listOf("CLAUDEX_QUOTA_POLL"),
        KnobDefault.Text("auto"),
        rule = TextRule.QUOTA,
        restartRequired = true,
    ),

    // V4-110: how often a subscription head re-polls its provider's plan-usage endpoint, in
    // milliseconds. Same five-minute cadence the poller always ran; floored in ConfigCoercion so an
    // operator's too-fast value cannot hammer the provider's usage endpoint.
    QUOTA_POLL_INTERVAL_MS(
        "quotaPollIntervalMs",
        listOf("SPLICE_QUOTA_POLL_INTERVAL_MS"),
        typedDefault = KnobDefault.Count(300_000L),
        rule = CountRule.THIRTY_SECONDS,
    ),

    // Per-head admission (each head is a different backend/account). Bounded by default since the
    // 2026-07-19 storm: unlimited (0) let ~650 concurrent streams OOM the 1G heap. NF-02: default
    // 12 (was 100) — splice's own perf-JSONL measurement (app/src/main/resources/splice.example.toml: 0.3% turn
    // failure at inflight<=14, 11% at 38, 67% at 100) sits INSIDE the 0.3% band with headroom
    // over kimi's proven 8. The ceiling belongs to the upstream ACCOUNT (Daemon.kt reasoning);
    // high-capacity backends (vLLM, enterprise keys) raise it via [providers.*.overrides]
    // or opt out with 0 = unlimited. Hot-PATCHable, no restart.
    MAX_INFLIGHT("maxInflight", listOf("CLAUDEX_MAX_INFLIGHT"), KnobDefault.Count(12L), rule = CountRule.ADMISSION),
    MAX_QUEUED("maxQueued", listOf("CLAUDEX_MAX_QUEUED"), KnobDefault.Count(512L), rule = CountRule.ADMISSION),

    // V4-354: one GLOBAL live switch for reading the redacted conversation Claude Code already wrote
    // locally. ON by default because it collects no new bytes. Exact request/response bodies belong to
    // per-head TRACE below (on by default since 2026-09-28, off per head);
    // this switch neither changes TRACE nor exposes its instructions, tools or raw headers.
    TRANSCRIPT_VIEW("transcriptView", listOf(), KnobDefault.Flag(true), scope = KnobScope.GLOBAL),

    // What splice does for a session a plan limit stopped. On "list", the default, it wakes it at a new login, at the
    // reset splice's own row stated and after a hold a restart cut, and writes down whom else it would wake. "on"
    // wakes those too, and "off" wakes nobody. Read live before every wake.
    SESSION_WAKE(
        "sessionWake",
        listOf(),
        KnobDefault.Text(KnobWords.WAKE_LIST),
        scope = KnobScope.GLOBAL,
        rule = TextRule.SESSION_WAKE,
    ),

    // The two prompt stores that are splice's own to stop (Oct 10: the user decides how much splice keeps). Both ON
    // by default, both read LIVE by their writers, so a PATCH stops the next copy with no restart. Off keeps what is
    // already held until Delete now.
    KEEP_TRANSCRIPT_COPIES("keepTranscriptCopies", listOf(), KnobDefault.Flag(true), scope = KnobScope.GLOBAL),

    // How many days a transcript copy is kept, apart from the history window (Oct 12):
    // each new copy first removes the copies of sessions last used before now minus this. Read live by that copy,
    // so a PATCH applies to the next one.
    TRANSCRIPT_COPY_DAYS(
        "transcriptCopyDays",
        listOf(),
        KnobDefault.Count(30L),
        scope = KnobScope.GLOBAL,
        rule = CountRule.POSITIVE_INT,
    ),
    KEEP_COMPACTION_SUMMARIES("keepCompactionSummaries", listOf(), KnobDefault.Flag(true)),
    KEEP_CODE_MODE_WORK("keepCodeModeWork", listOf(), KnobDefault.Flag(true)),

    // upstreamRetries, retryBackoffBaseMs, retryBackoffCapMs and retryBackoffJitterPct, and the four fold knobs, were
    // retired in 0.4.0 (failure-handling slice 4): RetryEngine decides every retry from what failed, and codex reads a
    // round its backend cut on its own. RetiredKnob keeps their names, so a setting that still uses one refuses boot.

    UPSTREAM_TIMEOUT_MS(
        "upstreamTimeoutMs",
        listOf("CLAUDEX_UPSTREAM_TIMEOUT_MS"),
        KnobDefault.Count(1_800_000L),
        scope = KnobScope.PROVIDER_BOUND,
        rule = CountRule.THIRTY_SECONDS,
        restartRequired = true,
    ),

    // Through WatchdogBudget, the watchdog's FIRST-OUTPUT tier: a probe, not a verdict. It is not a
    // socket timeout; a read waits up to UPSTREAM_TIMEOUT_MS (V4-125). 90_000 with STREAM_IDLE_MS below
    // and for the same reason; read that entry, including the 129-compaction scar it keeps.
    // Named rather than positional because §magic-number blesses this spelling (see STALL_REANCHOR_MS).
    FIRST_BYTE_TIMEOUT_MS(
        "firstByteTimeoutMs",
        listOf("CLAUDEX_FIRST_BYTE_TIMEOUT_MS"),
        typedDefault = KnobDefault.Count(90_000L),
        scope = KnobScope.PROVIDER_BOUND,
        rule = CountRule.FIRST_BYTE,
    ),

    // The Responses websocket pool closes a socket idle this long, so a finished conversation frees it. codex-rs
    // keeps one socket per conversation with no cap; ten minutes outlasts a slow tool call between turns.
    WS_IDLE_CLOSE_MS(
        "wsIdleCloseMs",
        listOf("SPLICE_WS_IDLE_CLOSE_MS"),
        typedDefault = KnobDefault.Count(600_000L),
        rule = CountRule.SECOND,
        restartRequired = true,
    ),

    // The pool retires an idle socket this old. The backend ends every socket at 60 minutes with
    // websocket_connection_limit_reached; 35 minutes retires it between turns, well before that.
    WS_MAX_AGE_MS(
        "wsMaxAgeMs",
        listOf("SPLICE_WS_MAX_AGE_MS"),
        typedDefault = KnobDefault.Count(2_100_000L),
        rule = CountRule.SOCKET_AGE,
        restartRequired = true,
    ),

    // The mid-output stall detector, and the one timer the reference client also keeps. codex-rs
    // (@63fe5a6, model-provider-info/src/lib.rs:26) sets DEFAULT_STREAM_IDLE_TIMEOUT_MS = 300_000
    // and applies it ONLY to the receive side, as timeout(idle_timeout, ws_stream.next()). We ran
    // 180_000 against the same backend and paid for it: on 2026-09-01 the idle tier alone ended 129
    // compactions, each one a whole transcript re-read that had already begun streaming. That scar is
    // why 300_000 was pinned here, and it is KEPT in this comment on purpose — a reader who finds the
    // number changed with the accident deleted has been handed the reasoning that caused it.
    //
    // 2026-09-18 (V4-125) — 90_000, and this is NOT a return to the 129. It is a different mechanism
    // wearing a smaller number, and the difference is the whole point of that row: a tier breach
    // stopped being a VERDICT. Silence past the tier now asks the round's path pulse whether the peer
    // is alive; a path that answers is HELD — polled on, never reaped short of the whole-turn cap —
    // and a path that cannot answer is discovered by its own read error, which the re-anchor
    // machinery already owns. The 129 died because 180_000 was the last word anyone said about them.
    // 90_000 is a question, asked sooner, of a watchdog that no longer ends turns: it buys how long
    // the operator waits before the proxy starts healing rather than how long a silent backend is
    // tolerated, and five minutes of the former is experienced as a hang. The provider can override the bound;
    // a live path is held to its session's wall, so slow models do not need a different timeout.
    STREAM_IDLE_MS(
        "streamIdleMs",
        listOf("CLAUDEX_STREAM_IDLE_MS"),
        typedDefault = KnobDefault.Count(90_000L),
        scope = KnobScope.PROVIDER_BOUND,
        rule = CountRule.STREAM_IDLE,
    ),

    // V4-116. The MID-OUTPUT STALL RE-ANCHOR tier: how long a round may sit silent AFTER the client
    // has seen content before splice stops waiting and resumes the turn itself (cancel the round,
    // re-POST from the salvage as an assistant prefill). 20s because a breach here is not a verdict,
    // it is the trigger of a repair the client cannot see: the measured deepseek stall (session
    // b10459ba, 2026-09-17) burned the whole 300_000 STREAM_IDLE_MS tier before ending a turn that
    // was continuable the entire time. NOT a replacement for STREAM_IDLE_MS — arm it for a head
    // whose upstream has been MEASURED to continue from a prefill (reanchor_prefill), because for a
    // head that cannot be prefilled an early reap has nothing to resume into and only costs a
    // slow-but-alive generation. STREAM_IDLE_MS stays that head's floor. Keep it at or above
    // 3 x the poll floor (250ms) or the poller samples it too late to matter.
    STALL_REANCHOR_MS(
        "stallReanchorMs",
        listOf("CLAUDEX_STALL_REANCHOR_MS"),
        // Named, not positional: §magic-number (the write-time mirror of detekt's MagicNumber)
        // blocks a NEW bare literal in a call argument, and this is the spelling it blesses. The
        // sibling entries above pass only because their literals are pre-existing.
        typedDefault = KnobDefault.Count(20_000L),
        scope = KnobScope.PROVIDER_BOUND,
    ),
    AUTH_CACHE_MS(
        "authCacheMs",
        listOf("CLAUDEX_AUTH_CACHE_MS"),
        KnobDefault.Count(60_000L),
        rule = CountRule.AUTH_CACHE,
        restartRequired = true,
    ),
    DEBUG(
        "debug",
        listOf("CLAUDEX_DEBUG", "CODEX_PROXY_DEBUG"),
        KnobDefault.Flag(false),
        scope = KnobScope.GLOBAL,
        restartRequired = true,
    ),
    CONTEXT_WINDOW_OVERRIDE(
        "contextWindowOverride",
        listOf("CODEX_MODEL_CONTEXT_WINDOW"),
        KnobDefault.NoCount,
        rule = CountRule.OPTIONAL_POSITIVE,
        restartRequired = true,
    ),
    GROK_PORT(
        "grokPort",
        listOf("GROK_PROXY_PORT"),
        KnobDefault.Count(3100L),
        restartRequired = true,
        rule = CountRule.PORT,
        legacyOwner = LegacyKnobOwner.GROK,
    ),
    GROK_MODEL(
        "grokModel",
        listOf("CLAUDE_GROK_MODEL", "CLAUDE_GROK_PINNED_MODEL"),
        KnobDefault.Text("grok-4.7"),
        legacyOwner = LegacyKnobOwner.GROK,
        restartRequired = true,
    ),
    XAI_API_BASE(
        "xaiApiBase",
        listOf("XAI_API_BASE"),
        KnobDefault.Text("https://api.x.ai/v1"),
        rule = TextRule.BASE_URL,
        legacyOwner = LegacyKnobOwner.GROK,
        restartRequired = true,
    ),

    // (GROK_AUTH_PATH and CODEX_AUTH_PATH retired Nov 9, 2026: no head read them once every reader took the provider's
    //  auth.file, AuthConfig.loginFile. RetiredKnob keeps their names so a value still set refuses boot.)
    CONTROL_PORT(
        "controlPort",
        listOf("SPLICE_CONTROL_PORT", "CONTROL_PROXY_PORT"),
        KnobDefault.Count(3096L),
        scope = KnobScope.GLOBAL,
        rule = CountRule.PORT,
        restartRequired = true,
    ),
    USAGE_WARN_PCT(
        "usageWarnPct",
        listOf("SPLICE_USAGE_WARN_PCT"),
        KnobDefault.Count(80L),
        rule = CountRule.PERCENT,
    ),
    USAGE_WARN_TOKENS_5H(
        "usageWarnTokens5h",
        listOf("SPLICE_USAGE_WARN_TOKENS_5H"),
        KnobDefault.Count(0L),
        rule = CountRule.NON_NEGATIVE,
    ),

    // ── shared MCP hosting (v0.4.0, FEATURES.md §8) ────────────────────────────────────────────
    // One McpHost serves every head; these four shape its lifecycle. Daemon-global, and since Oct 10 all
    // four are read LIVE through a reader on McpHostConfig rather than once at ControlPlane.start — a
    // per-head or provider override is refused. The [daemon] spellings (mcp_idle_timeout_ms
    // etc.) are the same knob under DaemonConfig's @SerialName transliteration.
    MCP_IDLE_TIMEOUT_MS(
        "mcpIdleTimeoutMs",
        listOf("SPLICE_MCP_IDLE_TIMEOUT_MS"),
        typedDefault = KnobDefault.Count(1_800_000L),
        scope = KnobScope.GLOBAL,
        rule = CountRule.SECOND,
    ),
    MCP_MAX_SERVERS(
        "mcpMaxServers",
        listOf("SPLICE_MCP_MAX_SERVERS"),
        typedDefault = KnobDefault.Count(32L),
        scope = KnobScope.GLOBAL,
        rule = CountRule.POSITIVE,
    ),
    MCP_REQUEST_TIMEOUT_MS(
        "mcpRequestTimeoutMs",
        listOf("SPLICE_MCP_REQUEST_TIMEOUT_MS"),
        typedDefault = KnobDefault.Count(1_800_000L),
        scope = KnobScope.GLOBAL,
        rule = CountRule.SECOND,
    ),
    MCP_INITIALIZE_TIMEOUT_MS(
        "mcpInitializeTimeoutMs",
        listOf("SPLICE_MCP_INITIALIZE_TIMEOUT_MS"),
        typedDefault = KnobDefault.Count(60_000L),
        scope = KnobScope.GLOBAL,
        rule = CountRule.SECOND,
    ),

    // ── request materialization (v0.4.0) ───────────────────────────────────────────────────────
    // The largest request BODY splice will decode/translate, in bytes; past it the client gets a
    // 413 rather than splice reading an unbounded body. Read per head from getConfig (HeadDeps).
    // Why 32 MiB (V4-374): the Messages API's own limit (platform.claude.com/docs/en/api/errors,
    // "Request size limits"), so splice is never the tighter hop for an Anthropic-shaped request; at
    // 8 MiB a screenshot-heavy session died with the client's canned "Request too large (max 32MB)".
    MAX_REQUEST_BYTES(
        "maxRequestBytes",
        listOf("SPLICE_MAX_REQUEST_BYTES"),
        typedDefault = KnobDefault.Count(32 * 1024 * 1024L),
        rule = CountRule.POSITIVE_INT,
    ),
    REQUEST_READ_TIMEOUT_MS(
        "requestReadTimeoutMs",
        listOf("SPLICE_REQUEST_READ_TIMEOUT_MS"),
        typedDefault = KnobDefault.Count(30_000L),
        rule = CountRule.POSITIVE,
    ),

    // How long the control listener lets a request body sit silent after its headers, before it closes
    // the connection and returns the ingress charge. Reset by every chunk, so a slow upload that keeps
    // sending is never cut; only a stalled one is.
    INGRESS_READ_IDLE_MS(
        "ingressReadIdleMs",
        listOf("SPLICE_INGRESS_READ_IDLE_MS"),
        typedDefault = KnobDefault.Count(30_000L),
        scope = KnobScope.GLOBAL,
        rule = CountRule.POSITIVE,
    ),

    // PROCESS-SHARED heap bytes for decoding/translating across the daemon, not a request count.
    // Zero derives the budget from JVM maximum heap minus the measured 384 MiB everyday resident.
    // RequestMaterializationGate caps overrides at that spare heap and reserves 6.5 times each
    // declared body (208 MiB measured for 32 MiB; unknown length reserves maxRequestBytes).
    // RequestHeapBudgetTest sends both everyday and full-size bursts through the real head.
    MATERIALIZATION_HEAP_BYTES(
        "materializationHeapBytes",
        listOf("SPLICE_MATERIALIZATION_HEAP_BYTES"),
        typedDefault = KnobDefault.Count(0L),
        scope = KnobScope.GLOBAL,
        rule = CountRule.NON_NEGATIVE,
    ),

    // Extra trusted roots (colon-separated absolute paths) for the statusline git-branch lookup.
    // Default empty: only $HOME and /tmp are trusted, so repos elsewhere (devcontainer /workspace,
    // /srv layouts) show no branch segment — unauthenticated /statusline must never exec
    // `git -C` against an untrusted path (review 2026-07-22).
    STATUSLINE_GIT_ROOTS(
        "statuslineGitRoots",
        listOf("CLAUDEX_STATUSLINE_GIT_ROOTS"),
        KnobDefault.Text(""),
        scope = KnobScope.ROUTE_LOCAL,
        rule = TextRule.GIT_ROOTS,
    ),

    // Colon-separated absolute folders; a session's project is the folder under one that holds its cwd (ProjectResolver).
    PROJECTS_FOLDERS(
        "projectsFolders",
        listOf("SPLICE_PROJECTS_FOLDERS"),
        KnobDefault.Text(""),
        scope = KnobScope.ROUTE_LOCAL,
        rule = TextRule.PROJECT_FOLDERS,
    ),

    // V4-176: THE SUPERVISION CONTRACT, as two names the operator supplies rather than two constants
    // splice asserts about the box it happens to run on.
    //
    // splice RESTARTS INTO a systemd user unit it does not own, and it SPAWNS hosted MCP servers into
    // a slice it does not create. Both requirements are real and neither is splice's to satisfy: a
    // unit that brings the process back is why `POST /api/daemon/restart` may drain at all, and a
    // slice with a memory ceiling is why a hosted server cannot eat the box. What was wrong was
    // spelling them as facts — one hardcoded unit name, one hardcoded slice name, and prose naming
    // the private tool that supplies them here. A reader packaging splice for their own machine could
    // act on none of it.
    //
    // Named by config, they become a documented integration point: whatever the reader's supervision
    // is called, they say so once. The defaults are what this repo's own install.sh layout produces,
    // so a box that changes neither needs no config at all, and a box that has neither still runs —
    // the daemon refuses the drain in words (DaemonRoutes) and says hosted children are uncapped
    // (McpContainment) instead of pretending.
    SUPERVISOR_UNIT(
        "supervisorUnit",
        listOf("SPLICE_SUPERVISOR_UNIT"),
        KnobDefault.Text("splice.service"),
        scope = KnobScope.GLOBAL,
        restartRequired = true,
    ),
    MCP_SLICE(
        "mcpSlice",
        listOf("SPLICE_MCP_SLICE"),
        KnobDefault.Text("app-mcp.slice"),
        scope = KnobScope.GLOBAL,
        restartRequired = true,
    ),

    // V4-130 (FEATURES.md 6): how many UTC days of message edges (`activity/edges-YYYY-MM-DD.jsonl`
    // under the state dir) are kept. Whole day files older than the window are deleted; today counts as
    // one of the days, and a window under two is kept as two, the UTC days one local day spans (V4-285:
    // the Teams chat reads the viewer's local day). Daemon-wide. V4-261: activity labels
    // (`activity/activity-YYYY-MM-DD.jsonl`) are not governed here. They are kept for today and
    // yesterday, the window of the one console view that reads them, the Teams page's Activity feed (the
    // viewer's local day, TeamsReads.activity), because a label carries file names, commands and search
    // patterns (ActivityStore.kt).
    ACTIVITY_RETENTION_DAYS(
        "activityRetentionDays",
        listOf("SPLICE_ACTIVITY_RETENTION_DAYS"),
        typedDefault = KnobDefault.Count(90L),
        scope = KnobScope.GLOBAL,
        rule = CountRule.POSITIVE_INT,
    ),

    // V4-367: a daemon-wide switch for storing SendMessage metadata. Existing day files remain until
    // retention or an explicit delete; false stops new appends at the next message (read live, EdgesStored).
    MESSAGE_EDGES(
        "messageEdges",
        listOf("SPLICE_MESSAGE_EDGES"),
        KnobDefault.Flag(true),
        scope = KnobScope.GLOBAL,
    ),

    // V4-130: the per-head switch for the activity label store. `*` stores every head, an empty value
    // stores none, otherwise a comma-separated list of head keys. Message edges use their own switch.
    ACTIVITY_STORE_HEADS(
        "activityStoreHeads",
        listOf("SPLICE_ACTIVITY_STORE_HEADS"),
        KnobDefault.Text("*"),
        scope = KnobScope.GLOBAL,
        restartRequired = true,
    ),

    // V4-173: the per-head upstream wire tap — how many of the most recent upstream REQUEST BODIES
    // the head keeps, in memory only, for `splice wire <head>`. OFF BY DEFAULT (0) and opt-in by
    // construction: a body carries the user's whole conversation, so nothing is kept unless an
    // operator names a count for a head, nothing is ever written to disk, and a restart forgets it.
    // Set on one gateway route or legacy command, never globally or by inheritance.
    WIRE_TAP(
        "wireTap",
        listOf(), // head-only: no env alias
        typedDefault = KnobDefault.Count(0L),
        rule = CountRule.NON_NEGATIVE_INT,
        restartRequired = true,
        scope = KnobScope.ROUTE_ONLY,
    ),

    // V4-174/V4-387: every head's FULL TRACE records each request, upstream attempt, response
    // and client frame in owner-only UTC day files. On by default (operator 2026-09-28) so a
    // failed session is replayable second by second. A provider opt-out applies to its commands
    // unless overridden on the command. There is no global switch.
    TRACE(
        "trace",
        listOf(), // head-only: no env alias
        KnobDefault.Flag(true),
        restartRequired = true,
        scope = KnobScope.ROUTE_ONLY,
    ),

    // V4-174: how many UTC days of trace files a traced head keeps; a day file is deleted at the UTC
    // midnight it leaves the window, or at the next start if the daemon was down (V4-273). Today
    // counts as one of the days.
    TRACE_RETENTION_DAYS(
        "traceRetentionDays",
        listOf("SPLICE_TRACE_RETENTION_DAYS"),
        typedDefault = KnobDefault.Count(7L),
        scope = KnobScope.ROUTE_LOCAL,
        rule = CountRule.POSITIVE_INT,
        restartRequired = true,
    ),

    // V4-174/V4-387: the longest body a trace record keeps whole, in characters. Raising the
    // default to 16 Mi keeps measured 1M-token turns whole; larger bodies remain explicitly
    // truncated, so a runaway record cannot grow without bound.
    TRACE_MAX_BODY_CHARS(
        "traceMaxBodyChars",
        listOf("SPLICE_TRACE_MAX_BODY_CHARS"),
        typedDefault = KnobDefault.Count(16L shl 20),
        scope = KnobScope.ROUTE_LOCAL,
        rule = CountRule.POSITIVE_INT,
        restartRequired = true,
    ),

    // V4-133, FEATURES.md §5/§6: PUT /api/budgets lets an operator create a budget with no
    // explicit action; this is what it gets. Hot (read per PUT, never snapshotted) so an operator
    // can tighten the default without a restart.
    BUDGET_DEFAULT_ACTION(
        "budgetDefaultAction",
        listOf("SPLICE_BUDGET_DEFAULT_ACTION"),
        KnobDefault.Text("warn"),
        scope = KnobScope.GLOBAL,
        rule = TextRule.BUDGET,
    ),

    // V4-133: how many days of rolled-out perf generations every head keeps in <state>/perf-archive
    // (PerfStats' rotation archive, wired by ManagedHeadFactory; kt-perf-history-archived keeps it
    // so). Same shape as activityRetentionDays: whole archived files older than the window are swept
    // on the next rotation. 0 turns the archive off: the one-generation rotate of before.
    //
    // SUPERSEDED, NOT RETIRED (Oct 10, 2026): historyRetentionDays below is the one window a person
    // sets, and it covers these records AND the hourly totals. This key stays readable because an
    // install that predates the setting must keep the window it already had — including the 90 days
    // it had by default. It is the CARRY-OVER source, read only when the new key is absent
    // (SpliceConfig.historyWindow); nothing writes it any more.
    PERF_ARCHIVE_RETENTION_DAYS(
        "perfArchiveRetentionDays",
        listOf("SPLICE_PERF_ARCHIVE_RETENTION_DAYS"),
        typedDefault = KnobDefault.Count(90L),
        scope = KnobScope.GLOBAL,
        restartRequired = true,
    ),

    // NEW Oct 10, 2026: the ONE history window (console Settings > Your data) — the hourly totals
    // and the request records, as one setting, because "how far back can I read this" is one
    // question about one set of days.
    //
    // DEFAULT IS ABSENT ON PURPOSE. A number here would become every upgrade's new window, and a
    // shorter one deletes history nobody asked it to (Oct 10: an upgrade never shortens
    // history on its own, so a 90 stays 90). Absent means "nobody has set this", which
    // SpliceConfig.historyWindow answers from the records window the install already had. A FRESH
    // install gets HISTORY_DEFAULT_DAYS written into its starter splice.toml, where the person can
    // read the number that governs their disk.
    //
    // STRING, NOT NUMBER: `forever` is a value a person may choose, and the one choice that is not
    // a window should not have to be spelled as one. ConfigCoercion refuses any other word by name.
    // NO RESTART. Every reader of this window reads it through KeptHistory at the moment it needs
    // it — each head's hourly store and its archive sweep, the backfill's reach, the retention the
    // console declares, and the history row itself. Changes are meant to apply without
    // a restart (asked for twice), and the console's rule is that a change reads "Applied" once (Oct 10,
    // 2026): a person who shortens their history has shortened it, and the save on Settings > Your
    // data trims every store to the moment it showed them. Saying restart-required here would be
    // asking for one that nothing needs.
    HISTORY_RETENTION_DAYS(
        "historyRetentionDays",
        listOf("SPLICE_HISTORY_RETENTION_DAYS"),
        typedDefault = KnobDefault.None,
        scope = KnobScope.GLOBAL,
        rule = TextRule.HISTORY_WINDOW,
    ),
    PERF_COLLECTION_ENABLED(
        "perfCollectionEnabled",
        listOf(),
        KnobDefault.Flag(true),
        scope = KnobScope.GLOBAL,
        restartRequired = true,
    ),
    TELEMETRY_PROMETHEUS_ENABLED(
        "telemetryPrometheusEnabled",
        listOf(),
        KnobDefault.Flag(false),
        scope = KnobScope.GLOBAL,
        restartRequired = true,
    ),
    TELEMETRY_OTLP_ENDPOINT(
        "telemetryOtlpEndpoint",
        listOf(),
        KnobDefault.Text(""),
        scope = KnobScope.GLOBAL,
        rule = TextRule.ENDPOINT,
        restartRequired = true,
    ),
    TELEMETRY_OTLP_PROTOCOL(
        "telemetryOtlpProtocol",
        listOf(),
        KnobDefault.Text("http/protobuf"),
        scope = KnobScope.GLOBAL,
        rule = TextRule.PROTOCOL,
        restartRequired = true,
    ),
    TELEMETRY_OTLP_HEADERS(
        "telemetryOtlpHeaders",
        listOf(),
        KnobDefault.Text("{}"),
        scope = KnobScope.GLOBAL,
        rule = TextRule.HEADERS,
        restartRequired = true,
    ),
    TELEMETRY_OTLP_SIGNALS(
        "telemetryOtlpSignals",
        listOf(),
        KnobDefault.Text(""),
        scope = KnobScope.GLOBAL,
        rule = TextRule.SIGNALS,
        restartRequired = true,
    ),

    ;

    /** The input kind follows the typed default, including a number with no default value. */
    public val kind: KnobKind = typedDefault.kind

    init {
        require(rule.kind == kind) { "$key has a ${rule.kind} rule for a $kind default" }
    }

    /** Only a route may set this for itself; there is no global or inherited value. */
    public val headOnly: Boolean get() = scope == KnobScope.ROUTE_ONLY

    /** Command edits stay local, but provider trace and display defaults still apply until overridden. */
    internal val inherited: Boolean get() = this == TRACE || (!headOnly && scope.provider)
    public val pinned: Boolean get() = rule == FlagRule.PINNED_OFF
    public val minimum: Long? get() = (rule as? CountRule)?.min
    public val maximum: Long? get() = (rule as? CountRule)?.max
    public val disposition: String get() = if (restartRequired) "restart" else "live"

    /** The actual destination of a command PATCH, absent for settings it cannot change. */
    public val commandTarget: KnobTarget? get() = scope.commandTarget.takeUnless { pinned }

    /** The untyped default the config layers read. A reader that expects a kind uses [count], [text] or [flag]. */
    public val default: Any? get() = typedDefault.raw()

    /** The count this knob defaults to. A knob whose default is another kind fails here, by name. */
    public fun count(): Long = (typedDefault as? KnobDefault.Count)?.value ?: kindError("a count")

    /** The text this knob defaults to. A knob whose default is another kind fails here, by name. */
    public fun text(): String = typedDefault.raw() as? String ?: kindError("text")

    /** The flag this knob defaults to. A knob whose default is another kind fails here, by name. */
    public fun flag(): Boolean = (typedDefault as? KnobDefault.Flag)?.value ?: kindError("a flag")

    private fun kindError(kind: String): Nothing = error("$key defaults to ${typedDefault.raw()}, not $kind")
}
