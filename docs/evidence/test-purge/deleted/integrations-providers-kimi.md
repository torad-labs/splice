# Deleted tests: integrations-providers-kimi (13)

### integrations/providers/kimi/src/test/kotlin/splice/oauth/DeviceLoginTokenlessTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a device poll answering 200 with no token is not a sign-in | **duplicate**: The aborted-flow test polls the same empty 200 and asserts the flow returns false. | DeviceLoginTokenlessTest > an aborted Kimi flow holds its ordinal while running then releases it |
| a device poll answering 200 with a real token signs in | **duplicate**: Same device flow sign-in with a token is already asserted to persist the credential by the observer test; the only extra check, token text, is repeated by the kimi shape test. | DeviceLoginObserverTest.kt > an observed device login reports the code through the observer, never the terminal or a browser |
| a throwing finalizer still yields SUCCESS | **duplicate**: Same throwing-finalizer-still-succeeds assertion with IOException; the IllegalStateException arm is the one that tests the wider failure mode, so this one never fails alone. | DeviceLoginTokenlessTest.kt > a finalizer throwing an IllegalStateException still yields SUCCESS |

### integrations/providers/kimi/src/test/kotlin/splice/oauth/KimiAccountLoginTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| kimi auto labels use the next provider ordinal | **duplicate**: Its auto-label ordinal assertion (kimi-3 after kimi-2) is a subset of the dangling-quota test, which asserts the next ordinal after existing entries and the persisted pool file. | KimiAccountLoginTest.kt > dangling quota reserves the next ordinal and preserves the kimi device identity |
| Kimi explicit relogin replaces its credential while refusing a simultaneous owner | **duplicate**: Relogin replacement and owner refusal are shared reservation code, tested identically for Muse. | AccountLoginMuseTest > muse explicit relogin replaces its credential while refusing a simultaneous owner |

### integrations/providers/kimi/src/test/kotlin/splice/oauth/KimiAuthProviderEvidenceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| symlink target creation and replacement update credential identity without poll logs | **duplicate**: Evidence reading is the shared CredentialFileEvidenceReader; Codex twin asserts the same outcomes. | CodexAuthProviderEvidenceTest > symlink target creation and replacement update credential identity without poll logs |

### integrations/providers/kimi/src/test/kotlin/splice/oauth/kimi/KimiRefreshTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a busy token endpoint is one exchange that answers unavailable | **duplicate**: Status classification is shared TokenEndpointReply; Grok loops the same five statuses. | GrokRefreshTest > a busy token endpoint is one exchange that answers unavailable |
| 401 ends the login's refresh after one request | **duplicate**: 401 classification is shared code. | GrokRefreshTest > 401 ends the login's refresh after one request |
| an invalid_grant body ends the login's refresh after one request, even under a busy status | **duplicate**: invalid_grant precedence is shared code. | GrokRefreshTest > an invalid_grant body ends the login's refresh after one request, even under a busy status |
| failed refresh logs status without exposing response body | **duplicate**: The body-free failure log line is written by shared code. | GrokRefreshTest > failed refresh logs status without exposing response body |

### integrations/providers/kimi/src/test/kotlin/splice/provider/kimi/KimiAuthProviderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| flat file read yields ApiKey with x-api-key header and empty prefix | **duplicate**: Asserts the same flat-file ApiKey with x-api-key header and empty prefix for the OAuth route, which the app-level passthrough test already checks at its credentials assertion. | KimiPassthroughArmTest.kt > without a primary each route uses the first readable Kimi login with its own headers |
| refresh rejected and the file changed only its refresh token - one POST, nothing adopted | **duplicate**: Shared RefreshExchange.confirm; Grok's test additionally asserts the UNCONFIRMED kind and no latch. | GrokAuthRefreshRecoveryTest > refresh rejected and the file changed only its refresh token - one POST, nothing adopted |

### integrations/providers/kimi/src/test/kotlin/splice/provider/kimi/KimiOAuthTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a sign-in asks kimi ai for its device code and still polls and refreshes the token at kimi com | **duplicate**: Lookalike hosts fall to the same defaults and assert the international device URL and kimi.com token URL. | KimiOAuthTest > an address that only resembles one of Kimi's hosts is not Kimi's |
