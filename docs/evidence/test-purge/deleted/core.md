# Deleted tests: core (130)

### core/src/test/kotlin/splice/core/auth/ClientAuthProviderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| credentials are the forward-mode marker, never null | **types-prove-it**: credentials() is declared to return non-null Credentials, so the never-null claim is guaranteed by the compiler and only the constant value is left. |  |
| a success is the forwarded login accepted, dated | **duplicate**: The neighbour asserts a 200 yields Accepted with its date; recovery after a 401 is asserted in the transport test. | ClientAuthProviderTest > an answer that says nothing about the login leaves the last verdict standing |
| refresh is inert and still yields the forward-mode marker | **restates-source**: refresh() returns the ClientForwarded constant, and the test compares it to that same constant, so it fails only if the line is edited on purpose. |  |

### core/src/test/kotlin/splice/core/auth/CredentialExpiryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a healthy lifetime is still now plus seconds - DR-177 status quo | **duplicate**: Healthy now-plus-seconds arithmetic is asserted by the Kimi refresh-threshold tests on real lifetimes; this unit check is measured redundant. | KimiAuthProviderTest.kt > refresh threshold math on healthy expires_in lifetimes |
| a lifetime whose milliseconds do not fit degrades to the synthesized ceiling - DR-177 | **duplicate**: Its input Long.MAX_VALUE/1000+1 is in the trap-control list, which asserts the same ceiling equality for it. | CredentialExpiryTest.kt > no input can produce a never-expiring credential - DR-177 trap control |
| a lifetime that fits in millis but overflows the clock also degrades - DR-177 | **duplicate**: Its input Long.MAX_VALUE/1000 is in the trap-control list, which asserts the ceiling equality for it. | CredentialExpiryTest.kt > no input can produce a never-expiring credential - DR-177 trap control |

### core/src/test/kotlin/splice/core/auth/ForeignHostLogTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a refused Host is logged once however often it returns | **duplicate**: The control-plane test sends three foreign-Host requests and asserts exactly one security line naming the listener. | ControlServerAccessTest > a request naming a foreign Host is refused before any route runs |
| past the cap the names go unnamed, said once | **duplicate**: The doubling test drops the first 17 lines and checks the exact counts, so a changed cap or missing notice shifts it. | ForeignHostLogTest > past the cap the refusals are counted, said at each doubling |

### core/src/test/kotlin/splice/core/auth/RefreshOutcomeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| failure lines are pairwise distinct so operators can tell the stories apart | **duplicate**: Its distinctness check is weaker than the sibling test, which already requires each failure line to carry its own distinguishing marker. | RefreshOutcomeTest.kt > every failure branch nulls with exactly one tagged distinguishable line |

### core/src/test/kotlin/splice/core/config/v4218/UserHomeContractTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| within outranks HOME for its block and restores the answer after - V4-218 | **duplicate**: The sibling test asserts inside a within block that dir is the outer path and that HOME returns after it, so this one adds nothing. | UserHomeContractTest.kt > within restores the outer answer when its block throws, nested or not - V4-218 |
| a blank CODEX_HOME names no home and an explicit one wins over the default | **duplicate**: Blank CODEX_HOME falling back to HOME is asserted through the hook; explicit CODEX_HOME winning is asserted by its neighbour. | PeerCodexHookTest > blank CODEX_HOME attaches to the injected home and never the working directory |

### core/src/test/kotlin/splice/core/failure/SpliceLinesPropertyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an unstated billing-cycle limit quotes its words and says no resend | **duplicate**: Quoting of a billing-cycle limit is asserted by the provider-words property, and its no-resend claim by the R-line property, both over generated cases. | SpliceLinesPropertyTest.kt > provider words appear only in verdict, payment and terminal-limit lines |
| pooled handed-over limits name the spent window when known and fall back cleanly when absent | **duplicate**: Pooled weekly and unwindowed sentences are asserted elsewhere, and HoldsThroughHeadsTest asserts the pooled 5-hour wording. | NoHoldSentencesTest (the test asserting pooledWindowText and pooledNoWindowText) |
| every line is one splice line of one or two sentences within 240 characters | **duplicate**: It runs the same assertReadable helper over the same generator with another seed, so the length and sentence checks are a strict subset of the sibling. | SpliceLinesPropertyTest.kt > no line holds a code, a count of tries, a host, a URL, an instant, a path, an id, a key or a stop phrase |

### core/src/test/kotlin/splice/core/failure/UnknownFieldsWordingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the refusal is final for the same bytes | **duplicate**: The head-level refusal asserts status 400 and x-should-retry false for the same unknown field. | LeftOutFieldsTest > turned off for one provider, the turn is refused there and runs on another |

