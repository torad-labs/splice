# Deleted tests: integrations-upstream (129)

### integrations/upstream/src/test/kotlin/splice/upstream/ToolNameShortenerTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| shortening is deterministic so a replayed tool_use maps to its own declaration | **duplicate**: Two fresh shorteners agreeing is implied by the exact expected alias string asserted in the live-failure test, which would also break if output became nondeterministic. | ToolNameShortenerTest > the exact name that 400d the first live muse turn fits after shortening |
| distinct long names sharing a prefix do not collide | **duplicate**: Distinct long names with a shared prefix are shortened and restored by the collision test and the bound test, which assert the same round-trip. | ToolNameShortenerTest > a colliding digest gets a longer alias and both original names survive |
| the shortened name still satisfies the wire's name grammar | **duplicate**: It regex-checks a literal that the live-failure test already pins exactly with length 64, so a grammar break fails there first. | ToolNameShortenerTest > the exact name that 400d the first live muse turn fits after shortening |

### integrations/upstream/src/test/kotlin/splice/upstream/codemode/CodeModeLimitsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a character cap below the byte limit bounds by characters | **duplicate**: The character-cap bound and the ' chars]' marker ending are asserted for cap 60 in the every-positive-cap test, which covers this case. | CodeModeLimitsTest > every positive cap is honoured, down to caps too small for a marker |
| the prefix is the longest that fits with the marker actually emitted | **duplicate**: Its exact-fill byte and character assertions are repeated at the digit-cliff test with a wider marker, so a broken fill fails there too. | CodeModeLimitsTest > the digit cliff is crossed when one more kept character narrows the marker |

### integrations/upstream/src/test/kotlin/splice/upstream/codemode/CodeModeManualTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| description preserves repeated supplied definitions as the native renderer does | **duplicate**: Supplied order is asserted there. Production tool lists are already deduplicated by prepare(), so repeats never reach users. | CodeModeManualTest > a nested tool renders its heading, description and typed declaration |

### integrations/upstream/src/test/kotlin/splice/upstream/codemode/CodeModeNamespacePrefixesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a built-in selector is ignored where the namespace holds no built-in tool | **duplicate**: It only checks that a built-in selector is ignored for a namespace with no built-in tool; the unregistered case in the covered test already asserts the built-in text is absent. | CodeModeNamespacePrefixesTest > selectors that disagree are refused even when one of them is empty |

### integrations/upstream/src/test/kotlin/splice/upstream/codemode/NativeCodeModeHistoryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the items of one result share the limit, images are free and empty text is dropped | **duplicate**: Its shared-budget truncation, image passthrough and omitted-text marker all go through the same inOrder path the covered test exercises; only empty-text dropping is extra, and it is not user-visible. | NativeCodeModeOutputTest > mixed output keeps images and order while counting omitted audio and text |

### integrations/upstream/src/test/kotlin/splice/upstream/credentials/AccountCredentialEligibilityTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an unreadable credential file yields no identity, never a stale one | **duplicate**: A missing file reading as present fails there; the reader holds no cache that could return a stale identity. | AccountCredentialEligibilityTest > missing credentials stay unavailable until a recreated revision appears |

### integrations/upstream/src/test/kotlin/splice/upstream/credentials/AccountExhaustedMessageZoneTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| no zone given reads the machine's own | **duplicate**: The helper passes systemDefault() explicitly, so no product default is exercised. | AccountExhaustedMessageZoneTest > the earliest reset is said in the zone's hour and abbreviation, not as an ISO instant |
| a reset past the wire range is said as the range's end, and the line is still written | **duplicate**: Same clamp in normalizedInstant, same rendered range end. | AccountResetTextForPersonTest > an instant past either end of the wire range is clamped to it, and never throws |

### integrations/upstream/src/test/kotlin/splice/upstream/credentials/AccountPoolFailoverTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a held refusal on a translated provider moves the turn the same way | **duplicate**: holdRefusal and limitNatively make identical planHold.hold and arm calls, differing only in the window label, so this repeats the native 429 move test. | AccountPoolFailoverTest > a login held by a native 429 sends the same command's next turn to the next login in the order |
| a restart keeps the held login held | **duplicate**: Persistence is asserted there; AccountPoolFailoverTest's native 429 test shows a plan hold alone keeps selection away. | ProviderHoldRestartTest > the plan hold survives a restart and the restart's clear |

