# Deleted tests: integrations-providers-muse (12)

### integrations/providers/muse/src/test/kotlin/splice/oauth/AccountLoginMuseTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| labeled muse login writes metadata beside the untouched primary | **duplicate**: Asserts the primary is untouched and the labeled pool file holds the key, which the named LoginMuseTest test asserts identically with the same fixture and label. | LoginMuseTest.kt > muse labeled pool mint writes the key beside the untouched primary |

### integrations/providers/muse/src/test/kotlin/splice/oauth/muse/LoginMuseTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| muse failed mint leaves a valid-but-unminted credential | **duplicate**: A denied mint and a throwing mint take the same no-key path; the named test already checks the token persists and api_key stays null. | LoginMuseTest.kt > a throwing muse mint after persist does not fail the login |
| muse labels reserve like kimi | **duplicate**: Checks explicit-then-automatic label reservation, the same mechanism the named AccountLoginMuseTest case exercises with muse-2 and muse-3 in one lease namespace. | AccountLoginMuseTest.kt > muse explicit labels lease the same namespace as automatic ordinals |
| muse spec parse of a body without expires_in uses 600s | **duplicate**: Parses a body without expires_in and asserts 600L, which the named test already asserts on the same deviceAuth.parse call. | LoginMuseTest.kt > muse device forms match the shared client-id and poll shape |
| an IOException from muse mint after persist does not fail the login | **duplicate**: An IOException thrown by the mint is the same after-persist failure as the named generic throw; both assert the login survives with no api_key. | LoginMuseTest.kt > a throwing muse mint after persist does not fail the login |

### integrations/providers/muse/src/test/kotlin/splice/oauth/muse/MuseRefreshTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a plan 403 on the mint is denied without latching the account token | **duplicate**: Asserts only that a 403 yields Denied, which the named test checks for Forbidden with the same MuseRefresh call and status-only detail. | MuseRefreshTest.kt > other failed statuses are denied in one call with status-only detail |

### integrations/providers/muse/src/test/kotlin/splice/provider/muse/MuseAuthProviderFixesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a poll that finds the subscription inactive refuses no turn and persists nothing | **duplicate**: Asserts the same no-persist, stored-key-still-served outcome plus more. | MusePollAndKeptKeyTest > an inactive subscription a poll finds is shown until a mint grants a key, and refuses no turn |
| unknown mint-body fields drop while on-disk unknowns survive | **duplicate**: Mint-body fields such as user_email, base_url and splice_auth_kind are asserted absent on disk, and the vendor field asserted present, by the named test using the same subscription key fixture. | MuseAuthProviderTest.kt > refresh mints in refresh mode and merges metadata without dropping credential fields |

### integrations/providers/muse/src/test/kotlin/splice/provider/muse/MuseAuthProviderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a restarted provider reads the minted key without another mint | **duplicate**: A fresh provider on a file already holding the key is the same disk-read path that the named test writes and the credentials-without-minting test reads with zero mints. | MuseAuthProviderTest.kt > refresh mints in refresh mode and merges metadata without dropping credential fields |

### integrations/providers/muse/src/test/kotlin/splice/provider/muse/MuseOAuthTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| login parse of a body without expires_in uses the 600s default | **duplicate**: Asserts the 600s constant equals itself and the default expiresIn, which the named test already checks on a parsed body with no expires_in. | MuseOAuthTest > device authorization response uses Muse defaults and clamps the interval |
| plan-tier rejection is a muse-only veto and is not an auth-body failure | **duplicate**: Checks isPlanTierRejection on two literal strings; the production path it feeds (MuseReplies.http line 45) is exercised end to end by the named property test. | MuseRepliesPropertyTest > a body naming the account's plan limit is Muse's verdict on the plan, in Muse's words |

### integrations/providers/muse/src/test/kotlin/splice/provider/muse/MuseRefusedKeyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a turn refused for the key on file mints a new one | **duplicate**: Its single refused-key mint is the first exchange of the named test, which already asserts Refreshed(minted-1) for a refused old key. | MuseRefusedKeyTest > two turns refused for the same key mint once, and both send the minted key |
