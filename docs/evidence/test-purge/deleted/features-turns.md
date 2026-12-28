# Deleted tests: features-turns (238)

### features/turns/src/test/kotlin/splice/head/ClientIdentityHeadersTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| other heads keep their provider-authored identity | **duplicate**: Provider-declared User-Agent is asserted at dialect level; sibling head tests already reject forwarded client identity. | PassthroughProviderTest > kimi's header set is reproduced from declared data alone |

### features/turns/src/test/kotlin/splice/head/ClientWindowBetaTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a request carrying the 1M-context beta is counted against the client's 1M window | **duplicate**: Asserts the same 1M-beta result (10 x 2 = 20) that the covered test asserts on its first line; no branch or user-visible value is unique to it. | ClientWindowBetaTest > a status-line post cannot discount a turn that names no window |
| a request without it is counted against the launch env's window, raw on the pinned row | **duplicate**: Its only assertion, a raw 10 for a turn with no beta and no window, is repeated verbatim by the covered test's second assertion. | ClientWindowBetaTest > a status-line post cannot discount a turn that names no window |
| a larger status-line window can still raise a turn's reported input | **duplicate**: A larger status-line window raising reported input is asserted with exact counts elsewhere. | ProviderRuntimeTest > the larger of the lane window and the last statusline window sizes the reply |

### features/turns/src/test/kotlin/splice/head/ErrorOutcomeLogTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a named spent plan window logs the recorded plan-limit outcome | **duplicate**: Checks the error:plan-limit outcome from a real turn, which the covered test asserts on every ending it reads back from the trace. | PlanLimitTurnEndingTest > every turn that meets a spent plan window ends plan-limit and names the reset |
| a burst 429 logs the recorded rate-limited outcome | **duplicate**: Checks the error:rate-limited outcome, which the covered test asserts on every turn through the same real head and trace path. | PlanLimitTurnEndingTest > a burst 429 that names no reset ends rate-limited on every turn |

### features/turns/src/test/kotlin/splice/head/HeadEconomicsSeamTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a turn whose snapshot has no cache-write counter folds as zero, and still counts | **duplicate**: The 429 turn has no cache-write counter and must still be counted in the rollup. | HeadEconomicsSeamTest > an upstream 429 is counted as a rate-limited turn in the rollup |

### features/turns/src/test/kotlin/splice/head/HeadEngineDispatchTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a synchronous sibling request build cannot stall a steady stream | **duplicate**: Blocking request builds off Netty, with another session still starting, is asserted harder with 65 blocked preparations. | HeadEngineDispatchTest > sixty five blocked preparations leave shared IO and another session free |

### features/turns/src/test/kotlin/splice/head/HeadEventsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a served turn is announced with its session and ends with its own perf row's key and outcome | **duplicate**: Its start-then-end event sequence for one served turn is a strict subset of the call list the covered test asserts for its first turn. | HeadEventsTest > edges, a local label and a near-miss label query are reported from the request that carries them |

### features/turns/src/test/kotlin/splice/head/HeadFileWriteCleanupTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| cleanup of a folder returns while the lane holds writes that belong to no file of that folder | **duplicate**: It tests a testFixtures temp-dir helper, not product code; the product pendingUnder scoping it relies on is asserted directly. | AsyncFileIoTest > pending writes under a root are its files and its owned tasks, delayed ones included, and no other |

### features/turns/src/test/kotlin/splice/head/HeadServerClientAuthTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a client-auth head serves a caller that presents no mgmt key | **duplicate**: The forwarding test serves a caller without the mgmt key and also checks the wire. | HeadServerClientAuthTest > a client-auth head forwards the caller's credential and wire knobs upstream, once |
| a gateway head runs a turn on the turn key and, for sessions launched before the split, the mgmt key | **duplicate**: Mgmt-key turns are asserted by the non-client forwarding test; turn-key turns by ClientIdentityHeadersTest's other-heads test. | HeadServerClientAuthTest > a non-client head forwards NO inbound header and uses its own credential |
| a client-auth head refuses the turn key too - neither splice key is an upstream credential | **duplicate**: The turn key is refused in Authorization and x-api-key, with nothing reaching upstream. | ClientIdentityHeadersTest > both local keys in every existing credential carrier remain refused with identity present |
| a client-auth head refuses the caller's own splice management key instead of forwarding it | **duplicate**: Management key refusal with the own-key line and no upstream request is asserted across carriers. | ClientIdentityHeadersTest > both local keys in every existing credential carrier remain refused with identity present |
| the refusal covers the x-api-key spelling of the same key | **duplicate**: x-api-key carrying the management key is refused and never sent in the identity carrier sweep. | ClientIdentityHeadersTest > both local keys in every existing credential carrier remain refused with identity present |
| a schemeless Authorization spelling of the key is refused, not forwarded verbatim | **duplicate**: A bare key as a whole header value is refused in the anthropic-version carrier through the same tokenizer. | ClientIdentityHeadersTest > both local keys in every existing credential carrier remain refused with identity present |
| an auth-param spelling of the key is refused - Digest response equals key | **duplicate**: The comma-delimited list also needs the '=' split to find the key. | HeadServerClientAuthTest > a comma-delimited auth-param list carrying the key is refused |
| a quoted auth-param spelling of the key is refused | **duplicate**: The sweep sends Digest response="key", the same quoted spelling, and expects refusal. | ClientIdentityHeadersTest > both local keys in every existing credential carrier remain refused with identity present |
| a whitespace-only Authorization line ahead of the key cannot smuggle it upstream | **duplicate**: Checked and forwarded values share one function; whitespace-only first lines are refused anyway as no credential. | HeadServerClientAuthTest > a blank Authorization line ahead of the key cannot smuggle it upstream |
| a blank x-api-key line ahead of the key cannot smuggle it upstream | **duplicate**: x-api-key goes through the same first-non-blank function the Authorization case pins. | HeadServerClientAuthTest > a blank Authorization line ahead of the key cannot smuggle it upstream |

### features/turns/src/test/kotlin/splice/head/HeadServerCollectDisconnectTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a stream-true turn abandoned mid-hold gets its gate slot back promptly | **duplicate**: Mid-stream hang-up freeing the slot is asserted by the sibling; client_abort sealing is covered in TurnEndingAccountingTest. | HeadServerCollectDisconnectTest > a client hang-up mid-stream asks upstream once and stops |
| a stream-false turn abandoned mid-collect runs on detached on its slot until the upstream ends | **duplicate**: Asserts a session-bearing collect keeps its slot while detached; the compaction replay test checks the same slot-travels-with-drive behaviour on a collect. | HeadServerCompactionReplayTest > a compaction whose client hangs up finishes detached and its answer is replayed to the retry |

### features/turns/src/test/kotlin/splice/head/HeadServerCompactCapTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a normal turn silent after the handshake is held past the first-output cap and dies only on the total cap | **duplicate**: Asserts the first-output tier never reaps a silent turn; the compact sibling asserts that same absence plus the total-cap ending. | HeadServerCompactCapTest > a compact turn silent after the handshake survives the first-output cap and dies only on the total cap |

### features/turns/src/test/kotlin/splice/head/HeadServerDetachedStopOrderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| stopDetached ends the compactions but leaves the scope alive for a restart | **duplicate**: Asserts a test-created scope stays active after stopDetached; a cancelling mutation is already caught by the restart compaction test, which needs that scope. | HeadServerCompactionReplayTest > a compaction after a head stop and start is still driven whole and its slot comes back |

### features/turns/src/test/kotlin/splice/head/HeadServerIntegrationTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| oversized request is rejected before parsing or upstream work | **duplicate**: Declared-length 413 with the same size sentence, before any body handling, is asserted on the ingress guard. | HeapIngressTest > the line-179 cap-change case asserting 413 and "This request is 64 bytes, more than the 8 bytes splice accepts." |
| models are discovery-wrapped and include the pinned model | **duplicate**: Exact discovery-wrapped ids, including the pinned model, are asserted on the same route. | HeadModelsTest > standalone head models list carries both Anthropic and OpenAI shapes with published metadata |
| basic turn streams a clean Anthropic SSE sequence | **duplicate**: message_start, ping and block ordering is asserted on the emitter; completed head turns are asserted elsewhere. | SseEmitterTest > start is lazy - first block emits message_start then ping then block |
| multipart reasoning stays native and is never mirrored into transcript text | **duplicate**: Mirroring is operator-locked off by require(), and the default lock is asserted directly. | TurnPipelineTest > the default pipeline keeps the reasoning mirror locked off |
| truncated stream emits an honest overloaded error | **duplicate**: A truncated stream ending as overloaded, never clean, is asserted on the same scenario. | ScenarioIntegrationTest > truncated - overloaded failure, never a clean end |
| zero-event empty body still falls back to the honest overloaded error | **duplicate**: Sends an empty body down the same no-events branch and asserts the same overloaded_error words the HTML-page sibling already checks. | HeadServerIntegrationTest > a zero-event page that is no JSON error is a broken path the client sends again |
| a 503 capacity signal is retried by the head and surfaces as overloaded_error when it persists | **duplicate**: The 529 twin asserts retry, overloaded_error and no api_error; 503 retry is asserted by the clearing case. Also costs 29 s. | HeadServerEndingsTest > a host 529 is retried by the head and reaches the client as overloaded_error, never api_error |
| count_tokens returns a local estimate without an upstream turn | **duplicate**: Asserts count_tokens answers locally with no upstream request, which the client-auth sibling asserts too, on the same route. | HeadServerClientAuthTest > a client-auth head counts tokens for a caller with no credential, locally |
| claude model ids are rejected with a 400-shaped error | **duplicate**: An unserved Claude id gets the same 400 invalid_request_error and "does not serve" line. | TurnPreparationTest > an absent declared tier receives a named invalid request without building a turn |
| malformed request body is pre-stream rejected with a 400-shaped error | **duplicate**: The real head's 400 with the same could-not-parse line is asserted on both routes. | HeadSerializationTest > both admission routes refuse deeply nested JSON without calling upstream |