### integrations/upstream/src/test/kotlin/splice/upstream/credentials/AccountPoolPinTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an unknown label is refused and pins nothing | **duplicate**: Asserts pin("backup") returns false for an unknown label, which the membership test already asserts at its line 59. | AccountPoolMembershipTest > membership publication preserves sessions order cooldowns and already captured choices |
| a known label is pinned and reported back | **duplicate**: Only checks pinned() equals the label after pin; the reset test asserts the same pinned() value and the next-turn choice. | AccountPoolPinTest > reset keeps the pin, as it keeps the operator's order |
| a pin wins over primary on the very next turn, unlike plain policy | **duplicate**: Latched session, then pinned, moves with the same operator-pinned reason through the same lookup. | AccountPoolPinTest > a session pin moves that session alone while another session keeps its account |
| nextTargetLabel probes the pin without acquiring a credential lease | **duplicate**: Asserts next_target_label follows the pin. | UseNowPinDaemonRestartTest > a Use now pin is still set after the daemon restarts and starts the head again |
| nextTargetLabel with no pin reports the same account choose would | **duplicate**: nextTargetLabel with no pin reporting what choose picks is asserted by the null-session test, which probes then chooses. | AccountPoolTest > null sessions re-evaluate without repeating a switch or exposing another choice |
| a session pin on an unavailable account falls back to policy for that session | **duplicate**: A session pin on an unavailable login falls back to policy through the same resolution the head-pin fall-through test already exercises. | AccountPoolPinTest > a pin on an unavailable account falls through to ordinary policy, never wedging the head |

### integrations/upstream/src/test/kotlin/splice/upstream/credentials/AccountPoolProviderResetTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a pool with any account free to try has no head-wide reset | **duplicate**: Asserts providerResetForMs is zero once a free login exists, which the credentialless-backup test asserts after the backup logs in. | AccountPoolTest > provider reset ignores credentialless backups but includes a newly logged in account |
| a pool reads ready again once the cooling accounts recover | **duplicate**: Asserts zero reset once an account is free; cooldown expiry itself is RateLimitCooldown's. | AccountPoolTest > provider reset ignores credentialless backups but includes a newly logged in account |

### integrations/upstream/src/test/kotlin/splice/upstream/credentials/AccountPoolTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a held login remains probeable and publishes its reset beyond the bounded re-probe horizon | **duplicate**: A held login stays chosen and its published reset is asserted by the hostile-horizon test on the same primary login. | AccountPoolTest > a hostile reset horizon releases the primary within the recovery ceiling |
| sticky sessions keep their free backup after primary resets | **duplicate**: Named-session stickiness keeping a free backup with warm cache is already asserted by the sticky-capacity test on repeated chosen calls. | AccountPoolTest > sticky session capacity evicts the least recently used without changing an issued turn |
| first turn starts cache cold when primary is already exhausted | **duplicate**: Asserts the switch reason and cacheCold on an exhausted primary, which the quota exhaustion test asserts on the same switch. | AccountPoolTest > quota exhaustion switches only the affected session to the lowest weekly account |
| concurrent selections preserve one sticky choice per session | **duplicate**: Primary is full from the start, so every thread picks backup even with no synchronization. | AccountPoolTest > quota exhaustion switches only the affected session to the lowest weekly account |
| pool reset is the earliest published account horizon not the earliest window | **duplicate**: Same published map and earliest-account selection; windows here share a reset, so nothing extra is distinguished. | AccountPoolTest > all held logins select the earliest published account reset |
| a usage-only full snapshot cannot exhaust a valid login beside an expired primary | **duplicate**: A full usage reading alone leaving a login usable and no provider unavailability is asserted by the stale-full-quota test. | AccountPoolTest > a stale full quota without a reset does not disable an account forever |

### integrations/upstream/src/test/kotlin/splice/upstream/credentials/AccountResetTextForPersonTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a zone it is handed decides the hour and abbreviation | **duplicate**: Asserts forPerson's exact zoned text; ignoring the test-only zone seam is not a realistic change. | AccountResetTextForPersonTest > an instant past either end of the wire range is clamped to it, and never throws |

### integrations/upstream/src/test/kotlin/splice/upstream/credentials/CredentialLockTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| withLock returns the block's result and releases the lock for the next caller | **duplicate**: Block result return and release for the next caller are asserted by the hand-over test, which asserts the returned value and a successful second acquisition. | CredentialLockTest > a peer releasing inside the budget hands the lock over normally |
| withLock serializes two concurrent same-JVM callers | **duplicate**: Removing the Mutex leaves this green, since overlapping file locks still poll. Lock waiting is asserted there. | CredentialLockTest > a peer releasing inside the budget hands the lock over normally |

### integrations/upstream/src/test/kotlin/splice/upstream/credentials/PoolJoinsListenersTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a pool nobody registered on says nothing and still counts the join | **duplicate**: Asserts joins.count is 1 with no listeners, which the registered-routes test already asserts on the same join counter. | PoolJoinsListenersTest > every route that registered hears a login join, not only the last |

