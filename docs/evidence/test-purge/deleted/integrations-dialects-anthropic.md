# Deleted tests: integrations-dialects-anthropic (51)

### integrations/dialects/anthropic/src/test/kotlin/splice/dialect/anthropic/EmptiedMessageTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a bare screenshot paste never becomes an empty content array | **duplicate**: Same bare-image message and allowlist; asserts one substitute block saying content was omitted. | EmptiedMessageTest > an emptied message both logs its dropped type and carries the substitute block |

### integrations/dialects/anthropic/src/test/kotlin/splice/dialect/anthropic/MfjsSanitizerTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a bare allOf hub is not stamped with an inferred type | **duplicate**: Also a bare allOf hub asserting no inferred type. | MfjsSanitizerTest > a non-array allOf rides verbatim and still suppresses the hub type |
| tuple-style items collapse to the first item schema | **duplicate**: The golden MFJS fixture has a tuple-items property that collapses to its first item, so any break in that collapse changes the golden bytes. | PassthroughGoldenTest > mfjs schema sanitizing is byte-stable |
| a ref node keeps only the ref, dropping siblings | **duplicate**: The golden fixture includes a ref node with siblings, which must reduce to only the ref; this test asserts the same rule without adding a case. | PassthroughGoldenTest > mfjs schema sanitizing is byte-stable |
| blocklisted keys are stripped everywhere | **duplicate**: The golden fixture carries format, title, $comment, $schema, exclusiveMinimum, minContains and prefixItems, so stripping of each blocklisted key already turns the golden red. | PassthroughGoldenTest > mfjs schema sanitizing is byte-stable |
| deeply nested schema collapses at the depth cap and terminates | **duplicate**: The golden fixture includes a properties chain past the depth cap, so the cap collapse and termination are already frozen by the golden bytes. | PassthroughGoldenTest > mfjs schema sanitizing is byte-stable |

### integrations/dialects/anthropic/src/test/kotlin/splice/dialect/anthropic/PassthroughAttributionBlockTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a passthrough that strips cache control still forwards it | **duplicate**: Cache-control stripping never removes blocks; forwarding of the attribution block is asserted exactly. | PassthroughAttributionBlockTest > the faithful passthrough head forwards the attribution block as the first system block |

### integrations/dialects/anthropic/src/test/kotlin/splice/dialect/anthropic/PassthroughCacheWriteTtlTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the hourly share is read from the breakdown even when the flat total wins | **duplicate**: Flat total plus breakdown there too; skipping the breakdown when flat exists turns it red. | PassthroughCacheWriteTtlTest > the hourly share outlasts a closing usage that repeats the total with no breakdown |
| a flat total with no breakdown reports no hourly share | **duplicate**: Defaulting a missing breakdown to hourly turns the survivor red. | PassthroughCacheWriteTtlTest > a closing usage with another total and no breakdown reports no hourly share |

### integrations/dialects/anthropic/src/test/kotlin/splice/dialect/anthropic/PassthroughClientSystemMetadataTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| replace keeps the captured billing block byte equal and first before the cached operator prompt | **duplicate**: Asserts same billing instances before the replacement; the cache-policy test covers the inherited ttl. | PassthroughClientSystemMetadataTest > all exact prefix billing text blocks retain their fields and order |
| strip still edits prompt paragraphs in place without removing metadata or cache policy | **duplicate**: Asserts billing block byte-identical, paragraphs edited in place and cache_control kept. | PassthroughSystemPromptTest > strip deletes the matched paragraphs inside a client block and keeps its cache_control |

### integrations/dialects/anthropic/src/test/kotlin/splice/dialect/anthropic/PassthroughEmptyThinkingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| no trace of the signed empty block rides upstream | **duplicate**: Same input; only a text block survives, so the signature cannot ride. | PassthroughEmptyThinkingTest > the incident shape never reaches the built request |
| splice's own synthetic signature does not save an empty block either | **duplicate**: The empty-thinking drop ignores signatures; exempting only splice's signature is not a change anyone would make. | PassthroughEmptyThinkingTest > the incident shape never reaches the built request |
| a signed thinking block that carries real reasoning is untouched | **duplicate**: Asserts signed real thinking keeps its text and signature. | PassthroughUnmintedThinkingTest > the verifying head drops thinking Anthropic did not sign and keeps what it did |
| a thinking block that received no thinking is never signed | **duplicate**: Asserts the empty thinking block closes unsigned. | PassthroughEmptyThinkingMintTest > a full block and an empty one in the same turn are judged separately |
| a thinking block that received real reasoning is still signed exactly once | **duplicate**: Asserts exactly one signature on the block with real reasoning. | PassthroughEmptyThinkingMintTest > a full block and an empty one in the same turn are judged separately |

### integrations/dialects/anthropic/src/test/kotlin/splice/dialect/anthropic/PassthroughFirstUserTextTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a bare string is that string's one text block, then the text | **duplicate**: Both go through PassthroughUserContent.extended's string branch. | PassthroughCompactionTailTest > string content is retained as the first text block before the custom tail |