### features/turns/src/test/kotlin/splice/head/HeadServerLivenessProbeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| API-key probes never become work | **duplicate**: Is the API-key arm of the same parameterised probe check; measured redundant and the forward-only arm fails for the same mistake. | HeadServerLivenessProbeTest > forward-only probes never become work |

### features/turns/src/test/kotlin/splice/head/HeadServerPreflightTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a healthy turn opens before the bounded silent hold | **duplicate**: It only checks a plain healthy turn returns 200 with message_stop and one upstream request; the hold-bound test above covers the same opener path, and any broken healthy turn fails many other tests. | HeadServerReviewTest > visible progress opens a silent ordinary and compact stream before the hold bound |

### features/turns/src/test/kotlin/splice/head/HeadServerProjectPromptTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a session inside a project root sends the project layer upstream beside the head's | **duplicate**: It checks only that the project layer text appears in the upstream body for a session in a project root, which the Anthropic layer-order test already asserts through the same session path; MEASURED-REDUNDANT. | HeadServerProjectPromptAnthropicTest > appended layers follow the client's blocks in head, project, project-head order and add no breakpoint |
| a session with no resolvable directory sends the head layer only | **duplicate**: Unresolved cwd yielding only the head layer is asserted with the exact prompt source and counter. | TurnPreparationSystemPromptTest > a session with no resolvable cwd gets the head layer only and the perf row says so |

### features/turns/src/test/kotlin/splice/head/HeadServerReviewTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| first model frame opens SSE before the precommit deadline | **duplicate**: The mock finishes right after release, so a late opener would still pass; lazy opening on first content is asserted on the emitter. | SseEmitterTest > start is lazy - first block emits message_start then ping then block |

### features/turns/src/test/kotlin/splice/head/PacedBurstTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| due and emergency drains record the exact longest residence of their held frames | **duplicate**: MEASURED-REDUNDANT; it asserts the same 41 ms and 73 ms out_hold_max values on the same pacer as the epoch test, minus the epoch. | PacedBurstTest.kt > PacedBurstTest > the longest hold keeps its epoch start through normal and emergency release |

### features/turns/src/test/kotlin/splice/head/ProviderRuntimeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a turn served with no head runs on the gateway's body and answers | **duplicate**: MEASURED-REDUNDANT; the headless 200-and-answer path it checks is also asserted by the parsed-versus-bytes test, which runs the same headless chat turn. | ProviderRuntimeTest.kt > a turn the gateway parsed reaches the provider exactly as the same turn handed as bytes |
| the door the gateway names is the door the turn's row says | **duplicate**: MEASURED-REDUNDANT; it only awaits a perf row naming door claude, which the served-turn test awaits in the same way with stronger assertions. | ProviderRuntimeTest.kt > a caller's served-turn id on a gateway turn names no ledger row |

### features/turns/src/test/kotlin/splice/head/QuotaFullReadingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a current week at 100 percent reads full until its reset, with no turn ever refused | **duplicate**: MEASURED-REDUNDANT; its week-at-100-percent assertion for fullWeek() is repeated in the both-full case of the five-hour test, with no new input. | QuotaFullReadingTest.kt > a full five-hour window alone is named, and both full name the later reset |
| a full reading is not a refusal | **duplicate**: Its only assertion, providerResetForMs equals 0 on a full reading, is repeated verbatim in the first-turn test at line 102. | QuotaFullFirstTurnTest.kt > a head whose reading is full still sends its first turn upstream |
| an owner-blocked account does not keep an otherwise full pool from reading full | **duplicate**: MEASURED-REDUNDANT; an unusable account excluded from a full pool is the same behaviour as the signed-out case, and the signed-out test asserts the same fullWeek result. | QuotaFullReadingTest.kt > a signed-out account does not keep an otherwise full pool from reading full |

### features/turns/src/test/kotlin/splice/head/RequestBodyReaderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| unknown length decoding preserves UTF8 characters split across read boundaries | **duplicate**: MEASURED-REDUNDANT; the boundary-split UTF-8 test runs the unknown-length path that the every-boundary test also covers, with more cases. | RequestBodyReaderTest.kt > UTF8 replacement and surrogate pairs match the whole body decoder at every boundary |
| the read timeout cancels an unfinished channel read | **duplicate**: MEASURED-REDUNDANT; its TimeoutCancellationException on a 1 ms ceiling is the first half of the widened-ceiling test, which asserts the same failure. | RequestBodyReaderTest.kt > a ceiling widened while the daemon runs bounds the next read, on the reader already built |

### features/turns/src/test/kotlin/splice/head/RetryReasonDeliveryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an unretryable rejection has no recovery line and keeps its 400, whose line says the prompt is too long | **duplicate**: Same overflow_http 400 with no recovery line and no thinking_delta as the kept re-sent-overflow test, which asserts the same line and absence. | RetryReasonDeliveryTest.kt > a request re-sent before it overflows still answers 400 with the overflow's line |
| a first message that overflows keeps its 400 and leaves out the words a client compacts on | **duplicate**: First-message overflow omitting the compaction phrase, saying first message, with the same error type, is asserted elsewhere. | HeadServerEndingsTest > a prompt too long tells Claude Code to compact, except on the conversation's first message |

### features/turns/src/test/kotlin/splice/head/ScenarioIntegrationTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| basic - minimal text turn | **duplicate**: Its only assertion is the text body of a basic stream that the multipart scenario already checks through the same reader and driveTurn path. | ScenarioIntegrationTest.kt > multipart - one thinking block, paragraph join, then text |

### features/turns/src/test/kotlin/splice/head/admission/AdmissionGateTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| release preserves cancellation after returning the permit and suppressing later failure | **duplicate**: Measured redundant; it checks the same release ordering and later-failure suppression as the kept heap-release test, differing only in the cancellation type thrown. | AdmissionGateTest.kt > a failed heap release still returns the candidate permit and preserves its throwable |

### features/turns/src/test/kotlin/splice/head/admission/AnotherTurnsRateLimitTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a turn after another turn gave up on a rate limit is sent to the provider and gets its answer | **duplicate**: Sibling proves the next turn reaches the provider after a give-up. No realistic change holds only successful answers. | AnotherTurnsRateLimitTest > a turn on a login the provider still limits is sent and gets the provider's own refusal |

### features/turns/src/test/kotlin/splice/head/admission/ForwardedRateLimitTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| account row wait includes a third append after the initial read | **tests-its-own-stand-in**: It exercises the file's private awaitAccounts polling helper, a test stand-in, not any product code, and it is measured redundant. |  |
| account row wait fails within its bound when the third turn produces no row | **tests-its-own-stand-in**: It only checks that the private awaitAccounts test helper times out, so it tests test scaffolding rather than a user-visible or product behaviour; measured redundant. |  |

### features/turns/src/test/kotlin/splice/head/admission/HeapIngressTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a refused connection closes when the client half-closes, not at the grace deadline | **duplicate**: It sends a refused chunked body, half-closes, and expects the connection to close on the client's FIN; CloseOrderTest asserts the same staged close sequence with the same grace constant. | HeapIngressCloseOrderTest.kt > a route refusal stages close when its reply finishes before request cleanup |

### features/turns/src/test/kotlin/splice/head/admission/PoolFailoverTurnTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the same buffered request moves to the next free login without a rate limit answer | **duplicate**: It asserts only an OK status and the one-then-two login order for a buffered request, both of which the buffered acceptance test asserts before its extra checks. | PoolFailoverTurnTest.kt > a client head records acceptance when a pooled login serves its buffered request |
| a forwarded single login records its stable label and never retries its native refusal | **duplicate**: Same claude-code label asserted there; 'every refused turn asks the provider itself' counts one send per refused turn. | ForwardedRateLimitTest > account rows name the effective caller login without guessing an unknown identity |
| a client head records acceptance when a pooled login serves its streamed request | **duplicate**: Same helper and assertions; the client's stream flag does not change how acceptance is recorded. | PoolFailoverTurnTest > a client head records acceptance when a pooled login serves its buffered request |
| a node's word on a head with no login of its own is answered here, never sent upstream | **duplicate**: Asserts 400, invalid_request_error, x-should-retry false and nothing sent upstream. | NewLeavesTodayTest > the LAN share's node-word refusal stops the turn with no login status |
| the node's word alone, without the relay's proof, gets no turn on a held login | **duplicate**: 120 seeded cases include SHARE_NODE_TOKEN without proof, expecting 401 and no vendor request. | PoolFailoverTurnTest > a caller that proves nothing gets no turn on a held login, whatever it presents |
| a head holding no login of its own still forwards any caller's own login | **duplicate**: Unproven callers on a head with no pool get 200 there, forwarding their own login. | ForwardedRateLimitTest > account rows name the effective caller login without guessing an unknown identity |