### core/src/test/kotlin/splice/core/listen/InheritedSocketsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| no variables means every listener binds itself | **duplicate**: Absent LISTEN_PID takes the same not-addressed-to-us return; breaking it would also fail every daemon boot test. | InheritedSocketsTest > descriptors meant for another process are left alone |
| a missing head is allowed and binds itself | **duplicate**: The stale-head test also omits head-b and asserts the rest are adopted. | InheritedSocketsTest > a socket for a head splice toml no longer names is left with the manager, and the rest are adopted |

### core/src/test/kotlin/splice/core/media/ImageHeaderProbeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a webp extended header decodes its minus-one canvas - DR-155 | **duplicate**: The ICC arm reads a 64x64 VP8X and fails if the minus-one +1 is dropped, so this arm adds only more sizes. | ImageHeaderProbeTest > a webp dimension chunk is found behind an ICC profile chunk - DR-155 |
| the live 1x1 that killed six turns is proven under an 8px floor - DR-155 | **duplicate**: Dropping a 1x1 PNG runs the same comparison the per-edge arm checks at 7x8, and the jpeg 1x1 arm also asserts a 1x1 drops. | ImageFloorTest > the floor is per-edge and the boundary value itself passes - DR-155; ImageFloorTest > classification comes from the bytes, not the declared media type - DR-155 |
| a null floor never drops, not even a real 1x1 - DR-155 | **duplicate**: Both dialect tests send a 1x1 with no floor configured and require it to ride upstream. | ChatImageFloorTest > with no floor configured the same 1x1 rides upstream untouched |
| the reason names the actual floor - DR-155 | **restates-source**: It compares a literal message string to itself and goes red only on a deliberate wording edit, with no behaviour beyond that text. |  |

### core/src/test/kotlin/splice/core/memory/HeapBudgetTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| process reservations leave proportional room for uncharged live objects and copies | **duplicate**: The share table pins the ledger at half the heap for large heaps through requests.limitBytes. | HeapBudgetTest > request bodies leave a quarter of a small heap free beside the resident allowance |
| a saturated read family leaves room for a maximum sized ingress request | **duplicate**: The read-share limit and the root keeping its remaining quarter are asserted with exact byte counts. | HeapBudgetTest > a read share refuses cumulative reservations and growth without taking the root's remaining heap |
| domains cannot each spend the same free heap | **duplicate**: Root refusal at capacity is asserted by the concurrent-admissions arm and debit and return by the request-lease arm, so this adds no new state. | HeapBudgetTest > concurrent admissions cannot overspend; HeapBudgetTest > a request's lease is debited from the ledger and returned to it |
| handoff never refunds while another owner retains the same objects | **duplicate**: Its share-then-close no-refund invariant is the one the closed-read arm asserts with the same ledger values after owners release. | HeapBudgetTest > a closed read keeps split shared outputs charged until their last explicit owner releases |
| partitioning a peak never refunds its retained owner during handoff | **duplicate**: Split-then-share with no refund during handoff is the same invariant the closed-read arm checks, down to the same charged totals. | HeapBudgetTest > a closed read keeps split shared outputs charged until their last explicit owner releases |
| concurrent admissions cannot overspend | **duplicate**: Root and views share one ledger lock and charge path; the parallel views test races the same code. | HeapBudgetTest > parallel reads cannot each spend their domain's same free quota |

### core/src/test/kotlin/splice/core/mode/ModeSettingsReaderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a well-formed table rides as on and heads, inline or as a sub-table | **duplicate**: Inline on and heads are asserted by the neighbour; sub-table flattening is generic TOML splitting, not mode reader logic. | ModeSettingsReaderTest > an entry for a provider the file does not hold leaves the mode as the rest of its table says |

### core/src/test/kotlin/splice/core/model/CacheWriteTtlTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an hourly write bills at the hourly price and a five-minute write at the cheaper one | **duplicate**: The mixed-duration figure pins both the five-minute and hourly Opus prices. | CacheWriteTtlTest > a turn that wrote at both durations pays each share at its own rate |

### core/src/test/kotlin/splice/core/model/ClientSpellingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a row over the floor is handed to the client with the 1M hint, and one under it as it is | **duplicate**: Whether a row over the floor gets the 1M spelling is decided at 424,999 and 425,000 by the floor arm, which already fails on any spelling change. | ClientSpellingTest > the floor is the smallest window holding twice the image cap of screenshots, rounded up |

### core/src/test/kotlin/splice/core/model/LiveWindowsCatalogTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| live hands a field reader the catalog in force | **duplicate**: The field reader gets its window through live(), which the every-window-method arm already asserts end to end; a broken live() fails there. | LiveWindowsCatalogTest > every window method answers from the declaration in force now |

