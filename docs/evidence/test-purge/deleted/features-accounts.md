# Deleted tests: features-accounts (6)

### features/accounts/src/test/kotlin/splice/accounts/availability/GatewayAvailabilityTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a login whose plan grants no access leaves the available list and names where its owner changes the plan | **duplicate**: Asserts the identical reason string, UNAUTHENTICATED status and exclusion from available. | SingleLoginPlanBlockDaemonTest > a single login its provider refused until the owner changes the plan reads blocked until a turn is served |

### features/accounts/src/test/kotlin/splice/accounts/pool/AccountWindowsCurrentTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a single login follows the same rule | **duplicate**: Same stale-reading rule through the same IsCurrent path; the pooled test asserts the window flags for the identical 4.5-hour reading, so this adds no failure it would not catch. | AccountWindowsCurrentTest > a pooled reading four and a half hours old is not current and keeps its figures |

### features/accounts/src/test/kotlin/splice/accounts/pool/AccountsRouteTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a single-login head with no quota snapshot keeps every window and plan null | **duplicate**: Its null-plan and null-window checks are the no-invented-figures rule that the quota-snapshot test and the api-key test already assert on the same row shape. | AccountsRouteTest > a single-login head with a quota snapshot carries its plan, windows and observed_at |

### features/accounts/src/test/kotlin/splice/accounts/pool/BlockedAccountRowTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a pool login its organization blocks says so in owner_block and carries no refusal | **duplicate**: It asserts the same organization owner_block words and null refusal that the native-login test asserts through the same blocked-credential mapping, differing only in the pool row. | BlockedAccountRowTest > the native Claude login its organization blocks is held, never told to sign in again |

### features/accounts/src/test/kotlin/splice/accounts/pool/RefusedAccountRowTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an account splice can load has no refusal | **duplicate**: Its only assertion is refusal is null for a loadable account, which the orphan test already checks for the null-refusal path on the same row builder. | RefusedAccountRowTest > an orphan is a missing credential with no refusal so it still renews |

### features/accounts/src/test/kotlin/splice/accounts/pool/SwitchRefusedAccountTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a label the pool does not have keeps its 400 | **duplicate**: Same 400 naming the unknown label. | AuthAndAccountsRoutesTest > switchAccount on an unknown label is a 400 naming it, and never pins anything |