### features/turns/src/test/kotlin/splice/head/admission/RateLimitRefusalClientContractTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the rejected header set never sets the overage-disabled reason | **duplicate**: It asserts the rejected header key set is exactly status and reset, so any added overage header fails it. | QuotaTrackerTest > a snapshot the last run persisted hours ago rides no client response |

### features/turns/src/test/kotlin/splice/head/admission/RequestMaterializationGateTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a small heap admits a tiny preflight body | **duplicate**: Admits one 1 KiB lease on a 256 MiB heap, a case the half-reserve test already admits through the same gate with 2 MiB bodies. | RequestMaterializationGateTest > a small heap reserves half for resident memory |
| a full-budget body waits for an empty gate and then runs alone | **duplicate**: Its full-budget wait and run-alone behaviour is already exercised by the sixteen-full-bodies test, which asserts the same bounded admission and queued entry. | RequestMaterializationGateTest > sixteen full bodies stay bounded by spare heap not request count |
| mixed bodies consume their own weight and fast failure never enters | **duplicate**: Mixed-weight fast failure against a busy gate repeats the oversized fast-fail assertions in the odd-weights test on the same gate. | RequestMaterializationGateTest > odd byte weights round upward and oversized fast-fail leases never wait |
| second lease waits until the first releases enough bytes | **duplicate**: The second lease waiting for the first to release bytes is the same queued-entry behaviour the sixteen-full-bodies test asserts by count. | RequestMaterializationGateTest > sixteen full bodies stay bounded by spare heap not request count |
| cancellation inside a lease refunds its complete weight | **duplicate**: Cancellation and failure release through the same finally block. | RequestMaterializationGateTest > failed materialization refunds its complete weight |

### features/turns/src/test/kotlin/splice/head/admission/TurnQuotaTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the primary answers when no pool is wired | **duplicate**: With no pool the resolver falls through to the primary, the same primary result the no-tracker-on-selected-account test returns through its fallback branch. | TurnQuotaTest > the primary answers when the selected account has no tracker |

### features/turns/src/test/kotlin/splice/head/compact/CompactPayloadsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an explicit opt-out reports its source without an instruction text field | **duplicate**: An empty instructions field is dropped by the same row-shaping code the first payload test exercises with non-empty instruction text. | CompactPayloadsTest > compact poll reports the source without exposing historical instruction text |

### features/turns/src/test/kotlin/splice/head/compact/CompactTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| marker canary - the verbatim v2 1 207 sentence is pinned | **restates-source**: Asserts compactMarkers.first() equals the same sentence the test copies, and size 5; it reads no external capture, so it only fails when the source literal is edited on purpose. |  |

### features/turns/src/test/kotlin/splice/head/compact/CompactionReplayTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an owner evicted from both caches while it is delivering still spends its file | **duplicate**: The same owner-evicted-while-delivering file-spend path is asserted by the file-backed test, which also checks the on-disk file. | FileCompactionRecordingsTest > an owner evicted from both caches spends its file, and a stale generation never spends a newer one |

### features/turns/src/test/kotlin/splice/head/compact/CompactionTailTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| unknown session has no project tier, so its model rule applies and any other model gets global | **duplicate**: A session with no project falls through to the global rule for an unknown model, which the confirmed-compaction test already asserts with its other-model case. | CompactionTailTest > confirmed compaction resolves the current project and wire model on every request |

### features/turns/src/test/kotlin/splice/head/compact/HeldCollectAnswersTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a collected answer completed after its client left is held for the identical retry | **duplicate**: Completed-after-client-left answer retrieval is asserted by the newer-hold test's getCompleted after finish with keep true. | HeldCollectAnswersTest > a newer hold under the same key supersedes an older one like a recording does |
| with no compaction under the key a retry finds nothing to follow | **duplicate**: An empty ledger returning null is checked by the ended-without-keeping test, which also asserts find returns null after a settled hold. | HeldCollectAnswersTest > an answer that ended without keeping leaves nothing for the retry |
| a retry while the compaction still drives follows it to its answer | **duplicate**: Retry following an in-flight hold to its completed answer is asserted by the newer-hold test's find-while-active and completion checks. | HeldCollectAnswersTest > a newer hold under the same key supersedes an older one like a recording does |

### features/turns/src/test/kotlin/splice/head/hold/OverloadRetryAfterTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| single-login handed-over weekly limit emits representative-claim seven_day with true unified-reset | **duplicate**: Same firm weekly Limited path; ClientWire only reads Lift.At's firm flag and HandOverHeaders never reads the lift source, so both tests fail together. | OverloadRetryAfterTest > firm body reset on weekly limit emits representative-claim seven_day |
| pooled recheck handoff omits representative-claim while keeping 30s recheck and true window reset | **duplicate**: Asserts 30s retry-after, reset now+30, no claim and the true 7d reset through a real head. | HoldsThroughHeadsTest > a pooled mixed-window limit handoff names the first login's window truthfully and omits representative-claim |
| overload without Retry-After emits no Retry-After header | **duplicate**: Asserts no retry-after when the provider stated none, through the same pushbackHeaders null return. | ForwardedRateLimitTest > a headerless throttle stays retryable without holding another login |
| overload with retry-after-ms rounds up to whole seconds | **duplicate**: The ms-to-seconds ceiling runs through WholeSeconds in secondsUntil, which the fractional-header test already pins through the same HandOverHeaders path. | OverloadRetryAfterTest > overload with fractional Retry-After passes whole seconds rounded up |

### features/turns/src/test/kotlin/splice/head/perf/HistoryRoutesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a second cut is counted from what the first one left | **duplicate**: Both read the same rewritten perf file after a save; the yes-test already asserts the remaining held count of 2 after the first cut. | HistoryRoutesTest > a yes saves the window and deletes exactly the turns that were counted |
| the save trims every other store at the same moment it cut the records at | **duplicate**: A wrong moment breaks that rollup comparison; a dropped call breaks 'a store that could not be trimmed is named'. | HistoryCutGrainTest > a save cuts the hourly totals and the records they are graded against by one rule |

### features/turns/src/test/kotlin/splice/head/perf/PerfStatsArchiveTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a rotated generation is archived and timestamped before JsonlSink would discard it | **duplicate**: The sweep test needs exactly one archived generation after two rotations via Files.list().single(), so a missing or misnamed archive already fails it. | PerfStatsArchiveTest > the sweep evicts an archived generation past the window and keeps the rest |

### features/turns/src/test/kotlin/splice/head/perf/PerfStatsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| every row keeps absent upstream write measurements null beside its retry count | **duplicate**: The websocket test asserts JsonNull on the same four upstream keys and retries 0 in the same serialized row, so this one adds no failing case. | PerfStatsTest > a websocket row reports acceptance and fragments with socket write times null |
| a retried row persists only the latest attempt with its retry count | **duplicate**: Latest-attempt logic lives in TurnPerf; row writing of these keys is covered by the header receipt row test. | TurnPerfTest > upstream milestones retain measured zero and never reuse an earlier attempt |
| record then tailNumeric roundtrips numeric fields | **duplicate**: Its string-excluded-from-numeric check is the same assertion the session test makes; its OUT_TOKENS value is already asserted by the tailN bounds test. | PerfStatsTest > a row names the client session when the turn carried one |
| a switched turn records its account and cold cache | **duplicate**: Asserts account and cache_cold values from real rows. | SwitchTurnPerfRowTest > the first turn after a switch writes a cache-cold perf row on the new account and the next one does not |
| a NUL hole between two valid rows yields the two rows and reports one skipped | **duplicate**: Same NUL-hole path with valid rows between holes and a skipped count; the many-rows test also checks survivors and the once-only log latch. | PerfStatsTest > many torn rows are counted in full and logged only once |
| missing file reads empty | **duplicate**: It asserts an absent file reads empty and logs nothing. | GatewayStateAbsenceTest > an inaccessible perf log logs once and renders empty |

### features/turns/src/test/kotlin/splice/head/perf/ProviderFailureRowTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a provider sentence that quotes the request back still reaches the row | **duplicate**: Unescaping comes from the JSON parser; lifting the provider's sentence into the row is what that test asserts. | ProviderFailureRowTest > a failed request records the status the provider answered and the provider's own words |

### features/turns/src/test/kotlin/splice/head/perf/SessionTotalsUsageCoverageTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a local refusal does not poison a session's exact zero spend | **duplicate**: Its unreported and unpriced zeros and exact zero spend for a refusal are asserted again by the refusal-only test and the no-request ending test. | SessionTotalsUsageCoverageTest.kt > a refusal-only session persists exact zero without a rate card |

### features/turns/src/test/kotlin/splice/head/pipeline/ClassifierRefusalDeliveryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an unrecognized category reaches the person like a known one | **duplicate**: Asserts future_category is quoted; the delivery test covers category with explanation. | ClassifierRefusalDeliveryTest > a category or an explanation given alone is quoted alone |

