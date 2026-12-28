# Deleted tests: integrations-dialects-openai-responses (177)

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/ResponsesFunctionNamespaceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a lite turn's additional_tools item carries the grouped list, and a non-lite turn's tools are unchanged | **duplicate**: Asserts lite tools ride in the functions namespace; golden wire tests pin it too. | ResponsesRequestBuilderTest > gpt-5-6 lite shape - instructions and tools ride as input items |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/ResponsesRepliesPropertyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a reply no table names is Unrecognized, with clientError set for a 4xx | **duplicate**: Same shared OpenAiReplies unnamed-status rows, including the 529 rule. | ChatRepliesPropertyTest > a reply no table names is Unrecognized, with clientError set for a 4xx |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/reasoning/ReasoningCacheRestartTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a restarted daemon injects the reasoning the last one recorded, for the same session | **duplicate**: Its only assertion, the main-scope reasoning after restart, is the first assertion of the later same-opening restart test, which fails for the same mistake. | ReasoningCacheRestartTest > same-opening subagents recover only their own reasoning after a head restart |
| a conversation idle for 31 minutes still injects every round | **duplicate**: It only checks that a 31-minute idle keyed conversation still injects, which the unit test for idle non-expiry already asserts with a larger gap. | ReasoningCacheTest > a keyed conversation never expires on idle - it ends at compaction or under the bounds |
| overlapping message text is replayed once before the following reasoning | **duplicate**: Its overlapping-text replay ordering is asserted by the reverse-completion test, which checks the same client text order before the following reasoning. | ReasoningPositionRestartTest > reverse message completion preserves client text order before following reasoning |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/reasoning/ReasoningCacheTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| lookups are conversation-scoped - another conversation's identical id never resolves | **duplicate**: Asserts no cross-conversation reasoning on the path production uses. | ReasoningCacheRestartTest > two sessions with a byte-identical opening hold separate conversations |
| an ACTIVE conversation never partially expires - the prefix-stability contract | **duplicate**: Its per-round TTL check on an active conversation fails only when the idle expiry it repeats also fails, so the idle-non-expiry test catches the same mistake. | ReasoningCacheTest > a keyed conversation never expires on idle - it ends at compaction or under the bounds |
| a compacted conversation ends WHOLESALE, never half, and spares its neighbor | **duplicate**: The unit check that a compacted conversation ends wholesale and spares its neighbor is repeated end to end by the restart compaction test, which also checks disk. | ReasoningCacheRestartTest > a compaction that succeeds ends its conversation, on disk too, and spares the neighbor session |
| byte ceiling evicts whole conversations until under bound | **duplicate**: A single byte-ceiling eviction case is a subset of the multi-eviction test, which fails whenever the byte ceiling stops evicting whole conversations. | ReasoningCacheTest > one oversized put evicts as many oldest conversations as the bound requires |
| stale eviction drops the WHOLE conversation - no partial hole survives a 400 | **duplicate**: The no-partial-hole stale eviction check is asserted again by the stale 400 test, which evicts the whole conversation and checks the sibling round is gone. | StripStaleReasoningTest > a stale 400 evicts the WHOLE conversation - the body amendment stays round-scoped |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/reasoning/ReasoningCacheWriteBehindTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| while a session's reasoning record is held on the disk, its own turn and another session's turn finish | **duplicate**: Sessions finishing while another session's record is held on disk is asserted inside the sessions' act step of the clean-stop property test, which fails the same way. | ReasoningCacheWriteBehindTest > after a clean stop the next start holds exactly the rounds memory held, in order, whichever thread wrote |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/reasoning/ReasoningReplayRequestRegressionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| replay enabled retains prior reasoning when the cache is disabled | **duplicate**: Asserts replay still injects prior reasoning with the cache disabled. | ReasoningSparseTerminalReplayTest > replay on with persistence off retains actual reasoning only in session memory |
| same-opening main thread and subagents write and replay only their own reasoning | **duplicate**: Asserts main, two subagents and a new one stay isolated, through write and replay. | ReasoningCacheRestartTest > same-opening subagents recover only their own reasoning after a head restart |
| changed text under the same tool call id does not replay later reasoning | **duplicate**: Its only check is a changed text tool result under the same call id dropping later reasoning, which the covered test also asserts with a changed second text result; the image variant 10462 keeps the shared helper exercised. | ReasoningReplayRequestRegressionTest > clearing one result does not excuse changing another result in the same history |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/reasoning/ReasoningSparseTerminalOrderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| terminal only complete order and independent rounds remain usable | **duplicate**: Round separation and terminal ordering at one position are asserted through real requests in the budget test; merging rounds reddens it. | ReasoningOptionalOrderBudgetTest > optional order proof yields to reasoning without losing authoritative order across restart |
| different sparse terminal batches cannot collectively invent a complete order | **duplicate**: Same sparse-batch scenario runs end to end through provider and restart, with the same expected orders. | ReasoningSparseTerminalReplayTest > cached same round sparse retries never combine into an invented terminal order |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/reasoning/ReasoningSparseTerminalReplayTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| actual sparse terminal reasoning keeps observed order in warm and restarted requests | **duplicate**: Sparse and complete terminal ordering, warm and restarted, is asserted by the retries test; permutations by the generated order test. | ReasoningSparseTerminalReplayTest > cached same round sparse retries never combine into an invented terminal order |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/reasoning/ResponsesCompactReanchorSeamTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a compact turn is re-anchor eligible - the same policy every other round gets | **duplicate**: Returning no policy for compact turns breaks the end-to-end detached compaction re-anchor. | DetachedCompactionTearTest > a detached compaction whose upstream tears is re-anchored and its retry gets the whole answer |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/reasoning/ResponsesCompletedSchemaTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an already complete streamed schema object is delivered once when completion repeats it | **duplicate**: Suffix-versus-completion delivery of schema JSON, delivered once, is asserted by the sibling prefix case. | ResponsesCompletedSchemaTest > completed JSON repairs the buffered prefix before sparse terminal schema delivery |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/reasoning/ResponsesMessageContinuityTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| late remaining chunks reconcile with the suffix already delivered at completion | **duplicate**: The sibling sends a late remaining chunk after completion too; losing the stream offset throws there as well. | ResponsesMessageFrontierTest > a new identified message at a reused index retains its real completion suffix |
| a distinct message at the same index still delivers identical legitimate text | **duplicate**: Reused-index message identity is asserted by the frontier test; only a contrived equal-text dedup would differ. | ResponsesMessageFrontierTest > a new identified message at a reused index retains its real completion suffix |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/reasoning/ResponsesReanchorTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a lite turn replays the cut turn's partial prose as commentary | **duplicate**: Lite recovery already asserts replayed partial prose is commentary; the standard test asserts the key shape. | ResponsesReanchorPolicyTest > a lite recovery posts ordered native reasoning and unfinished prose before its marker |
| re-anchor preserves an original phase when native message history supplies it | **duplicate**: Preserving native final_answer on replayed prose is asserted end to end from the streamed item. | ResponsesReanchorPolicyTest > native re-anchor retains final_answer announced before an interrupted text delta |
| a poison tool tear refuses continuation | **duplicate**: Its partial also sets hasToolUse, so removing the tear check leaves it green; it adds nothing. | ResponsesReanchorPolicyTest > a committed tool_use refuses continuation - no orphan function_call, no double dispatch |
| the rule reads no failure type - a rejection is the engine's to end | **duplicate**: The rule never reads the cause; RetryEngine ends rejections regardless, so adding a filter here is unlikely and barely visible. | ResponsesReanchorPolicyTest > a mid-stream rate limit continues, because the re-POST is where a real 429 becomes readable |
| an api_error failure is retryable too | **duplicate**: The rule ignores failure type; continuation after an in-band server failure is already asserted. | ResponsesReanchorPartialTest > a flat error event's discriminator is not vendor provenance |
| a torn compaction restarts verbatim - its usage-only partial has nothing to replay | **duplicate**: Usage never counts as salvage; the empty-partial verbatim restart is the same branch and output. | ResponsesReanchorPolicyTest > an empty partial restarts from scratch - the whole-request retry |
| a provider-reported failure event carries the partial too | **duplicate**: Provider-reported failures carrying partial text are asserted by the flat-error test; response.failed partials by the usage test. | ResponsesReanchorPartialTest > a flat error event's discriminator is not vendor provenance |
| a deterministic upstream rejection is never re-POSTed | **duplicate**: The same invalid_parameter code with harder wording asserts it is never re-sent. | ResponsesReanchorPartialTest > a deterministic code with transient-sounding text still never re-POSTs |
| a transient server failure remains eligible for a clean restart | **duplicate**: Partial on a textless response.failed and verbatim restart of an empty partial are each asserted elsewhere. | ResponsesReanchorPolicyTest > an empty partial restarts from scratch - the whole-request retry |
| reasoning envelopes ride the failed round for replay | **duplicate**: A broken stream keeping reasoning envelopes on the failed round is asserted elsewhere. | ResponsesReasoningRunTest > a broken encrypted-only stream retains salvage and presents no placeholder |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/reasoning/ResponsesWouldContinueTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a round that has opened a tool call would not be | **duplicate**: The live route test turns false once a Responses round opens a tool call. | LiveTurnWillResumeTest > will_resume reads true while a round has only streamed prose and false once it opens a tool call |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesCallPairingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a custom tool call whose result never existed is answered with an aborted custom output | **duplicate**: Asserts the same custom_tool_call_output aborted stand-in that the wrong-kind test already asserts with an identical shape. | ResponsesCallPairingTest > a result of the wrong kind does not answer a call, so the call is answered aborted and the result dropped |
| a tool search whose result never existed is answered with a completed client search that found nothing | **duplicate**: The property asserts the search stand-in's status, execution, empty tools and id prefix; exact ids are pinned by sibling kinds. | ResponsesCallPairingPropertyTest > every call is answered, no result goes out without its call, and each reasoning id goes out once |
| a local shell call whose result never existed is answered with an aborted function output | **duplicate**: Local shell call gets the same function_call_output aborted path as a function call, which the earlier test already pins. | ResponsesCallPairingTest > a function call whose result never existed is answered aborted right after it, with Codex's id |
| a call without an item id gets a stand-in without one, as Codex's older history does | **duplicate**: The property asserts a call without an item id gets a stand-in without one. | ResponsesCallPairingPropertyTest > every call is answered, no result goes out without its call, and each reasoning id goes out once |
| results whose call is gone are not sent, and a server search result or a shell result stays | **duplicate**: The property generates orphan, server-search and shell results and asserts which are sent. | ResponsesCallPairingPropertyTest > every call is answered, no result goes out without its call, and each reasoning id goes out once |
| a call sent twice goes out once, with the result it was sent with and no stand-in | **duplicate**: The property asserts each call goes out once, keeping its own results without a stand-in. | ResponsesCallPairingPropertyTest > every call is answered, no result goes out without its call, and each reasoning id goes out once |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesCallerLoadTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a second load is written at its own place and both tools are called through the caller | **duplicate**: Generated multi-load conversations require Muse to know every currently loaded tool with its schema. | ToolChangeEveryHeadTest > every head gives its model the conversation's current tools and sends nothing its backend refuses |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesCodeModeProjectionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an appended declared callback preserves its byte-unchanged replay prefix | **duplicate**: The codemode test asserts the same prefix rebuild, segment counts and replay items, and more. | CodeModeNativeClassificationTest > an appended declared callback does not erase the preceding native capture |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesContextRepeatTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a reminder repeated after every tool round reaches the model once | **duplicate**: Single repeated reminder reaching the model once is the same dedupe assertion the alternating-reminder test makes with the same STYLE text. | ResponsesContextRepeatTest > two reminders that alternate every round reach the model once each |
| a distinct message rides where the client put it, and the reminder after it is still a repeat | **duplicate**: Distinct messages staying and interleaved repeats dropping are asserted by the alternating-reminder case. | ResponsesContextRepeatTest > two reminders that alternate every round reach the model once each |
| the next turn's input begins with this turn's, so the cached prefix holds | **duplicate**: Next-turn prefix check repeats the first-turn prefix assertion that the bundled-style test also makes. | ResponsesContextRepeatTest > a style reminder bundled two or three times is still one reminder even on first appearance |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesDocumentAdmissionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| citation-looking literal text and unrelated unknown metadata do not request document annotations | **duplicate**: Admission reads typed document blocks only; turning it into a raw JSON scan is not a realistic change. | ResponsesDocumentAdmissionTest > generated document requests refuse enabled citations in messages and tool results only |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesDocumentInputTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a user document becomes a public input_file part instead of an omission marker | **duplicate**: Public user document base64 input_file shape is asserted by the generated metadata test's base64 body case in the same user-message position. | ResponsesDocumentMetadataTest > generated titles and contexts stay adjacent to every public document body |
| tool results retain ordered text image and document content parts | **duplicate**: Ordered text, image and URL document parts with call_id are asserted more fully. | ResponsesToolResultContentTest > mixed tool result content retains public type and source order |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesDocumentSourcesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| generated document content sequences preserve every text and image position | **duplicate**: Ordered text, image and text array positions are already asserted by the surrounding-order test's content array case. | ResponsesDocumentSourcesTest > generated public document sources preserve literal content and surrounding order |
| generated document source updates cannot reuse stale cached fragments | **duplicate**: Stale cached fragment under a colliding hash is the same failure the colliding-hash metadata test pins, with the same Aa and BB values. | ResponsesDocumentMetadataTest > title and context changes cannot hit a fragment cached under a colliding hash |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesDynamicToolStateTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a direct lite request withholds source deferred declarations without selecting an executor | **duplicate**: Lite and standard share the initiallyAvailable surface; withholding and lite placement are each asserted. | ResponsesDynamicToolStateTest > defer loading keeps a source tool unavailable before any addition |
| generated redefinitions keep declaration order schemas and following calls aligned | **duplicate**: Generated redefinition alignment of declarations and calls is asserted again by the generated source timeline test with the same schema and call checks. | ResponsesDynamicToolStateTest > generated source timelines preserve schemas and current automatic availability |
| an inline definition introduces a tool outside the initial catalog | **duplicate**: Inline introduction of an outside tool with its call is covered by the generated timeline test that introduces and calls tools the same way. | ResponsesDynamicToolStateTest > generated source timelines preserve schemas and current automatic availability |
| an inline introduction supplies the schema for its later source reference | **duplicate**: Later source reference reusing an inline schema is asserted by the generated timeline test's reference and call checks. | ResponsesDynamicToolStateTest > generated source timelines preserve schemas and current automatic availability |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesImageFloorTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a JPEG frame after a long metadata segment still needs its closing marker | **duplicate**: Cut JPEGs are rejected through the same validator elsewhere; a prefix-only probe reddens other real-JPEG tests. | CodeModeFunctionOutputTest > truncated JPEG GIF and WebP data cannot poison the next request |
| an undersized tool_result image is declared instead of vanishing | **duplicate**: It asserts the same undersized marker text and tool-result output as the kept mixed-marker test, which fails on any change to that marker. | ResponsesImageFloorTest > an unreadable and an undersized tool_result image each get their own marker |
| an unreadable tool_result image is declared, not dropped in silence | **duplicate**: Its unreadable-image marker assertion is an exact-list subset of the kept mixed-marker test, so the same regression reds there. | ResponsesImageFloorTest > an unreadable and an undersized tool_result image each get their own marker |
| a fully readable tool_result image emits no drop marker | **duplicate**: A readable image staying inside function output is asserted; the floor boundary has its own test. | ResponsesImageFloorTest > incomplete images become notices in direct and structured tool input without losing other parts |
| a compact turn carries images like any turn | **duplicate**: Image handling takes no compact flag, and byte-identical compaction with images is already asserted. | ResponsesRequestBuilderTest > compaction is built byte-identical to a turn |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesMessagePhaseTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a standard Responses turn infers phases without the Lite marker | **duplicate**: It checks the same commentary and final_answer phase inference as the kept lite test, using the same history with only the model name changed. | ResponsesMessagePhaseTest > a lite turn replays the preamble before a tool call as commentary and the answer as final_answer |
| assistant preamble stays commentary when the following assistant message calls a tool | **duplicate**: Same split-message preamble then tool_use shape, asserting commentary. | ResponsesAssistantPhaseFragmentCacheTest > phase inference does not reuse a cached message from another tool placement |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesPriorReasoningTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| with replay on every turn's reasoning rides back | **duplicate**: The kept fragment test runs with replay on and asserts every reasoning item it carries, so a replay-on regression reds there. | ResponsesReasoningFragmentCompatibilityTest > warm fragments keep newly inserted reasoning boundaries across restart and removal |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesPublicInputMediaTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| tool result preserves text image file order identity and explicit error verdict | **duplicate**: Asserts ordered parts, verdict text, no status and call_id; base64 file data is asserted in the sibling media-source test. | ResponsesToolResultContentTest > mixed tool result content retains public type and source order |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesRawRequestControlsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| client diagnostics are dropped and the turn is sent | **duplicate**: Its body is a strict subset of the kept diagnostics case, which asserts both the admission and the diagnostics field being off the wire. | ResponsesRawRequestControlsTest > every field Claude Code 2_1_321 sends is admitted, and the two no model reads stay off the wire |
| a field splice does not know is left out of the request and named | **duplicate**: It runs the same ResponsesLeftOut and build-equality assertions as the kept unknown-hint test, only with field names instead of hint values. | ResponsesRawRequestControlsTest > a hint whose value splice does not know is left out of the request and named |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesReasoningContextTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a reasoning context splice does not know is omitted and the turn is admitted | **duplicate**: Its reasoning.context session case is the same input the kept unknown-hint test names and leaves out, with the same assertions. | ResponsesRawRequestControlsTest > a hint whose value splice does not know is left out of the request and named |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesRequestBuilderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| client max_tokens becomes the Responses output limit | **duplicate**: It asserts max_output_tokens equals client max_tokens, which the kept raw sampling controls test already asserts with the same CODEX-shaped request. | ResponsesRawRequestControlsTest > raw sampling controls survive alongside token and effort controls |
| grok ladder reaches xhigh on the top budget rung and the ultracode alias | **duplicate**: Both cases assert grok emits xhigh on the same ladder, and the kept grok ladder test covers that wire value with the same profile. | ResponsesRequestBuilderTest > grok ladder passes xhigh through (upstream clamps pre-4_6), emits tool_choice, floors disabled to low |
| summary delivery - null omits stream_options, a mode is sent as written | **duplicate**: Omitting stream_options with no delivery quirk is asserted by the kept summary-delivery test, and a null delivery mode builds the same request. | ResponsesRequestBuilderTest > summary delivery rides with the quirk and an actual summary, never otherwise |
| gpt-6-astra rides the lite shape like the 5-6 family | **duplicate**: The golden test pins the full lite-shape request bytes for a gpt-6 model, including additional_tools and developer instructions, so this shape check adds nothing. | ResponsesPreparationGoldenTest > cache key and all request bytes match the preparation baseline |
| gpt-5-6 lite without tools - developer instructions only, no additional_tools item | **duplicate**: Its exact input kinds reject a stray additional_tools item on a toolless lite turn; toolless parallel false is pinned elsewhere. | ResponsesRequestBuilderTest > tool_use and tool_result map to function_call items with inline image parts |
| google gemini-2_5-pro keeps effort max on an OpenAI-shaped profile | **duplicate**: It asserts that a non-mini model keeps effort max, which the kept mini-clamp test already asserts for a non-mini model with the same max effort. | ResponsesRequestBuilderTest > mini clamps effort max to xhigh, other models keep max |
| compact inherits the session model and effort - the cache law | **duplicate**: Compaction inheriting the session model and effort is already implied by the kept byte-identical compaction test, which compares the full request bytes. | ResponsesRequestBuilderTest > compaction is built byte-identical to a turn |
| purity - identical inputs build identical requests, store false, stream true | **duplicate**: Store false and stream true are pinned in the golden request bytes, and identical-input determinism is implied by that golden byte comparison. | ResponsesPreparationGoldenTest > cache key and all request bytes match the preparation baseline |
| grok compaction inherits the session effort like every provider | **duplicate**: Compaction has no provider-specific effort path; the shared byte-identity test catches any compact-dependent reshaping. | ResponsesRequestBuilderTest > compaction is built byte-identical to a turn |
| compact instructions are the session's system prompt verbatim | **duplicate**: The compaction-equals-turn byte test already fails if a directive lands in instructions for the compaction, and the same instructions go to the turn. | ResponsesRequestBuilderTest > compaction is built byte-identical to a turn |
| one turn's entry injects once even with two tool_use blocks | **duplicate**: Asserts the same single-injection rule by id; placement before function_call is pinned by the cache-hit test. | ReasoningInjectionTest > cache and legacy client replay never duplicate an rs_ id |
| a cache miss is byte-identical to a build that never heard of the cache | **duplicate**: Compares two null lookups, so miss-path changes affect both equally; exact input kinds catch any inserted item. | ResponsesRequestBuilderTest > tool_use and tool_result map to function_call items with inline image parts |
| deferral on - deferred names absent, tool_search last, other fields unchanged | **duplicate**: Byte-exact golden pins deferred tool absent, tool_search last, and the other lite fields. | ResponsesCodexWireGoldenTest > Codex lite request keeps client tool search byte exact |
| turn N+1 (adds a tool_use plus tool_result of a deferred tool) keeps input(0) byte-identical to turn N | **duplicate**: Both assert input(0) is byte-identical between a cold turn and a turn with deferred history, with the same bodies and options. | ResponsesRequestBuilderTest > additional_tools bytes are identical whether or not history already used a deferred tool |
| deferral off - a warm deferred-shaped tool_use still emits no declaration | **duplicate**: Without a policy nothing is deferred, so no declaration can be replayed; the partition test pins that. | ToolSurfaceTest > feature off - every tool eager, deferred empty |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesStrictnessSerializationTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the Codex forced false policy remains authoritative | **duplicate**: The Codex wire golden builds the same forceStrictFalse tool and pins strict false in its request bytes, so this one-field check duplicates it. | ResponsesCodexWireGoldenTest |
| offering a strict deferred tool requires profile strictness support | **duplicate**: Same tool_reference resolution through offered(); strictness refusal itself is pinned by 'strict true is declined'. | ResponsesToolDeclarationAdmissionTest > offering a withheld programmatic-only definition still refuses direct execution |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesSystemPromptTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| append leaves lite's leading developer item alone and adds a second one right after it | **duplicate**: Lite append ordering is asserted by the layers test, which goes red if the new developer item lands before the client's leading one. | ResponsesSystemPromptTest > layers keep their order after lite's tools and base instructions, and the user turn stays behind them |
| strip on the non-lite shape edits the top level instructions in place | **duplicate**: The strip-edits-top-level-instructions assertion is repeated in the append-then-strip test, which fails for the same mistake. | ResponsesSystemPromptTest > strip edits the client instructions even when an append layer added a developer item first |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesToolDeclarationAdmissionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an inline source custom tool remains a JSON function | **duplicate**: Same custom-type check; inline definitions are exercised by the allowlist and input-examples tests. | ResponsesToolDeclarationAdmissionTest > a source custom tool remains an ordinary JSON function |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesToolResultMediaTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a text-only tool_result renders nothing | **duplicate**: A text-only result rendering nothing is the same no-media-for-text behaviour already asserted as literal text output in the content test. | ResponsesToolResultContentTest > text-only output stays literal and error disposition stays explicit content |
| with no floor configured a tiny image is delivered | **duplicate**: The floor test already expects the tiny image to be omitted; if the floor were ignored the mixed test would deliver it and fail. | ResponsesToolResultMediaTest > mixed readable, unreadable and undersized images keep the ordinary path's order |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/request/ResponsesToolResultVariantsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| error verdict is distinguishable from lifecycle status | **duplicate**: Its is_error=true output and no-status assertions are repeated in the content test, which checks the same error disposition and absent status. | ResponsesToolResultContentTest > text-only output stays literal and error disposition stays explicit content |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/stream/ConversationSummaryPartsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| shared composite identity is injective across ambiguous concatenations | **duplicate**: The ambiguous-concatenation injectivity check is a weaker subset of the legacy-delimiter injectivity test, which fails for the same identity collision. | ConversationSummaryPartsTest > shared composite identity is injective when values contain the legacy delimiter |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/stream/HarvestedTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a null free-form reasoning field falls back to the summary parts | **duplicate**: A null free-form field falling back to summary is exercised by the join test, whose exact string equality fails if null leaks or the fallback breaks. | HarvestedTest > two reasoning items join as one paragraph break with no spurious separators |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/stream/LoopGuardTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| two identical failures do not arm | **duplicate**: Arming at two failures would add key c2 to the keys set asserted by the third-failure test, so that test fails for the same mistake. | LoopGuardTest > third identical failure arms the directive on that result |
| a success between failures resets the streak | **duplicate**: A success between failures resetting the streak is the same reset behaviour the edit-between-failures test asserts, failing identically if reset breaks. | LoopGuardTest > an edit between identical failures of the same command resets the streak |
| unmarked results never arm (polling and flaky tools) | **duplicate**: Its unmarked, verdict-less Edit result must clear streaks; treating unmarked results as failures turns it red. | LoopGuardTest > an edit between identical failures of the same command resets the streak |
| is_error false never arms even on identical repeats | **duplicate**: The is_error false no-arm case is covered by the marker-present variant with the same repeats, which goes red if is_error false is ignored. | LoopGuardTest > is_error false wins over a marker the tool output happens to contain |
| the marker still arms the guard when is_error is absent | **duplicate**: It asserts the same conversation(3) keys set as the third-failure test without is_error, so it adds no distinct check. | LoopGuardTest > third identical failure arms the directive on that result |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/stream/ResponsesHeldReasoningTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| item completion and response completion do not deliver a literal prefix twice | **duplicate**: Sends the '&lt;' delta, item done and completion, asserting exactly one delivery. | SummaryStatusHeadersTest > raw prefix completion emits once and cannot carry into a later item |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/stream/ResponsesProviderWordsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a plain string error is the message its cause quotes | **duplicate**: Asserts the cause's said text for a plain string error. | ResponsesStringErrorTest > a string-typed error payload keeps the vendor's text |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/stream/ResponsesReasoningRunTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a run of hidden reasoning shows only its readable summary before the call | **duplicate**: Its one-run assertion that hidden blocks never reach the sink is already enforced by the call-sequence check in the kept prose test, whose ReasoningRunSink records every addRedactedThinking as a 'hidden' call. | ResponsesReasoningRunTest > readable reasoning keeps its place around prose while legacy replay remains decodable |
| a legacy grouped input sends GPT every reasoning item once in order | **duplicate**: Its nine-item legacy replay order check is the same mechanism the kept prose test checks on two runs, with the same id-ordering assertion over the legacy input, so it adds no new failure mode. | ResponsesReasoningRunTest > readable reasoning keeps its place around prose while legacy replay remains decodable |
| a run the stream ends on shows only its real readable text | **duplicate**: It re-asserts emittedThinking and a single openThinking row for a streamed summary that the kept fold-delta test already asserts with the same stream shape, and was measured redundant. | ResponsesRedactedEmissionTest > a streamed reasoning summary sets emittedThinking - the fold delta path |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/stream/ResponsesStopSequenceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a stop split across two deltas is never half shown, and the turn ends on it | **duplicate**: The split-delta case is the same mechanism that the kept split-stream test checks, which asserts shown text stops before the partial stop, so a regression would fail there too; measured redundant. | ResponsesStopSequenceTest > a stop split between the stream and the final snapshot is found, and nothing past it is shown |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/stream/ResponsesStreamTranslatorTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| multipart reasoning joins into ONE thinking block with paragraph breaks | **duplicate**: The survivor streams two delta parts and asserts the exact paragraph-joined thinking, both visible and in the outcome. | SummaryStatusHeadersTest > completed multi-part snapshots preserve each part once with explicit or implicit indices |
| done-only tool arguments (no deltas) are emitted once before close | **duplicate**: Same done-only harvest branch; the survivor asserts the exact arguments reach the sink. | ResponsesCallerCallsTest > a call whose arguments come only with its end is handed over whole |
| done arguments are NOT re-appended when deltas already streamed them | **duplicate**: It sends deltas then full done arguments and asserts exact JSON, so re-appending turns it red. | ResponsesCallerCallsTest > a listed tool's call and a caller call in one answer each reach Claude Code as meant |
| text opens lazily on first delta and usage lands | **duplicate**: Same body text and usage; lazy openText ordering is pinned by the sparse-prefix test's exact call list. | ResponsesTerminalCancellationTest > a completed response returns its content and usage while the upstream body stays open |
| a failed compact turn still carries its billed usage | **duplicate**: Failed-event usage harvest is identical; the compact flag does not affect the partial. | ResponsesReanchorPartialTest > a failed event's usage block is harvested into the partial |
| a torn compact turn preserves streamed summary text for mid-stream continuation | **duplicate**: Same torn-stream partial text and emittedText; compaction takes no separate branch there. | ResponsesReanchorPartialTest > a truncated stream after text carries the partial prose |
| harvest fallback fills sparse deltas from the terminal object | **duplicate**: Terminal-only text is its zero-prefix case; thinking backfill is asserted by ResponsesTerminalBudgetTest's below-cap readable backfill. | ResponsesTextCompletionTest > generated text partitions reconcile optional done and terminal suffixes once |
| fold-eligible turn collects reasoning envelopes and reasoning_tokens | **duplicate**: Folding requires parsed reasoning_tokens 516 and a collected encrypted envelope replayed upstream. | HeadServerFoldTest > fold-and-continue - a truncated round then a clean round fold into ONE response |
| response incomplete with reason content_filter is an honest failure, not a clean stop | **duplicate**: content_filter must yield a permanent Failure there; the reader's Refused(FILTER) mapping is pinned by ResponsesRepliesPropertyTest. | ResponsesTerminalCancellationTest > failed and filtered terminals retain billing without enabling retry salvage after cancellation |
| response incomplete with reason max_output_tokens stays a clean incomplete success | **duplicate**: Asserts Success with incomplete=true for a max_output_tokens terminal. | ResponsesToolArgsValidationTest > max_output_tokens inside a tool call ends the turn on the cap, not at tool_use or an error |
| a successful tool round with envelopes fires the capture with real ids | **duplicate**: That tool-id capture path must record the real call_id and envelope end to end. | ReasoningCacheRestartTest > a client that sends no session id finds its reasoning after a restart by its opening alone |
| the captured envelope carries the exact encrypted content, not just an id-derived value | **duplicate**: Asserts the exact encrypted content comes back through the real codec. | ReasoningCacheRestartTest > a client that sends no session id finds its reasoning after a restart by its opening alone |
| a truncated stream (EOF without terminal) never seeds the capture | **duplicate**: Asserts only that a non-success EOF turn does not fire the capture, the same gate the failed-terminal test pins with a real call id. | TurnReasoningCaptureTest > a failed terminal after reasoning and a real call id never seeds the capture |
| a text-only round never fires the capture | **duplicate**: Asserts only that a round with no tool call does not fire the capture, a non-seeding case already covered by the adjacent does-not-seed wall; no user-visible behaviour is unique to it. | TurnReasoningCaptureTest > a synthetic-id tool round never seeds the cache |
| runaway upstream trips the shared buffer cap into an honest local failure | **duplicate**: Same guard, local verdict and unwind; text bytes counting toward the cap is pinned by the terminal-envelope budget test. | ResponsesRunawayGuardTest > a runaway reasoning stream trips the shared buffer cap and unwinds the upstream |
| truncated tool arguments plus a terminal is a Failure, not corrupt Success | **duplicate**: Same arguments.done latch; malformed-JSON rejection is also pinned by ResponsesItemDoneToolArgsTest's truncated-args test. | ResponsesToolArgsValidationTest > an opened tool with zero argument deltas is a Failure |
| valid tool arguments still succeed | **duplicate**: Asserts only hasToolUse on a valid streamed tool call, which the tool-flow test already checks along with the exact wire sequence. | ResponsesStreamTranslatorTest > tool flow - eager open on item added, args stream to same index, done closes |
| a refusal is permanent, so the client is not invited to re-send identical bytes | **duplicate**: Identical delta-only input; asserts cause equals Refused(MODEL), which carries permanence and provider provenance. | ResponsesProviderWordsTest > a model's refusal is the provider's words its cause quotes |
| a streamed refusal delta is a provider-reported failure, not a clean completed turn | **duplicate**: Streamed deltas plus completed must fail with the words; type and null partial are asserted by the refusal.done test. | ResponsesRefusalHonestyTest > a token-streamed refusal keeps every word, repeats included |
| a refusal content part on the completed response fails the turn | **duplicate**: Same completed-output refusal carrier with the same type, provenance and message assertions. | ResponsesRefusalHonestyTest > a non-empty refusal part beside real prose fails the turn |
| the streamed and completed carriers of one refusal do not double-append | **duplicate**: Checks the streamed-plus-completed subset of the three-carrier test, which asserts the same refusal appears exactly once. | ResponsesRefusalHonestyTest > all three carriers of one refusal appear exactly once |
| an empty refusal part leaves an ordinary completed turn a Success | **duplicate**: An empty part cannot trip the gate through any single realistic edit; the survivor pins harmless refusal parts. | ResponsesRefusalHonestyTest > a boolean refusal content part beside real output is not a refusal |
| a boolean refusal delta riding a working stream is not a refusal | **duplicate**: Delta and part branches share one strIfString expression. | ResponsesRefusalHonestyTest > a boolean refusal content part beside real output is not a refusal |
| the streamed-then-args-done flow is untouched | **duplicate**: Runs the same delta, args-done, item-done, completed flow as the tool-flow test and asserts only that the outcome is Success, which that test asserts more precisely. | ResponsesStreamTranslatorTest > tool flow - eager open on item added, args stream to same index, done closes |
| an object error payload is unchanged - control | **duplicate**: Asserts object error messages survive into the evidence. | ResponsesProviderWordsTest > a failure event's cause quotes its message field through the filter, never its code |
| a round with no message item is not messageClosed | **duplicate**: An empty completed output wrongly marked closed would skip the re-send; ResponsesRedactedEmissionTest asserts reasoning never closes a message. | OneEngineThroughHeadsTest > an empty answer is asked again once a turn, a recovery from a server error between them |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/stream/ResponsesTerminalBudgetTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| terminal-readable backfill is checked before returning a clean success | **duplicate**: Same post-harvest capacity check and local failure assertions. | ResponsesTerminalBudgetTest > terminal-only envelope cannot exceed the budget or flush a held literal |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/stream/ResponsesTerminalCancellationTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| cancellation after a parsed response terminal cannot discard its reported usage | **duplicate**: Same cancellation-after-terminal success and usage; cached-token accounting is covered by head economics tests. | ResponsesTerminalCancellationTest > a cancelled raw reader still hands its parsed terminal to accounting after sink cleanup |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/stream/ResponsesTruncatedEndingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a tear with no deeper cause is named by its own words | **duplicate**: Same message builder and the same tear-named sentence as the peer-close test, which fails for the same mistake; MEASURED-REDUNDANT, and it adds no distinct user-visible wording. | ResponsesTruncatedEndingTest > a peer's close ends the truncated sentence in its own words |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/stream/SequentialCutoffRenderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a stream torn before summary done exposes no partial cutoff text | **duplicate**: Cutoff deltas never leaking is already asserted; the completed-parts test also checks they stay held mid-stream. | SequentialCutoffRenderTest > done parts of the active item render once - deltas and stale dones are dropped |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/stream/SummaryStatusHeadersTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a repeated header-only item renders nothing, its completed item included | **duplicate**: Asserts a repeated header renders once, the same claim the captured nine-header round already checks through the same header dedup path; MEASURED-REDUNDANT. | SummaryStatusHeadersTest > the captured gpt-6-sol round renders each of its nine headers once |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/stream/SummaryTurnDedupTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| continuation round's re-titled section is suppressed turn-scoped, new sections pass | **duplicate**: A continuation round re-titled section is suppressed by the same SharedSummaryParts mechanism the cross-turn test already fails on; MEASURED-REDUNDANT, no distinct behaviour. | SummaryDedupCrossTurnTest > a new turn's leading tail restatement is suppressed against conversation-shared state |
| without shared state the same repeat passes (the bug this fixes) | **tests-its-own-stand-in**: Asserts that a translator with fresh state lets a repeat through, which pins the bug rather than user behaviour; it only goes red when dedup improves, and nothing a user sees depends on it. |  |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/tools/ResponsesToolSearchTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| no reasoning envelopes - no dangling reasoning item injected | **duplicate**: Asserts the same tail of exactly the verbatim call and its output with no reasoning or prose, which the never-forwarded test already asserts; MEASURED-REDUNDANT. | ResponsesToolSearchTest > never-forwarded prose (emittedText false) is never replayed |
| the round's emitted prose is replayed as an assistant item before the call | **duplicate**: Asserts the exact replayed assistant item and its position. | ResponsesAssistantTextAuthorTest > the prose a tool-search round replays is the item the builder writes for it |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/tools/ToolSearchIndexTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| underscore-split matching finds the tool via a spaced query | **duplicate**: Substring matching finds these terms in the raw name, so removing the underscore split leaves this test green. | ToolSearchIndexTest > exact-name query ranks the named tool first |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/tools/ToolSurfaceStrictAndRecoveryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| deferredToolObject passes through emitStrict true - unaffected by removing forceStrictFalse | **duplicate**: Asserts deferred strict true passes through with emitStrict. | ResponsesStrictnessSerializationTest > ordinary and deferred declarations explicitly preserve every strictness choice |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/tools/ToolSurfaceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| latch closed - every tool eager | **duplicate**: Asserts a closed latch yields zero deferred tools through a real provider. | CodexProviderTest > a shape-400 through amendBodyOnFailure strips tool_search, closes the latch once, next turn is eager |
| mcp prefix rule - 50 MCP deferred, 16 built-ins eager | **duplicate**: Splits 50 MCP tools by the same prefix rule that the 8-tool floor test already exercises and asserts on the deferred count; MEASURED-REDUNDANT with no distinct claim. | ToolSurfaceTest > min_deferred floor - 7 MCP tools all eager, 8 splits |
| dropToolSearchTool also strips tool_search_call, tool_search_output, and the dangling reasoning before it | **duplicate**: Asserts the same two-item survivor shape after stripping a reasoning, call and output round, which the contiguous-run test asserts with identical input size; MEASURED-REDUNDANT. | ToolSurfaceStrictAndRecoveryTest > dropToolSearchTool strips the ENTIRE contiguous run of reasoning items, not just the nearest one |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/websocket/ResponsesWsCodeModeChainingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an exec round chains and sends only the script output | **duplicate**: MEASURED-REDUNDANT; the developer-note test already asserts the exec output-only delta with custom_tool_call_output as the sole chained item. | ResponsesWsCodeModeChainingTest > a developer note after the output rides the delta in order |
| an exec call the round leaves unanswered still full-sends | **duplicate**: MEASURED-REDUNDANT; the open-exec full-send with the call id in the reason is asserted by the log-and-full-send test in the compaction chain class. | ResponsesWsCompactionChainTest > an ordinary turn that leaves a code-mode exec call open is left alone and the log says so |
| a rewritten prefix with exec items still full-sends | **duplicate**: MEASURED-REDUNDANT; a rewritten prefix with exec items takes the same full-send predicate that the session test already checks for function items. | ResponsesWsSessionTest > a rewritten prefix full-sends |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/websocket/ResponsesWsCompactionChainTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a compaction that rewrote its history still full-sends | **duplicate**: MEASURED-REDUNDANT; a compaction that rewrote history hits the same rewritten-prefix full-send path the session test asserts. | ResponsesWsSessionTest > a rewritten prefix full-sends |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/websocket/ResponsesWsPrefillTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| successful prefix warmup seeds normal delta frame without exposing generate flag | **duplicate**: MEASURED-REDUNDANT; the warmup-then-chain test already asserts the generated frame chains with no generate flag, which this repeats for the additional-tools path. | ResponsesWsPrefillTest > ordinary Responses instructions and function tools can warm up without an executor |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/websocket/ResponsesWsRunnerTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a decoded fragment before send acceptance never invents a post-accept wait | **duplicate**: MEASURED-REDUNDANT; a timing-metric variant of the bracketing test that checks the same named clocks with one more fragment ordering. | ResponsesWsTimingTest > send completion and the first decoded fragment bracket only their named clocks |
| ordinary public function requests can warm up and chain without an executor | **duplicate**: MEASURED-REDUNDANT; the same ordinary public-function warmup and chain is already asserted at the session level, with the runner path adding no distinct outcome. | ResponsesWsPrefillTest > ordinary Responses instructions and function tools can warm up without an executor |
| concurrent sessions never receive another turn's captured routing state | **duplicate**: Asserts a fresh turn in the same session starts without state, which catches any shared routing state. | ResponsesWsTurnStateTest > metadata captures the first backend turn state and echoes it only on later frames |
| a held tool call from the terminal gates the next round's chaining | **duplicate**: MEASURED-REDUNDANT; the held-call aborted-closure and chaining behaviour is already asserted by the compaction chain test, and the answered leg is covered by the developer-note test. | ResponsesWsCompactionChainTest > an ordinary turn that leaves the answer's function call open chains onto that answer with the call aborted |
| each failure terminal is recognised as a failure | **duplicate**: MEASURED-REDUNDANT; the same three failure names are parameterized in the clears-chain test, which fails when any of them is not recognised as a failure. | ResponsesWsRunnerTest > a failure terminal clears the chain and the next round full-sends |
| a clean terminal commits the chain and the next round chains | **duplicate**: MEASURED-REDUNDANT; the clean-terminal commit is asserted by the turn-state test, which requires the next round to chain after a completed round. | ResponsesWsTurnStateTest > metadata captures the first backend turn state and echoes it only on later frames |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/websocket/ResponsesWsSessionPrefillTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a commit under the current epoch still chains | **duplicate**: A current-epoch commit chaining is asserted there; clearing first adds no realistic failure. | ResponsesWsSessionPrefillTest > another conversation's clear does not void an in-flight commit |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/websocket/ResponsesWsSessionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| first round is a full send and carries type response_create | **duplicate**: Asserts the frame type; no_prior_chain and no previous_response_id are pinned by the digest-bound and lite-frame tests. | ResponsesWsSessionConcurrencyTest > concurrent commits and clears never corrupt the chain maps |
| a tool round chains and sends only the function_call_output | **duplicate**: Measured redundant: its tool-round chained delta is asserted again by the runner's chaining test, and no branch is unique to it. | ResponsesWsRunnerTest > a clean terminal commits the chain and the next round chains |
| a turn that never answers the call the server holds chains with that call closed as aborted | **duplicate**: Measured redundant: the same unanswered-call-closed-as-aborted chain is asserted by the compaction chain test. | ResponsesWsCompactionChainTest > an ordinary turn that leaves the answer's function call open chains onto that answer with the call aborted |
| a user follow-up chains despite unreplayed final-answer reasoning | **duplicate**: Production path chains with unreplayed final reasoning there; this test only exercises a constructor default production overrides. | ResponsesWsSessionTest > streamed assistant item proves only its own text for same-key chaining |
| same-key fork with unverified assistant text never chains onto another branch | **duplicate**: Measured redundant: the same unverified-assistant-text fork refusal is asserted in the streamed-assistant test's second frame check. | ResponsesWsSessionTest > streamed assistant item proves only its own text for same-key chaining |
| an unknown item type in the suffix full-sends | **duplicate**: Measured redundant: the unknown-shape bail is the same generic suffix path the tool-search bail test already drives. | ResponsesWsSessionTest > a same-key fork cannot drop an unobserved tool search declaration |
| chains are scoped per conversation key | **duplicate**: Measured redundant: per-key isolation is already asserted by the cross-conversation commit test, and no branch is unique to it. | ResponsesWsSessionPrefillTest > another conversation's clear does not void an in-flight commit |
| a chain larger than the total byte cap is evicted to full-send status quo | **duplicate**: Measured redundant: its over-cap no_prior_chain outcome is asserted by the smaller-budget branch of the byte-budget test. | ResponsesWsSessionTest > prefixes compare wire bytes and retain only padded digests |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/websocket/WsPeerCloseTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a peer close with a reason carries the reason into the tear | **duplicate**: Measured redundant: reason formatting runs the same tear-message code the first peer-close test already asserts. | WsPeerCloseTest > a peer close before any output names its status, its reason and the events before it |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/websocket/WsQuirkWiringTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| quirk on constructs a ws runner | **duplicate**: Measured redundant: the quirk-on path is already asserted end to end by the opt-in capability test, so this only restates it. | OpenAiResponsesWebSocketCapabilityTest.kt > public OpenAI Responses transport is available when opted in |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/websocket/WsSizeRefusalCountTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a 1009 that fails the send itself is the same refusal | **duplicate**: Measured redundant: a failing send and a delivered send both reach the same refusal count and SSE fallback the sibling test asserts. | WsSizeRefusalCountTest > a 1009 before the first event refuses the frame and the round rides SSE |

