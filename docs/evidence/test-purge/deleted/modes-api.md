# Deleted tests: modes-api (3)

### modes/api/src/test/kotlin/splice/modes/api/ManifestLifecycleOnlyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| hook-only door mode with explicit empty tools and omitted server loads cleanly | **duplicate**: The omitted-tools variant asserts the same clean hook-only, lifecycle-only load. | ManifestLifecycleOnlyTest > hook-only door mode with omitted tools and omitted server loads cleanly |

### modes/api/src/test/kotlin/splice/modes/api/ManifestOnForTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| on_for names Claude Desktop, and a manifest without it names none | **duplicate**: It only checks that on_for = ["desktop"] parses to DESKTOP, which VisualModeTest already asserts on the real visual manifest; the empty default is trivial. | VisualModeTest.kt > the catalog reads it whole, on for Desktop alone, as the server visual whose drawing tools name its view |

### modes/api/src/test/kotlin/splice/modes/api/ModeRuleTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a caller on_for names is on by the manifest, every other caller is not, and splice toml's word wins | **duplicate**: Manifest parsing rejects every on_for caller except desktop, so the head case it exercises cannot occur; the Desktop-plus-splice-toml rule is asserted end to end in ModeMcpTest. | ModeMcpTest.kt > a mode on_for names Desktop is Desktop's alone until splice toml says on or off for every session |