### integrations/dialects/anthropic/src/test/kotlin/splice/dialect/anthropic/PassthroughGoldenTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| compact turn shape is byte-stable | **duplicate**: Compact shaping is pinned there; key order and effort rungs are pinned by other goldens and ladder tests. | PassthroughRequestBuilderTest > compaction is built byte-identical to a turn |
| content block allowlist is byte-stable | **duplicate**: Allowlist drops asserted there; empty-thinking drop by the incident-shape test. | PassthroughRequestBuilderTest > disallowed blocks are dropped while native references survive at both content levels |
| signature synthesis on an unsigned thinking block is byte-stable | **duplicate**: Asserts the exact sink transcript including synthesized signature before close. | PassthroughStreamTranslatorTest > full turn re-indexes blocks, synthesizes one signature, and normalizes usage |
| an upstream-signed thinking block is byte-stable and never double-signed | **duplicate**: Same events; asserts one signature, the real one, before close. | PassthroughStreamTranslatorTest > an upstream signature is forwarded and NOT doubled by synthesis at close |

### integrations/dialects/anthropic/src/test/kotlin/splice/dialect/anthropic/PassthroughLoadedToolTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| every tool the model reads as loaded is offered without defer_loading | **duplicate**: Defer lifting is asserted there; shortened marker names by PassthroughToolReferenceTest's shortening-head test. | PassthroughLoadedToolTest > a tool rides deferred exactly when the client deferred it and no reference in the conversation names it |

### integrations/dialects/anthropic/src/test/kotlin/splice/dialect/anthropic/PassthroughOutputShapeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an empty end_turn carries structural evidence and closes as a finished answer | **duplicate**: Drives the real passthrough translator and asserts the same shape string and clean finished ending. | TurnPipelineTest > an Anthropic message the model ended empty on end_turn ends clean, never empty_model |

### integrations/dialects/anthropic/src/test/kotlin/splice/dialect/anthropic/PassthroughProviderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| upstream url is the Anthropic Messages path on the configured base | **duplicate**: Asserts the same full /v1/messages upstream URL. | KimiPassthroughArmTest > oauth and api-key kimi paths share headers identity quirks and messages url |
| a head that declares nothing emits nothing vendor-specific | **duplicate**: Its exact key-set assertion on a head that declares nothing is subsumed by the static-headers test, which asserts the exact key set including any injected vendor header. | PassthroughProviderTest > static headers ride without an identity supplier |
| quirks reach the builder — kimi deforms where a neutral head does not | **duplicate**: Asserts cache_control stripped for kimi; the neutral-head daemon test asserts it preserved. | MultiProviderDaemonTest > kimi api-key passthrough retains Moonshot identity headers |
| re-anchoring is actually wired, so the third retry layer is not dead code | **duplicate**: Unwiring reanchorPolicy stops the second request there. | OneEngineThroughHeadsTest > the same cut on a head with prefill on is re-anchored from what arrived |

### integrations/dialects/anthropic/src/test/kotlin/splice/dialect/anthropic/PassthroughReanchorTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| restart-only refuses a visible salvage, and that is the muse case | **duplicate**: Same prefill=false refusal of a visible salvage. | PassthroughReanchorTest > the default constructor is restart-only, so an unmeasured vendor cannot be made worse |
| an empty salvage restarts the whole stream verbatim | **duplicate**: With an empty salvage the verbatim-restart arm returns before the prefill check, so the restart-only test already asserts the same identity on the same branch. | PassthroughReanchorTest > restart-only still restarts the whole stream when nothing visible was salvaged |
| the controller never mutates the request body it was handed | **duplicate**: JsonObject is immutable; in-place mutation of the request is not a change anyone would make. | PassthroughReanchorTest > the continuation changes messages and thinking and leaves every other field byte-for-byte |
| thinking already disabled keeps the prefill and the field stays exactly disabled | **duplicate**: Asserting thinking is exactly disabled by value on a body that already declares disabled repeats the forced-off assertion of the enabled case, which fails for the same mistake. | PassthroughReanchorTest > thinking enabled still continues, with thinking forced off for the continuation round |

### integrations/dialects/anthropic/src/test/kotlin/splice/dialect/anthropic/PassthroughRequestBuilderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| cache_control is deep-stripped from system, message blocks, and tools | **duplicate**: Checks cache_control is removed from system, blocks and tools; the golden cache-control fixture pins the same stripped bytes. | PassthroughGoldenTest.kt > cache_control stripping and verbatim field copy are byte-stable |
| absent thinking omits both keys | **duplicate**: Asserts thinking and output_config are absent when thinking is absent, which the configured-effort test already asserts in the same request shape. | PassthroughRequestBuilderTest.kt > a configured effort informs meta effort only when thinking is entirely absent |
| tools carry sanitized input_schema, drop strict, default description | **duplicate**: Checks the sanitized input_schema type, dropped strict and default description, all of which the golden MFJS fixture pins byte for byte. | PassthroughGoldenTest.kt > mfjs schema sanitizing is byte-stable |
| compact keeps tools and tool_choice and INHERITS the session effort | **duplicate**: Asserts compact keeps tools, tool_choice and inherited effort, which the byte-identical compaction-versus-turn test already checks by comparing the entire request. | PassthroughRequestBuilderTest.kt > compaction is built byte-identical to a turn |
| sampling params pass through when the strip quirk is off | **duplicate**: Golden carries temperature, top_p and top_k with the strip quirk off. | PassthroughGoldenTest > adaptive thinking rewrite and effort ladder are byte-stable |