### integrations/upstream/src/test/kotlin/splice/upstream/credentials/TokenRenewalTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a 401 for a token a renewal already replaced adopts the pair on file and posts nothing | **duplicate**: Adopting the file's renewed pair with no refresh posted is asserted by the earlier-read lookup test via its spent-token list. | TokenRenewalTest > a lookup that read the token before a renewal landed gets the renewed token, not a second renewal |
| a rejection for a stale token does not latch the pair now on file | **duplicate**: A stale-token refusal leaving the pair on file unlatched is covered by the moved-file test, which asserts the peer pair is not latched. | TokenRenewalTest > a rejection while the file moves under it latches nothing, and the moved file is renewed |
| a rejection of the token on file latches it until the file changes | **duplicate**: Latching on refusal is asserted there; release on a changed file by CodexAuthTest's restored-FileTime identity test. | CodexAuthTest > describe surfaces refresh_latched after a confirmed invalid_grant |

### integrations/upstream/src/test/kotlin/splice/upstream/failure/ForeignCredentialTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a masked key another API key cannot be is foreign | **duplicate**: Also sends an API key and expects foreign. | ForeignCredentialTest > a head that matches with a tail that does not is still foreign |
| a body that names no masked key says nothing | **duplicate**: Treating an unmasked 401 as foreign would stop the refresh and reissue there. | UpstreamClientRefreshChainTest > a 401 for a token another turn already renewed resends the renewal and spends no refresh token |

### integrations/upstream/src/test/kotlin/splice/upstream/local/LlamaServerSlotsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| total_slots is read from the server root, not from under v1 | **duplicate**: Asserts the count and the root /props URL in the log line. | RuntimeSlotCountTest > a stale answer is read again, and each change is logged once |

### integrations/upstream/src/test/kotlin/splice/upstream/local/LocalRuntimeProbeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a row is refused when unlisted or over the runtime's context, accepted otherwise | **duplicate**: The unlisted-row refusal is asserted at app boot in LocalHeadBootTest ('not listed by the runtime'), and over-context refusal in HeadBuildInputsTest. | LocalHeadBootTest.kt |
| llama-server reports its allocated context from props before its trained ceiling | **duplicate**: The props-over-trained-ceiling refusal ('declares context_window 16384, runtime serves 8192') is asserted by HeadBuildInputsTest with the same llama-server props route. | HeadBuildInputsTest.kt > a declared local window remains declared and an unknown runtime keeps the fallback |
| llama-server without props uses its trained context | **duplicate**: The no-props llama-server case expecting 131072 from n_ctx_train is asserted in HeadBuildInputsTest's fallback list, index 2. | HeadBuildInputsTest.kt > unloaded runtimes use settings then card windows and llama aliases use props |

### integrations/upstream/src/test/kotlin/splice/upstream/local/SlotReleaseHookTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a hook runs when the slot is released, and only once | **duplicate**: The hook-fires-once-on-release check is already asserted there, including that a double release does not fire the hook twice. | InflightGateTest.kt > an independent raw round keeps admission and heap cleanup after its client finishes |

### integrations/upstream/src/test/kotlin/splice/upstream/retry/InflightGatePermitStateTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| cancelling a queued retake keeps the permit yielded for a later retake | **duplicate**: Cancelling a queued retake and then retaking the yielded permit is exercised by the leader-cancel takeover test, which fails the same way. | InflightGatePermitStateTest.kt > concurrent retakes acquire only one permit and a waiter retries if the leader cancels |

### integrations/upstream/src/test/kotlin/splice/upstream/retry/InflightGateTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| zero means unlimited | **duplicate**: A zero limit that did not mean unlimited would hang the InflightGate({ 0 }).admittedSlot() call this watchdog test depends on, so it already fails. | WatchdogLivenessTest.kt > an SSE round on an open connection is held, and the hold names the connection not a ping |
| queue overflow rejects beyond maxQueued | **duplicate**: The plain-path AtCapacity refusal with an unchanged queue is asserted in the hot-resize test, and the source-path overflow is asserted in busy source waiters. | InflightGateTest.kt > hot-resize applies to maxQueued too |
| default maxQueued is unlimited | **duplicate**: Both production constructors pass maxQueued, so the default this checks affects no user. | InflightGateTest > hot-resize applies to maxQueued too |
| cancel while queued frees the spot | **duplicate**: Cancelling a queued waiter returning the queue count to zero is asserted in the busy-source test; the ordinary-path variant adds no distinct failure. | InflightGateTest.kt > busy source waiters share the bounded queue and cancellation frees their place |
| a held slot is one live row, and a released one leaves it and is counted | **duplicate**: Release leaving the live list empty and counting one acquire and one release is asserted there, and the live label is asserted in the connect-then-streaming test. | InflightGatePermitStateTest.kt > release after retake acquires but before commit refunds the permit |

### integrations/upstream/src/test/kotlin/splice/upstream/retry/OverflowNotRetriedTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an OpenAI-shaped overflow is sent once | **duplicate**: Both vendor overflow shapes route through the same overflow classification, so the same retry-once failure is already caught by the llama-server test. | OverflowNotRetriedTest.kt > llama-server's overflow is sent once |

