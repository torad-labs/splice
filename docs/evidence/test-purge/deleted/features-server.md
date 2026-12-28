# Deleted tests: features-server (18)

### features/server/src/test/kotlin/splice/server/ServerAccessTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| someone neither a team nor their own setting names may use every command | **duplicate**: Its default-allow check for a person with no team and no setting is repeated by eve's 200 on OWN in the covered test, which sets no team or person command. | ServerAccessTest.kt > a command the server does not serve, or no command at all, is refused and changes nothing |

### features/server/src/test/kotlin/splice/server/ServerClientVersionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a request that names no version, as a script's does, is served | **duplicate**: Only asserts a no-version turn is served under a minimum; that test's first assertion already gets 200 for a no-version turn under the same minimum, sharing the version check. | ServerAliasClientTest > a check-in stands for a laptop whose turns name no version, for that person alone |

### features/server/src/test/kotlin/splice/server/ServerHandoverTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| systemd handover closes the revocation feed and keeps the in-flight turn whole | **duplicate**: The container handover runs the same feed, idle-close, queued-turn and finish assertions; no deterministic unchecked-only break found. | ServerHandoverTest > container handover closes the revocation feed and keeps the in-flight turn whole |

### features/server/src/test/kotlin/splice/server/ServerListenerTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a client that hangs up mid-turn frees its slot while the head is still busy with it | **duplicate**: Hang-up freeing the per-person slot at a cap of one is asserted by the keepalive test. | ServerKeepaliveTest > a client that hangs up while its stream is kept alive is hung up on at the head, and frees its slot |

### features/server/src/test/kotlin/splice/server/ServerOpenAiKeepaliveTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a kept-alive completion passes over a server that takes no connection, and hears the next one's answer | **duplicate**: Its only new step is a keepalive wrapper around the same dead-server pass-over; the pool test asserts the same answer from gpu-2 and the same healthy readings. | ServerOpenAiPoolTest > a server that takes no connection is passed over at once and reads down from then |

### features/server/src/test/kotlin/splice/server/ServerOpenAiModelTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a model the door's catalog lists is answered with its row, and the provider's server is asked nothing | **duplicate**: It repeats a successful lookup returning the catalog row with nothing reached on the provider, which the pool-list lookup test already asserts for the same row. | ServerOpenAiPoolListTest > a list and a lookup follow a member whose own list changes while they are read |
| without a live key a lookup is refused 401 in OpenAI's error shape, and the provider is asked nothing | **duplicate**: Model lookup shares key admission and OpenAI voice with the list route, which the survivor checks. | ServerOpenAiRouteTest > without a live key both routes answer 401 in OpenAI's error shape, and the provider is asked nothing |

### features/server/src/test/kotlin/splice/server/ServerOpenAiPoolListTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a list over members replaced while it is read is refused, never answered empty | **duplicate**: List and lookup share the same consistent-read loop and refusal. | ServerOpenAiPoolListTest > a lookup over members replaced while it is read is refused, never answered 404 |

### features/server/src/test/kotlin/splice/server/ServerOpenAiRouteTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| what the server refuses reaches the client in the server's own status and words | **duplicate**: It checks only that a refused status and its body pass through unchanged, which the reply test asserts too, with the same body shape and a stricter check. | ServerOpenAiReplyTest > a refusal keeps the server's status, its words and its Retry-After, and none of its other headers |
| a streamed completion reaches the client event by event as the server writes it, and ends with DONE | **duplicate**: Survivor checks the appended DONE; ServerOpenAiStreamIdleTest's role-chunk test reads events before the server finishes. | OpenAiToolSurfaceTest > stream tool errors keep another index alive and compose with usage hiding and ending |

### features/server/src/test/kotlin/splice/server/ServerProfileTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| no key, a key the server never issued and a revoked key are each refused 401 | **duplicate**: Profile sits behind the common key admission; missing and unknown keys are also checked in ServerListenerTest. | ServerListenerTest > a revoked key stops at the next request and an expired one when its time comes, each said as what it is |

### features/server/src/test/kotlin/splice/server/ServerStreamIdleTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a head whose connection closes in the middle of an event ends its client's stream with an error event | **duplicate**: Both tests call assertCutShort on a head that closes mid-event, and HeadAnswers.kt:244-254 sends both down the same cut-short branch, so the same mistake turns both red; 5255 stays. | ServerStreamIdleTest > an event whose blank line never came before the connection closed is no event, and ends with an error |

### features/server/src/test/kotlin/splice/server/backup/ServerBackupScheduleTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a server that starts with no snapshot takes one at once | **duplicate**: With no snapshot, untilDue reaches the same coerceIn(0) wait and the same first snapshot write as the old-snapshot start, so the no-snapshot test adds no separate failure. | ServerBackupScheduleTest > a server that starts with its newest snapshot an interval old takes one at once |

### features/server/src/test/kotlin/splice/server/ledger/FixedMeterTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a server with no hourly price has no fixed row | **duplicate**: Its only assertion is that an empty price map yields an empty fixed list, and the report-level test already fails if any extra fixed row appears when no cost meters are configured. | ExternalMeterReportTest > without cost meters the report and state keep their provider-only defaults |

### features/server/src/test/kotlin/splice/server/pool/UpstreamModelProbeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| pool model listing keeps the same bearer identity as readiness | **duplicate**: Both tests run the same servesModels helper, and the measurement found this bearer variant was not the only test failing for a listing-identity mistake. | UpstreamModelProbeTest > pool model listing keeps the same x-api-key identity as readiness |

### features/server/src/test/kotlin/splice/server/pool/UpstreamPoolsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a provider that is one server has no pool, and no row in the upstream list | **duplicate**: Measured redundant: the upstream-list row behaviour it asserts is also checked by the per-server row assertions in the in-flight test. | UpstreamPoolsTest > a turn one head of a provider has in flight is in flight for its other head, and each server has one row |

### features/server/src/test/kotlin/splice/server/telemetry/ResourceStampTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| snake_case metrics, logs, and spans envelopes are canonicalized and stamped | **duplicate**: Same envelopes, spoof removal and stamp over the real route; record preservation is checked by the gzipped test. | ServerTelemetryRelayTest > snake_case OTLP JSON metrics, logs, and traces are canonicalized and stamped with server identity |
| ambiguous camelCase and snake_case envelopes in the same payload are rejected | **duplicate**: Mixed camelCase and snake_case keys make the root object two keys long, so they fail the same root.size check that rejects the extra-key payload in the covering test. | ResourceStampTest > unrecognized envelopes, wrong signal keys, extra keys, and duplicate keys are rejected |
