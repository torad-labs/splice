package splice.core.perf.observation

import splice.core.perf.PerfKeys

/** Legacy row descriptions are part of the local and support schemas, in pipeline order. */
internal object PerfLegacyMetrics {
    private const val MS = "ms"
    private const val COUNT_UNIT = "count"
    private const val BYTES_UNIT = "bytes"
    private const val SECONDS = "seconds"
    private const val TOKENS = "tokens"
    private const val SPEED_CODE = "code"

    fun definitions(): List<PerfMetricDefinition> = buildList {
        PerfKeys.markOrder.mapTo(this, ::stage)
        addAll(admission())
        addAll(transport())
        addAll(attempts())
        addAll(limits())
        addAll(traffic())
        addAll(gaps())
        addAll(usage())
        addAll(outcomes())
        addAll(recovery())
    }

    private fun stage(id: String): PerfMetricDefinition {
        val description = when (id) {
            PerfKeys.FIRST_BYTE ->
                "Legacy first upstream byte stage completion from TurnPerf construction; not meaningful model " +
                    "content or first client byte"
            PerfKeys.TOTAL ->
                "Legacy total stage mark from TurnPerf construction to finish; excludes route pre-admission; " +
                    "not arrival_to_terminal_ms"
            else -> "Legacy $id completion mark from TurnPerf construction (legacy origin)"
        }
        return entry(id, MS, description)
    }

    private fun admission(): List<PerfMetricDefinition> = listOf(
        duration(PerfKeys.ADMIT_WAIT_MS),
        duration(
            PerfKeys.PRE_ADMISSION_MS,
            "Route entry to the legacy stage-clock origin, including dispatch, auth and model-roster waits.",
        ),
        duration(
            PerfKeys.MODEL_ROSTER_WAIT_MS,
            "The model-roster portion of PRE_ADMISSION_MS, before an inflight slot is acquired.",
        ),
        duration(
            PerfKeys.ADMIT_HELD_MS,
            "Only on a request the gate HELD because its command's limit was full: how long it sat in the " +
                "queue. A request that went straight in has no such field, whatever ADMIT_WAIT_MS reads, since " +
                "a pass through an open gate is not waiting. \"Waited in line\" counts and lists the requests " +
                "that carry it.",
        ),
        duration(PerfKeys.LEASE_WAIT_MS),
        duration(PerfKeys.PREP_MS),
        duration(
            PerfKeys.ACCOUNT_CHECKS_MS,
            "Elapsed account evidence and per-call policy admission, including any wait, not CPU time.",
        ),
        duration(PerfKeys.CREDENTIAL_HOLD_MS, "Elapsed credential hold admission, separate from per-attempt AUTH_MS."),
        duration(PerfKeys.SIZE_PREFLIGHT_MS, "Elapsed measured-input size preflight before the drive begins."),
        duration(PerfKeys.OUTBOUND_PREP_MS, "Elapsed local request rendering/compression before an upstream attempt."),
    )

