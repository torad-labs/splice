# Deleted tests: integrations-dialects-openai-chat (40)

### integrations/dialects/openai-chat/src/test/kotlin/splice/dialect/chat/ChatHonestEndingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a finished empty answer is the model's closed message, a cut one is not | **duplicate**: That and its length-cut sibling (empty_model) assert both halves of messageClosed end to end. | PersistedNamesTest > a finished answer with nothing in it ends clean and writes no cause |
| a stream stalled mid tool arguments leaves the tool open | **duplicate**: It asserts the same toolTearOpen flag as 10203 on a stream that ends by watchdog instead of a tear; measured redundant on branch coverage. | ChatHonestEndingTest > a stream torn mid tool arguments is a tear with the tool open |

### integrations/dialects/openai-chat/src/test/kotlin/splice/dialect/chat/ChatImageFloorTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an undersized tool_result image is declared inside the tool output | **duplicate**: It asserts the same tool-output marker sentence that 10215 asserts inside a tool_result; the only extra check is the absence of a follow-up message. | ChatImageFloorTest > a mixed tool_result marks each drop for what it was and forwards the rest |

### integrations/dialects/openai-chat/src/test/kotlin/splice/dialect/chat/ChatProseToolGrammarTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a text block is closed before a tool block opens | **duplicate**: It checks the same text-close-then-open call order on the delta path that 10229 checks; measured redundant on branch coverage. | ChatProseToolGrammarTest > prose and the first tool in one frame stay in order |
| the finish-reason flush closes prose before opening the deferred tool | **duplicate**: Its finish-flush close sequence is asserted again with identical call order by 10232, so a missing flush close fails both. | ChatProseToolGrammarTest > prose between a nameless slot and its flush is closed at the real open |
| prose between a nameless slot and its final echo is closed at the real open | **duplicate**: Same final-echo adoption path; asserts prose closes before the tool opens. | ChatToolFoldTest > a final echo adopting a pending slot closes the prose block first |

### integrations/dialects/openai-chat/src/test/kotlin/splice/dialect/chat/ChatReasoningReplayTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an earlier answer carries the reasoning the model wrote before it | **duplicate**: Its assertions (earlier assistant text and reasoning replayed on a self-served head) are a strict subset of the several-blocks test, which checks the same reasoning and text on the same mapping. | ChatReasoningReplayTest.kt > reasoning that reached the client as several blocks rides back whole and in order |
| an earlier tool call carries the reasoning that chose it | **duplicate**: Its tool-call id, reasoning-on-call and role order are each asserted by the several-blocks replay test or the shared assistant tool_calls message test. | ChatReasoningReplayTest.kt > reasoning that reached the client as several blocks rides back whole and in order; ChatRequestBuilderTest.kt > assistant text and tool_calls share one message |

### integrations/dialects/openai-chat/src/test/kotlin/splice/dialect/chat/ChatRequestBuilderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| base64 image maps to a data-url image_url part alongside text | **duplicate**: The data:image/png;base64 image_url mapping it checks is also asserted by the tool_result image follow-up test, which uses the same mapping. | ChatRequestBuilderTest.kt > tool_result images ride a follow-up user message with a reference marker |
| unreadable image source leaves an honest marker instead of dropping the message | **duplicate**: Asserts the unreadable-source marker on a user message of images only. | ChatImageFloorTest > an undersized and an unreadable image keep separate counts and reasons |
| a partially unreadable tool_result declares the dropped image | **duplicate**: Asserts the partial unreadable marker in tool output while the readable image forwards. | ChatImageFloorTest > a mixed tool_result marks each drop for what it was and forwards the rest |
| a message that maps to nothing does not leave two messages of one role in a row | **duplicate**: A message that maps to nothing merging two user turns into first and second is asserted verbatim by the wait-notice test on the same code path. | ChatReasoningReplayTest.kt > a turn that held only a wait notice still maps to nothing |
| a tool_result holding only an unknown block leaves a marker in the tool output | **duplicate**: The unknown-block marker and the no-leak check for tool-output omissions are asserted by the enumerated-block and tool_reference tests. | ChatRequestBuilderTest.kt > a block kind splice does not enumerate leaves a marker, not a silent drop; a tool_reference whose name is not a plain tool name keeps the omission text and never carries the name |
| no tool_choice field when there are no tools to choose from | **duplicate**: Golden request has no tools; an added tool_choice changes its bytes. | ChatContractTest > chat canonical request matches the golden bytes |
| a compact turn with no system prompt invents no system message | **duplicate**: Any compact-only system shaping breaks byte identity; a no-system-only variant is implausible. | ChatRequestBuilderTest > compaction is built byte-identical to a turn |