### core/src/test/kotlin/splice/core/model/ModelCatalogTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| unknown families fall to the default - never substring-matched | **duplicate**: Its unknown-family assertion equals the default-override arm's 272k default, and its substring check cannot fail because the rule's window is also 272k. | ModelCatalogTest > default override applies only when positive |
| wrap unwrap and suffix strip | **duplicate**: Wrap and unwrap are asserted by the wrapped-ids arm and bracket stripping, including the containsMatch 1m case, by the non-tier brackets arm. | ModelCatalogTest > wrapped ids keep the discovery prefix and display names - allowlist stays unwrapped; ModelCatalogTest > non-tier brackets ship byte-identical and only trailing tier hints strip |
| the 500k scale is declaration-order-proof | **duplicate**: A stripped-key collision would already give the two tier rows the wrong windows. | ModelCatalogTest > two tier rows on ONE upstream model keep their own windows |
| a DECLARED 1m row needs no exemption - the arithmetic already yields exactly 1 | **duplicate**: It asserts scale 1e6 for a declared 1m row, the same expected value the usage-scaling arm asserts for grok-4.3[1m]; the 256k identity line adds nothing. | ModelCatalogTest > usage scaling gives a row a window the client cannot be told about |
| a window edit reaches a running process through the window that session reported | **duplicate**: Its 400k-over-272k scale is the session-own-window arm's exact assertion, and the launch-window follow is asserted by the live-declaration arm. | SessionWindowScaleTest > a session's own window replaces the launch env for an env-governed id; LiveWindowsCatalogTest > every window method answers from the declaration in force now |
| a 1m id ignores the posted session window | **duplicate**: Its Hint(400k) scale of 1e6 on a 1m id is the same final line the request-window arm asserts. | SessionWindowScaleTest > a window read off the request stands where a 1m id's million would |

### core/src/test/kotlin/splice/core/model/ModelListWireTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a row with nothing of either shape gets both, the provider that serves it named as its owner | **duplicate**: Filling owner and dates is asserted here, and type and object overrides by the published-facts neighbour. | ModelListWireTest > a date or owner in a type its shape does not allow is filled as if it were absent |

### core/src/test/kotlin/splice/core/model/ReadableIdsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a readable name reaches the upstream model its selector names | **duplicate**: The hinted readable name exercises the same unwrap, stripSuffixes and selectorOf results. | ReadableIdsTest > a window hint on a readable name stays on the model |
| a provider keyed by a lab's other name leaves the lab's name out of its models, as its head does | **duplicate**: Its nameOf of grok-4.7 on the xai provider is asserted verbatim by the whole-name arm, and the build-latest case follows the same naming rule. | ReadableIdsTest > the whole name a client was given before the short one still reaches its model |

### core/src/test/kotlin/splice/core/model/TokenCostTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the measured deepseek session prices at the published off-peak flash card | **duplicate**: Same arithmetic and measured total are asserted exactly elsewhere. | SessionCostTest > two heads on one provider price differently and never leak into each other |
| peak is twice off-peak and is never silently averaged with it | **tests-its-own-stand-in**: Asserts peak equals exactly twice off-peak using rates the test itself defines as 2x; TokenCost and ratesFor contain no peak selection logic to break. |  |
| a head card wins over the provider model entry | **duplicate**: Head-override-first through ratesFor is asserted with the same two prices via SessionCost. | SessionCostTest > two heads on one provider price differently and never leak into each other |
| a zero-token session costs nothing and says so | **duplicate**: Checks that an empty token bucket prices to zero, the same zero-bill arithmetic that the all-zero usage test already asserts. | TurnBillTest > a reported all-zero usage remains a measured zero-dollar bill |
| OpenAI's line is MORE than 272K, so exactly 272000 input tokens stays at the base card | **duplicate**: The xAI test puts 199999 input exactly on the threshold at base price, so a > to >= change fails there. | TokenCostTest > a request that reaches xAI's 200k line bills every token at the tier, output included |

### core/src/test/kotlin/splice/core/model/TurnBillObservedPriceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| known output with no input group still has a lower bound | **duplicate**: Checks the output-only lower bound and null usd, which the output-with-unknown-input test already asserts on the same counters path. | TurnBillObservedPriceTest > output with unknown input cannot assume either declared tier |
| all observed zeros remain a known zero price | **duplicate**: Asserts TurnBill.usd of counters(Usage()) is 0.0, which the all-zero usage test already checks through priceOf on the same input. | TurnBillTest > a reported all-zero usage remains a measured zero-dollar bill |

