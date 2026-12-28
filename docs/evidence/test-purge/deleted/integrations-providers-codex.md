# Deleted tests: integrations-providers-codex (20)

### integrations/providers/codex/src/test/kotlin/splice/oauth/LoginPersistShapeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the codex on-disk shape, token under tokens, is a sign-in | **duplicate**: It only checks the codex-shaped token is signed in, which the same real LoginCodex exchange in LoginCollisionTest asserts with the same ok result. | LoginCollisionTest > a successful codex exchange survives retained quota and occupied suffixes |
| existing credential and quota keep their label when the account signs in again | **duplicate**: Re-sign-in keeping its label and retained quota is asserted again by the repeated-repair test, which runs the same exchange and checks both files. | LoginCollisionTest > repeated codex repair reuses the same identity rather than growing the pool |

### integrations/providers/codex/src/test/kotlin/splice/provider/codex/CodexProviderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| positive source output caps never become Codex generation limits | **duplicate**: Asserts no max_output_tokens on Codex turns; random cap values hit the same flag. | CodexResponsesArmTest > the arm reads the backend's code_mode_only mark each turn, and says once when none is known |
| account id header present when the flag is on | **duplicate**: Asserts the header on the wire; Accept is asserted in CodexResponsesArmTest. | CodexHeadRoutingHeadersTest > a codex head as setup writes it sends the account id header, and one whose config turns it off does not |
| account id header absent when the flag is off - even with an account id available | **duplicate**: Asserts the header is absent on the wire when config turns it off. | CodexHeadRoutingHeadersTest > a codex head as setup writes it sends the account id header, and one whose config turns it off does not |
| SSE metadata events do not capture routing state without an HTTP header | **duplicate**: Asserts the same refusal through the real head, on the wire. | CodexTurnStateSseTest > SSE event-only state is not echoed on the continuation |
| codex production profile sends sequential_cutoff summary delivery | **duplicate**: Pins the Codex default sequential_cutoff; ResponsesRequestBuilderTest pins its wire serialization. | ResponsesQuirksOverlayTest > absent keeps the codex default, off omits it, and the named mode is sent |
| codex production profile suppresses an exact within-item summary repeat | **duplicate**: Same events and same single-render assertion. | SequentialCutoffRenderTest > an exact within-item done part repeat is suppressed |

### integrations/providers/codex/src/test/kotlin/splice/provider/codex/CodexRoutingHeadersTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| two sessions never share a thread id | **duplicate**: Asserts two sessions send different thread ids. | CodexHeadRoutingHeadersTest > the thread-id header and the body's client_metadata thread id carry one value, and the cache key stays |

### integrations/providers/codex/src/test/kotlin/splice/provider/codex/auth/CodexAuthTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| pkce - verifier and challenge are url-safe base64 without padding | **duplicate**: Fixed-vector test on the shared generator already pins unpadded URL-safe verifier and challenge. | PkceTest > s256 matches RFC 7636 Appendix B test vector |
| jwt claim extraction pulls the chatgpt account id | **duplicate**: accountIdFromIdToken only forwards to accountIdFromToken, which the metadata test already checks on a token carrying the same chatgpt_account_id claim. | CodexAccountMetadataTest > JWT account label claims exclude email |
| refresh rejected while a peer rotated the file - the peer's pair is adopted, one POST | **duplicate**: Adopt-after-rejection lives in shared RefreshExchange.confirm; Kimi's twin asserts posts, file, served token and latch. | KimiRereadFailureTest > refresh rejected while a peer rotated the file - the peer's pair is adopted, one POST |
| below the stale floor, credentials() blocks and returns the refreshed token | **duplicate**: Same 10s-remaining blocking refresh asserting the new token. | CodexAuthTest > write failure during persist serves the rotated token, never throws, and writes it later |
| access token without an exp claim serves as-is (legacy - non-JWT shape) | **duplicate**: Asserts an opaque token serves with zero refresh calls inside the window, the first half of the ceiling test on the same fixture with no new branch. | CodexAuthTest > non-jwt access token ages out at the synthesized ceiling |
| inside window but not expired a failed refresh still serves the current token | **duplicate**: Same clock, same 60-second expiry, same denying refresh, same assertion that the current token is served; the prefetch-tier test is an identical setup. | CodexAuthTest > above the stale floor (prefetch tier), a failed background refresh still serves the current token |
| fully expired token with dead refresh yields null | **duplicate**: Expired-plus-refused is decided by the shared renewal ladder, not Codex code. | KimiAuthProviderTest > expired token with a failing refresh yields null |

### integrations/providers/codex/src/test/kotlin/splice/provider/codex/failure/CodexPlanLimitBodyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the live weekly body reads as a seven-day plan limit at its reset | **duplicate**: Checks the seven-day claim, reset and window seconds for one weekly body; the property test asserts the same planLimit fields over generated weekly bodies. | CodexRepliesPropertyTest > a usage_limit_reached 429 is a limit until the reset it named, naming the window it spent |
| a window the body does not name has no length, rather than a length of nothing | **duplicate**: An unnamed window has null windowSeconds; the property test's null-minutes arm asserts exactly that for the same body shape. | CodexRepliesPropertyTest > a usage_limit_reached 429 is a limit until the reset it named, naming the window it spent |
| a five-hour window, an odd window and an unnamed window are named as such | **duplicate**: Five-hour, 60-minute and unnamed claim strings are asserted by the property test, which generates those same minute values and compares the planLimit claim. | CodexRepliesPropertyTest > a usage_limit_reached 429 is a limit until the reset it named, naming the window it spent |
| only a duration is enough, measured from now | **duplicate**: The head-level body carries only resets_in_seconds, so dropping the duration fallback turns it red. | ReadOnceThroughHeadsTest > codex's usage_limit_reached names the weekly window it spent and when it resets |
