# Deleted tests: integrations-mcp (10)

### integrations/mcp/src/test/kotlin/splice/control/mcp/McpCompactHttpUpstreamTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a fresh session whose handshake is not acknowledged is closed and never used | **duplicate**: Its unacknowledged-session assertions (no tools/call sent, DELETE of up-2) are repeated inside the later shared-failure test, which fails for the same mistake. | McpCompactHttpUpstreamTest > callers rejected on one generation share a failed re-initialization and a later call starts afresh |

### integrations/mcp/src/test/kotlin/splice/control/mcp/McpContainmentTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a slice that carries a ceiling is where the child is spawned | **duplicate**: Its systemd-run argv check with --slice is the same assertion ConfiguredSliceTest makes for the ceiling path, and the file's own comment names no other coverage. | ConfiguredSliceTest |

### integrations/mcp/src/test/kotlin/splice/control/mcp/McpHostLifecycleTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| at capacity the longest-idle streamless server is evicted for the newcomer | **duplicate**: Its eviction of the idle server for a newcomer is asserted by the overflow test, which checks hosted(fake) is false after init(fake2) at maxServers=1. | McpHostLifecycleTest > overflow forces reinitialize with or without GET and closing its pump releases capacity |

### integrations/mcp/src/test/kotlin/splice/control/mcp/McpProbeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a server that cannot list its tools in the time given is given up on, by kind | **duplicate**: Its timeout-kind assertion on a too-short list budget repeats the same kind-of-give-up check the handshake probe test already makes. | McpProbeTest > a handshake the child never finishes is given up on, by kind |
| a server that answers in time lists its tools and leaves no session behind | **duplicate**: The route test asserts ok, tools listed and zero sessions. | McpServerRowsRouteTest > Test starts a server that is not running, lists its tools and leaves no session behind |

### integrations/mcp/src/test/kotlin/splice/control/mcp/McpRefusalRepliesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| initializing a name that is not hosted answers 503 with the words | **duplicate**: Asserts the same 503 and byte-identical not-hosted body. | InProcessMcpServedTest > the name is the daemon's only for the head it is on, and every other name goes to the hosted servers |

### integrations/mcp/src/test/kotlin/splice/control/mcp/McpSessionAdoptionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a session the client ended stays ended | **duplicate**: It asserts a 404 after endSession twice, which the ending-one-session test already asserts with a 404 for the ended session. | McpHostLifecycleTest > ending one session keeps the other's access |
| an adopted session is one session on the server's own count | **duplicate**: Its session count of one for an adopted session repeats the sessions count of two asserted after adoption in the idle-retire test. | McpHostLifecycleTest > idle sessions retire while another session keeps their shared process alive |

### integrations/mcp/src/test/kotlin/splice/control/mcp/McpSessionsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| resource update overflow ends the session with an explicit error instead of false invalidations | **duplicate**: Its overflow ends the session and the next request must reinitialize, the same overflow-to-reinitialize behaviour the lifecycle overflow test asserts on the stream and at 404. | McpHostLifecycleTest > overflow forces reinitialize with or without GET and closing its pump releases capacity |

### integrations/mcp/src/test/kotlin/splice/control/mcp/ToolsListCacheTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a listing is kept for the next session and dropped when the child changes its tools | **duplicate**: Its cache-kept and cache-dropped-on-change checks are reached through the host test, which asks the child once for shared sessions and again after list_changed. | McpHostTest > tools list is asked of the child once for every session until the child says it changed |