### integrations/dialects/openai-chat/src/test/kotlin/splice/dialect/chat/ChatStreamTranslatorTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| final-message tool_calls are harvested when no deltas carried them | **duplicate**: Harvesting tool_calls that only the final message carries is exercised by the final-only tool test, which fails if that harvest breaks. | ChatStreamTranslatorTest.kt > a final-only tool call alongside an echo of a streamed call is emitted, not dropped |
| truncated without finish is overloaded | **duplicate**: A stream cut without a finish frame mapping to overloaded is asserted by the stricter truncation test, which also checks OVERLOADED and the truncated wording. | ChatStreamTranslatorTest.kt > finish_reason null then truncation is a retryable failure not a clean stop |
| error frame is a failure | **duplicate**: An error frame becoming a failure whose evidence carries the message is asserted by the provider-words error test, which checks the same message field. | ChatProviderWordsTest.kt > an error event's cause quotes its message through the filter, and the log keeps the message |
| openai-shaped stream with explicit nulls stays clean and null-free | **duplicate**: Also sends content null and finish_reason null, and asserts the exact body text. | ChatStreamTranslatorTest > reasoning_content null is ignored but real reasoning opens a thinking block |
| watchdog fire without a finish stays an overloaded failure | **duplicate**: Asserts the watchdog cause on an unfinished stream; plain truncation yields the same overloaded type. | ChatHonestEndingTest > reader cancellation escapes unless the watchdog ended the round |
| content_filter maps to an honest failure, never a clean end_turn | **duplicate**: Asserts content_filter ends as an invalid_request failure with the filtered cause. | PersistedNamesTest > a filtered chat answer writes CONTENT_FILTERED |
| streamed tool_calls are not re-applied from a trailing final-message echo | **duplicate**: Its check that a trailing echo does not re-append arguments onto an open tool block is asserted by the nameless-pending echo test, which also asserts a single json delta. | ChatStreamTranslatorTest.kt > final-message name completes a nameless pending tool without duplicating args |
| finish_reason max_tokens marks the turn incomplete like the standard length | **duplicate**: That test asserts max_tokens and length both mark the turn incomplete, the same mapping this single-text max_tokens case asserts. | ChatHonestEndingTest.kt > the output cap inside a tool call ends the turn on the cap, not at tool_use or an error |
| truncated tool arguments plus a terminal is a Failure, not a corrupt Success | **duplicate**: Truncated tool arguments followed by a tool_calls finish must fail rather than succeed with corrupt JSON, which the honest-ending test asserts as a ToolTear failure. | ChatHonestEndingTest.kt > the output cap inside a tool call ends the turn on the cap, not at tool_use or an error |
| valid tool arguments still succeed with byte-identical wire | **duplicate**: It replays the same index-streamed tool call and asserts the same openTool, json and closeAll wire sequence as the tool_calls-by-index test. | ChatStreamTranslatorTest.kt > tool_calls stream by index and map to tool_use |
| an all-whitespace refusal buffer is not a refusal | **duplicate**: A whitespace-only refusal beside real content must stay a Success, which the empty-or-null refusal test asserts with a whitespace refusal frame. | ChatRefusalHonestyTest.kt > an empty or null refusal on every frame leaves a normal turn untouched |
| a numeric refusal flag is not a refusal | **duplicate**: A numeric refusal flag takes the same non-string primitive path as the boolean flag, which the boolean streaming test already asserts is not a refusal. | ChatRefusalHonestyTest.kt > a boolean refusal flag riding a working stream is not a refusal |
| a boolean refusal flag on a non-streaming final message is not a refusal | **duplicate**: Both carriers share one strIfString read. | ChatRefusalHonestyTest > a boolean refusal flag riding a working stream is not a refusal |
| a refusal whose second chunk repeats the first keeps both | **duplicate**: Repeated tokens already catch any substring dedup on deltas. | ChatRefusalHonestyTest > a token-streamed refusal keeps every word, repeats included |