### core/src/test/kotlin/splice/core/model/TurnBillTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| missing token counts do not become a zero-dollar bill | **duplicate**: Asserts absent tokens yield a null usd, which the absent-cache-buckets test covers on the same TurnBill.usd path. | TurnBillObservedPriceTest > a price cannot replace absent cache buckets with measured zeros |
| a row written before the absorbed counters prices exactly as it did | **duplicate**: Plain rows without absorbed counters, including cache-write subtraction, are priced exactly elsewhere. | SessionCostTest > cache-WRITE tokens bill at the declared cache_write rate, not at the input rate |
| absorbed rounds on one side of a tier price exactly, and straddling ones within the tier premium | **duplicate**: Dropping the request count does not turn it red; per-request tier separation is asserted by its neighbour. | TurnBillTest > each absorbed round is priced as a request of its own, at its own tier |

### core/src/test/kotlin/splice/core/parse/AnthropicParseTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| string content becomes a single text block | **duplicate**: Message and tool_result content share ContentSerializer's bare-string branch, asserted on the wire elsewhere. | ChatRequestBuilderTest > tool_result is emitted before sibling user text so the tool message follows the assistant |
| adjacent system blocks concatenate with no invented separator | **duplicate**: The rich fixture asserts the exact concatenated system text, so an invented separator fails it. | AnthropicParseTest > rich fixture - tools, results, images, replay, unknown blocks, system blocks |
| the attribution block is dropped so the system text is stable across first prompts | **duplicate**: Two dialect tests assert identical attribution-free system text across fingerprints. | ResponsesAttributionBlockTest > two first prompts build the same instructions, with no attribution text in them |
| the raw body keeps the attribution block, which is what the passthrough forwards | **duplicate**: Passthrough test asserts the raw body's attribution block is forwarded. | PassthroughAttributionBlockTest > the faithful passthrough head forwards the attribution block as the first system block |
| tool_result with bare string content parses | **duplicate**: Bare-string tool_result content is asserted on the Chat wire. | ChatRequestBuilderTest > tool_result is emitted before sibling user text so the tool message follows the assistant |
| tool_result carries the structured is_error flag | **duplicate**: LoopGuard tests distinguish true, false and absent is_error from parsed bodies. | LoopGuardTest > is_error false wins over a marker the tool output happens to contain |

### core/src/test/kotlin/splice/core/perf/PromptTokenEstimateTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a request of text alone is its bytes over three | **duplicate**: Asserts a text-only request equals fromBytes of its length, the identical assertion the plain-text document test makes on the same path. | PromptTokenEstimateTest > a plain-text document counts by its text, not at the flat media cost |

### core/src/test/kotlin/splice/core/perf/TurnPerfTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a single SSE attempt retains one transport start | **duplicate**: Checks a lone SSE attempt retains one transport start, which the earlier test asserts after the same UpstreamAttemptTiming construction. | TurnPerfTest > transport starts survive timing resets without changing accepted-round attempts |
| websocket acceptance retains zero and a protocol change retires its callbacks | **duplicate**: Zero waits and stale-attempt rejection share one record path; WS acceptance timing is also covered. | TurnPerfTest > upstream milestones retain measured zero and never reuse an earlier attempt |
| hasMark reflects whether a stage has been recorded | **duplicate**: hasMark's recorded and unrecorded answers drive the first-delta behaviour asserted elsewhere. | ClientChannelProgressTest > a delta splice writes before the first upstream byte is not the model's first token |
| unmeasured timings are absent and a measured zero retains its event kind | **duplicate**: Persisted rows assert unmeasured timings absent, measured zeros kept and gap kind. | PerfStatsTest > measured rows carry timing fields while unmeasured rows omit them |
| maxima keep the longest value and its event kind while snapshots remain immutable | **duplicate**: Ties, longer replacement, kind and snapshot immutability are asserted through the same recordMax. | TurnPerfTest > epoch maxima keep zero ties and immutable intervals through a wall clock jump |

### core/src/test/kotlin/splice/core/perf/observation/PerfToolBehaviorTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| overlapping tools remain correlated and finish after their request once | **duplicate**: Distinct tool ids are asserted here; finish-once and duration are in PerfToolBehaviorTest's prepared completion. Tools hold no request-finish state. | McpObservationTest > owned MCP calls retain independent session links without inference lifecycle events |

### core/src/test/kotlin/splice/core/pool/UpstreamPoolTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| turns in flight together are spread over the servers, the first listed first | **duplicate**: Its first-listed spread of turns across a, b, c is asserted again by the new-session assignments s1 to s4 alternating a, b, a, b. | UpstreamPoolTest > a session's later turns go back to the server that served it, however busy, and new sessions are balanced |
| a server that failed its health check takes no turn until a check passes | **duplicate**: Failed-health exclusion is already asserted by the preferred-server test when b is unhealthy and turns go to a; the extra readings add no new behaviour. | UpstreamPoolTest > a person's preferred server takes their turns however busy, while it is healthy |
| under a per-server cap a full preferred server gives a new session's turn to the least busy with room | **duplicate**: Full-preferred-server routing to the least busy server with room is asserted again by the session-home test (c, not b) under the same reserve setup. | UpstreamPoolTest > a session whose server is full goes to the least busy healthy server with room and keeps its home |
| turns admitted before any of them leased never add up past the cap, a lease already taken included | **duplicate**: Server-level test asserts reservations plus a taken lease never exceed the cap. | ServerLoadTest > turns admitted before any leased never add up past inflight_per_upstream, a lease already taken counted |
| a pool given its cap when it is made holds it from its first lease, before any turn is reserved | **duplicate**: Pool built with a cap refuses past it before any reservation, asserted through UpstreamPools. | UpstreamPoolsTest > a pool made after server mode named its per-upstream cap holds it from its first turn |