### features/turns/src/test/kotlin/splice/head/pipeline/TurnPipelineTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an error splice emits says its voice's line for the cause and none of the payload | **duplicate**: For every leaf, buffered and streamed, the client reads exactly the voice's line and no evidence. | OutcomeSentenceTest > every failure's turn record says the line its client read |
| deterministic and transient failures are errors without assistant text | **duplicate**: Its transient API_ERROR and permanent-flag checks run the same finishStream path with the same evidence as the type-and-permanence test, which already pins both. | TurnPipelineTest.kt > the pipeline hands the emitter the failure's own type and permanence |
| an emitted thinking block covers the turn with the operator mirror off | **duplicate**: It only swaps the display mode from thinking to text; the emitted-thinking path still ends terminal with no texts, which the sibling test asserts. | TurnPipelineTest.kt > a native thinking block covers the turn even though the text mirror will not fire |
| the harvest-fallback shape is still an honest error - buffer full, wire empty | **duplicate**: It makes the same run call with showReasoning thinking instead of hide, and both assert an OVERLOADED error for the same band input. | TurnPipelineTest.kt > the band is an honest error when reasoning is not displayed as text |
| a message the model closed empty ends clean and is tagged, never empty_model | **duplicate**: PassthroughStreamTranslator sets messageClosed, so the Anthropic test drives the same shared closed-empty branch through the real translator and also checks tag and terminal. | TurnPipelineTest.kt > an Anthropic message the model ended empty on end_turn ends clean, never empty_model |
| below the mirror floor is an honest error with the lock enforced | **duplicate**: With the mirror locked, below-floor and in-band reasoning both end as the same honest error, so the floor boundary no longer changes any user-visible outcome. | TurnPipelineTest.kt > the band is an honest error when reasoning is not displayed as text |
| the former mirror band stays an empty_compact error | **duplicate**: With the lock enforced, band reasoning on a compact turn produces the same empty_compact error and no wire text as the empty case, so this adds no new behaviour. | TurnPipelineTest.kt > an empty compact turn is an empty_compact error, never an empty success |
| a permanent failure reaches the emitter marked as such | **duplicate**: Permanence is passed through the same finishStream line, and the sibling test already asserts a permanent Limited failure keeps permanent true. | TurnPipelineTest.kt > the pipeline hands the emitter the failure's own type and permanence |

### features/turns/src/test/kotlin/splice/head/round/ReanchorRunnerTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| budget exhaustion surfaces the honest error after the appended blocks | **duplicate**: Same ReanchorRunner budget-exhaustion path: three asks, one error frame, no message_stop; the covering test asserts the same counts. | ReanchorRunnerTest.kt > ReanchorRunnerTest > an idle watchdog fire continues - the round is reaped, not the turn |
| an OPEN tool tear keeps today's honest error | **duplicate**: Its open-tool case requires a Failure through ReanchorRunner; dropping the toolTearOpen check would salvage it. | CodeModeSourceRefusalWireTest > retryable IO tear after visible tool call and unfinished hidden exec never reanchors |
| an ineligible failure surfaces immediately - error, not clean stop | **duplicate**: A null policy with a plain retryable failure asserts one error and no message_stop, the same null-policy error path the covering test already checks. | ReanchorRunnerTest.kt > ReanchorRunnerTest > a gone client never continues - no zombie re-POSTs |
| a search round continues once, appends, and the turn emits exactly one terminal | **duplicate**: The covering test needs the continuation to run (usage 5 from two rounds) and checks the same single-continuation text path; the extra searchAsks count adds no client-visible behaviour. | ReanchorRunnerTest.kt > ReanchorRunnerSearchTest > search salvage carries the round's real emitted text truthfully |
| reanchor null and a non-null search still runs the loop | **duplicate**: Same null-reanchor search loop with one message_stop assertion; it is a near-copy of the search continuation test and fails in its place. | ReanchorRunnerTest.kt > ReanchorRunnerSearchTest > hasToolUse in the outcome reaches the controller, which then blocks the continuation |
| a turn refused after a billed round observes the round before the refusal | **duplicate**: It asserts the billed round before an Ended refusal is observed, which the covering test also drives through RoundResult.Ended and checks for exact usage. | RoundUsageObservationTest.kt > RoundStrategyUsageObservationTest > a failed round that reports its usage twice is observed once |

### features/turns/src/test/kotlin/splice/head/round/RoundSpliceSalvageTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| single-round failure with reported usage stamps its own burn | **duplicate**: It asserts a single failed round's own usage is stamped; the single-round runner test checks the same stamping through the real path. | RoundSpliceSalvageTest.kt > RoundStrategySingleRoundTest > the single-round path carries the failed round's own burn |
| an unreported terminal preserves the prior bill once while its own request stays unknown | **duplicate**: Same unreported-terminal arithmetic (input 0, clientContext 55, usd null) with only the output number changed; the covering test checks every assertion here. | RoundSpliceSalvageTest.kt > RoundSpliceSalvageTest > terminal round with no input report keeps prior context outside its unknown bill |
| single-round provider salvage survives without a continuation partial | **duplicate**: Its only claim is that provider salvagedUsage passes through; the covering test asserts that same salvage survives and is additionally guarded by a partial. | RoundSpliceSalvageTest.kt > RoundSpliceSalvageTest > a content-only partial cannot hide the terminal provider salvage |
| client abandonment carries the absorbed burn | **duplicate**: Asserts absorbed burn rides an abandonment with no intercepted usage; the covering test checks the same absorbed-plus-terminal fold and asserts exact totals. | RoundSpliceSalvageTest.kt > RoundSpliceSalvageTest > client abandonment preserves intercepted burn alongside earlier gateway rounds |

### features/turns/src/test/kotlin/splice/head/round/RoundUsageUnknownContinuationTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a genuinely local round keeps its explicit known zero bill | **duplicate**: Same plusRound no-request arm with full equality; zero tokens price at zero almost regardless. | RoundUsageUnknownContinuationTest > no-request values are identities before and after a posted round |
| an unreported continuation absorbs known input once without inheriting its bill | **duplicate**: An unreported continuation versus an unreported terminal runs the same absorb-input-once arithmetic; the covering test asserts input 100 and null usd for the same shape. | RoundUsageUnknownContinuationTest.kt > RoundUsageUnknownContinuationTest > an unreported terminal absorbs known input once and leaves its request unknown |

### features/turns/src/test/kotlin/splice/head/scripted/ScriptedProviderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a scripted websocket close reaches a Responses head | **duplicate**: Scripted 1011 websocket close is a harness self-check; WsPeerCloseFallbackTest already drives the 1011 close through the Responses socket path with real assertions. | WsPeerCloseFallbackTest.kt |
| virtual time moves a five-hour wait without real time passing | **duplicate**: Tests the harness's virtual clock, which hold tests already depend on. | HoldsThroughHeadsTest > a five-hour limit holds with one line and thirty-second pings, then continues two seconds after reset |

### features/turns/src/test/kotlin/splice/head/scripted/SessionToolSurfaceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an upstream error after a hidden call retains its provider failure | **duplicate**: It asserts the same API_ERROR retained after a hidden call that the closed-hidden-call test already checks with reported=true, adding no distinct behaviour. | SessionToolSurfaceTest > a closed hidden call cannot turn a provider error or EOF into tool use |

### features/turns/src/test/kotlin/splice/head/scripted/TodayWireCharacterizationTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a server error mid-answer ends with today's type and family | **duplicate**: api_error after content asserted there; AnthropicRepliesPropertyTest covers reading the api_error event. | SseEmitterPreContentRuleTest > the rule reads content LIVE - content arriving after construction closes the remap |
| an overflow before content answers HTTP 400 invalid_request_error | **duplicate**: Asserts 400, invalid_request_error and x-should-retry false. | HeadServerPreflightTest > upstream overflow before client content is HTTP 400 before SSE |
| a full head answers 529 overloaded_error | **duplicate**: Asserts 529 and the exact overloaded_error body; ClientWireRecordTest covers its retry family. | HeadServerCapacityTest > third concurrent request is shed with a 529 at capacity |
| a restart ends a running turn as overloaded_error | **duplicate**: Asserts status, overloaded_error, restart line and outcome for a cut running turn. | HeadServerStopDrainTest > a turn beyond the drain receives a restart overload before its socket closes |
| a console stop ends as invalid_request_error | **duplicate**: Asserts invalid_request_error for a console stop mid-answer. | HeadServerTurnStopTest > a stopped stream ends saying the operator stopped it, and its re-send is refused here once |

### features/turns/src/test/kotlin/splice/head/trace/TraceCensusTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the count is the full decode's on every kind of line the two reads could part on | **duplicate**: Its pinned digest includes on_disk and skipped over the same store. | TraceCensusTest > the listed turns and the count are today's, byte for byte |
| a record torn after its leading fields is skipped, and a turn only it named is not on disk | **duplicate**: Same store holds torn t2 and t5 records; digest pins turns, attempts and counts. | TraceCensusTest > the listed turns and the count are today's, byte for byte |
| the newest turns are today's, byte for byte | **duplicate**: Newest-turn selection is asserted there; day and rolled-file order is pinned by the full listing digest. | TraceTailTest > the newest turns are the ones written to last, and each comes whole |

