# Deleted tests: integrations-codemode-bridge (102)

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/ActiveOwnerSideRequestTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a real callback resumes after an earlier completed rewrite | **duplicate**: It only resumes a parked callback and checks the cell advanced to 2, which the side-request test does at its end with the same assertions. | ActiveOwnerSideRequestTest > a same-key side request without callbacks leaves the later script parked |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/BackendCodeModeOnlyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a model the backend marks code_mode_only gets exec with code_mode_models unset | **duplicate**: Its only assertion, a backend-marked model getting exec with no operator list, is repeated with the same builder and model in the refreshed-roster test, which fails for the same mistake. | BackendCodeModeOnlyTest.kt > the port is read each turn, so a refreshed roster reaches the next turn of a builder already built |
| a hidden model the backend leaves out of its list reaches code mode only by code_mode_models | **duplicate**: Unmarked model gets no exec, and a listed unmarked model does; this repeats both. | BackendCodeModeOnlyTest > a model the list names but the backend does not mark still does |
| no backend list known leaves the operator's list alone, and an empty one leaves no model | **duplicate**: Its operator-list-only positive case is asserted by the unmarked-list test, and its empty-roster negative case is asserted by the final step of the refreshed-roster test. | BackendCodeModeOnlyTest.kt > a model the list names but the backend does not mark still does; BackendCodeModeOnlyTest > the port is read each turn, so a refreshed roster reaches the next turn of a builder already built |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/BranchConversationTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| two branches of one conversation run their turns at once | **duplicate**: The history test holds the main branch open and asserts the side branch completed meanwhile. | BranchConversationTest > each branch's script resumes on its own branch's history |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/ClientScriptsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a call the person refused is answered in the client's words | **duplicate**: Refusal text is not special; client words passing through when no output is held is asserted elsewhere. | ClientScriptsTest > an output the conversation keeps sending outlives a day, and one it dropped does not |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeAcknowledgedReplayTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| acknowledged replay still distinguishes a new user message | **duplicate**: New client content interrupting a waiting script is asserted end to end; acknowledged-boundary errors also hit the native-item test. | CodexCodeModeActiveInterruptionTest > additional content interrupts incomplete active batches without advancing |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeCanonicalOrderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a later root keeps the older posted permutation instead of recapturing admission order | **duplicate**: Calls the same assertCaptured helper with the same olderPostedOrder=true fixture that the retained-payload test uses, so a permutation regression fails there too. | CodeModeCanonicalOrderTest > identical captured payloads at distinct bundle witnesses retain both occurrences |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeCarryForwardTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| after the single file is gone a corrupt file drops only its conversation | **duplicate**: Corrupt per-conversation files are already exercised by the sibling test, which also checks the other conversations are restored from the single file. | CodeModeCarryForwardTest > a file that does not read back does not keep the single file's copy of its conversation out |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeCellLeaseTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a forward wall clock jump does not expire a parked cell | **duplicate**: A wall-clock-based lease would fail the backward-jump test too, so the forward-jump check adds no failure mode the other test lacks. | CodeModeCellLeaseTest > a backward wall clock jump does not extend the monotonic idle lease |
| a completed predecessor lease does not block the next model engine | **duplicate**: Asserts that add succeeds for a next key while a predecessor lease is held, which the sibling test already checks; the completion-specific case is not distinct. | CodeModeCellLeaseTest > a new model key admits independently without displacing an executing engine |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeClearedCallbackHistoryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a verified cleared callback goes out as the client's call with the cleared text | **duplicate**: The single-callback case of the chain test, which already runs the same verified-clear wire check with and without a restart. | CodeModeClearedCallbackChainTest > several cleared accepted callbacks go out as the client's tool calls with the cleared text |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeClientContextsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a measured round passes through untouched | **duplicate**: Only asserts that a measured outcome is returned by identity, which the sibling test exercises by reporting measured rounds before checking the carried context. | CodeModeClientContextsTest > a step that measured nothing carries the newest measured context, and its own usage stays zero |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeContinuityPhaseTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the preface code mode records is the item the client replays for it | **duplicate**: Compares the recorded item to the replay string directly; a mismatched phase would duplicate the preface and fail the sibling's upstream count of one. | CodeModeContinuityPhaseTest > a finished script's preface is placed once and its result goes back to it |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeContinuityRetentionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a forged captured native payload cannot be healed by retaining a response | **duplicate**: Makes the same forged-payload restoreBaseline rejection assertion that the sibling test already makes on a larger fixture. | CodeModeContinuityRetentionTest > a rejected capture leaves an ordinary record outside its native span canonical |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeConversationFilesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a newer generation of the same conversation cannot be overwritten by an older write | **duplicate**: Asserts an older write must not overwrite a newer generation on disk, which the newer-snapshot test checks too: its final disk-equals-newest assertion fails under the same overwrite. | CodeModeConversationFilesTest > a newer snapshot equal to disk still waits behind the older pending generation |
| a restart restores every conversation whole | **duplicate**: Its restart-restores-all check of alpha, beta and gamma repeats the restart reads in the parallel-admission and byte-pressure restart tests, which fail on the same lost-record mistake. | CodeModeConversationFilesTest > parallel admissions of the same conversation both survive a restart |
| each conversation is one file named by the hash of its key, and no key is in a name | **duplicate**: Other store tests locate files by nameOf(key), so any change to hashed naming fails them. | CodeModeStoreLayoutTest > a file that holds another conversation than its name says is dropped, never loaded under the wrong name |
| a restart after a conversation went does not bring it back | **duplicate**: Restart reads only what is on disk, and the no-file test already proves an evicted conversation has no file, so a restart cannot bring it back. | CodeModeStoreLayoutTest > a conversation with no record and no marker left has no file |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeConversationRetentionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a conversation larger than the cache keeps its replay on the next turn | **duplicate**: Checks that a turn's replay survives cache trimming, the same behaviour the turn-replay test asserts with a one-byte cache, and both fail on the same eviction defect. | CodeModeConversationRetentionTest > a turn's replay remains available while another conversation fills the cache |
| restart can load an oversized conversation from its journal | **duplicate**: Restart with an oversized conversation keeps its replay, which the byte-pressure restart test also asserts for every conversation, and the same lost-replay defect fails both. | CodeModeConversationRetentionTest > byte pressure preserves every conversation across cache eviction and restart |
| a live conversation keeps every record while eighteen other conversations fill the head | **duplicate**: Asserts the live conversation keeps all records while others fill the head; the head-count test asserts the same live-conversation guarantee and fails on the same eviction bug, at 0.18s less cost. | CodeModeConversationRetentionTest > the head's count takes whole conversations, least recently used first, never the live one |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeDisposedSourceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a terminal waiting on the key cannot certify a disposed source | **duplicate**: Its disposed-source rejection checks duplicate the lost and expired billing-row checks in the parsed-after-disposal test, which fails on a certified disposed source. | CodeModeDisposedSourceTest > a terminal parsed after disposal settles only its original posting row |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeDurableValueRoundTripTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| every formerly mutable snapshot field participates in equality and copy | **types-prove-it**: Asserts that data-class fields participate in equality and copy, which the Kotlin compiler generates; no custom logic is exercised beyond the generated equals and copy. |  |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeDynamicToolsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a source history-only definition becomes callable from exec | **duplicate**: MEASURED-REDUNDANT; its history-addition case is the second case of the covering test, which asserts the same callable Late tool in exec. | CodeModeDynamicToolsTest > native tools without initial direct declarations retain their executor and callbacks |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeEmptyOpeningTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| image-only agent openings keep distinct callbacks and the existing persisted identities | **duplicate**: MEASURED-REDUNDANT; image-only and empty-text openings both reach the same no-text-hash path and assert the same persisted keys, so the covering test fails for the same mistake. | CodeModeEmptyOpeningTest > empty-text agent openings keep distinct callbacks and the existing persisted identities |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeExecWireTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| exec and the pre-V4-388 splice_exec are both this bridge's outer call | **duplicate**: MEASURED-REDUNDANT; only checks validation.outer returns null for two names, while the app runtime test drives a splice_exec custom call end to end. | CodeModeBridgeRuntimeTest.kt |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeHistoryScaleTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| interleaved branches reuse their addressed parent and never rewrite another branch | **duplicate**: MEASURED-REDUNDANT; asserts that a later write to one branch leaves another branch's sent items unchanged, which the covering restart test asserts for two branches. | CodeModeDurableRetentionTest > sibling branches retain independent durable history and output state across restart |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeItemStatusTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| complete and legacy terminal-only items retain whole-source admission | **duplicate**: Measured redundant: its complete and legacy terminal-only cases assert the same once-only execution and callback that the eager-execution test asserts, with no branch of its own. | CodeModeItemStatusTest.kt > complete and legacy items execute eagerly once even if their reader later tears |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeJournalRecoveryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| newer legacy sibling with changed conversation identity wins over journal extension preference | **duplicate**: Same newest-mtime selection between differing .json and .jsonl states; conversationId is just another differing field. | CodeModeStoreDurabilityTest > different states with equal record clocks retain the file actually written later |
| a torn final delta leaves earlier durable state readable and a retry can append | **duplicate**: Its torn text is one of the prefixes the every-prefix test reads and retries. | CodeModeJournalRecoveryTest > every prefix of a torn first delta keeps the committed checkpoint |
| a delta torn inside a multi-byte character keeps the committed checkpoint | **duplicate**: The patch variant tears inside the same UTF-8 character, through the same line reader, and checks the base survives. | CodeModeJournalRecoveryTest > a patch torn inside UTF-8 keeps its base and retry commits the complete field |
| a cell write compacts a journal that outgrew its cells while the head ran | **duplicate**: The surrogate test compacts through the identical dirtyKeys and changedRecord save and asserts the same compacted contents. | CodeModeJournalRecoveryTest > an outgrown journal holding an unpaired surrogate compacts as an append writes it |
| a new patch cell missing only defaulted source state has no complete base | **duplicate**: Legacy insertion test already rejects rows missing only an optional defaulted field (dispatch, revision), which the completeness check alone catches. | CodeModeJournalRecoveryTest > legacy insertions need no new fields but only explicit failed boot can reopen their source |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeJournalSwitchTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| with the switch off a save writes no file, and back on the next save writes one | **duplicate**: Same journaling-off early return; the live-switching test asserts disk bytes unchanged while off and written once back on. | CodeModeLiveSwitchPartialAndInterruptTest > live-switching journaling off and back on flushes dirty records and behind-memory history |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeLateContentTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a replay item nothing put there still stops the script | **duplicate**: Appends reasoning after the results and asserts the script stops, exactly as the reasoning-history test does. | CodeModeReasoningHistoryTest > reasoning the client adds after the results still stops the script |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeLoadedToolSurfaceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a tool loaded mid-conversation leaves the first item byte for byte as the turn before sent it | **duplicate**: The app-level load test asserts GPT's first item stays identical after a held-back tool is loaded. | CodeModeToolLoadTest > a tool a script found is loaded by the client before GPT reads the script, and the next script has it |
| the loaded tool stays callable from a cell | **duplicate**: Measured redundant: it only asserts that a loaded tool is callable from a cell, which the dynamic-tools executor tests already fail on in its place. | CodeModeDynamicToolsTest.kt > native tools without initial direct declarations retain their executor and callbacks |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeLockOrderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a late reader failure cannot recreate an expired record | **duplicate**: Asserts an expired record is not recreated after a late reader failure; the abandon-path test asserts the same no-resurrection outcome through interrupt, and this one is measured redundant. | CodeModeLockOrderTest > abandoning an expired owner cannot journal its interruption completion back into the store |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeNamespaceSurfaceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a flat list and its grouped form produce the same surface | **duplicate**: Flat input producing a grouped exec and wait surface is already asserted; grouped input has its own surviving test. | CodeModeDynamicToolsTest > native execution replaces direct allowed tools with the caller's outer choice |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeNativeAnchorTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a missing older opaque anchor does not abandon unchanged native client history | **duplicate**: Asserts an unchanged native with a missing older anchor restores with no error and one copy; the adjacent claim test checks the same restore-without-error outcome and is not measured as lost. | CodeModeNativeAnchorTest > duplicated canonical prose does not shift a later unchanged native out of its claim |
| an absent native with a retired prior anchor restores before its following stable item | **duplicate**: Restores an absent native before a following stable item with a retired prior anchor; the multiple-following-items test exercises the same placement and is measured redundant here. | CodeModeNativeAnchorTest > an absent native restores before the first of multiple following stable items |
| an absent native is not guessed when the client also removed its immediate following witness | **duplicate**: Checks a later surviving item does not substitute for a missing witness and yields the absent error; the owned-successor test asserts that same substitution refusal and is measured redundant. | CodeModeNativeAnchorTest > an owned opaque successor witnesses an absent native across an older callback expansion |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeNativeDiagnosticsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an absent native placement failure is not reported as a proven edit | **duplicate**: Asserts an absent native placement failure yields the 'could not be placed: absent' error; the owned-successor test asserts that same error text and branch, and this one is measured redundant. | CodeModeNativeAnchorTest > an owned opaque successor witnesses an absent native across an older callback expansion |
| every native branch has one pinned reason | **restates-source**: Compares a hand-copied table of branch wire names and reason strings to the enum's own reason() output, so it fails only when someone edits those lines on purpose; the strings are already asserted by the anchor tests. |  |
| a genuine extra occurrence inside a complete captured slot still reports an edit | **duplicate**: Asserts an extra native occurrence inside a complete slot reports nativeOrder; the counted-witness test asserts the same nativeOrder rejection for an extra occurrence and is measured redundant. | CodeModeNativeAnchorTest > counted native witnesses retain repeats and reject extra or reordered occurrences |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeNativeLifecycleTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a running native cell lost by restart never becomes fake completed output | **duplicate**: The reused-id test ends with the same restart-loss assertion: Failure saying source was not rerun. | CodeModeNativeLifecycleTest > a running cell lost after restart is not masked by an older completed cell with the same id |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModePoolSoakTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| six hours of the same day never refuse a script while a cell is parked | **duplicate**: Env-gated six-hour variant runs the same soak body as 9458 with more minutes; same pool-refusal assertion, so it fails for the same mistake. | CodeModePoolSoakTest.kt > two hours of seats, vanishing subagents and ended sessions never refuse a script while a cell is parked |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeReasoningArrivesOnceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a round's reasoning in the client's history and in the record is emitted once before the callback | **duplicate**: Asserts the same once-emission of a round's reasoning as 9468 with a simpler history and no context message; 9468 fails for the same mistake. | CodeModeReasoningArrivesOnceTest.kt > a round's reasoning in the client's history and in the record is emitted once past a context message |
| a record with no copy in the client's history still emits its reasoning once | **duplicate**: The reload test rewrites a client history without reasoning and asserts each record's reasoning is emitted. | CodeModeReplayGrowthTest > records reloaded without their stored copies post the body they posted with them |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeReasoningHistoryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| reasoning from an earlier tool call is history, and the script finishes with its results | **duplicate**: Happy-path reasoning-as-history check whose assertions (script gets both results, advances equal 2) are a strict subset of 9472, which also checks the same flow. | CodeModeReasoningHistoryTest.kt > a system message after the results waits for the output in a history with reasoning |
| a system message with a call unanswered still stops the script in a history with reasoning | **duplicate**: Unanswered call plus system message stopping the script is asserted by the late-content parameterized test. | CodeModeLateContentTest > a callback still unanswered when content arrives stops the script there |
| reasoning right where the script started is new content, not history | **duplicate**: Tail-start new-content check without a preface; 9477 runs the same reasoning-at-tail-start assertion with the preface present and fails for the same mistake. | CodeModeReasoningHistoryTest.kt > reasoning nothing recorded before the script's preface is new content |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeReplayGrowthTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| scripts captured from splice's own posts keep each reasoning item once | **duplicate**: The reload test drives the same capture loop with doubled segments and asserts one reasoning item per record; duplication growth fails it. | CodeModeReplayGrowthTest > records reloaded without their stored copies post the body they posted with them |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeResponseBatchTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| two completed exec items preserve both raw calls before either native result | **duplicate**: Two completed exec items with raw calls before results is asserted again by 9490 with the same assertNativeBatch helper and the same callback-free host, so 9490 fails for the same mistake. | CodeModeResponseBatchTest.kt > terminal only transport drains two exec items before posting another model request |
| callback blocked first exec retains and later dispatches the second sealed source | **duplicate**: Same callback-blocked first exec, later second source, and native batch assertion. | CodeModeResponseBatchTest > an unfinished earlier item cannot block the first completed exec callback |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeRetireHandOverTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a script finished before the restart is in that conversation's next request to the next daemon | **duplicate**: The active-hold test also has the next daemon post an idle conversation's finished script. | CodeModeRetireHandOverTest > next daemon waits on active hold while serving idle conversations immediately |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeRoundAllocationTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| one encoder preserves every anchor in the same 420 item allocation history | **duplicate**: Per-item digest equality over the same prefix items is asserted by 9504 through InputDigest.hex and hexItems on a superset of inputs, so 9504 fails for the same mistake. | CodeModeRoundAllocationTest.kt > reused digest scratch retains escapes scalars and item boundaries |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeSealedStartupFailureTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| failure after item sealing but before startup entry does not revoke the accepted whole source | **duplicate**: Flagged MEASURED-REDUNDANT; its late-failure-after-complete source read is already exercised by the sealed-item test where provider failure wins worker scheduling. | CodeModeSealedStartupFailureTest > a sealed item retains its effect and owned callbacks when provider failure wins worker scheduling |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeStreamDurabilityTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| producer deltas stay unexecutable until the whole item is durable | **duplicate**: Flagged MEASURED-REDUNDANT; its check that a streamed producer delta is unexecutable until completion is asserted by the cursor and refused-save tests. | CodeModeStreamDurabilityTest > a refused whole item save keeps source unexecutable until its durable retry; CodeModeSourceCursorCertificationTest > a cursor reads only a completed whole item |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeUpstreamPostTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a redirectable round post keeps its perf record through the code-mode wrapper | **duplicate**: Only checks the perf object identity on a redirectable wrapper; the same wrapping is cast-checked in 9581 and perf-checked for plain posts in 9580. | CodeModeUpstreamPostTest > a post that takes trees is handed the round's own tree, both ways it posts |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeUsageObservationTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a consumed source owns no missing bill beside the next posted request | **duplicate**: The source-cut test takes the same no-request-prefix merge branch and asserts no missing bill or absorbed round. | CodeModeUsageObservationTest > an already counted source cut cannot become another missing final request |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodexCodeModeBridgeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| onHeadStop closes the code-mode runtime | **duplicate**: Its only assertion, that onHeadStop closes the runtime, is repeated by the first assertion of the restart test, which fails in the same way. | CodexCodeModeBridgeTest > a head restart opens a fresh runtime, so code mode survives stop then start |
| immediate history survives a later cell with dependent callbacks | **duplicate**: The generated append-only sweep mixes callback-free and multi-callback scripts and requires every one, in order, in each post. | CodeModeAppendOnlyHistoryTest > an append-only conversation keeps every script and only ever extends what GPT was sent |
| callback history keeps its position across a user turn and later cell | **duplicate**: The sweep checks script position between client messages, no nested calls, and stable prefixes. | CodeModeAppendOnlyHistoryTest > an append-only conversation keeps every script and only ever extends what GPT was sent |
| client parallel disable exposes one runtime call at a time | **duplicate**: The one-call-per-round check under disableParallel is repeated by the late-content test that drives the same disableParallel interceptor and the same single runtime advance. | CodeModeLateContentTest.kt, the disableParallel interceptor test at line 115 |
| passive sibling content before an owned result is preserved and interrupts further callbacks | **duplicate**: Sibling content before an owned result with a new instruction is the same interruption the parameterized test covers, including the no-advance and closed-cell assertions. | CodexCodeModeActiveInterruptionTest > additional content interrupts incomplete active batches without advancing |
| historical nonbridge image result passes without bridge conversion | **duplicate**: Its single assertion that a historical image body yields an armed interceptor is already made by the image-marker test on the same builder. | CodexCodeModeBridgeTest > turn builder admits an image result as an announced marker, never a refusal |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodexCodeModeCapacityTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a dead session is reaped at capacity without changing its retained history | **duplicate**: Reaping a dead session sets the same closed cell, LOST phase and session-ended log that the capacity reclaim test asserts for the same mistake. | CodexCodeModeCapacityTest > capacity reclaims a parked cell only after its session ended |
| a lost record retried with the same request continues upstream with its evidence | **duplicate**: The lost-then-retried flow it runs is the same one the worker-limit test drives, and that test asserts every callback id and the COMPLETED phase. | CodexCodeModeCapacityTest > interruption evidence past the worker text limit completes with every result |
| capacity takes a fresh unknown cell before a live one instead of refusing | **duplicate**: Unknown-before-live eviction order is asserted directly by the lease test. | CodeModeCellLeaseTest > capacity reclaims an ended session's cell first, then an unknown one, then a live one |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodexCodeModeHistoryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a completed A record cannot rewrite B's changed text result | **duplicate**: Its changed-text upstream post and no-rerun check are asserted by the divergent consumed replay test, which fails for the same mistake. | CodexCodeModeHistoryTest.kt > divergent consumed replay goes upstream without advancing and original history resumes |
| native search history absent from callbacks is restored across cell resumes | **duplicate**: Its only distinct assertion is that tool_search items stay off the wire, which the ExecWire test pins directly, as the test's own comment admits. | CodeModeExecWireTest.kt > a code-mode round posts no tool_search history, and an untouched body goes out byte for byte |
| an edited history sent again on later turns never reruns or abandons its script | **duplicate**: It repeats the single-turn fallback test three times with the same no-abandon and advance-count assertions, so one turn fails whenever three turns fail. | CodexCodeModeHistoryTest.kt > a native search ahead of a running script falls back once and the script still gets its result |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodexCodeModeInstructionsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| rebuilding an eligible request never accumulates guidance or mutates caller instructions | **duplicate**: Repeated builds of the same request comparing equal and an unmutated caller body duplicate the append test's prefix and single-section checks. | CodexCodeModeInstructionsTest.kt > eligible turns append guidance to the original developer item without moving history |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodexCodeModeLifecycleTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| completed mapping replays opaque pair after final upstream failure without rerunning source | **duplicate**: A one-cell replay after final upstream failure is the subset of the multi-cell ordered replay test, which asserts the same no-rerun and replayed-output facts. | CodexCodeModeLifecycleTest.kt > retry replays every immediate cell from a failed continuation in order |
| missing result does not consume the cell and corrected retry advances once | **duplicate**: Missing and duplicate results take the same reject-without-consuming path, and the duplicate-result test checks the same advance counts. | CodexCodeModeLifecycleTest.kt > duplicate result does not consume the cell and corrected retry advances once |
| head stop advances generation and a fresh cell starts successfully | **duplicate**: Restart then fresh script is checked more strictly by the terminal-runtime restart test. | CodexCodeModeBridgeTest > a head restart opens a fresh runtime, so code mode survives stop then start |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodexCodeModeLimitsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a result at the exact byte boundary is admitted untouched | **duplicate**: Its exact-byte-boundary admission is asserted by the upstream limits test at MAX_TEXT_BYTES/2 with assertSame, which is a stronger check. | CodeModeLimitsTest.kt > text within both limits is returned untouched |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodexCodeModeMediaTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a saved screenshot turn with oversized empty output replays the header and image once | **duplicate**: It runs the same checkReplay helper and the same header-and-image-once assertion as the caption replay test, adding only 16384 empty parts that cost 0.17s. | CodexCodeModeMediaTest.kt > a posted script with its caption stuck to the image replays both in place across restarts |
| an image result the previous daemon accepted still matches after the upgrade | **duplicate**: Document variant takes the same legacy-text comparison with no stored media. | CodexCodeModeMediaTest > a document result the previous daemon accepted still matches after the upgrade |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodexCodeModeRecoveryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| malformed JSON remains invalid journal state on the real bridge | **duplicate**: Malformed journal isolation is already asserted by the corrupt-checkpoint recovery test; this adds only a file-removal check on the real bridge. | CodeModeJournalRecoveryTest > a corrupt committed checkpoint cannot abort recovery of another conversation |
| a journal missing a required record field remains invalid on the real bridge | **duplicate**: Its MissingFieldException decode check is framework behaviour already isolated as decode corruption by the journal recovery test. | CodeModeJournalRecoveryTest > a committed patch or delta omitting expired is isolated as decode corruption at load |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodexCodeModeRetentionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an idle head's record leaves the disk within the sweep interval of its 24 hours | **duplicate**: The 24-hour boundary on a parked record is asserted by the neighbour; timer-driven disk removal by the sweep tests. | CodexCodeModeRetentionTest > closing a record's idle cell and stopping its head do not restart its 24 hours |
| a parked cell still belongs to its working session after thirty one minutes | **duplicate**: The liveness-gap test sweeps a live session's cell idle 29 minutes and requires it to remain. | CodeModeCellLeaseTest > a temporary liveness gap starts its lease after the last positive sample |
| unknown sessions lose their parked cells after the idle bound without another turn | **duplicate**: Unknown-session idle loss is asserted by the lease test; timer-driven parking by the closing-idle-cell test. | CodeModeCellLeaseTest > a backward wall clock jump does not extend the monotonic idle lease |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodexCodeModeStartupFailureTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| spawn EOF preserves the unstarted source and retries it once | **duplicate**: assertRetry wraps every non-IllegalArgument error in CodeModeStartException, so this spawn-EOF case runs the same path as the restore test. | CodexCodeModeStartupFailureTest > unstarted source retries after the bridge is restored from disk |
| spawn IO preserves the unstarted source and retries it once | **duplicate**: Spawn IO is wrapped in the test's FailingStartRuntime into the same CodeModeStartException, so it exercises the identical assertRetry path as the EOF case. | CodexCodeModeStartupFailureTest > unstarted source retries after the bridge is restored from disk |
| startup timeout preserves the unstarted source and retries it once | **duplicate**: CodeModeTimeoutException is wrapped into CodeModeStartException by FailingStartRuntime, so it reaches the same startup branch as the EOF case. | CodexCodeModeStartupFailureTest > unstarted source retries after the bridge is restored from disk |
| startup host loss preserves the unstarted source and retries it once | **duplicate**: Host loss is wrapped into CodeModeStartException by the test runtime and asserts the same outcome as the EOF retry case. | CodexCodeModeStartupFailureTest > unstarted source retries after the bridge is restored from disk |
| startup infrastructure failure preserves the unstarted source and retries it once | **duplicate**: Infrastructure failure is wrapped into CodeModeStartException by the test runtime, so it repeats the EOF retry path with no distinct branch. | CodexCodeModeStartupFailureTest > unstarted source retries after the bridge is restored from disk |
| startup runtime exception preserves the unstarted source and retries it once | **duplicate**: A runtime IllegalStateException is wrapped into CodeModeStartException by the test runtime, repeating the same assertRetry path as the EOF case. | CodexCodeModeStartupFailureTest > unstarted source retries after the bridge is restored from disk |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodexCodeModeTurnIsolationTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| hash-colliding conversation progresses while the other upstream post is blocked | **duplicate**: Its hash-collision independence is the same stripe-serialization property the overlapping-instance test fails on, and the reverse-collision twin adds nothing. | CodexCodeModeTurnIsolationTest > same session changed history can start while another instance is starting |
| reverse hash collision leaves the first conversation independent too | **duplicate**: Reverse collision checks the same no-shared-stripe property as the forward case; a stripe regression fails the overlapping-instance test the same way. | CodexCodeModeTurnIsolationTest > same session changed history can start while another instance is starting |
| another conversation in the same session never retires a parked sibling without pressure | **duplicate**: Conversation identity ignoring the conversation key would close the main cell when the subagent starts in the soak test. | CodeModePoolSoakTest > a full pool takes a live session's subagent cell before the session's own older one |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/callbacks/mcp/CodeModeMcpOwnershipTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a callback stays ordinary if its owner changes while a transport read is delayed | **duplicate**: Reconcile rejecting a changed owner is covered by the mutation table; the delayed thread adds no product lock. | CodeModeMcpOwnershipTest > evicted replaced hidden or reissued callback owners cannot authorize a completed capture lookup |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/state/CodeModeSaveBudgetTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an oversized first snapshot is refused before any durable write | **duplicate**: The retry test also refuses an oversized live snapshot through capacity.snapshot before any write. | CodeModeSaveBudgetTest > a failed save retains its retry without writing an uncharged replacement |
| a source streamed larger after its save stays charged while the saved snapshot holds the old one | **duplicate**: Its check that a streamed-larger source stays charged for both copies is also failed by the re-widen test, which asserts the same saved-plus-live charge with a stricter bound. | CodeModeSaveBudgetTest > one appended character that re-widens a Latin-1 source is charged at the new width |
| loss error is charged at stored width before a refused durable save | **duplicate**: A missing pre-save charge for the loss error would also make the refused-growth test store the long message instead of the empty fallback, so that test fails for the same mistake. | CodeModeSaveBudgetTest > refused loss error growth still closes the cell and records a terminal loss |
| a step with no delivered witness saves the bytes it always did | **duplicate**: Both restart tests read saved steps and fail if a witness-less step writes null deliveredText or deliveredNative keys. | CodeModeReplayGrowthTest > an issued step's delivered witness survives a restart and still owns the client's echo |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/stream/CodeModeFunctionOutputTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a single text item is a string including empty text | **duplicate**: The terminated-output test asserts the single-text string form. Empty single text is unreachable: a header is always prepended. | CodeModeNativeLifecycleTest > terminating a yielded cell returns native termination without executing wait as JavaScript |

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/stream/early/CodeModeEarlyWriteTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the Mac session's own script opens at its path and streams its css | **duplicate**: The randomized split test covers template literals with quotes, newlines, paths and character-sized deltas; no distinct change breaks only this sample. | CodeModeEarlyWriteTest > whatever way the script is split, the path and the whole file come out as the script wrote them |
