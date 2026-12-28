# Deleted tests: features-auth (9)

### features/auth/src/test/kotlin/splice/auth/claude/AddedLoginHeadersTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an older account whose token expired is passed over, and every live one is tried in the pool's order | **duplicate**: Asserts the expired account is excluded and live ones keep add order. | AddedLoginHeadersTest > with every live account refused, each is still tried, and one renewed is a change the recheck sees |
| a dead account the pool renews is a change the recheck asks again for | **duplicate**: Its only claim is that a dead account's renewal changes the presented models, the same recheck signal the covering test already asserts when the asked-with account dies and is replaced. | AddedLoginHeadersTest.kt > the recheck sees an account arrive and the one asked with die, never a renewal |

### features/auth/src/test/kotlin/splice/auth/claude/ClaudeAccountFoldersTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a head reads only its own accounts | **duplicate**: It asserts head isolation of account listing, which the covering test already checks in both directions with HEAD and OTHER_HEAD accounts. | ClaudeAccountFoldersTest.kt > a remove takes only the label it names, and never the caller's own sign-in |
| the same account may be added to another head | **duplicate**: It adds the same uuid to both heads and asserts each landing. | ClaudeAccountFoldersTest > a remove takes only the label it names, and never the caller's own sign-in |
| signing in again under an existing label replaces that account's own folder and keeps one entry | **duplicate**: Signs in again under the same label, asserting it lands and replaces the token. | ClaudeAccountFoldersTest > a sign-in filed while the old token is being renewed is the one that stays |
| a removed account is gone, and removing twice says so | **duplicate**: Missing-label refusal is the second removal; actual removal is asserted in the removed-while-renewing test. | ClaudeAccountsArmTest > the caller's own sign-in and a label this head never had are each refused in words |

### features/auth/src/test/kotlin/splice/auth/claude/ClaudeCarryingPlacesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a session that stays on its native login keeps its place without a missing-place diagnostic | **duplicate**: Its assertions (native place kept for a staying session, no missing-place line) are repeated verbatim in the covering test's final assertions. | ClaudeCarryingPlacesTest.kt > a session switching from a native login to an added pool account reports no previous place |
| a single unknown send clears its session and the next matched send restores the place | **duplicate**: Asserts a newer send replaces that session's place only; unmatched remembering is held by the unmatched-send test. | ClaudeCarryingPlacesTest > a session switching from a native login to an added pool account reports no previous place |

### features/auth/src/test/kotlin/splice/auth/claude/ClaudeLoginLocationsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the Claude head has one login place, Claude Code's own home | **duplicate**: Asserts place id, credentials path and head key; production never reads the extra accountFile assertion's value. | ClaudeLoginLocationsTest > a gateway Claude provider with no head reads Claude Code's own login place |