### features/turns/src/test/kotlin/splice/head/trace/TraceHeapShareTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a failed read closes its admission view | **duplicate**: A failed read and a refusal both exit through the same withRead close path; the refusal test already shows the admission view is closed on a thrown exception. | TraceHeapShareTest > a partway capacity refusal closes its admission view |
| explicit output release restores both the trace domain and process ledger | **duplicate**: Checks the same release restoring both the domain quota and the root ledger. | HeapBudgetTest > a closed read keeps split shared outputs charged until their last explicit owner releases |

### features/turns/src/test/kotlin/splice/head/trace/TraceRouteTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an older packed reply exceeding the read share cannot block a newer page | **duplicate**: It runs the same oversized-older-reply limit 3 throws, limit 2 returns newest assertions as the unfinished-attempt test, minus the extra unfinished attempt. | TraceSearchPageTest > one unfinished attempt cannot make an oversized older reply mandatory |
| a page retired with rows remaining releases its index before a newer hit | **duplicate**: Its busy-peer page equality check rests on the same busyDay and pageAlone setup and assertion as the active-peer share-release test that also covers the newer owner. | TraceSearchPageTest > an active peer pack releases its share when the newer owner needs heap |
| an active peer holding a first match releases its share so two newer matches fit | **duplicate**: Asserting two newest matches fit beside a peer's first match is one case of the interleaved-page test, which checks every page size across the same store layout. | TraceSearchPageTest > interleaved matches fill each page before a required oversized body regardless of attempt order |
| timeout during unresolved sibling attempts returns time instead of a speculative failure | **duplicate**: Timing out on unresolved sibling attempts returning time with no hits is already asserted by the unfinished-attempts starvation test with the same clock and stop reason. | TraceRouteTest > older unfinished attempts cannot starve the latest hits before the shared deadline |
| caller cancellation during an unresolved search is not a partial page or a capacity failure | **duplicate**: Its check that cancellation throws rather than returning a partial page is asserted by the open-pack cancellation test, which also throws CancellationException. | TraceSearchPageTest > cancelling with an open pack leaves the same route ready for a newer page |
| a refusal filling the page at exact EOF has no unread rows | **duplicate**: A single refusal filling the page with stopped_on null is the first half of the deadline-crossed test, which asserts the same null stop reason. | TraceSearchPageTest > a deadline crossed finishing a refusal matters only if work remains |
| a search reads back only as far as since | **duplicate**: Its only assertion, that a since bound yields no hits, is the exhausted-window check the inclusive-window test already makes with stopped_on null. | TraceRouteTest > a combined page and its oldest timestamp follow interleaved stores and the inclusive window |

### features/turns/src/test/kotlin/splice/head/trace/body/TraceChunkStorageTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| three growing turns round trip exactly while common bodies and prefixes occupy one daily pack | **duplicate**: MEASURED-REDUNDANT; its prefix sharing is asserted by the passthrough test and its round trip by the day-fit read-back test. | TraceChunkStorageTest.kt > a passthrough envelope edit stores unchanged client and upstream chunks once; TraceDayFitTest > every body reads back byte identical through the trace API from the v2 store |
| a missing body pack keeps metadata and explicit unavailable references | **duplicate**: MEASURED-REDUNDANT; a missing pack keeping metadata and marking the body unavailable is what the recovery test asserts too. | TraceRecoveryTest.kt > a missing pack leaves legacy bodies and selected record metadata available |
| a corrupt chunk keeps metadata and never substitutes empty successful text | **duplicate**: MEASURED-REDUNDANT; a corrupt chunk keeping metadata and marking the body unavailable is already asserted by the corrupt v2 entry test. | TraceDayFitTest.kt > a corrupt v2 entry fails by name and costs only its own body |

### features/turns/src/test/kotlin/splice/head/trace/body/TraceDayFitTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a missing v2 pack fails by name | **duplicate**: MEASURED-REDUNDANT; both assert the same pack missing or unreadable message on a missing v2 pack. | TracePackIntegrityTest.kt > strict hydration names missing packs while retaining inline compatibility |

### features/turns/src/test/kotlin/splice/head/trace/body/TraceKnownTextTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| busy days store every body as the plain rule's chunks and read each one back exactly | **duplicate**: MEASURED-REDUNDANT; busy-day read-back is asserted by the day-fit test and its chunking by the edited-body sweep, which is 20 seconds. | TraceDayFitTest.kt > every body reads back byte identical through the trace API from the v2 store; TraceKnownTextTest > a body one char away from a stored one at any cut is stored as the plain rule's chunks |

### features/turns/src/test/kotlin/splice/head/trace/body/TraceRecoveryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| one corrupt body keeps the other records readable and reports it unavailable | **duplicate**: MEASURED-REDUNDANT; one corrupt body leaving the other records readable and reported unavailable is the same assertion as the day-fit corrupt-entry test. | TraceDayFitTest.kt > a corrupt v2 entry fails by name and costs only its own body |
| invalid trailing entry headers heal at the last complete entry before later appends | **duplicate**: MEASURED-REDUNDANT; a damaged trailing header healing before later appends is what the torn-tail day-fit test asserts. | TraceDayFitTest.kt > a torn v2 tail heals before the next append and a reference into it fails by name |
| one damaged answer cannot hide an intact client body in the same record | **duplicate**: MEASURED-REDUNDANT; per-body isolation within one record is the corrupt-entry test's claim, checked there in the client-damaged direction. | TraceDayFitTest.kt > a corrupt v2 entry fails by name and costs only its own body |

### features/turns/src/test/kotlin/splice/head/trace/body/TraceSummaryValidationTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| header preserving truncate and regrow cannot reuse a stale body certificate | **duplicate**: MEASURED-REDUNDANT; truncate and regrow invalidating cached certificates is asserted by the integrity test on the same pack behaviour. | TracePackIntegrityTest.kt > same inode truncate and equal size regrowth invalidate both literal and chunk caches |

### features/turns/src/test/kotlin/splice/head/transport/CallerCredentialTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a selected login that is another account's replaces the caller's credential | **duplicate**: MEASURED-REDUNDANT; the other account's login replacing the caller's credential is asserted by the carrier test with the same output. | CallerCredentialTest.kt > every credential carrier goes, in any spelling, and nothing else does |
| turn headers with no caller credential are left as they are | **duplicate**: MEASURED-REDUNDANT; headers without a caller credential passing unchanged is already the nothing-else-changes assertion of the carrier test. | CallerCredentialTest.kt > every credential carrier goes, in any spelling, and nothing else does |

### features/turns/src/test/kotlin/splice/head/transport/CodexTurnStateToolLoopTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| over HTTP every request of a Claude Code turn echoes its turn state, and a new prompt starts without one | **duplicate**: MEASURED-REDUNDANT; its per-request HTTP echo is asserted by the subagent test, though the fresh-prompt-starts-bare half is then unpinned, a trade the flag accepts. | CodexTurnStateToolLoopTest.kt > two subagents of one session whose first messages are identical each keep their own turn state |

### features/turns/src/test/kotlin/splice/head/transport/EmptyReasoningRunTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a hundred empty items in a burst are not enough without ten minutes of them | **duplicate**: MEASURED-REDUNDANT; a short burst of empty items not tripping the run is the first assertion of the Nov 8 loop test. | EmptyReasoningRunTest.kt > the Nov 8 loop ends the turn once it has run long enough, across socket rotations |
| a round that ends before any run trips keeps its own outcome | **duplicate**: An untripped run passes the torn outcome through on every ordinary failed round. | MidStreamTearContinuesTest > the same tear on a head without the prefill quirk keeps the honest error |

### features/turns/src/test/kotlin/splice/head/transport/MidStreamTearContinuesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a tear after content continues and the client reads one coherent message | **duplicate**: Same splice, one terminal, two posts; prefill shape is pinned by PassthroughReanchorTest. | MidStreamTearContinuesTest > a reset after content continues like the torn chunk it is |
| a chunk stream torn before any content frame is sent fresh instead of ending the turn | **duplicate**: Same truncate-before-content reissue as 7383, which asserts the same single terminal, no error and two POSTs; prefill is irrelevant before any content, so this copy adds nothing. | MidStreamTearContinuesTest > the torn chunk stream is sent again verbatim on a head that rejects prefill |

### features/turns/src/test/kotlin/splice/head/transport/RoundEndTornGateTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an ending that never came leaves the same writes on the client | **duplicate**: Checks a normal ending still flushes a held tool call; the HeadServer toolcall integration test goes red on the same lost flush, so this unit copy adds nothing. | HeadServerIntegrationTest.kt > toolcall streams tool_use with input_json_delta and stop_reason tool_use |

### features/turns/src/test/kotlin/splice/head/transport/TornAttemptDraftTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| text a fold held from a torn attempt is not flushed beside the answer that replaced it | **duplicate**: The sink's discard of a torn attempt's held fold text is asserted directly by BufferingWireSinkTest's discard test; this stream-level copy only repeats that same mechanism. | BufferingWireSinkTest.kt > discard drops only what was written since the round began |