### core/src/test/kotlin/splice/core/process/LinuxProcStatTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an unavailable later field does not erase earlier evidence | **duplicate**: Short and malformed stat records are exercised through the process subtree. | ProcTableTest > a server subtree includes the wrapper child but not an unreadable parent |

### core/src/test/kotlin/splice/core/prompt/HeadSystemPromptTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an absent config resolves nothing | **duplicate**: An absent config is the default HeadSystemPrompt with no text or file, and the layers test already asserts that resolves to nothing. | SystemPromptLayersTest > a head with no prompt and no projects resolves nothing at all |
| replace mode is carried to the seam and named in the source | **duplicate**: Carrying replace mode for head text is already asserted by the head-replace layers test; only a source label string differs. | SystemPromptLayersTest > a replace at the head layer keeps every later append after it |
| a prompt file is read at load and named in the source | **duplicate**: Reading a prompt file at load and returning its text is asserted by the relative-file layers test, which checks the read path and the content. | SystemPromptLayersTest > a quoted key and a home-relative root resolve, and a relative file reads under the root |
| a missing file is a config error naming the path, never an empty prompt | **duplicate**: A missing or unreadable prompt file already fails at load with the file named, asserted by the project-file refusal test. | SystemPromptLayersTest > a project prompt file that cannot be read is refused at load, never skipped |
| strip mode is carried to the seam, named in the source, and its patterns are parsed at load | **duplicate**: Strip mode reaching the seam is only the mode and source label; the replace-mode propagation test covers the same carry path. | SystemPromptLayersTest > a replace at the head layer keeps every later append after it |
| a strip layer whose file holds a bad regex is a config error at load, never a layer that strips nothing | **duplicate**: A bad regex in a strip file raises the same load-time error from the same parser, which the paragraph strip test already asserts by line. | ParagraphStripTest > a line that is not a regex is a config error naming the line |

### core/src/test/kotlin/splice/core/prompt/ParagraphStripTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a pattern is a find inside the paragraph, so a heading paragraph can be named by any of its lines | **duplicate**: Its plausible break, full match instead of find, fails the prefix-pattern test. | ParagraphStripTest > a matched paragraph is deleted and every other paragraph keeps its bytes and order |
| the count distinguishes nothing matched from some matched from all matched | **duplicate**: All-stripped yielding nothing is asserted on the wire; counts 1 and 2 are asserted by neighbours. | PassthroughSystemPromptTest > strip drops a block stripped to nothing and leaves an untouched request the same instance |
| a removed paragraph takes exactly one separator with it, never leaving a double gap | **duplicate**: Exact output after removals, separators included, is asserted by the first strip test. | ParagraphStripTest > a matched paragraph is deleted and every other paragraph keeps its bytes and order |

### core/src/test/kotlin/splice/core/prompt/SystemPromptLayersTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| append everywhere stacks all three layers in order head then project then project-head | **duplicate**: Head, project, project-head append order is asserted by the head-replace test, which yields N, P, H in the same order. | SystemPromptLayersTest > a replace at the head layer keeps every later append after it |
| two replaces - head and project - leave the project replace and the later append | **duplicate**: A head replace under a project replace is dropped by the project-replace test, which asserts the same P, H result. | SystemPromptLayersTest > a replace at the project layer drops the head layer and keeps the project-head append |
| two replaces - project and project-head - leave only the deepest replace | **duplicate**: Project replace dropping the head layer and project-head replace dropping the project layer are each asserted, so the pair adds nothing. | SystemPromptLayersTest > a replace at the project-head layer drops both earlier layers |
| a replace at every layer leaves exactly one layer - the last one stands | **duplicate**: An all-replace fold leaving only the deepest layer repeats the project-head replace test, which asserts the same single-layer result. | SystemPromptLayersTest > a replace at the project-head layer drops both earlier layers |
| the cwd itself counts as its own project root | **duplicate**: That test resolves cwd equal to the project root and expects the project layer. | SystemPromptLayersTest > a project-head layer for a DIFFERENT head does not apply |

