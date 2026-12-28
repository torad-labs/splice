# Deleted tests: integrations-providers-anthropic (2)

### integrations/providers/anthropic/src/test/kotlin/splice/provider/anthropic/ClaudeRepliesPropertyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the updated-terms answer blocks the account until its owner accepts the terms, at any status | **duplicate**: The HTTP updated-terms block is status-independent in ClaudeReplies.blocked, and the heads test drives the same 400 answer to the same ACCEPT_TERMS block; the in-band twin (11474) stays. | AccountBlockThroughHeadsTest.kt > with no other login the turn ends naming the login and the terms its owner accepts in claude_ai |
| a bare 429 that names a wait is left to the standard reader | **duplicate**: A bare 429 carrying Retry-After is returned null by notClaudeCode, and the heads Retry-After 429 tests fail if that guard is removed, so this unit row repeats their check. | TransientRetryAfterThroughHeadsTest.kt > two held turns share repeated probes until a real answer wakes both |