### features/turns/src/test/kotlin/splice/head/transport/WsRoundDriverTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a completed WS burst delivers its terminal without waiting for the watchdog | **duplicate**: MEASURED-REDUNDANT: a completed websocket burst asserting message_stop and one attempt is already asserted by the WsPlanHoldTest answer-over-websocket test and the WsRoundDriverTest perf-bytes test. | WsRoundDriverTest.kt > WsPlanHoldTest > a turn the upstream answers over the websocket ends its login's plan hold |
| a failure terminal before any client frame leaves drive as a NeedsSse value | **duplicate**: It only checks the internal NeedsSse return value and STREAM_END marks; the SSE fallback test asserts the user-visible result of the same failure path end to end. | WsRoundDriverTest.kt > WsRoundReserveTest > a failure terminal before any client frame falls back to the SSE path |
| a round re-served over SSE writes no terminal and no close to the client | **tests-its-own-stand-in**: It asserts only that a hand-written RecordingSink subclass saw no closeAll call; the SSE fallback test checks the client body for the completed turn. | WsRoundDriverTest.kt > WsRoundReserveTest > a failure terminal before any client frame falls back to the SSE path |
| a socket torn before any client frame is answered on a fresh socket, not over HTTP | **duplicate**: MEASURED-REDUNDANT: a torn socket before output is answered on a fresh socket with no HTTP request, the same outcome the connection-limit fresh-socket test already asserts. | WsRoundDriverTest.kt > WsRoundReserveTest > a connection limit before any client frame is answered on a fresh socket, not over HTTP |
| a plain SSE success retains one transport start and one accepted attempt | **duplicate**: MEASURED-REDUNDANT: its plain-SSE path asserts the same transport_attempt_starts and attempts counters that the sibling test asserts on the same perf row. | WsRoundDriverTest.kt > TransportAttemptStartsTest > a websocket first-event timeout followed by SSE success retains two transport starts |
| a policy refusal before any client frame ends the round as its own failure, not a NeedsSse | **duplicate**: It asserts an internal WsRoundResult type and cause fields; the sibling test checks that the refusal is never re-sent over SSE and reaches the client as invalid_request_error. | WsRoundDriverTest.kt > WsRoundFailureTest > a policy refusal before any client frame reaches the client as invalid_request_error, never re-sent |

### features/turns/src/test/kotlin/splice/head/turn/AccountTurnSelectionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a 401 its renewal cannot cure moves the turn to the backup before any byte | **duplicate**: MEASURED-REDUNDANT: its 401-after-renewal path ends with the same move to the backup login before any byte that the failed-renewal test asserts with the same header lists. | AccountTurnSelectionTest.kt > AccountTurnSelectionTest > a failed renewal moves the turn to the backup before any byte |
| held quota readings never invent an admission refusal before the provider can answer | **duplicate**: MEASURED-REDUNDANT: a fully held pool that wrongly refused locally would also fail the earliest-reset test, which asserts the provider still serves the turn with status OK. | AccountTurnSelectionTest.kt > AccountTurnSelectionTest > when every quota window is held the turn asks the earliest reset login and carries its windows |
| reset text clamps below the four digit wire date range | **duplicate**: Same clamp in normalizedInstant; production has no caller of format. | AccountResetTextForPersonTest > an instant past either end of the wire range is clamped to it, and never throws |

### features/turns/src/test/kotlin/splice/head/turn/CodexCodeModeReanchorTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a completed reanchored script retains its exact upstream recovery input | **duplicate**: Asserts the same posts count and single runtime start as the reanchor resume test, with no distinct user-visible outcome of its own. | CodexCodeModeReanchorTest > reanchored source resumes from the history the client actually received |

### features/turns/src/test/kotlin/splice/head/turn/HeldModelFallbackTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a session that named no fallback goes on under a model with room | **duplicate**: Same outcome with no session fallback: the turn goes to Opus. | HeldModelFallbackTest > a signed-out login keeps no session waiting for Fable |

### features/turns/src/test/kotlin/splice/head/turn/InFlightTurnKeepsAccountTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a turn in flight when its account fills finishes on that account and the next turn switches | **duplicate**: The mid-turn stream finishing with message_stop and no second account request is asserted there too, so this repeats it. | SessionsSwitchIndependentlyTest > a switch caused by one session does not move a session that is mid-turn on the first account |

### features/turns/src/test/kotlin/splice/head/turn/LiveTurnIdleReadingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a turn that streamed then went silent accumulates idle while age keeps growing | **duplicate**: Idle accumulating after the last provider byte is already asserted at 3000 ms in the keep-alive test, which covers the same mechanism. | LiveTurnIdleReadingTest > client keep-alives and ping frames do not reset provider silence |
| provider activity updates only the turn owning that slot | **duplicate**: Its check that one turn's activity does not touch another is repeated by the two-silent-turns test, which asserts each turn's own idle and seen-output. | LiveTurnsTest > two turns silent for the same time are told apart by whether the provider has answered |

### features/turns/src/test/kotlin/splice/head/turn/LiveTurnsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| concurrent turns in one session keep distinct live ids on their counted slots | **duplicate**: The distinct live ids per turn are already checked by the listing test, which asserts turn-1 and turn-2 on separate slots. | LiveTurnsTest > a turn is listed from admission until its slot is released, oldest first, with its age |
| the registry answers each head's own turns and nothing for a head it was not given | **duplicate**: A map lookup of each head's registry; the route test reaches the same registry by head name and asserts its output. | LiveTurnIdleReadingTest > the route says whether the provider has answered, and headers alone have not |

### features/turns/src/test/kotlin/splice/head/turn/PromptSurvivalTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a carried layer reads as carried and a stripped one as deleted | **duplicate**: Its carried-versus-stripped check runs on the same present() function the nested-value test already exercises with a carried layer. | PromptSurvivalTest > the text is found wherever a string value holds it, not only at the top level |

### features/turns/src/test/kotlin/splice/head/turn/RetryAlwaysArmedTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a transient failure the upstream recovers from still reaches the client as a success | **duplicate**: Same overload_once scenario, also asserts the two POSTs. | HeadServerIntegrationTest > a capacity signal that clears on the head's retry completes the turn |
| the FIRST persistent-429 turn holds to each stated reset, and a limit that never lifts ends saying so | **duplicate**: Asserts the outlasted line, send count and family for the same ending. | HoldsThroughHeadsTest > a limit that misses three stated resets ends with the outlasted-limit line |
| the collect path answers the FIRST persistent-429 turn with a real 429, still a rate limit in words | **duplicate**: Asserts a real 429 on the collect path, with reset headers too. | NonStreamHoldsThroughHeadsTest > a non-stream limit an hour away returns its true reset without scheduling a later send |

### features/turns/src/test/kotlin/splice/head/turn/RoundSerializationTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| round wire keeps non ASCII escaping and nested tool blocks byte identical | **duplicate**: Nearly the same golden through the one serializer that RoundBody uses. | JsonWireTest > wire strings preserve non ASCII escaping nested tool blocks and scalar spellings |

### features/turns/src/test/kotlin/splice/head/turn/ToolLoopTurnsPropertyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a skill's text beside its result continues the turn, and what the person types there starts one | **duplicate**: Its random steps include both skill texts and typed words beside skill results. | ToolLoopTurnsPropertyTest > every request echoes the first token its own Claude Code turn received, and a new prompt starts empty |
| two subagents of one session whose first messages are identical each keep their own turn | **duplicate**: Identical subagent first messages are already exercised by the randomized property test, which shares session and conversation keys and separates them only by agent id. | ToolLoopTurnsPropertyTest.kt > ToolLoopTurnsPropertyTest > every request echoes the first token its own Claude Code turn received, and a new prompt starts empty |

### features/turns/src/test/kotlin/splice/head/turn/TurnEndingAccountingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| held rows retain observed false true and absent permanence decisions | **duplicate**: Measured redundant; it writes the same failure_permanent field from the same encoder that the conn-reset permanence test already asserts for both false and true. | TurnEndingAccountingTest.kt > TurnFailurePermanenceTest > a reported failure retains permanence when its terminal write falls back to conn-reset |
| reported failures retain both permanence decisions in their encoded perf rows | **duplicate**: Measured redundant; both permanence decisions are already asserted in the encoded perf row by the conn-reset permanence test, which uses the same encoder. | TurnEndingAccountingTest.kt > TurnFailurePermanenceTest > a reported failure retains permanence when its terminal write falls back to conn-reset |

### features/turns/src/test/kotlin/splice/head/turn/TurnFinishTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a fired total cap watchdog reaches the rendered turn line | **duplicate**: Measured redundant; it repeats the same finish-path watchdog-to-line wiring as the idle test, and the total-cap wording is already asserted by the verdict test. | TurnFinishTest.kt > TurnFinishTest > a fired mid-output idle watchdog reaches the rendered turn line; TurnLineWatchdogVerdictTest.kt > a silent compaction ended by the total cap names that verdict |
| an empty-model downgrade reaches health and the log - DR-88 | **duplicate**: Measured redundant; the DR-88 empty_model test asserts the same 529 status, health counter, finish-degraded log and perf tag that the parameterized empty-model case already asserts. | TurnFinishTest.kt > TurnFinishTest > closed empty messages stay clean while empty model and compact errors stay degraded |

