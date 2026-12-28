# Deleted tests: features-harness (7)

### features/harness/src/test/kotlin/splice/harness/AgentCallTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the next turn puts the call and its result back where the client holds the answer | **duplicate**: Asserts the answered call and result are put back before the answer, then the user turn. | AgentCallTest > a call cut at the token limit is not put back, since nothing answered it |

### features/harness/src/test/kotlin/splice/harness/CapabilityMcpTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| open, each failure lets the turn go on as it is today | **duplicate**: Runs the same six failing servers as the closed test; the only difference is the failOpen branch, which CapabilityFailureTest > open, each failure lets the turn go already asserts. | CapabilityMcpTest > closed, each failure refuses the turn naming the capability, and the provider gets nothing |

### features/harness/src/test/kotlin/splice/harness/CapabilityRuleTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a terminal session's first turn is called once, and its next turn is not | **duplicate**: Asserts the worker is asked once for a first turn followed by a later turn; the later-turns test asserts that same single ask over the same two-turn sequence. | CapabilityLaterTurnsTest > the text stays on every later request, across a restart, with the worker asked once |

### features/harness/src/test/kotlin/splice/harness/ModeHooksTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a session-start hook places its context once and keeps it on every later turn | **duplicate**: Checks the session-start context survives into later turns and counts hook runs; the bare-string test asserts the context appears in both provider bodies. | ModeHooksTest > what a session-start hook left stays when the first message comes back as a bare string |
| a session-start hook chooses the model its session runs on | **duplicate**: Asserts ChooseModel sets the body model to astra-small, which the preservation test already asserts after the same hook runs. | ModeHookModelPreservationTest > a session-start model hook preserves agent-added tools, prompts, and chained request rewrites |
| a request hook changes the body on its way to the provider | **duplicate**: A single request-hook body rewrite is a subset of the preservation test's chained rewrites, which assert the same rewritten fields reach the provider body. | ModeHookModelPreservationTest > a session-start model hook preserves agent-added tools, prompts, and chained request rewrites |
| a hook that refuses refuses the turn with its reason, and the provider gets nothing | **duplicate**: Asserts a hook refusal appears in the stream and the provider gets nothing; the request-hook refusal test asserts the same refusal text through the same refusal path. | ModeHooksTest > a first turn a request hook refused leaves the first turn to the next prompt |
