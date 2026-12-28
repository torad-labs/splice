# Deleted tests: integrations-oauth (9)

### integrations/oauth/src/test/kotlin/splice/oauth/AccountListingAfterRestartTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an orphan lists beside a live credential in the writer's order | **duplicate**: Its orphan-beside-live listing repeats the orphan case of the test above; the mistake it guards, an orphan listed without a credential, is already caught there. | AccountListingAfterRestartTest.kt > an orphaned quota lists its label with no credential after a fresh discover |

### integrations/oauth/src/test/kotlin/splice/oauth/AccountLoginTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a second unlabeled login rewrites the primary instead of stranding it | **duplicate**: Rewrites an existing primary with no pool entry; unlabeled primary planning is covered by the first-login test. | PrimaryLabelLoginTest > signing the primary account in again under its own label rewrites the primary |
| dangling quota reserves ordinals before login and preserves the kimi device identity | **duplicate**: Same fixture and assertions, plus real device identity. Grok runs the same ordinal and archive code. | KimiAccountLoginTest > dangling quota reserves the next ordinal and preserves the kimi device identity |

### integrations/oauth/src/test/kotlin/splice/oauth/LoginExchangeDiagnosticsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a 200 carrying a real token still signs in | **duplicate**: Its only extra assertion is the success line; the observer test runs the same 200-with-token exchange and fails if the token is refused or the credential file is missing. | OAuthLoginObserverTest > an observed browser login reports the authorize URL through the observer, then completes on the callback |

### integrations/oauth/src/test/kotlin/splice/oauth/OAuthPasteReaderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| once the browser sign-in wins, the next line typed goes to the next prompt | **duplicate**: It checks the same parked-reader regression with one typed line; the two-prompt test types two lines after the same sign-in and fails on the same stolen-line mistake. | OAuthPasteReaderTest > two prompts in a row after a sign-in each get their own line |

### integrations/oauth/src/test/kotlin/splice/oauth/OAuthPrimaryAccountTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a rename names the first account and leaves its credential byte for byte | **duplicate**: Its rename-and-credential-unchanged check is a strict subset of the per-kind test, which asserts the same name and the same byte-for-byte credential after the same rename. | OAuthPrimaryAccountTest > a display name is text for every registered OAuth kind, never a credential selector |

### integrations/oauth/src/test/kotlin/splice/oauth/OrphanedQuotaRenewalTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| linked quota moves as a link and leaves its target untouched | **duplicate**: Asserts a linked quota is archived as the same link, without creating or writing its target. | KimiAccountLoginTest > dangling quota reserves the next ordinal and preserves the kimi device identity |

### integrations/oauth/src/test/kotlin/splice/oauth/ReturningAccountLoginTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| two accounts whose sign-ins derive one label each keep their own login | **duplicate**: Real Codex logins assert the same -2 suffix and both credentials kept. | LoginCollisionTest > two members of one workspace each keep their own login |

### integrations/oauth/src/test/kotlin/splice/oauth/UnloadableAccountSelectionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an orphan and a refused link are listed and every turn still goes to the primary | **duplicate**: Stronger selection case with zero orphan or link reads; listing is covered by AccountListingAfterRestartTest. | UnloadableAccountSelectionTest > a full primary stays selectable without handing turns to an orphan or a refused link |