### features/turns/src/test/kotlin/splice/head/turn/TurnLineWatchdogVerdictTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a mid-output fire names the tier, the limit it fired on and the idleness that tripped it | **duplicate**: Measured redundant; it asserts the same mid-output idle line string that the finish-path idle test already checks through the same renderer. | TurnFinishTest.kt > TurnFinishTest > a fired mid-output idle watchdog reaches the rendered turn line |

### features/turns/src/test/kotlin/splice/head/turn/TurnPreparationSystemPromptTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a head that configures no prompt sends exactly the bytes its provider built | **duplicate**: No layers means the turn returns untouched; no realistic change alters those bytes. | SystemPromptLayersTest > a head with no prompt and no projects resolves nothing at all |
| the prompt sits in the same position with the same bytes on a later turn | **duplicate**: Same position and prefix stability, checked on real upstream bodies. | HeadServerProjectPromptResponsesTest > the prompts sit at the same place with the same prefix before them on every turn |

### features/turns/src/test/kotlin/splice/head/turn/TurnPreparationTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a session whose cwd cannot be resolved gets the head layer only | **duplicate**: Asserts the same head-only bytes and head:kimi append source as the later test, which also checks the perf row. | TurnPreparationSystemPromptTest > a session with no resolvable cwd gets the head layer only and the perf row says so |

### features/turns/src/test/kotlin/splice/head/turn/TurnProgressLineTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a quiet turn names its head and says it has no answer yet, and the next line says still | **duplicate**: Its two exact wording assertions repeat the first two heartbeat lines of the cadence test, which also covers the fresh flag. | TurnProgressLineTest > one quiet stretch speaks at its 1st, 2nd, 4th and 8th heartbeat |

### features/turns/src/test/kotlin/splice/head/turn/TurnStreamerCleanupTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| recording failure preserves the first error and suppresses slot release failure | **duplicate**: Recording OOM primary with release failure suppressed is the same assertion shape as the persistence-failure test, which asserts identical primary and suppressed lists. | TurnStreamerCleanupTest > a replay persistence failure still returns the permit and preserves its throwable |
| a launch failure after handoff returns ownership and tears the recording | **duplicate**: Launch failure after handoff asserts inflight 0 and an incomplete recording, both already asserted by the queued-dispatcher launch failure test. | TurnStreamerCleanupTest > a dispatcher that queues then throws cannot drive after launch ownership was returned |

### features/turns/src/test/kotlin/splice/head/turn/TurnUsageStampTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| success and salvage keep no-request ownership through the row and hourly adapter | **duplicate**: Asserts no-request ownership through the row, zero price and hourly counts via the same stamp. | NoRequestAccountingTest > an intercepted pre-send refusal retains ownership despite a prepared request body |
| a held no-request ending writes ownership through the retained row stamp | **duplicate**: Same held-release stamping path; ownership counters are generic TurnBill output. | TurnEndingAccountingTest > a row held for a streaming round lands with that round's usage at the time its turn ended |
| posted salvage clears any earlier no-request stamp | **duplicate**: Checks that a later stamp clears earlier no-request ownership, the same replacement the late-posted-missing test asserts through the real stamp path. | NoRequestAccountingTest > a late posted missing report replaces earlier no-request ownership |
| a held posting row keeps its completed raw usage when a source claim releases with none | **duplicate**: Same held row, raw usage recorded late, null release, output counted once. | TurnUsageStampTest > a posting row keeps reported raw salvage when its source ends after the successful step |
| a dialect that reports no cache-creation bucket stamps a literal zero, not an absent key | **duplicate**: Asserts TurnBill writes a literal zero cache-write counter. | UsageMeasurementsTest > default billing zeros do not acquire measurement presence |
| a salvaged stamp carries the cache-write bucket too, so billed tokens are not lost | **duplicate**: Salvaged cache-write reaching the perf row is already asserted at 5 through the real passthrough salvage path via the same setKnownCounters. | PassthroughFailureUsageTest > usage reported before a passthrough error survives into the retained row |
| a cancellation with no completed raw round leaves the cache-write counter absent | **duplicate**: Absent cache-write and cached counters on a turn with no usage are asserted by the no-usage passthrough failure test on the same counters. | PassthroughFailureUsageTest > a passthrough failure with no usage leaves retained token fields absent |

### features/turns/src/test/kotlin/splice/head/turn/stream/PendingSseTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a recovery line commits the stream at once, and a later overflow stays inside it | **duplicate**: Asserts the hold line arrives at once; in-band late errors are covered by the silent-deadline test. | HoldsThroughHeadsTest > a five-hour limit holds with one line and thirty-second pings, then continues two seconds after reset |
| a limit handed to the client before any line answers 429 naming its reset | **duplicate**: The 429 with retry-after and unified reset headers is asserted end to end through real heads, so this unit copy adds no new client-visible check. | HoldsThroughHeadsTest.kt > a single-login session without a wall header gets a 429 naming its true two-hour reset |
| a first model frame commits before the silent deadline | **duplicate**: Its decide call has no timeout guard, so it passes even if the first model frame never commits; ordering it checks is already pinned by the cancelled-compaction test. | PendingSseTest > the first visible progress delta commits before the silent deadline |

### features/turns/src/test/kotlin/splice/head/usage/EconomicsStoreTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a no-request refusal is exact zero in the persisted hour | **duplicate**: Asserts zero unreported, zero unpriced and zero cost for a no-request turn, the same counters the covering test asserts; its persistence step adds nothing new. | UnknownFailureEconomicsTest > a no-request hour remains priced when the head has no rate card |
| input-only failure preserves input but never prices the absent output | **duplicate**: Input-only failure only re-checks unreported and unpriced counts that the covering test already asserts for missing usage; no cost assertion is made here. | UnknownFailureEconomicsTest > missing cache usage and an unknown earlier bill both mark the hourly totals |
| reported zero usage is priced and does not count as unreported | **duplicate**: Records a reported zero output and asserts it stays priced, not unreported. | EconomicsStoreTest > local code steps are separate from turns but their tokens and price are retained |
| turns on two models in one hour sum at their own cards | **duplicate**: Per-model card selection is asserted there; hourly summing is asserted by the local-code-steps test. | EconomicsStoreTest > a haiku turn on a fable-pinned head is priced at haiku's card |
| a turn with no card counts as unpriced, never as zero dollars | **duplicate**: A card-less model turn yields the same unpriced count and haiku-only cost as the covering test's null-model turn, so a mistake in unpriced accounting fails both. | EconomicsStoreTest > the priced hour persists and reloads |
| turns in the same hour fold into one bucket | **duplicate**: Folding same-hour turns into one bucket is asserted by the covering test, which reads single() over three same-hour turns and checks summed tokens. | EconomicsStoreTest > local code steps are separate from turns but their tokens and price are retained |
| a new hour opens a new bucket | **duplicate**: The covering test records in two hours and asserts two buckets read oldest first in the forever store, the same new-bucket behaviour. | EconomicsStoreTest > the hours are kept for the window the person set, and forever keeps every hour |
| a head that never defers keeps deferralTurns at zero so the UI can render it as absent | **duplicate**: A never-deferring head leaves deferralTurns at zero; the covering test's two-turn denominator check fails on any bug that counts non-deferring turns. | EconomicsStoreTest > only turns that reported a tool partition count toward deferralTurns |
| a turn with cache writes folds into a bucket loaded from the old shape | **duplicate**: Records into a loaded old-shape hour; cache-write summing and absent-key zero are tested separately. | EconomicsStoreTest > an hour written before the cost field reads null and stays null |

### features/turns/src/test/kotlin/splice/head/usage/QuotaHistoryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the history gains a line when the plan's reading moves and none when it repeats | **duplicate**: Asserts a repeated reading adds no line and a moved one does, with login names. | QuotaHistoryTest > two logins of one head share its history, each line under its own login's name |

### features/turns/src/test/kotlin/splice/head/usage/UsageTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a search round obeys the RoundUsage law - last-round input cached, summed output reasoning | **duplicate**: Asserts last-round input and cached win while output accrues, the same RoundUsage law the salvage test asserts; search rounds add no branch. | RoundSpliceSalvageTest.kt > terminal round's harvested usage folds onto absorbed rounds |
| the pinned row rides raw - the launch env IS its declared 256k | **duplicate**: Pinned row at 256k rides raw with identical input 60000, window 256000 and 39.0625 percent as the session-at-row-window test. | UsageTest.kt > SessionWindowUsageTest > a session already at the row's window rides raw and an unknown session is assumed on the launch env |
| a 500k row halves the reported counts so it compacts at a REAL 500k | **duplicate**: Halving a 500k row is asserted again with cached tokens at 76800 input and 50 percent; the cached=0 variant exercises the same scale factor. | UsageTest.kt > UsageScalingTest > cache_read scales with input, so the compaction ratio is unchanged by the cached split |
| output tokens are never scaled - they are not part of the context total | **duplicate**: Asserts output_tokens stays 7 raw on a scaled payload, which the codex reserve test already asserts in the same builder path. | UsageTest.kt > UsageScalingTest > codex reserve scales every input bucket while output stays raw |
| a 1m row rides Claude Code's own hook and is reported exactly | **duplicate**: A 1m row reporting input 400000 and window 1000000 is asserted by the session-window 1m test with the same builder. | UsageTest.kt > SessionWindowUsageTest > a 1m row ignores the session window - the client sizes it from the id |
| an inaccessible usage file logs the read failure, not a silent empty | **duplicate**: Checks the same read-failure log on an unreadable usage file; the parent-denied test drives the same AccessDenied branch without the symlink hop. | UsageTest.kt > UsageScalingTest > an untraversable usage-file parent logs the read failure |
| a turn that writes the prefix reports the write as a write, never as input | **duplicate**: Write-only case subtracts the write from input and reports it as creation, the same arithmetic the read-plus-write test asserts with a larger case. | UsageTest.kt > ClientCacheWriteTest > a turn that reads the prefix and writes its new tail reports all three buckets |