    private fun transport(): List<PerfMetricDefinition> = listOf(
        duration(
            PerfKeys.ARRIVAL_TO_UPSTREAM_WRITE_MS,
            "Arrival to the final successfully flushed request byte of the latest upstream attempt.",
        ),
        duration(
            PerfKeys.UPSTREAM_WRITE_TO_FIRST_BYTE_MS,
            "Final SSE request-body flush to the first positive upstream body read.",
        ),
        duration(
            PerfKeys.ARRIVAL_TO_WS_SEND_ACCEPTED_MS,
            "Arrival to JDK send-future acceptance, not socket or TLS drain.",
        ),
        duration(
            PerfKeys.WS_SEND_ACCEPTED_TO_FIRST_FRAGMENT_MS,
            "JDK send acceptance to the first decoded text fragment, before JSON event assembly.",
        ),
        count(
            PerfKeys.WS_REFUSED_TOO_LARGE,
            "WebSocket attempts whose peer refused the request frame as too large: a 1009 close before any event.",
        ),
        count(
            PerfKeys.WS_PRE_OUTPUT_FALLBACKS,
            "WebSocket rounds re-served over HTTP/SSE before any client bytes, after the fresh-socket retry " +
                "failed too.",
        ),
        count(
            PerfKeys.WS_FRESH_SOCKET_RETRIES,
            "WebSocket rounds that failed before client bytes on a socket fault and were sent again at once on " +
                "a fresh socket.",
        ),
        count(
            PerfKeys.WS_TRANSPORT_DECLINES,
            "WebSocket rounds the socket could not take at all: its connect, its send or its first event failed.",
        ),
        count(PerfKeys.WS_PREFILL_ROUNDS),
        count(PerfKeys.WS_PREFILL_BYPASSES),
        duration(
            PerfKeys.ARRIVAL_TO_UPSTREAM_HEADERS_START_MS,
            "OkHttp responseHeadersStart receipt on the arrival clock, before Ktor's response handoff.",
        ),
        duration(
            PerfKeys.UPSTREAM_HEADERS_START_TO_KTOR_HEADERS_MS,
            "Header receipt on OkHttp's call thread to Ktor's response handler, both on the arrival clock.",
        ),
        duration(PerfKeys.AUTH_MS),
        duration(PerfKeys.BACKOFF_MS),
        duration(PerfKeys.REFRESH_MS),
        duration(PerfKeys.WRITE_MS),
        duration(PerfKeys.USAGE_MS),
    )

    private fun attempts(): List<PerfMetricDefinition> = listOf(
        count(PerfKeys.ATTEMPTS),
        count(
            PerfKeys.TRANSPORT_ATTEMPT_STARTS,
            "Transport attempts begun, including attempts abandoned before their first event.",
        ),
        count(
            PerfKeys.REFUSED_RUNTIME_PORT,
            "Port of a proven refused connect to a loopback runtime, absent for resets and remote failures.",
        ),
        count(
            PerfKeys.NO_REQUEST,
            "UsageHistory explicitly owns no final upstream request; absent token observations are not missing " +
                "bills.",
        ),
        count(
            PerfKeys.LOCAL_STEP,
            "One client-facing code-mode step synthesized without an upstream post, not a turn.",
        ),
        count(
            PerfKeys.ACTIVITY_QUERY,
            "Claude Code's activity side query, answered by the head itself with no model: a local step of its " +
                "own kind.",
        ),
        count(
            PerfKeys.COMPARE,
            "A row written by a Compare models send (POST /api/playground): it has no session and is no " +
                "project's work, so a project view must never fold it into \"no project\". It counts everywhere " +
                "else a request counts.",
        ),
        duration(
            PerfKeys.CODE_MODE_CANONICAL_MS,
            "Elapsed milliseconds inside canonical history passes, summed on the owning turn.",
        ),
        duration(
            PerfKeys.CODE_MODE_TURN_LOCK_WAIT_MS,
            "Elapsed milliseconds acquiring the code-mode conversation turn lock, including cancelled waits.",
        ),
        count(
            PerfKeys.CODE_MODE_DIVERGENCE,
            "A changed code-mode callback was sent upstream without touching the owner's queued script.",
        ),
        count(
            PerfKeys.CODE_MODE_START_REJECTED,
            "Failed executable source released a pending runtime boot or disposed its unadopted cell.",
        ),
        count(PerfKeys.RETRIES),
        count(PerfKeys.REFRESHES),
        count(
            PerfKeys.EMPTY_RETRIES,
            "Rounds re-sent once, same body, after the model answered with nothing (EmptyAnswerRetry).",
        ),
        count(
            PerfKeys.EMPTY_CONTINUES,
            "Rounds carried on from their own reasoning, with a request for the answer, after the model " +
                "answered with reasoning alone (EmptyAnswerRetry, on a vendor whose quirks ask for it).",
        ),
    )