### integrations/dialects/openai-responses/src/test/kotlin/splice/dialect/responses/websocket/WsUpstreamTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a failed handshake returns null and registers nothing | **duplicate**: Measured redundant: the failed connect returning null is asserted by the connect-failure hygiene test, with no unique branch. | WsUpstreamLogHygieneTest > connect failure logs only the digest |
| a completed round returns the connection to the pool and the next round reuses it | **duplicate**: Asserts reuse without reconnect or abort. The same socket cannot change generation. | WsUpstreamTest > a thousand conversations each keep their own socket, and none is evicted |
| a reconnect after any poisoning yields a STRICTLY greater generation | **duplicate**: Asserts a reconnect raises the generation. Three reconnects add nothing against a monotonic counter. | WsUpstreamTest > a poisoned connection is never reused and the reconnect gets a NEW generation |
| a send that throws synchronously returns null and poisons the connection | **duplicate**: Measured redundant: a failed send poisoning the socket and forcing a reconnect is asserted by the deregistration test on the same path. | WsUpstreamTest > a poisoned connection is DEREGISTERED, and its conversation reconnects |
| an ERRORED close before the first event returns null and poisons | **duplicate**: Measured redundant: errored-close poisoning is asserted at the listener, and the clean-close null return is covered by its sibling. | WsUpstreamInboxListenerTest > onClose and onError close the inbox with the right cause AND poison the connection |
| a terminal FIRST event completes the round with a single emission | **duplicate**: Measured redundant: a terminal first event leaving the connection clean and reusable is asserted by the terminal-collector test. | WsRoundStreamTerminalTest > a collector stopping on the terminal leaves a clean connection available for the next round |
| a mid-round ERRORED tear throws IOException carrying the cause and poisons | **duplicate**: Measured redundant: a mid-round tear throwing IOException and poisoning is asserted by the clean-tear test on the same branch. | WsUpstreamTest > a mid-round CLEAN tear throws IOException and poisons the connection |
| a collector that throws mid-round poisons the connection so leftover frames cannot bleed | **duplicate**: Measured redundant: a mid-round collector exit poisons the socket through the same cancellation path the cancel test asserts. | WsUpstreamTest > flow cancellation mid-round poisons the connection instead of returning it to the pool |
| the background sweep retires a socket at its age limit even when it is never idle long | **duplicate**: Measured redundant: the age-limit retirement and abort count are asserted by the age-limit test on the shared retirement branch. | WsUpstreamSocketAgeTest > an idle connection at the age limit is retired and the round rides a fresh socket |
| a binary frame is a protocol anomaly and poisons the connection | **duplicate**: Measured redundant: a binary frame poisoning the socket is asserted by the handshake-anomaly test, which also checks the abort. | WsUpstreamInboxTest > an anomaly during the handshake is latched until the connection is published |
| sequential fragmented events do not bleed into each other | **duplicate**: Measured redundant: fragment buffer handling is asserted by the fragmented-frame test, and no branch is unique to the sequential case. | WsUpstreamInboxTest > fragmented text frames assemble into ONE event |
| a frame arriving on a closed inbox is an anomaly | **duplicate**: Measured redundant: both a closed and an overflowing inbox reach the same anomaly callback the overflow test asserts. | WsUpstreamInboxListenerTest > an inbox that overflows is an anomaly, never a silently dropped frame |
| connect and a concurrent second socket log only the digest | **duplicate**: Measured redundant: the same digest-only logging is asserted on the connect-failure path, with no unique branch. | WsUpstreamLogHygieneTest > connect failure logs only the digest |
| a send whose future never completes falls back on the SEND budget | **duplicate**: Measured redundant: the stalled-send fallback and its send-budget charge are asserted by the frame-size budget test on the same path. | WsUpstreamSendBudgetTest > the send budget grows with the frame - five megabytes are not judged on the floor |