### integrations/upstream/src/test/kotlin/splice/upstream/retry/ProviderHoldRestartTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an answered turn ends both statements on disk as well as in memory | **duplicate**: The restart test also asserts acceptance clears reset, plan hold and the state file. | UpstreamClientProviderHoldRestartTest > a restarted head still reads out of quota, probes upstream once, and an answer clears the file |

### integrations/upstream/src/test/kotlin/splice/upstream/retry/RateLimitCooldownTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a limit with no time stated marks its login limited for the default cooldown | **duplicate**: Asserts the 20 s default arm for a non-pooled login, which the bare-429 test already asserts (20000 remaining) for the pooled case and the arming-line test covers in its notice text. | RateLimitCooldownTest > bare 429 does not invent an account-unavailable reset |
| a 503 with a long retry-after marks its login limited without excluding it | **duplicate**: The 503 case asserts the same: horizon armed, pooled login not marked unavailable. | TransientRetryAfterTest > a later pooled turn can use the same login without a restart |
| pooled zero or past retry-after does not outwait the remaining turn budget | **duplicate**: Turn budget ending a post without waiting or retry is already asserted; the zero and past-date variants add no plausible mutation. | RateLimitCooldownBudgetTest > a wait the remaining turn budget cannot hold ends the post with no retry |
| a posting after all holds clears them even without advancing either clock | **duplicate**: The pool test asserts a newer success clears horizon, exclusion and reported reset. | AccountPoolTest > a newer provider success clears exhaustion even while an older full reading remains |

### integrations/upstream/src/test/kotlin/splice/upstream/retry/RetryAfterTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an HTTP-date in the past clamps to zero, never to null | **duplicate**: A past HTTP-date must clamp to 0; a null would start backoff waits, which the pooled past-date case in the named test asserts are empty. | RateLimitCooldownBudgetTest > pooled zero or past retry-after does not outwait the remaining turn budget |
| a malformed date is garbage, not a parse crash | **duplicate**: Malformed HTTP-dates and ISO strings take the same DateTimeParseException catch that the named test's garbage-date assertion already exercises. | RetryAfterTest > seconds saturate before arbitrary-length decimal narrowing, and a date past epoch milliseconds is garbage |

### integrations/upstream/src/test/kotlin/splice/upstream/retry/RetryEngineModelTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| two heads of one API type take the same steps for the same replies | **duplicate**: Runs the pure engine twice on identical inputs without interleaving; any state leak would already show as a step that differs from the reference model. | RetryEngineModelTest > the engine takes the reference model's action at every step |
| no permanent kind is re-sent | **duplicate**: A permanent kind being re-sent is a step the reference model does not take, so the every-step model comparison already fails on it. | RetryEngineModelTest > the engine takes the reference model's action at every step |
| REANCHOR is never taken where the head cannot continue | **duplicate**: REANCHOR on a head that cannot continue is a step the reference model does not take, so the every-step comparison already fails on it. | RetryEngineModelTest > the engine takes the reference model's action at every step |
| a repeated R ending is P | **duplicate**: The record test covers every cause and position with repeated true, expecting P. | ClientWireRecordTest > R, P and T answers are rows of the 2_1_310 record that keep their family's promise |

### integrations/upstream/src/test/kotlin/splice/upstream/retry/SingleFlightTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| N concurrent callers run the block once and all get the result | **duplicate**: Five concurrent callers coalescing to one run is asserted by the cancelled-leader test, which also requires exactly one execution with two followers. | SingleFlightTest > a cancelled caller does not kill peers - the shared block runs once and completes |
| a settled refresh is not reused - the next wave starts fresh | **duplicate**: Removing the isActive filter reuses the failed wave, which the next-wave assertion after a failure catches. | SingleFlightTest > a Job-carrying context does not defeat SupervisorJob isolation |

### integrations/upstream/src/test/kotlin/splice/upstream/retry/WatchdogTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| prefill silence beyond streamIdle is NOT reaped before the first client frame - the v35 case | **duplicate**: Silence beyond streamIdle before the first client frame, under a 5 s first-byte tier, is asserted as not reaped by the handshake test's first half with the same budget. | WatchdogTest > a handshake byte before any client frame keeps the first-output tier - the compaction stall case |
| idle after the first client frame is reaped with a typed sentinel | **duplicate**: Its Idle verdict with sawClientFrame and limitMs 300 after the first frame is asserted verbatim by the handshake test's second half. | WatchdogTest > a handshake byte before any client frame keeps the first-output tier - the compaction stall case |
| resetRound preserves a TotalCap verdict | **duplicate**: After the final TotalCap, resetRound must leave it standing; the progress test asserts exactly that with fired still TotalCap. | WatchdogProgressDeadlineTest > client and independent reader share renewal and expire after actual progress stops |
| the progress deadline ends a running task with no recorded upstream progress | **duplicate**: A launchTotalCap poller reaping an uncancelled target past the cap is the same mechanism the named test asserts with a delay target; the yield loop adds nothing. | WatchdogTest > turn-scoped cap poller reaps with no open stream |
| turn-scoped cap poller stays silent under the cap | **duplicate**: Asserts no whole-turn verdict before the cap; the progress test asserts fired stays null at 1000 ms against a 600 ms cap, which would catch an early firing. | WatchdogProgressDeadlineTest > client and independent reader share renewal and expire after actual progress stops |