    private fun limits(): List<PerfMetricDefinition> = listOf(
        entry(
            PerfKeys.EARLIEST_RESET_EPOCH_SECONDS,
            SECONDS,
            "The exact instant a spent window comes back, never the capped client retry deadline: the " +
                "selector's earliest exhausted-account reset when admission turned the request away, and the " +
                "plan window's own reset on every other turn that ended error:plan-limit (V4-444).",
        ),
        entry(
            PerfKeys.RESUME_AT_EPOCH_SECONDS,
            SECONDS,
            "A provider-stated retry or resume instant, including Retry-After; it need not describe a spent window.",
        ),
        count(
            PerfKeys.PROVIDER_STATUS,
            "V4-444: the HTTP status the provider's own answer carried, for a turn whose failure came back as a " +
                "response. ABSENT when no answer came back at all ; a transport failure, or a local hold that " +
                "refused the turn before it was sent ; because 0 there reads as a status the provider returned. " +
                "The outcome tag says what splice made of it; this says what the provider replied, which is the " +
                "fact the console's Requests list could not show.",
        ),
        entry(
            PerfKeys.LIMIT_WINDOW_SECONDS,
            SECONDS,
            "V4-444: how long the spent plan window is, in SECONDS, beside [EARLIEST_RESET_EPOCH_SECONDS]'s " +
                "instant when it comes back. Converted at the provider that reads it (codex writes " +
                "`limit_window_minutes`), so no vendor unit reaches this file. Absent when the provider did not " +
                "say, which is every provider but codex today.",
        ),
    )

    private fun traffic(): List<PerfMetricDefinition> = listOf(
        entry(PerfKeys.REQ_BYTES, BYTES_UNIT, "Legacy req_bytes observed bytes; no new event value is inferred"),
        entry(
            PerfKeys.UPSTREAM_REQ_BYTES,
            BYTES_UNIT,
            "Legacy upstream_req_bytes observed bytes; no new event value is inferred",
        ),
        entry(PerfKeys.SSE_BYTES_IN, BYTES_UNIT, "Legacy sse_bytes_in observed bytes; no new event value is inferred"),
        count(PerfKeys.EVENTS_IN),
        duration(
            PerfKeys.UP_GAP_MAX_MS,
            "POST-to-first-event wait and later reader-side silence, excluding synchronous downstream delivery.",
        ),
        count(PerfKeys.UP_GAPS_2S),
        duration(PerfKeys.UP_BLOCKED_MAX_MS),
        duration(
            PerfKeys.UP_BLOCKED_TOTAL_MS,
            "Total synchronous downstream delivery time, including suspension, across every observed event.",
        ),
        entry(PerfKeys.UP_GAP_END, "enum"),
        duration(
            PerfKeys.UP_CONTENT_GAP_MAX_MS,
            "Longest upstream wait for content, including ping-only stretches and terminal tails, excluding " +
                "delivery.",
        ),
        duration(PerfKeys.OUT_HOLD_MAX_MS, "Longest pacer residence and gap between successful client frame writes."),
        duration(PerfKeys.OUT_GAP_MAX_MS),
        duration(
            PerfKeys.OUT_TICK_LATE_MAX_MS,
            "Longest a pacer release tick ran past its 16 ms schedule, counted on turns whose frames that tick " +
                "released.",
        ),
        count(
            PerfKeys.ARRIVAL_BURSTS,
            "Visible deltas grouped into bursts by arrival gap before the pacer: the bursts, the largest in " +
                "deltas, and the longest silence a burst broke (the first burst of a turn follows no silence " +
                "and records none).",
        ),
    )

