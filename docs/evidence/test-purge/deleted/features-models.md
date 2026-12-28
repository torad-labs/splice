# Deleted tests: features-models (14)

### features/models/src/test/kotlin/splice/models/catalog/LatestModelSelectorTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| selects newest Anthropic models per tier and prefers undated alias at equal version | **duplicate**: Measured redundant; newest-per-family selection for Anthropic tiers is asserted again by the dynamic future-versions test, and the alias-at-equal-version title is not what its assertion checks. | LatestModelSelectorTest.kt > dynamically selects unseen future versions without any hardcoded model allowlist |
| selects newest OpenAI and Codex models across distinct variant families | **duplicate**: Measured redundant; newest OpenAI and Codex family selection is asserted by the dynamic future-versions test and the all-mode policy test in ModelSelectionTest. | LatestModelSelectorTest.kt > dynamically selects unseen future versions without any hardcoded model allowlist |
| handles empty input and dated-only snapshots deterministically | **duplicate**: Measured redundant; the empty-input check is trivial and the dated-only snapshot case is the same newest-by-date selection the dated-ID test already asserts with several pairs. | LatestModelSelectorTest.kt > a date in an ID is never read as its version, however it is written |

### features/models/src/test/kotlin/splice/models/catalog/ModelSelectionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| default policy serves latest model per family for unconfigured providers | **duplicate**: Measured redundant; its default-LATEST served set for an unconfigured provider is asserted again by the reset-to-LATEST check in the all-mode test. | ModelSelectionTest.kt > all mode serves every model, overrides stay non-blocking for new API models, and latest restores default |

### features/models/src/test/kotlin/splice/models/discovery/CodexToolModeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the hidden code_mode_only rows are dropped by discovery, so only code_mode_models can name them | **duplicate**: Measured redundant; the hidden gpt-reserve row is asserted as unusable with a hides reason in UpstreamRosterTest, which fails for the same drop. | UpstreamRosterTest.kt > a row that says it cannot run a turn is unusable, and says why |

### features/models/src/test/kotlin/splice/models/discovery/ModelDiscoveryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a listed price reaches the discovered model, and a model with no price stays without a card | **duplicate**: An end-to-end test prices a discovered model's turn from the listed card. | OpenRouterStatuslineCostTest > a turn on a discovered model shows its figure on the status line at the listed card |

### features/models/src/test/kotlin/splice/models/list/ListedPricingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a listed card is read per million tokens with the cache prices where OpenRouter lists them | **duplicate**: The tiered-card test asserts the same per-million input, output and cache read and write values. | ListedPricingTest > an override that starts at a prompt size is the long-context tier |
| a model that lists no cache price bills reads and writes at its input price | **duplicate**: A card with no cache prices, reads at input and null write, is asserted exactly. | ListedPricingTest > an override that names a time of day and no size is not a tier |

### features/models/src/test/kotlin/splice/models/list/ModelsProbeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a responses provider is asked for its list like any other | **duplicate**: Measured redundant; a responses provider goes through the same dialect-agnostic probe path and the same published-roster assertion as the openai-chat case. | ModelsProbeTest.kt > an openai-chat provider is asked at its dialect path with a bearer |
| an added Claude account the endpoint refuses passes the ask to the next, whose list the head gets | **duplicate**: Passing a refusal to the next account is proven by the two-account refusal count; success returns through the ordinary path. | ModelsProbeTest > every added Claude account refused says how many were asked, and how one is renewed or signed in again |

### features/models/src/test/kotlin/splice/models/list/UpstreamRosterTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the xai shape yields ids, windows and every alias | **duplicate**: Measured redundant; ids, windows and aliases are parsed by the same path that the alias-matching test and the published-list discovery test exercise. | UpstreamRosterTest.kt > a declared row is matched through an alias and through its tier suffix |
| a display name and a models envelope are both read | **duplicate**: Measured redundant; the display_name label is asserted by the published-list discovery test and the models envelope is parsed by the local-runtime roster test. | ModelDiscoveryTest.kt > a published list becomes the models that can run a turn |
| a bare array is a model list | **duplicate**: Bare-array reading lives in shared ListedRows, asserted through the splice add path. | AddListedModelsTest > a list answered as a bare array is read, as discovery reads it |
| a row that publishes no capabilities is never presumed unusable | **duplicate**: Measured redundant; the id-only row with no capability fields is discovered as usable in the published-list test, which is the same never-presumed-unusable rule. | ModelDiscoveryTest.kt > a published list becomes the models that can run a turn |