### core/src/test/kotlin/splice/core/reasoning/ReasoningHistoryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| text coalescing and a split UTF16 surrogate pair preserve history identity | **duplicate**: Split surrogate pairs are chunked at size 1 and 2 in the vector test, which asserts the same pinned identity key for every chunk size. | ReasoningHistoryTest > installed history vectors preserve UTF16 units and snapshots across encoding boundaries |

### core/src/test/kotlin/splice/core/reasoning/ReasoningReplayEnvelopeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a real item still round-trips - DR-76 control | **duplicate**: A real item's encode-then-decode is a control already implied by the roundtrip test, which asserts full equality of a real item. | ReasoningReplayEnvelopeTest > readable reasoning content survives encrypted envelope roundtrip without changing v1 |

### core/src/test/kotlin/splice/core/terminal/CliPaletteTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| NO_COLOR wins at any value, including empty | **duplicate**: Empty NO_COLOR beating a 256color TERM is asserted through a real command. | ModelsCommandTest > NO_COLOR in the caller's env reaches the report, which is then its plain text |
| no colour emits no escape bytes | **duplicate**: A rendered NO_COLOR table is asserted to contain no escape byte. | StatusTableTest > state survives NO_COLOR, carried by the glyph rather than the tone |

### core/src/test/kotlin/splice/core/topology/AuthKindDefaultsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| Muse registers its own credential and records the native file only for doctor | **restates-source**: Most asserts copy Muse literals (wire name, Muse Code, both paths) back from the source; keep only the isOAuth registration and the defaultAuthFileFor equality, which test behaviour. |  |

### core/src/test/kotlin/splice/core/topology/DiscoveredCatalogTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| nothing discovered is exactly the declared catalog | **duplicate**: Empty discovery keeping the declared catalog is also checked by the next test, which asserts the same declared rows survive when discovered models are added. | DiscoveredCatalogTest > discovered models follow the declared rows in endpoint order, and a declared row keeps its model |

### core/src/test/kotlin/splice/core/topology/DoorSelectorAliasesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an alias of a prefix to a provider splice toml declares says nothing | **duplicate**: An alias of a prefix to a declared provider yields no findings, the same outcome and code path as the old-custom-prefix test right beside it. | DoorSelectorAliasesTest > an old custom prefix is an alias too, and so is the one a head gave |

### core/src/test/kotlin/splice/core/topology/ListedRatesCatalogTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a declared row with no rates takes the card the provider lists for it | **duplicate**: A declared row with no rates taking the listed card is the same mechanism the tier-suffix test exercises on a declared row with no rates. | ListedRatesCatalogTest > a listed card reaches a row that stands behind a tier suffix, under its bare id |
| a discovered model takes its listed card, and one the provider lists no price for stays unpriced | **duplicate**: A discovered model taking its listed card is the path the tier-suffix test sends a discovered id through; the unpriced half is already asserted by the vendor-price test. | ListedRatesCatalogTest > a listed card reaches a row that stands behind a tier suffix, under its bare id |
| a card written on the row wins over the listing | **duplicate**: Swapping row and listing precedence also lets the listing beat the head card, which fails the survivor. | ListedRatesCatalogTest > a head's own card wins over the listing and over the row |

### core/src/test/kotlin/splice/core/topology/NativeCodeModeTimeoutRetirementTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an ordinary provider configuration keeps the absent timeout setting valid | **duplicate**: Every topology parse builds quirks without the timeout, so rejecting absence fails widely. | HeadRatesOverrideTest > the head card overrides the provider entry for the ids it names and only those |

### core/src/test/kotlin/splice/core/topology/PooledClientModelTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| two published ids spelling one declared row present its Claude model once, on the exact id | **duplicate**: Two published spellings of one row presenting one override is the same single-presenter outcome the first-spelling test asserts, and a double presenter would fail there too. | PooledClientModelTest > with no published id equal to the declared one, the first that spells it presents it |

### core/src/test/kotlin/splice/core/topology/ProviderFamilyRuleTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| every registered auth kind names a family, so a new kind cannot arrive uncoloured | **duplicate**: It compares against the registry's kinds and needs a non-null family-derived name for each. | HeadVoiceFactsTest > every sign-in splice runs names the company a person signs in with |
| a family the operator wrote names a rented GPU behind a tunnel, which its address cannot | **duplicate**: Dropping `provider.family ?:` makes the vast tunnel local, which that test refuses. | HeadVoiceFactsTest > a provider splice cannot name is not named, and is not taken for a local one |
| runtimes on the operator's own machine are one family, whatever each is called | **duplicate**: Same loopback api-key rule; extra key names exercise nothing different. | HeadVoiceFactsTest > a model server on this machine is local and names no provider |