    private fun gaps(): List<PerfMetricDefinition> = listOf(
        count(PerfKeys.ARRIVAL_BURST_MAX_DELTAS),
        duration(PerfKeys.ARRIVAL_SILENCE_MAX_MS),
        duration(
            PerfKeys.UP_GAP_MAX_START_EPOCH_MS,
            "Epoch starts belong to the same winning intervals as their corresponding maxima.",
        ),
        duration(PerfKeys.OUT_HOLD_MAX_START_EPOCH_MS),
        duration(
            PerfKeys.UP_WIRE_GAP_MAX_MS,
            "Consecutive positive SSE read completions or WS text callback entries, not packet arrival.",
        ),
        duration(PerfKeys.UP_WIRE_GAP_MAX_START_EPOCH_MS),
        duration(
            PerfKeys.UP_READ_WAIT_MAX_MS,
            "SSE time inside a positive Source.read; WS demand-to-text callback time.",
        ),
        duration(PerfKeys.UP_READ_WAIT_MAX_START_EPOCH_MS),
        duration(
            PerfKeys.UP_READ_IDLE_MAX_MS,
            "SSE positive-read return to next call; WS text callback entry to the following demand.",
        ),
        duration(PerfKeys.UP_READ_IDLE_MAX_START_EPOCH_MS),
        count(PerfKeys.FRAMES_OUT),
        count(
            PerfKeys.CONTENT_FRAMES_OUT,
            "Frames that carried CONTENT ; everything except the structural turn-opening pair (message_start + " +
                "ping). G5's safe-reissue probe keys off THIS, not [FRAMES_OUT]: since message_start moved to " +
                "upstream-handoff (dead-air fix), frames_out goes non-zero before the client has seen a single " +
                "token, which would silently disable pre-content reissue and downgrade a torn stream from a " +
                "retryable overloaded_error to a raw api_error. Reissuing after only the opening pair is safe ; " +
                "ensureStarted() is idempotent, so nothing duplicates.",
        ),
        count(PerfKeys.FRAMES_SKIPPED),
        entry(PerfKeys.BYTES_OUT, BYTES_UNIT, "Legacy bytes_out observed bytes; no new event value is inferred"),
    )

    private fun usage(): List<PerfMetricDefinition> = listOf(
        tokens(PerfKeys.OUT_TOKENS),
        tokens(PerfKeys.IN_TOKENS),
        tokens(PerfKeys.CACHED_TOKENS),
        tokens(
            PerfKeys.CACHE_WRITE_TOKENS,
            "V4-85: prompt-cache WRITE tokens (cache_creation_input_tokens). A DISJOINT part of [IN_TOKENS], " +
                "exactly as [CACHED_TOKENS] is ; the row's `in_tokens` contains both ; so the cache-MISS bucket " +
                "is `in_tokens - cached_tokens - cache_write_tokens`. This key exists because a cache write " +
                "bills at its own premium rate: without it SessionCost could only see the write folded inside " +
                "`in_tokens` and charged it as a miss, leaving a head's declared cache_write rate as arithmetic " +
                "over a permanently-zero operand. Written on every turn (0 on dialects whose wire reports no " +
                "such bucket), the same way [CACHED_TOKENS] is.",
        ),
        tokens(
            PerfKeys.CACHE_WRITE_1H_TOKENS,
            "Oct 10, 2026 review: the share of [CACHE_WRITE_TOKENS] written at the 1-hour TTL, never an " +
                "addition to it. Both vendors that report the split price an hourly write above a five-minute " +
                "one (Anthropic 2x input against 1.25x, Moonshot K3 6 against 3), so pricing the whole bucket " +
                "at the five-minute rate undercharged every turn that held a cache for an hour. Written only " +
                "when positive, like [REASONING_TOKENS]: an absent key is a turn that wrote no hourly cache, or " +
                "a row from before the counter, and both mean the write bucket bills at the five-minute rate. " +
                "NOT a billing key: a row's completeness still turns on the four buckets alone.",
        ),
        count(
            PerfKeys.ABSORBED_ROUNDS,
            "The rounds a turn billed before its final one ([splice.core.turn.AbsorbedRounds]). [IN_TOKENS] is " +
                "the final round's input, the context; each absorbed round was a request of its own, billed and " +
                "metered, so its buckets ride beside it. Written only when the turn absorbed a round, so an " +
                "absent key reads as none, which is what every row written before them means.",
        ),
        tokens(PerfKeys.ABSORBED_IN_TOKENS),
        tokens(PerfKeys.ABSORBED_CACHED_TOKENS),
        tokens(PerfKeys.ABSORBED_CACHE_WRITE_TOKENS),
        tokens(
            PerfKeys.ABSORBED_CACHE_WRITE_1H_TOKENS,
            "The absorbed rounds' share of [ABSORBED_CACHE_WRITE_TOKENS] at the 1-hour TTL, read like " +
                "[CACHE_WRITE_1H_TOKENS] and written only when positive.",
        ),
        tokens(
            PerfKeys.ABSORBED_OUT_TOKENS,
            "The part of [OUT_TOKENS] the absorbed rounds produced; [OUT_TOKENS] stays the turn's whole output.",
        ),
        tokens(
            PerfKeys.REASONING_TOKENS,
            "The reasoning part of [OUT_TOKENS] ([splice.core.turn.Usage.reasoningTokens]): a Responses model " +
                "reports it inside its output-token details, so it is already counted in [OUT_TOKENS] and " +
                "pricing must never add it again. Written only when the turn reported some, so an absent key is " +
                "a row from a dialect that reports none, or from before this counter, and reads as null rather " +
                "than zero.",
        ),
    )