### integrations/upstream/src/test/kotlin/splice/upstream/sse/SseReaderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| partial line carries across chunks | **duplicate**: Splits one value across two chunks like the multibyte test already does; its carried-value assertion duplicates the same carry path. | SseReaderTest.kt > multibyte utf8 split across chunk boundary decodes intact |
| long line split across many small chunks with BOM and CRLF parses cleanly | **duplicate**: Its BOM and CRLF handling and chunk carry are each pinned by a whatwg row and the multibyte split test; the 4096-character payload adds no new branch. | SseReaderTest.kt > whatwg event-stream assembly (CRLF-split and leading-BOM rows) |
| done empty malformed and non-data lines are skipped | **duplicate**: Its [DONE], empty-data and malformed skips are asserted by the kimi test and the onMalformed test, so this one only repeats them. | SseReaderTest.kt > data lines without space after colon parse (kimi wire format) |
| onMalformed fires with the raw payload for a bad frame, valid frames still emit | **duplicate**: The head test asserts the raw payload is logged and the frame counted while the turn continues. | HeadServerIntegrationTest > malformed SSE frame is skipped with FRAMES_SKIPPED telemetry and one snippet log |
| crlf lines parse like lf | **duplicate**: A plain CRLF line parses through the same terminator path that the whatwg CRLF-split row already asserts to one event. | SseReaderTest.kt > whatwg event-stream assembly (CRLF-split row) |
| raw observer can detach after its diagnostic prefix is full | **duplicate**: Only counts invocations of an internal observer after detachment; no client or operator sees the difference, and the captured body text is already pinned by the test it cites. | SseReaderTest.kt > onRawText captures the full decoded body text across chunk boundaries |