### core/src/test/kotlin/splice/core/topology/TopologyResolveHeadKeyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| resolves a topology key verbatim | **duplicate**: Verbatim key resolution is asserted again by the key-beats-command test, which resolves key b to itself and would fail on the same mistake. | TopologyResolveHeadKeyTest > a key match wins over any command match |
| resolves a wrapper command to its topology key | **duplicate**: Command matching is asserted there; losing it would empty the two-key list. | TopologyResolveHeadKeyTest > two heads sharing a command are ambiguous, not unknown |
| unknown names resolve to null | **duplicate**: An unknown name returning null is asserted by the ambiguous-command test, which checks resolveHeadKeys of nope is empty beside a null resolveHeadKey. | TopologyResolveHeadKeyTest > two heads sharing a command are ambiguous, not unknown |
| two heads on the same port collide, naming both - JW-13 | **duplicate**: Asserts the same grouping of port owners; head-to-head uses the identical groupBy. | ConfigHonestyPinsTest > portCollisions counts the control plane as a listener - V4-109 |
| portCollisionMessage names both heads and the port - JW-13 | **restates-source**: It compares the exact message literal the source builds with the same literal; it goes red only when that line is edited on purpose, while the collision test already checks heads and port. | TopologyResolveHeadKeyTest > two heads on the same port collide, naming both - JW-13 |

### core/src/test/kotlin/splice/core/topology/availability/ProbeSingleUrlFindingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an openai-chat provider on one base_url is one the probe can ask | **duplicate**: It asserts a valid single openai-chat provider yields no findings, which the refusal test already shows since its expected findings never name index 0 for the valid solo entry. | ProbeSingleUrlFindingTest > an entry that is no provider, a pool, another dialect or a repeat refuses boot at its place |

### core/src/test/kotlin/splice/core/turn/HeadStopSignalTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a fresh head generation cannot reset the old signal | **duplicate**: Only sharing stop state between instances would fail it, which nobody would do. | HeadStopSignalTest > child work observes its head stop fence before unwinding |

### core/src/test/kotlin/splice/core/usage/ModelWeekRetentionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a different account week carries nothing forward, as before | **duplicate**: Asserts the next week carries an empty model list. | ClaudeUsageProbeTest > a reading with no model weeks keeps the last ones for the same week only |

### core/src/test/kotlin/splice/core/usage/PlanLimitOfTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a rejected five-hour claim with its reset ahead is a spent plan window | **duplicate**: A rejected five-hour claim with a future reset is asserted as a plan limit again by the millisecond-reset test, which feeds the same spent() shape. | PlanLimitOfTest > a reset spelled in milliseconds is the same instant |
| every seven-day claim is a plan window a week long | **duplicate**: It generates seven_day_opus with resets and expects the plan lift, so PlanLimits must accept it. | AnthropicRepliesPropertyTest > every Anthropic error reply reads as the kind its status and error type name, at the lift it states |

### core/src/test/kotlin/splice/core/usage/QuotaHeadersTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the unified family from a passthrough upstream round-trips through the snapshot | **duplicate**: Upstream unified utilization and reset are parsed and relayed; credential observations test covers the seven-day window. | QuotaTrackerTest > unified headers on the same round win over the extra family |
| fromUpstream ignores the x-codex family | **cannot-fail**: fromUpstream returns unified(header), which reads only anthropic-ratelimit-unified keys, so no x-codex or x-ratelimit key can change its result (QuotaHeaders.kt lines 69-81). |  |
| a refusal states rejected and the plain reset, which is the member a client reads | **duplicate**: Asserts rejected status, plain reset and accompanying window utilization. | QuotaTrackerTest > a rejected refusal states rejected and the plain reset, snapshot or no snapshot |
| the plain reset is opt-in and absent from every allowed response | **duplicate**: Exact key list excludes the plain reset; no production caller passes ALLOWED with a reset. | QuotaHeadersTest > BYTE IDENTITY - the default call writes today's family and not one member more |

### core/src/test/kotlin/splice/core/usage/UsageWarnPlanTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a subscription head at 99 percent of its 7d window is critical, and says which window | **duplicate**: Same 99 percent seven-day critical result; reset formatting is asserted by other UsageWarnPlanTest cases. | UsageWarnPayloadTest > a subscription head's warn speaks for its fullest live plan window |

### core/src/test/kotlin/splice/core/usage/v4425/PlanLimitRefusalZoneTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| non-billing reset windows avoid ISO text, an em dash and phrases that end a client's wait | **duplicate**: Generated lines cover every window, rejecting ISO dates, em dashes and stop phrases. | SpliceLinesPropertyTest > no line holds a code, a count of tries, a host, a URL, an instant, a path, an id, a key or a stop phrase |