    private fun outcomes(): List<PerfMetricDefinition> = listOf(
        count(
            PerfKeys.CUT_SOURCE_ROUNDS,
            "Source rounds this turn cut while they still streamed ([splice.core.turn.Usage.cutRounds]): " +
                "steering a parked code-mode script ends its round before the backend's terminal, so the tokens " +
                "that round used are billed upstream and never reported here. Written only when the turn cut " +
                "one, so an absent key reads as none.",
        ),
        count(
            PerfKeys.SPLICE_TOOL_CALLS,
            "The calls of tools splice answers that a turn's model made and splice worked (docs/specs/harness.md, " +
                "decision 15): the ones answered while the turn was held, and the ones started beside a client's " +
                "own calls. Written only on a turn that had one, so an absent key reads as none.",
        ),
        duration(
            PerfKeys.SPLICE_TOOL_MS,
            "How long a turn was held while the calls [SPLICE_TOOL_CALLS] counts were worked, in milliseconds: each " +
                "round's calls run at once, so a round counts the time its slowest call took. A call worked beside " +
                "a client's own adds none: the turn is not held for one. Written with [SPLICE_TOOL_CALLS].",
        ),
        count(
            PerfKeys.SOURCE_ATTEMPTS,
            "The upstream tries made by the turn that posted a code-mode script's source, on the row of a later " +
                "client step that source's reset ended. That step made no try of its own, so its [ATTEMPTS] " +
                "stays 0 and this says the stream it waited on reset after this many. Written only on such a " +
                "step, so an absent key reads as none.",
        ),
        count(
            PerfKeys.FAILURE_PERMANENT,
            "The classified failure's retry decision: 1 is permanent, 0 retryable; absent when no decision was " +
                "observed.",
        ),
        entry(
            PerfKeys.SPEED_ASKED,
            SPEED_CODE,
            "gpt-speed: the speed the turn's request asked for, as its Speed code (0 standard, 1 fast, 2 " +
                "ultrafast). Written only beside [SPEED].",
        ),
        entry(
            PerfKeys.SPEED,
            SPEED_CODE,
            "gpt-speed: the speed the backend says it served the turn at, from the response's service_tier, as " +
                "its Speed code; the row is priced at that speed's card. Written only on a turn whose answer " +
                "named a tier, so an absent key says nothing about speed.",
        ),
        count(PerfKeys.INFLIGHT, "Concurrent turns in flight on this head at admission ; the live-concurrency gauge."),
        count(
            PerfKeys.ASYNC_IO_DROPS,
            "IO-005: AsyncFileIo.droppedCount() at admission ; the cumulative process-wide count of " +
                "state/telemetry writes dropped at queue capacity, riding every turn's perf row the same way " +
                "[INFLIGHT] rides a live gauge. A one-time stderr warning at the first drop otherwise leaves " +
                "every later drop silent; this makes the running total watchable via /mgmt/logs + the perf " +
                "aggregation without polling a new endpoint.",
        ),
        count(PerfKeys.TOOLS_EAGER),
        count(PerfKeys.TOOLS_DEFERRED),
        count(PerfKeys.SEARCH_ROUNDS),
    )

