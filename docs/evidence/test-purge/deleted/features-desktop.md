# Deleted tests: features-desktop (14)

### features/desktop/src/test/kotlin/splice/desktop/DoorPickerRowsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| two providers each list the models they declare | **duplicate**: Checks that two providers' models both appear in the picker in order, which the custom-API-key picker test already asserts through the same lineup.picker path. | DoorPickerRowsTest.kt > a model added on a custom API's key is in the picker beside the signed-in accounts' models |
| a bare Claude id whose tier the provider does not map is still refused, held or by default | **duplicate**: Partial model_slots with an unmapped tier refused and never sent upstream. | UpgradeFrom064DaemonTest > a 0 6 4 head's tiers, prompt and prefix serve on the door, and an unmapped tier is still refused |
| a provider that serves the exact Claude model wins over another's opus slot | **duplicate**: Asserts exact Claude model beats the held provider's tier slot through the same branch. | DoorRoutingTest > a model check before a switch to a Claude model is answered by the provider that serves it |
| Desktop settings and discovery use the same models while reasoning reaches the picker | **duplicate**: Asserts behavesAs Opus 5.5 and maxEffort max; matching names across discovery and settings come from one ordered list. | DoorPickerRowsTest > a provider's declared effort vocabulary reaches Desktop's reasoning control and discovery |
| a model whose provider names no reasoning levels has Desktop's effort control from low to high | **duplicate**: Asserts a model with no stated reasoning gets low, medium, high; DesktopModelSettingsTest covers maxEffort high. | ModelCatalogDaemonTest > a start publishes one catalog every list agrees on, and a provider edit shows at the next start |

### features/desktop/src/test/kotlin/splice/desktop/DoorRoutingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| non-Anthropic lineup still refuses normal bare Claude model while routing auto-mode review to Codex | **duplicate**: Same refusal and review routing through the real door. | DesktopDoorTest > Codex-only door refuses normal bare Claude model but routes auto-mode reviews (string and block system) |
| mixed lineup routes auto-mode review to Anthropic without overwriting Codex session provider | **duplicate**: Asserts the same codex, claude, codex-haiku sequence. | DesktopDoorTest > mixed door keeps Codex session affinity across Anthropic auto-mode review |

### features/desktop/src/test/kotlin/splice/desktop/acp/DesktopPeerResilienceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| lazily resolves owner-bound peer to journal receipts when startup registration reply was lost | **duplicate**: Journals a receipt with peerName null via owner lookup; socket delivery is covered by the native receipts test. | DesktopPeerReceiptsTest > revoking peer ownership stops further receipt writes for that peer |

### features/desktop/src/test/kotlin/splice/desktop/catalog/LiveDiscoveryNamingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a cold roster with no previous publication keeps the literal selector | **duplicate**: Ends with a cold publication where the literal 4.7 takes claude-xai--4.7; legacy prefix is tested elsewhere. | LiveDiscoveryNamingTest > removing a provider releases its reserved selectors |
| the first login after signed-out restarts respects an ordinary published selector | **duplicate**: It runs the same checkReentry helper with no second selector; the other test runs identical restart and re-login checks with the second selector, so this one fails for no new mistake. | LiveDiscoveryNamingTest > both disambiguated selectors survive signed-out restarts and withdrawal |
| a login that goes missing with no credential change leaves the published catalog once a read notices | **duplicate**: A login lost with no credential change leaves the catalog once a read notices. | DoorCatalogDriftTest > api models serves the catalog of the providers signed in now, as the door's lists do |

### features/desktop/src/test/kotlin/splice/desktop/pipe/ClaudeLineTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an Antigravity model, written either way, sends the session to agy | **duplicate**: Covers the joined --model= form; ClaudeLineTest's wrapper test covers the spaced form. | DesktopLaunchTest > a session on an Antigravity model runs on splice desktop acp in place of Claude Code, with no key |

### features/desktop/src/test/kotlin/splice/desktop/setup/DesktopAppLibraryManagedTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| DesktopManagedPolicy within overrides platform managed paths for its block | **tests-its-own-stand-in**: It checks that the DesktopFixtures.within test seam overrides the managed paths, which only verifies the test stand-in, not any user-facing behaviour. | DesktopAppLibraryManagedTest > managed and refusal report first existing platform managed path when redirected is null |

### features/desktop/test/splice-scripts.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| a script's own call reaches the session | **duplicate**: Its single script call is the first step of the nested-script test, which fails whenever a script's call stops reaching the session. | splice-scripts.test.ts > an agent that a script starts can run scripts of its own, and so can the agents under it |