### core/src/test/kotlin/splice/core/util/CancellablesBestEffortTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an arbitrary RuntimeException is captured, not propagated | **duplicate**: runCatchingBestEffort branches only on CancellationException and Error, so a RuntimeException takes the same capture path as the IllegalStateException test beside it. | CancellablesBestEffortTest > an IllegalStateException is captured, not propagated |

### core/src/test/kotlin/splice/core/util/JsonElementInternerTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| Aa and BB structural hash collisions have distinct tokens | **duplicate**: Its Aa/BB collision check is repeated by the values list in the later test, which asserts token equality matches JSON equality for both strings. | JsonElementInternerTest.kt > token equivalence agrees with JSON equality for nested arrays and scalar spellings |
| reordered fields have one token while their wire spellings stay distinct | **duplicate**: Reordered-object token identity is covered by the later test's reordered object pair; the remaining toString checks only re-test the JSON tree rendering, not the interner. | JsonElementInternerTest.kt > token equivalence agrees with JSON equality for nested arrays and scalar spellings |
| each raw instance is structurally hashed once including equal copies and collisions | **tests-its-own-stand-in**: It counts calls to a hash lambda the test itself injects, so it asserts the test's own counter rather than any output or user-visible behaviour. |  |
| duplicates preserve sequence order and counted multiplicity | **duplicate**: Order is preserved by List.map by construction, and copy/duplicate token identity is already asserted by the equivalence matrix test. | JsonElementInternerTest.kt > token equivalence agrees with JSON equality for nested arrays and scalar spellings |

### core/src/test/kotlin/splice/core/util/JsonWireTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| stream consumers keep the same bytes as the legacy tree wire including malformed surrogates | **duplicate**: Same surrogate and control list, compared with tree bytes through the stream writer. | JsonWireTest > a whole body is the legacy tree wire's UTF-8 bytes, exactly, however many scratch drains it takes |
| wire byte contracts retain array order exponent case empty containers and escaped keys | **duplicate**: Round-trips escaped keys, 1E2, arrays and objects byte for byte. | JsonWireTest > request nesting counts mixed containers but never quoted delimiters or escaped quotes |
| joined materialization preserves long borrowed spans and adjacent chunk boundaries | **duplicate**: Long spans around the buffer size, with offsets and surrogates, are compared through string and write. | JsonWireTest > stream escaping and UTF8 spans remain exact at scratch buffer boundaries |
| wire byte counts match the UTF8 encoder without allocating the wire byte array | **duplicate**: bytes() fails if the shared size counter miscounts any of these strings. | JsonWireTest > a whole body is the legacy tree wire's UTF-8 bytes, exactly, however many scratch drains it takes |

### core/src/test/kotlin/splice/core/util/SafeFailureTextTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| filesystem failures keep their safe diagnostic text - DR-65 control | **duplicate**: It asserts a NoSuchFileException keeps its path through SafeFailureText.render, which the HandledFailures test already asserts end to end for the same exception class. | HandledFailuresTest.kt > records handled failure, increments count, and emits safe log line |

### core/src/test/kotlin/splice/core/util/v4419/LocalTimeTextTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an instant is said in the zone it was given, with that zone's own abbreviation | **duplicate**: Asserts the exact formatted instant for Tokyo and Chicago. | PlanLimitRefusalZoneTest > the reset is said in the zone it is given, with that zone's abbreviation |
| the abbreviation follows daylight time instead of being a fixed label | **duplicate**: The formatter's z handles daylight time; hardcoding a label is not a realistic change. | PlanLimitRefusalZoneTest > the reset is said in the zone it is given, with that zone's abbreviation |
| no zone given reads the machine's own | **restates-source**: It compares LocalTimeText() with LocalTimeText(ZoneId.systemDefault()), which is the same expression as the constructor default, so it only fails if someone edits that default line on purpose. |  |

### core/src/test/kotlin/splice/core/version/ClientUserAgentMemoryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| another tool's User-Agent never becomes the one splice presents | **duplicate**: A non-Claude User-Agent returns no version from the parser, so the tracker never remembers it; the parser test and the older-client-does-not-take-identity-back test already catch that mistake. | ClientVersionTest.kt > Claude CLI user agent yields its dotted numeric version |

### core/src/test/kotlin/splice/core/version/ClientVersionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| statusline emits once per session without consuming aggregate or peer surfaces | **duplicate**: Once per session and unconsumed aggregate asserted; per-session independence is in the newest-version test. | ClientVersionSurfaceTest > health stays aggregate while statusline warns once for its session |

### core/src/test/kotlin/splice/core/wire/ErrorEnvelopeBytesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the envelope serializes to exactly the bytes the four hand-written sites produced | **duplicate**: Pins the exact same envelope bytes and key order without usage. | ErrorEnvelopeBytesTest > usage rides as a SIBLING of error, and is omitted entirely when absent |