### integrations/dialects/openai-chat/src/test/kotlin/splice/dialect/chat/ChatSystemPromptTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| append inserts the prompt after the client system messages and before the first user | **duplicate**: Its index mapping pins insertion after system and before user; the leads-the-conversation sibling asserts the content. | ChatSystemPromptTest > append leaves every client message byte-identical |

### integrations/dialects/openai-chat/src/test/kotlin/splice/dialect/chat/ChatToolFoldTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a final-only tool closes the streamed prose block before opening | **duplicate**: Asserts the same text-close-before-tool-open order as the pending-slot test; the only difference is the slot path, which that test already exercises. | ChatToolFoldTest.kt > a final echo adopting a pending slot closes the prose block first |
| final-message name and args both final-only open the tool with real input not empty | **duplicate**: Checks the adopted name and full final arguments on the same pending-slot path that the args-completed test already asserts. | ChatToolFoldTest.kt > stream args cut short are completed from the final copy, so the client gets the whole input |

### integrations/dialects/openai-chat/src/test/kotlin/splice/dialect/chat/ChatUsageTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| chat usage without a provider report has no observed billing counters | **duplicate**: Asserts the exact counter map, so any default-reported counter fails there. | ChatUsageTest > nested cached zero without input remains an observed cache bucket |
| flat cached zero aliases without input remain observed cache buckets | **duplicate**: Asserts a flat cached zero is observed; the DeepSeek fallback test covers the other alias. | ChatUsageTest > actual cache presence survives incremental output but default billing cache zero remains unknown |

### integrations/dialects/openai-chat/src/test/kotlin/splice/dialect/chat/IdSlotRequestTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a head without slot affinity sends no id_slot and holds no lease | **duplicate**: Built without affinity; a stray id_slot changes the golden bytes. | ChatContractTest > chat canonical request matches the golden bytes |

### integrations/dialects/openai-chat/src/test/kotlin/splice/dialect/chat/InBandErrorClassifiedTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an in-band 500 is a server error that heals | **duplicate**: A 500 in-band chunk is already asserted to read as the same server-error kind as its HTTP twin by the generated property test. | ChatRepliesPropertyTest.kt > the same error reads as the same kind as an HTTP body and as an in-band event |
| a typed in-band error the same bytes reproduce is not advertised as retryable | **duplicate**: invalid_prompt reads as Rejected, which is permanent by class; type-only lookup is exercised by other rows. | ChatRepliesPropertyTest > the same error reads as the same kind as an HTTP body and as an in-band event |
| a vendor's own numeric code is its kind, not an HTTP status | **duplicate**: The vendor code 1301 is in UNKNOWN_CODES and the property test already asserts an unnamed in-band code reads as Unrecognized, not a 5xx. | ChatRepliesPropertyTest.kt > a reply no table names is Unrecognized, with clientError set for a 4xx |
| an in-band rate limit is a rate limit | **duplicate**: rate_limit_exceeded in-band is checked against its HTTP 429 kind by the property test, which covers the same mistake. | ChatRepliesPropertyTest.kt > the same error reads as the same kind as an HTTP body and as an in-band event |

### integrations/dialects/openai-chat/src/test/kotlin/splice/dialect/chat/SlotAffinityTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a new conversation never takes a slot with a turn in flight | **duplicate**: Dropping the in-flight filter would hand a busy slot to a new conversation, which the rebuilt-table test asserts against via the in-flight lease. | SlotAffinityTest.kt > a changed slot count rebuilds the table, and an old lease ends on its own table |