    private fun recovery(): List<PerfMetricDefinition> = listOf(
        count(
            PerfKeys.POST_SEND_RETRIES,
            "UP-004: retries of a SocketException/SocketTimeoutException that fired AFTER the request body was " +
                "(possibly) fully written ; the upstream may already be processing/billing the prior attempt. " +
                "Diagnostics were label-only (\"transport-possible-duplicate\" in the retry log); this makes the " +
                "double-issue rate countable in the perf row, not only greppable.",
        ),
        count(
            PerfKeys.REANCHORS,
            "V4-116: mid-stream re-anchors this turn SPENT ; the proxy resumed the turn from its own salvage " +
                "after a stall or a tear. A COUNT_UNIT, not a flag, because the question the next incident asks is " +
                "\"how many times did splice try before giving up\", and the ending message reports the same " +
                "number. Zero/absent on a turn that never re-anchored, which is the expected-delta instrument: " +
                "a deploy where this stays 0 on a head that stalls is a false landing.",
        ),
        count(
            PerfKeys.REANCHORS_FROM_SCRATCH,
            "V4-444: how many of those [REANCHORS] re-POSTed the request VERBATIM, because nothing the client " +
                "could see had been salvaged (thinking only, or a tear before the first text delta). The two " +
                "are different things to the person reading the row and splice has always known which it did -- " +
                "the runner compares the continuation against the body it just posted, one line before the " +
                "counter moves -- but only the journal said so, so a surface reading the row could not tell an " +
                "answer RESUMED from a round STARTED OVER. Absent on a turn whose every continuation carried a " +
                "partial, which is the common case.",
        ),
        duration(
            PerfKeys.STALL_MS,
            "V4-116: the upstream SILENCE that triggered each re-anchor, summed in ms ; the watchdog's own " +
                "`idleMs` at the moment it fired, so the row answers \"silent how long\" without archaeology " +
                "through the journal. Paired with [REANCHORS] on purpose: neither number is interpretable alone " +
                "(one POST after 9 minutes of silence and five POSTs after 20 seconds each are opposite " +
                "diagnoses), and a stall judged by the mid-output stall tier reports a value at that tier, not " +
                "the 300s streamIdle an operator would otherwise assume. A SUM like every other duration " +
                "counter here ([BACKOFF_MS], [REFRESH_MS]); a turn with two stalls reports both.",
        ),
    )

    private fun duration(id: String, description: String = observed(id, MS)): PerfMetricDefinition =
        entry(id, MS, description)

    private fun count(id: String, description: String = observed(id, COUNT_UNIT)): PerfMetricDefinition =
        entry(id, COUNT_UNIT, description)

    private fun tokens(id: String, description: String = observed(id, TOKENS)): PerfMetricDefinition =
        entry(id, TOKENS, description)

    private fun observed(id: String, unit: String): String {
        val quantity = if (unit == MS) "summed elapsed milliseconds" else "observed value"
        return "Legacy $id $quantity; no new event value is inferred"
    }

    private fun entry(
        id: String,
        unit: String,
        description: String = observed(id, unit),
    ): PerfMetricDefinition = PerfMetricDefinition(
        id,
        description,
        PerfMetricType.LEGACY,
        unit,
        "legacy row clock or count",
        "legacy row boundary",
        "legacy completed rows; absence is never synthesized",
        projections = setOf(PerfProjection.LOCAL, PerfProjection.SUPPORT),
    )
}