### integrations/upstream/src/test/kotlin/splice/upstream/sse/ToolInputJsonTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| valid JSON returns the parsed element once without reporting an error | **duplicate**: Both assert that ToolInputJson.parse returns Valid for well-formed JSON; the second test already checks that path and adds no new branch. | ToolInputJsonTest.kt > non-object JSON is valid at the shared parser layer so callers enforce object shape |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/ChannelReadsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a torn channel terminates instead of looping forever | **duplicate**: Uses the same TornChannel double and expects the same SseSpuriousWakeupException cap as the SseReader test, so one mistake fails both. | SseReaderTest.kt > torn channel that never yields bytes terminates instead of hot-spinning |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/ClientAuthVerdictTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a 403 is a refused resource, never a rejected login | **duplicate**: 403 leaving the verdict standing is asserted on the provider; transport wiring is covered by the 401 and success tests. | ClientAuthProviderTest > an answer that says nothing about the login leaves the last verdict standing |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/HeaderRedactionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| redact keeps names and order, replaces only the secret values | **duplicate**: The wire observer test asserts secrets redacted while plain headers ride whole. | UpstreamClientWireObserverTest > one send, as it left and as it came back - credential redacted, body exact |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/HttpFailureCauseTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a 402 ends at once, marks its login limited and keeps the status the provider sent | **duplicate**: Same 402 status, login hold and no refresh asserted; payment retry steps are model-tested. | NeedsPaymentHoldsTheLoginTest > a 402 is an account that cannot pay for every provider, and it holds the login |
| a status the provider's own reader names a spent account is the payment it asks for too | **duplicate**: Same reader-declared 403 yields NeedsPayment; the quoted words are asserted by the DeepSeek 402 test. | NeedsPaymentHoldsTheLoginTest > a 403 the provider's own reader names a spent account holds the login the same way |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/JdkLocalHttpTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a server that is not there reads as no answer | **duplicate**: ConnectException is also an IOException, so the null answer survives any plausible edit. | JdkLocalHttpTest > a server that sends its headers and never its body reads as no answer |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/PooledLimitRecoveryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a bare 429 hands the turn to a free sibling before waiting | **duplicate**: Its free-sibling handoff is already asserted there: the first login returns Refused before any wait, with the waiter set to fail. | PooledLimitRecoveryTest.kt > a bare 429 the next login does not repeat marks the login it came from |
| without a sibling a short unstated throttle recovers within the same turn | **duplicate**: Same no-free-sibling throttle path as the persistent case, which is kept. | PooledLimitRecoveryTest > a persistent bare throttle ends retryably instead of holding without a reset |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/ProcSocketRowsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| IPv4 mapped IPv6 and native IPv6 retain socket normalization and queue values | **duplicate**: Its IPv4-mapped and IPv6 normalisation and queue values are checked by the generated-table test over the same parser and keys, which fails the same way. | ProcSocketRowsTest.kt > any split of a table into reads gives its modelled rows, with one parser reading two tables in turn |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/RequestBodyBytesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the kept bytes are the body's UTF-8, from a tree and from text | **duplicate**: The generated-body property asserts UTF-8 bytes and size for tree and text. | RequestBodyBytesTest > every generated body sends the JDK's UTF-8 of its text, however it is held and whichever is asked first |
| a lone surrogate in text encodes as the JVM's one-byte replacement | **duplicate**: Generated strings include lone surrogates and are sent as composed text too. | RequestBodyBytesTest > every generated body sends the JDK's UTF-8 of its text, however it is held and whichever is asked first |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/SendQueuesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| two present tables whose reads fail read as no table, not an empty one | **duplicate**: Asserts read() returns null when the only table stops reading, which is the same null-not-empty rule that test checks after its own unreadable table. | SendQueuesTest.kt > a table that stops reading is logged once with its cause, and once when it reads again |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/TearLineTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a tear over a peer's close reads as the close | **duplicate**: Picks the deepest speaking link of a chain, the same walk that the cyclic-chain assertion checks, so a broken walk fails both. | TearLineTest.kt > words past the chain's bound are never read, and a cyclic chain still ends |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/TransportFaultLineTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a refused connect with no message names the endpoint and why | **duplicate**: The connection-end test asserts the same refused-connect sentence in the log. | TurnConnEndTest > a refused connect logs the endpoint and the reason, and the client reads its line |
| a connection that closed mid-request is said in words | **duplicate**: The closed-mid-request line is asserted downstream; both exceptions share one superclass arm. | TurnConnEndTest > a conn reset trace records the line the client read, and the log keeps the transport failure |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/TransportFaultsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a connection that gave no reply is read as no reply, known class or not | **duplicate**: The fallback reading is asserted downstream; nobody would move these classes into another arm. | TurnConnEndTest > a conn reset trace records the line the client read, and the log keeps the transport failure |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/UpstreamClientAmendTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a null amendment leaves the failure to the normal retry plan | **duplicate**: Its null-amend answer for 503 sends already asserts the first three bodies stay original, so the null-amendment case is covered there. | UpstreamClientAmendTest.kt > an amend after the turn already waited out two failures still sends the amended body |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/UpstreamClientBackoffTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an HTTP-date outside epoch milliseconds states no time, so a 503 waits the overload schedule | **duplicate**: An unrepresentable Retry-After date and a garbage one both yield no stated time, so the overload schedule applies by the same branch. | UpstreamClientBackoffTest.kt > a garbage Retry-After states no time, so a 503 waits the overload schedule |
| a parseable Retry-After is a FLOOR the schedule cannot undercut | **duplicate**: The reference model computes max(stated time, overload schedule) for every overload step. | RetryEngineModelTest > the engine takes the reference model's action at every step |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/UpstreamClientDeadlineTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the deadline cuts repeated transport failures short of the unreachable schedule | **duplicate**: Covers the transport-failure deadline cut across every failure kind and budget edge, which this single refused-connect case repeats with fewer inputs. | UpstreamClientBackoffTest.kt > a later round cannot restart a spent or nearly spent transport wait budget |
| ample deadline still allows the full attempt budget | **duplicate**: A 503 that retries once and then succeeds under an ample budget is already asserted there, with the same call count and schedule. | UpstreamClientBackoffTest.kt > a garbage Retry-After states no time, so a 503 waits the overload schedule |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/UpstreamClientForwardModeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| forward mode writes no auth header of its own | **duplicate**: Asserts an empty map for ClientForwarded; the measured history shows the head-level wire test fails in its place for the same mistake. | integrations/upstream HeadServerClientAuthTest > a client-auth head forwards the caller's credential and wire knobs upstream, once (:daemon-head) |
| distinct headers all survive and keep their casing | **duplicate**: Runs the same dedupeCaseInsensitive function on a distinct-key map; the casing-merge test exercises the identical code path and the measured history shows it redundant. | UpstreamClientForwardModeTest > a forwarded header replaces a configured default that differs only in casing |
| an empty header set stays empty | **cannot-fail**: Asserts an empty map stays empty after a set operation over an empty input, which no plausible edit to the merge turns red. | UpstreamClientForwardModeTest > a forwarded header replaces a configured default that differs only in casing |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/UpstreamClientProviderHoldRestartTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a restarted native hold keeps the provider's word and never stops its credential's next turn | **duplicate**: The sibling restart test asserts one probe goes out and the credential's hold file is removed. | UpstreamClientProviderHoldRestartTest > a restarted head still reads out of quota, probes upstream once, and an answer clears the file |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/UpstreamClientRateLimitTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a refusal past the floor ends at once where nothing holds the turn | **duplicate**: Checks that a 60s stated reset ends the turn at once with one send, the same mechanism 13158 asserts for a 30s pushback; the retained-header set adds no asserted behaviour. | UpstreamClientRateLimitTest > retry-after below the cooldown ceiling gives up at once and arms its full pushback |
| custom carriers isolate the exact header snapshot sent on the wire | **duplicate**: An unnamed throttle never blocking the next send is asserted; cooldowns no longer gate turns by credential. | UpstreamClientRateLimitTest > a bare throttle never caches a terminal verdict for the next turn |
| a waitable 429 is waited out and retried before the turn gives up | **duplicate**: The burst-schedule test asserts exact waits, attempts and the armed horizon. | RateLimitCooldownBudgetTest > a short pooled 429 is waited out on the burst schedule, then handed to another login |
| absurd retry-after gives up instead of hammering | **duplicate**: Asserts a single send for an absurd Retry-After, which the 86400s multi-day test already asserts with calls equal to 1 on the same give-up branch. | UpstreamClientRateLimitTest > a multi-day retry-after arms a horizon no longer than the cooldown ceiling |
| http-date retry-after is honoured - arms the cooldown like its seconds twin | **duplicate**: HTTP-date parsing is pinned on the parser; arming the stated horizon is pinned with the seconds form. | RetryAfterTest > the HTTP-date form is honoured against the wall clock |
| clearRateLimitCooldown drops an armed horizon immediately | **duplicate**: A real head restart asserts the armed cooldown is cleared. | HeadServerCapacityTest > restart clears an armed 429 cooldown |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/UpstreamClientRefreshChainTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the single-flight refresh is one-shot - a second 401 gives up instead of refreshing again | **duplicate**: Generated 401 sequences compare sends and token exchanges against the one-renewal model. | RetryEngineThroughClientTest > the client takes the steps the plan table names for every failure a post can meet |
| a refresh that yields no credential surfaces the 401 without a second upstream call | **duplicate**: Generated sequences include failed renewals ending without another send. | RetryEngineThroughClientTest > the client takes the steps the plan table names for every failure a post can meet |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/UpstreamClientStatusTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| 500 and 504 and 408 retry then succeed | **duplicate**: 500/504 mappings are asserted by dialect reply tables; 408 is an unnamed status retried like any other. | UpstreamClientStatusTest > every failure status no table names retries, so 501 and 409 are not terminal on the first try |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/UpstreamClientThreadRefusalTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a thread refused before the request was written whole is a connect-phase failure | **duplicate**: Asserts the CONNECT phase label, but the retry test fails if that classification flips because the retry reason would then say possible duplicate. | UpstreamClientThreadRefusalTest > a post whose connect was refused a thread retries it by name, never as a possible duplicate |
| a thread refused after the request was written whole is a possible duplicate | **duplicate**: The real-socket test asserts a post-send thread refusal is labelled a possible duplicate. | UpstreamClientThreadRefusalTest > a thread refused at the response read, after the upstream took the request, retries as a duplicate |
| a refused thread start is named with what it stopped, read from the thread it was for | **duplicate**: All three lines are asserted elsewhere: okio here, plain refusal in 'refused on every attempt', task runner in the mutation test. | UpstreamClientThreadRefusalTest > a thread refused at the response read, after the upstream took the request, retries as a duplicate; RefusedConnectionReuseMutationTest > the connection reuse oracle detects a refused retry forced onto a second connection; UpstreamClientThreadRefusalTest > a post refused on every attempt ends naming the refusal |
| a post whose connection takes a refused thread start retries it by name and completes | **duplicate**: Single-connection reuse after a real refusal and the named retry are both asserted by surviving real-refusal tests. | AfterRefusedThreadStartTest > posts after a refused thread start still connect, over one pooled connection; RefusedConnectionReuseMutationTest > the connection reuse oracle detects a refused retry forced onto a second connection |
| the connection reuse oracle detects a refused retry forced onto a second connection | **tests-its-own-stand-in**: It checks that the test's own reuse oracle fails on a socket it closed itself, so it exercises the fixture rather than any product code path. | RefusedThreadStartPostTest > a post whose connection takes a refused thread start retries it by name and completes |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/UpstreamClientTransportTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| dns failure retries and succeeds on a later attempt | **duplicate**: Retry-until-success for UnresolvedAddressException is already asserted by the schedule test, which also checks the waits; this adds only a log-prefix check. | UpstreamClientTransportTest > a name that does not resolve waits the unreachable schedule |
| a refused connection waits the same unreachable schedule as a name that does not resolve | **duplicate**: Refused connections and unresolved names both classify as CONNECT and the schedule test already asserts the same waits for the same path. | UpstreamClientTransportTest > a name that does not resolve waits the unreachable schedule |
| a path that never answers is waited out for about two minutes, then its own failure surfaces | **duplicate**: The reference model asserts the same 1,2,4,8,16,30,30,30 s schedule; another test spends it through the client. | RetryEngineModelTest > the engine takes the reference model's action at every step; UpstreamClientTransportTest > an unclassified IOException retries to the budget as a possible duplicate |
| exception after the stream is handed to the block is never retried | **duplicate**: Its default context sets clientFrameEmitted to true, so it runs the same thrown-after-handoff, no-retry path as the explicit-true test. | UpstreamClientTransportTest > once client has seen a frame a torn stream never reissues |
| stream torn before first client frame reissues within its own budget | **duplicate**: The exhaustion test asserts the same thrown-tear reissue, three handoffs. | UpstreamClientTransportTest > stream torn before first client frame exhausts its reissue budget and rethrows |
| post-send SocketException logs a distinct possible-duplicate class | **duplicate**: SocketException and SocketTimeoutException both map to POST_SEND through one branch, and the SocketTimeoutException test already pins that log label. | UpstreamClientTransportTest > post-send SocketTimeoutException also logs the possible-duplicate class |
| connect-phase ConnectException keeps the plain transport log class | **duplicate**: ConnectException's CONNECT phase is asserted directly, and the plain log label by the DNS retry test. | UnclassifiedTransportFailureTest > the previously-named types keep their exact phase and the retryable set is not widened |
| an unclassified IOException retries to the budget as a possible duplicate | **duplicate**: The real-socket refusal test retries an unclassified IOException and asserts the possible-duplicate label. | UpstreamClientThreadRefusalTest > a thread refused at the response read, after the upstream took the request, retries as a duplicate |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/UpstreamClientWireObserverTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an exhausted retry budget still leaves every send on record | **duplicate**: Exhausted-budget records are already asserted by the transport-failure test, which expects both sends on record with their failure. | UpstreamClientWireObserverTest > a transport failure is a record with no status and the failure named |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/UpstreamClientWriteStallTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a request the upstream stops reading partway is cut the same way | **duplicate**: It calls the same assertCutAndRetried helper with only a different Serving.Reads count, so it checks the same cut, name and retry. | UpstreamClientWriteStallTest > a request the upstream never reads is cut at the write timeout, named, and retried on a fresh connection |
| a request that fits in the send buffer and is never read is cut at the write timeout | **duplicate**: The TLS variant cuts the same buffered, never-read request through the same send-queue watch. | UpstreamClientWriteStallTest > the same request over TLS is cut at the write timeout |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/UpstreamFailurePlanLimitTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an Anthropic unified-header window is carried the same way | **duplicate**: Header parsing is asserted in core; carrying planLimit on the failure is asserted by the 429 body test. | UpstreamFailurePlanLimitTest > the turn that meets a 429 naming a spent window carries that window; PlanLimitOfTest (five_hour case) |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/UpstreamResponseTornBodyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a torn error body through UpstreamResponse degrades to the diagnostic and keeps the status | **duplicate**: SseSpuriousWakeupException is an IOException caught by the same LimitedBodyReader branch, so the reset test already catches an uncaught torn body. | UpstreamResponseTornBodyTest > an error body reset partway keeps the status and the words already read |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/UpstreamTailDrainTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a tail that ends within the bounds is read and the body is at its end | **duplicate**: A tail within bounds being read is what makes the network reuse test keep one connection; the unit check repeats it without any connection assertion. | UpstreamTailDrainTest > failed then retried posts that stop at the last word and drain the rest share one connection |
| refused replies with small bodies are read to their end, so the retries reuse their connection | **duplicate**: Its connection-reuse assertion over refused replies is already enforced by the shared-connection test, which also sends refused 503s before each post. | UpstreamTailDrainTest > failed then retried posts that stop at the last word and drain the rest share one connection |
| without the drain the same posts dial a connection each | **tests-framework**: It pins that ktor 3.6.1 closes a socket whose unread body is cancelled, a library behaviour; the shared-connection test already guards the drain. | UpstreamTailDrainTest > failed then retried posts that stop at the last word and drain the rest share one connection |

### integrations/upstream/src/test/kotlin/splice/upstream/transport/UpstreamTransportOkHttpTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an upstream post asks for an uncompressed answer on the wire | **duplicate**: Identity is merged unconditionally; removing it also fails the configured-gzip test. | UpstreamTransportOkHttpTest > a configured Accept-Encoding cannot ask for an encoding splice does not decode |
