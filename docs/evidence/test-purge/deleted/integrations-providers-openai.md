# Deleted tests: integrations-providers-openai (6)

### integrations/providers/openai/src/test/kotlin/splice/provider/openai/ApiKeyAuthProviderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| env wins over file and store | **duplicate**: describe resolves the same chain with env, file and store all set and reports environment. | ApiKeyAuthProviderTest > describe names which link of the chain supplies the key |
| auth file beats store when env is absent | **duplicate**: The same chain with file and store reports file as the source. | ApiKeyAuthProviderTest > describe names which link of the chain supplies the key |
| store is the durable fallback when env and file are absent | **duplicate**: Store fallback key value is asserted by the blank-env case. | ApiKeyAuthProviderTest > blank env value falls through to the store |

### integrations/providers/openai/src/test/kotlin/splice/provider/openai/LiteHeaderEveryProviderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a codex-shaped quirk pair on gpt-6 still emits the lite header | **duplicate**: Asserts the lite header on a codex-shaped gpt-6 turn, which the named Codex test already asserts on both the first and compaction turns. | CodexProviderTest > a built turn carries codex-rs's session, thread and routing headers for its session |
| a grok-shaped quirk profile does not emit the lite header | **duplicate**: A grok profile with default lite quirks has no regex, so it only repeats the default-quirks no-header negative that the named test asserts. | LiteHeaderEveryProviderTest > an api-key openai head pinned to openai slash gpt-6 emits nothing |

### integrations/providers/openai/src/test/kotlin/splice/provider/openai/OpenAiChatTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| request builder maps messages, tools, and tool results to chat shape | **duplicate**: Re-checks the tool_calls and tool-role message shape already asserted by the dialect module's ChatRequestBuilderTest and its golden-bytes ChatContractTest, with no new case. | ChatRequestBuilderTest > assistant text and tool_calls share one message |