### features/turns/src/test/kotlin/splice/head/v4404/OutcomeSentenceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an upstream-failed turn after three retries reads in words | **duplicate**: Asserts the client line equals the trace sentence for an upstream failure, which the every-leaf loop asserts for each failure cause. | OutcomeSentenceTest.kt > every failure's turn record says the line its client read |

### features/turns/src/test/kotlin/splice/head/wire/BufferingWireSinkTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| dropAll drops the tentative output - reasoning already live, nothing else reaches the wire | **duplicate**: Unit check that dropAll discards tentative output; the fold failure paths that call dropAll assert nothing reaches the wire, so this adds nothing. | HeadServerFoldTest.kt |

### features/turns/src/test/kotlin/splice/head/wire/ClientChannelDetachTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a closed channel without a recording still throws ISE and flips clientGone | **duplicate**: Same rethrow path; ISE capture is asserted by the recording closed-channel test. | ClientChannelDetachTest > a channel without a recording still throws and flips clientGone |
| a write to a response Ktor cancelled still cancels a turn without a recording, and flips clientGone | **duplicate**: The cancelled-response catch is exercised by the recording variant, and the no-recording rethrow is the same line the ISE test reaches. | ClientChannelDetachTest.kt > a write to a response Ktor cancelled is client loss - a recording channel detaches, nothing thrown |

### features/turns/src/test/kotlin/splice/head/wire/ClientChannelFlushQuietlyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a dead-socket IOException is contained | **duplicate**: An IOException and an ISE both go through the same runCatchingCleanup in flushQuietly, so the ISE containment test already covers it. | ClientChannelFlushQuietlyTest.kt > a closed-channel IllegalStateException is contained - the primary outcome stands |
| a healthy flush flows through untouched | **duplicate**: Healthy flush asserts only that the flush ran once with no throw, which the containment test asserts on the same path. | ClientChannelFlushQuietlyTest.kt > a closed-channel IllegalStateException is contained - the primary outcome stands |

### features/turns/src/test/kotlin/splice/head/wire/ClientChannelProgressTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the identical frame through the model's port does count, so the exclusion is the port and not the bytes | **duplicate**: Asserts CONTENT_FRAMES_OUT counts a model frame through the model port, which the delta-before-first-byte test asserts on the same port. | ClientChannelProgressTest.kt > a delta splice writes before the first upstream byte is not the model's first token |

### features/turns/src/test/kotlin/splice/head/wire/CollectingTerminalTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a call the output cap cut is dropped and the answer ends at max_tokens | **duplicate**: Output-cap cut with partial arguments takes the same max_tokens and text-only path as the no-argument cut test, which asserts the same content types. | CollectingTerminalTest.kt > a call the output cap cut before its first argument is dropped too |
| a buffered unnamed rate limit stays retryable | **duplicate**: Same buffered 429 rate_limit_error for an unnamed throttle, through the real head. | TodayWireCharacterizationTest > a non-stream unnamed throttle stays retryable when the turn cannot wait longer |
| a buffered failure answers by whose error it is | **duplicate**: That asserts 400 invalid_request; the blank-name tool test asserts 529 overloaded; ClientWireRecordTest pins the families. | CollectingTerminalTest > a permanent failure returns an error status and body without assistant content |

### features/turns/src/test/kotlin/splice/head/wire/FrameRecordingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| failed append preserves prior frames and wakes followers with an honest verdict | **duplicate**: Refused append preserves frames there; FrameRecordingTest's drive-verdict test covers followers receiving whole=false. | HeadServerCompactionReplayTest > a detached head recording charges the head ledger rather than the process default |
| a follower that starts after completion gets every frame in order and returns | **duplicate**: Follow after completion replays every frame in order, which the detached-replay test asserts by completing then following. | ClientChannelProgressTest.kt > a status line is recorded like any other frame, so a detached compaction replays what its client saw |
| a recording is not complete until told so | **duplicate**: isComplete only flips on complete(), and the mid-way follower returns only after complete(), which fails if isComplete never flips. | FrameRecordingTest.kt > a follower that starts mid-way gets the rest as it arrives and returns at completion |

### features/turns/src/test/kotlin/splice/head/wire/PassthroughProductionWireTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a text delta aimed at a tool block never reaches the production wire | **duplicate**: Same kind guard on the production wire; PassthroughStreamTranslatorTest's dropped text_delta test covers the tool-only shape. | PassthroughProductionWireTest > a text delta lands only on the text block index |

### features/turns/src/test/kotlin/splice/head/wire/RecoveryEpisodeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| failures that follow one another before a word more reaches the client show one line | **duplicate**: It sends three identical failures and expects one line, the same dedupe the neighbouring test already checks with two different failures. | RecoveryEpisodeTest.kt > RecoveryEpisodeTest > an episode is one episode whatever the failures in it were |

### features/turns/src/test/kotlin/splice/head/wire/SseEmitterTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| terminal is idempotent and ends with message_stop | **duplicate**: Same sealed-after-terminal guard; the abandon test covers a terminal after ending. | SseEmitterTest > an error after the turn ended writes no line |
| error path emits a single error event and seals | **duplicate**: Same single error event and no clean stop afterwards. | SseEmitterTest > a permanent failure is an error event without assistant text or a clean stop |
| a failure after a streamed tool_use still ends as an error | **duplicate**: Its only new input is a streamed tool block before emitError, and the seal-after-error behaviour it asserts is the one the named test already checks with a different cause. | SseEmitterTest.kt > SseEmitterTest > a permanent failure is an error event without assistant text or a clean stop |
| signature delta rides content_block_delta between thinking deltas and block stop | **duplicate**: It checks that a signature_delta precedes content_block_stop, which the named test asserts through the same signatureDelta and closeBlock path for the notice block. | ProgressNoticeOrderTest.kt > ProgressNoticeOrderTest > the notice stops before the model's next block starts |
| non-stream terminal message derives the same stop reasons | **duplicate**: It maps an incomplete terminal to max_tokens through TerminalEnvelope, and the named collected-body test asserts that same max_tokens result on the collected path. | PassthroughNativeWireTest.kt > PassthroughNativeWireTest > a collected body keeps server tool input and every citation, and ends a cut tool as max_tokens |

### features/turns/src/test/kotlin/splice/head/wire/SseEscapingParityTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| usage payload passthrough does not disturb parity | **duplicate**: It re-checks byte parity for a plain string already covered by the specials test, and its Usage().inputTokens == 0 assertion only restates a constructor default the compiler does not check. | SseEscapingParityTest.kt > SseEscapingParityTest > specials, DEL, non-ASCII and surrogate pairs match kotlinx byte for byte |

### features/turns/src/test/kotlin/splice/head/wire/TurnKnownEndTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an unnamed pre-content rate limit and an api error stay retryable | **duplicate**: Both causes are R; in-band non-overloaded would fail the re-send promise. | ClientWireRecordTest > R, P and T answers are rows of the 2_1_310 record that keep their family's promise |
| after content the type is left alone - the client is finalizing what it already holds | **duplicate**: It asserts after-content RATE_LIMIT and API_ERROR, which OwnTypes returns for those causes; the record test checks every after-content family answer against the same ownType. | ClientWireRecordTest.kt > after content the type is the cause's own |
| a type the client already retries rides through untouched | **duplicate**: Overloaded and Budget are both enumerated there, with re-send and stop checked. | ClientWireRecordTest > R, P and T answers are rows of the 2_1_310 record that keep their family's promise |
| a PERMANENT pre-content failure stops the turn in band | **duplicate**: Same cause, same invalid_request_error, on the emitted frame. | SseEmitterPreContentRuleTest > a permanent failure is never advertised as transient |
| permanence changes nothing once content has reached the client | **duplicate**: It asserts API_ERROR after content for Unrecognized causes, the same ownType mapping the record test already checks; permanence does not enter that mapping. | ClientWireRecordTest.kt > after content the type is the cause's own |

### features/turns/src/test/kotlin/splice/head/wire/WireTapTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| keeps the last N bodies, oldest first | **duplicate**: Same eviction, order and last=N, through the route. | HeadWireTapTest > the ring keeps the last N bodies, oldest first, and --last narrows it |
| keep one evicts ownership with its body and preserves the supplied opaque id | **duplicate**: Same keep-one eviction with identical bodies and serialized turn_id. | HeadWireTapTest > an untraced tap keeps request ownership after keep one evicts an identical request |
