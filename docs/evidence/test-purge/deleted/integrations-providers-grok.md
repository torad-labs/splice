# Deleted tests: integrations-providers-grok (15)

### integrations/providers/grok/src/test/kotlin/splice/oauth/OAuthAccountFilesMutationTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| remove deletes a labeled credential and its quota | **duplicate**: Credential removal is asserted here; quota removal is implied by the signed-out test's second remove returning false. | OAuthAccountFilesMutationTest > a rotation in flight cannot restore a signed-out login |
| remove of an unknown slot reports false, never throws | **duplicate**: Asserts remove of an unknown slot returns false, which the second remove call in the covered test already asserts on the same code path. | OAuthAccountFilesMutationTest > removing a signed-out slot removes its retained quota and name, not another login |

### integrations/providers/grok/src/test/kotlin/splice/oauth/grok/GrokRefreshTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a busy token endpoint is one exchange that answers unavailable | **duplicate**: The 429/5xx-to-Unavailable mapping lives in shared OAuthTokenRefresh; GrokTokenRefreshSpec only parses, and the Codex twin fails for the same regression. | CodexRefreshTest > a busy token endpoint is one exchange that answers unavailable |
| a send that throws reaches the caller after one request | **duplicate**: Exception passthrough is in shared OAuthTokenRefresh, not grok code, and the identical Codex test fails for the same mistake. | CodexRefreshTest > a send that throws reaches the caller after one request |
| 401 ends the login's refresh after one request | **duplicate**: The 401-to-InvalidGrant mapping is in shared OAuthTokenRefresh; the grok copy repeats the Codex test with the same stub and assertions. | CodexRefreshTest > 401 ends the login's refresh after one request |
| an invalid_grant body ends the login's refresh after one request, even under a busy status | **duplicate**: invalid_grant-under-busy-status handling is in shared OAuthTokenRefresh, and the identical Codex test covers the same regression. | CodexRefreshTest > an invalid_grant body ends the login's refresh after one request, even under a busy status |
| malformed JSON on a 200 response returns Denied without throwing | **duplicate**: Malformed-200 handling is in shared OAuthTokenRefresh; the Codex test with the same name and assertion fails for the same mistake. | CodexRefreshTest > malformed JSON on a 200 response returns Denied without throwing |

### integrations/providers/grok/src/test/kotlin/splice/provider/grok/GrokAuthPrefetchFailureTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| background lock failure is safely logged and never escapes | **duplicate**: Lock failure containment is shared ladder code; only the log tag differs. | CodexAuthPrefetchFailureTest > background lock failure is safely logged and never escapes |

### integrations/providers/grok/src/test/kotlin/splice/provider/grok/GrokAuthProviderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| file without expires serves as-is (legacy shape) | **duplicate**: A file without expires serves as-is with zero refresh calls, which the mtime-outside-window test asserts on the same synthesized-expiry path. | GrokAuthProviderTest > synthesized expiry from mtime outside proactive window serves as-is |
| synthesized expiry fully elapsed with dead refresh yields null | **duplicate**: A synthesized-elapsed expiry with a dead refresh returns null through the same expiry comparison that the mtime-inside-window test exercises with a live refresh. | GrokAuthProviderTest > synthesized expiry from mtime inside proactive window triggers proactive refresh |
| below the stale floor, credentials() blocks and returns the refreshed token | **duplicate**: Its blocking-tier return of the refreshed token is already asserted by the mtime-inside-window test, which places the token 10 s below the stale floor. | GrokAuthProviderTest > synthesized expiry from mtime inside proactive window triggers proactive refresh |

### integrations/providers/grok/src/test/kotlin/splice/provider/grok/GrokAuthRefreshRecoveryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| describe surfaces refresh_latched after a confirmed invalid_grant | **duplicate**: Asserts refresh_latched equals invalid_grant after a confirmed refusal, which the covered test checks on the same describe field under the same condition. | GrokAuthRefreshRecoveryTest > only a confirmed invalid grant for the current pair stops renewal |

### integrations/providers/grok/src/test/kotlin/splice/provider/grok/GrokOAuthTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| pkce verifier and challenge are distinct base64url | **duplicate**: makeGrokPkce delegates to the shared PkceGenerator.s256, whose RFC 7636 vector test already pins verifier and challenge as distinct base64url values. | PkceTest.kt > s256 matches RFC 7636 Appendix B test vector |

### integrations/providers/grok/src/test/kotlin/splice/provider/grok/GrokProviderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| grok serves a real turn through the shared dialect and machine on oauth | **duplicate**: Daemon turn asserts bearer and session cache key; other Grok tests assert OAuth token read and null account id. | MultiProviderDaemonTest > the grok head was wired with api-key auth against the responses dialect |
| health carries the grok port | **duplicate**: Health port is generic HeadServer behaviour, asserted more strictly on an ephemeral port. | HeadServerBoundPortTest > a head started on port 0 reports the port it bound, and health and the snapshot agree |
