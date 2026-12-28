# Deleted tests: features-onboarding (4)

### features/onboarding/src/test/kotlin/splice/onboarding/AddCommandTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an oauth profile signs in and lands its provider, and a refused sign-in writes nothing | **duplicate**: Refused sign-in leaving the config unchanged, then a successful codex sign-in, is asserted by the sibling. | AddCommandTest > an oauth file without token material still requires a sign-in |

### features/onboarding/src/test/kotlin/splice/onboarding/AddListedModelsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an anthropic list is asked for its largest page, so a model past the first 20 is listed | **duplicate**: Its only fact, that a model past the first 20 rows is listed, is also required by the covered test, whose dated-ID row is the 21st and fails the same way if the page size is wrong. | AddListedModelsTest > a model declared under its undated name is listed by its dated ID, and an unlisted one still stops the add |
| a model declared under its undated name is checked against the dated row's window | **duplicate**: Window-of-listed-row check for a name the endpoint lists is asserted by the covered test with the same modelWindows detail path, so a broken row-window lookup fails both. | AddListedModelsTest > a row declared under a name the endpoint lists it by is listed, and checked against that row's window |

### features/onboarding/src/test/kotlin/splice/onboarding/AddWriteOwnerOnlyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an add rewrites splice toml owner-only, whatever the old file's mode | **duplicate**: Both tests start from a default-mode (644) file and assert rw------- after AddWrite; the linked test's target assertion fails in the same way if owner-only rewrite breaks. | AddWriteOwnerOnlyTest.kt > an add through a linked splice toml keeps the link and writes its target |