### integrations/dialects/anthropic/src/test/kotlin/splice/dialect/anthropic/PassthroughStreamTranslatorTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| error event maps to the matching ErrorType | **duplicate**: Maps each Anthropic error wire type to ErrorType, but the app-level failure tests already exercise these classifications end to end through the heads. | OneEngineThroughHeadsTest.kt |
| no message_stop is a retryable truncation failure | **duplicate**: A stream ending without message_stop yields the same Torn NO_TERMINAL cause that the read-tear test already asserts. | PassthroughStreamTranslatorTest.kt > PassthroughReadFailureTest > a read tear keeps the open tool and bill unless the client is gone |
| stop_reason max_tokens marks the turn incomplete | **duplicate**: Same max_tokens-to-incomplete mapping, asserted on the client-facing stop_reason. | PassthroughNativeWireTest > a tool call cut by the upstream's max_tokens reaches the client as max_tokens, opened with its real usage |
| the flat cache_creation key still wins over the nested object | **duplicate**: Sends flat 12 beside nested 99 and asserts cache write 12, so nested precedence or summing fails there. | PassthroughOutputShapeTest > shape usage stays disjoint and a usage-only delta preserves the stop reason |
| an opened but empty thinking block does not count as delivered content | **duplicate**: An opened but empty thinking block asserts emittedThinking is false, the same gate the whitespace-only thinking test asserts with a near-identical fixture. | PassthroughStreamTranslatorTest.kt > a whitespace-only thinking delta does not count as delivered content |
| stop_reason model_context_window_exceeded triggers client compaction | **duplicate**: Same stop reason checked at the client line; AnthropicRepliesPropertyTest asserts TooLong. Only the log wording is extra. | ReadOnceStandardThroughHeadsTest > a stop_reason model_context_window_exceeded after content says the answer filled the window |
| the capacity breach cancels the upstream instead of draining it | **duplicate**: Asserts the runaway guard stops upstream collection at the breach, which the open-block-registry test already asserts by counting emitted events at the cap. | PassthroughStreamTranslatorTest.kt > PassthroughRunawayCancellationTest > open block registry count trips the shared capacity guard |
| neutral head forwards a web_search_tool_result block verbatim | **duplicate**: On the neutral head both block types reach openRawBlock, as does the fallback branch. | PassthroughServerToolForwardTest > neutral head forwards a server_tool_use block and its args verbatim |
| neutral head forwards citations_delta on a live text block | **duplicate**: Neutral quirks; asserts both citations survive on the text block. | PassthroughNativeWireTest > a collected body keeps server tool input and every citation, and ends a cut tool as max_tokens |
| a duplicate start at a live tool index closes the evicted block | **duplicate**: Same kind-independent retire path; asserts the evicted block closes before the replacement opens. | PassthroughBlockEvictionTest > a duplicate start at a live thinking index signs the evicted block |
| a well-formed turn is untouched by the eviction guard | **duplicate**: Asserts the same wire call list as the full-turn test on the identical fixture, so it adds no distinct failure it would not already catch. | PassthroughStreamTranslatorTest.kt > full turn re-indexes blocks, synthesizes one signature, and normalizes usage |

### integrations/dialects/anthropic/src/test/kotlin/splice/dialect/anthropic/PassthroughSystemPromptTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| append leaves every client block byte-identical, cache_control breakpoint included | **duplicate**: Checks append leaves client blocks byte-identical including cache_control, which the client-metadata append test asserts with a full request equality. | PassthroughClientSystemMetadataTest.kt > append still keeps all client blocks unchanged and adds an uncached trailing block |
| replace makes the prompt the whole system field, the client blocks gone | **duplicate**: Checks replace makes the prompt the whole system field with client blocks gone, which the lookalike-prefix replace test already asserts through full request equality. | PassthroughClientSystemMetadataTest.kt > lookalike prefixes and non text blocks do not survive replace |

### integrations/dialects/anthropic/src/test/kotlin/splice/dialect/anthropic/PassthroughToolReferenceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| every tool one search loaded retains its native reference | **duplicate**: Blocks are scrubbed independently, so a second reference exercises nothing new. | PassthroughToolReferenceTest > a tool ToolSearch loaded reaches kimi through its native reference |

### integrations/dialects/anthropic/src/test/kotlin/splice/dialect/anthropic/failure/AnthropicRepliesPropertyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a stop_reason refusal reads as Refused(MODEL) carrying its category and explanation | **duplicate**: With its null-details and both-fields siblings, it asserts every quoting branch through the real translator. | ClassifierRefusalDeliveryTest > a category or an explanation given alone is quoted alone |
