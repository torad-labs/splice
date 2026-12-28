# Deleted tests: app (209)

### app/src/test/kotlin/splice/app/AuthDialectCompatibilityBootTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a compatible client passthrough head still serves on caller auth | **duplicate**: The same caller-credential passthrough turn is asserted there with a stricter check that the credential is forwarded exactly once, so this one fails for the same mistake. | MultiProviderDaemonTest.kt > the claude head serves a turn on the caller's own credential |

### app/src/test/kotlin/splice/app/CodeModeLanguagesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| bundled regex language is available to JavaScript | **tests-framework**: Runs a JavaScript RegExp match and join inside the GraalJS engine, so it checks the JS engine rather than splice code; it is also flagged flake and measured redundant. |  |

### app/src/test/kotlin/splice/app/CompactionOptOutTopologyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| topology parser retains explicit project-model opt-out | **duplicate**: Asserts only that an empty project instructions value parses, which the next test already checks end to end through textFor("astra", project) returning empty. | CompactionOptOutTopologyTest > a splice toml's compaction tables resolve by precedence, with file text read from beside the toml |

### app/src/test/kotlin/splice/app/DaemonBootFailureTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the boot net still names the failing call chain - DR-170 | **duplicate**: Checks that boot frames name the failing call chain, but DaemonFailureChainTest asserts the same frame rendering through the same BootFailureReport handler on a real throwable. | DaemonFailureChainTest > an internal coroutine wrapper retains cause and suppressed locations without messages |

### app/src/test/kotlin/splice/app/DaemonLogTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a message is never double-terminated | **duplicate**: A double terminator would add an empty line that the three-line count in the covering test already rejects, so this adds nothing and is measured redundant. | DaemonLogTest > each message becomes exactly one daemon-log line, with or without a trailing newline |
| a daemon told its stderr is the boot log writes each line to daemon-log alone - V4-258 | **duplicate**: Its after-boot assertion that a served line stays out of stderr is repeated by the V4-353 test, which checks the same post-bootEnded stderr silence. | DaemonLogTest > a daemon told its stderr is the boot log copies boot lines there until up - V4-353 |

### app/src/test/kotlin/splice/app/DaemonTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| head health is reachable on its own port | **duplicate**: Checks that a head answers /health with ok on its own port, which MultiProviderDaemonTest already asserts for every head; it is measured redundant. | MultiProviderDaemonTest.kt (per-head /health ok check at line 337) |
| daemon lock is single-flight | **duplicate**: Checks that a second DaemonLock loses and a closed lock is reacquirable, which the cross-process lock test covers with a real winner and loser; measured redundant. | DaemonLockCrossProcessTest.kt |

### app/src/test/kotlin/splice/app/ExampleConfigTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a duplicated models key in one head takes it off instead of silently unioning | **duplicate**: A duplicated models key in one head goes through the same pre-decode roster guard as the reopened-table case, which already asserts the head is taken off; measured redundant. | ExampleConfigTest > a reopened head table takes that head off instead of unioning rosters - DR-44 |
| a braces-dropped inline model roster takes its head off before ktoml loops on it | **duplicate**: A braces-dropped roster is the same bare-roster input as the quoted-key test, which asserts the same head is taken off before ktoml loops; measured redundant. | ExampleConfigTest > a quoted models key with a bare roster also takes its head off before ktoml |

### app/src/test/kotlin/splice/app/HeadSystemPromptConfigTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a head that names no mode gets append | **duplicate**: Asserts only that an unnamed mode resolves to append, a default the core prompt tests already exercise; measured redundant against its own file. | HeadSystemPromptTest.kt |

### app/src/test/kotlin/splice/app/LiveWindowsDaemonTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a window a local runtime starts serving reaches the door | **duplicate**: A local runtime's new window reaching the door is already asserted there, and the same window follow is in LocalRuntimeWindowFollowTest; this copy adds only a flaky six-second wait. | DoorLocalWindowDaemonTest.kt > a headless local provider's runtime moving its window reaches Desktop's model list and the door's list |

### app/src/test/kotlin/splice/app/MainTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a failed rotate reconciles and the NEXT line is written | **duplicate**: DaemonLogTest runs the same external-logrotate wedge and asserts the next line lands, so this MainTest copy checks nothing new. | DaemonLogTest.kt > a failed rotate on a removed file reconciles written so the next line still lands |

### app/src/test/kotlin/splice/app/McpGlobalReadTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the operator's servers are read as they are now | **duplicate**: The recovery test rewrites the file under one reader and sees each new server set, so caching is caught. | McpGlobalReadTest > malformed config reports a bounded safe diagnostic and recovers |

### app/src/test/kotlin/splice/app/McpInventoryWiringTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| production wiring migrates the canonical home's own server, real filesystem roots | **duplicate**: The simpler canonical-home migration of exa is asserted as MIGRATED inside the head-copy test, which is the same scenario with more setup. | McpInventoryWiringTest.kt > a head's materialized copy takes the canonical plan's answer, a head isolating mcps stays its own |

### app/src/test/kotlin/splice/app/MultiProviderDaemonTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the claude head is assembled by a real daemon from TOML alone | **duplicate**: Checking that the claude head appears in /api/heads and answers health is implied by the next test, which sends a real turn through that same head and port. | MultiProviderDaemonTest.kt > the claude head serves a turn on the caller's own credential |

### app/src/test/kotlin/splice/app/PackagedCodeModeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the shipped jar carries no legacy GraalJS runtime | **removed-feature**: Its main assertions check that GraalJS and legacy worker classes, SBOM names and license names are absent from the jar, which only re-checks a removed runtime; the run test covers the shipped host. | PackagedCodeModeTest.kt > the shipped jar extracts and runs code mode on its bundled native host |

### app/src/test/kotlin/splice/app/ShimHeadersTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the caller's headers come first, and the launch's own follow | **duplicate**: The ordering of caller headers before the launch's own header is asserted in the next test, which also covers planted headers being dropped. | ShimHeadersTest.kt > an outer session's planted headers give way, in any case and indent, and a wrapper's identity stays |

### app/src/test/kotlin/splice/app/ShippedStandingPromptTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a Responses head that sets no prompt gets splice's shipped instructions appended to Claude Code's | **restates-source**: Its phrase and length checks copy the shipped prompt's wording and fail only on a deliberate edit to that text; keep only the APPEND mode and the shipped header assertion. |  |
| a head on another dialect gets nothing it did not get before | **duplicate**: The chat head getting no standing prompt is asserted by the prior test's emptyList on the same chat topology, so this one repeats it. | ShippedStandingPromptTest.kt > a head with no strip key sends the layers it sent before |

### app/src/test/kotlin/splice/app/SocketHandoffTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| descriptors addressed to a different process are not touched | **duplicate**: The core plan test already asserts that descriptors addressed to another pid yield no handoff, and the app wrapper only passes that result through. | InheritedSocketsTest.kt > descriptors meant for another process are left alone |
| a hand-off without names is refused before anything is bound | **duplicate**: The core test refuses a descriptor count without names as a Refuse plan, which is the same defect this app test reaches through SocketHandoff. | InheritedSocketsTest.kt > a count that disagrees with the names is refused |

### app/src/test/kotlin/splice/app/accounts/RefusedLinkedAccountTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an orphan wires as a missing credential with no refusal | **duplicate**: The next test already asserts the orphan lost account is not present and carries no refusal key, so this test repeats that check. | RefusedLinkedAccountTest.kt > the head's account descriptions carry the refusal for the linked account alone |

### app/src/test/kotlin/splice/app/auth/AuthProbeLoopTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| first tick already unhealthy logs initial health check, not a transition, and still calls refresh | **duplicate**: The recovery test asserts the same first-tick initial-unhealthy line as its first entry, so this test's only extra is a refresh call count. | AuthProbeLoopTest.kt > unhealthy to healthy across ticks logs exactly one recovery line |

### app/src/test/kotlin/splice/app/auth/SignInPlanMatrixTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| oauth kinds never enable paste capture | **duplicate**: All OAuth kinds share oauthSignIn, and the Muse test asserts its tokenCapture is null. | SignInPlanMatrixTest > Muse sign-in names Meta and derives the command from the head |
| oauth wrapper falls back to the topology key when command is absent | **duplicate**: Both assert a null wrapper falls back to the head key for the command; the Muse test does this with the same planner branch and keeps the fallback covered. | SignInPlanMatrixTest > Muse sign-in names Meta and derives the command from the head |

### app/src/test/kotlin/splice/app/auth/claude/ClaudeAccountsArmTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| every other head's answer is the generic port's, untouched | **duplicate**: The daemon test signs in and removes OAuth accounts through the real ControlPlane, which wraps the generic port in this arm. | ProviderLoginEditsDaemonTest > a sign-in, remove and rename leave a streaming turn to finish and change the running provider at once |

### app/src/test/kotlin/splice/app/auth/claude/ClaudeLivePoolMembershipTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a login landed after boot is selectable by the very next product send, no restart | **duplicate**: It is the same land, pin and next-send sequence, with no restart, that the covering test performs for a login landed after boot. | ClaudeLivePoolMembershipTest > the first stored login activates a booted caller and removing it restores the unpooled path |
| removing an account withdraws it from the booted pool before another product send | **duplicate**: Its removal, pin-refused, pin-surviving and next-send assertions are a strict subset of the covering test's sequence without the held send. | ClaudeLivePoolMembershipTest > a removed in-flight login keeps its captured credential while the next send uses a surviving member |

### app/src/test/kotlin/splice/app/cli/CliExitCodeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| unknown commands return usage exit code | **duplicate**: The neighbour asserts exit 2 and usage for an unknown verb through the same branch. | CliExitCodeTest > an unknown verb with help remains a usage error |
| login help after a named head does not start that login | **duplicate**: Login help after a named head runs the same parse-null and usage-exit path that the every-verb help loop already checks with a synthetic head; no branch is unique to this test. | CliExitCodeTest.kt > CliExitCodeTest > every registered verb prints help before or after other words without producing a command |

### app/src/test/kotlin/splice/app/cli/ConfigFixSessionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a prompt every head on the provider is served the same way moves and leaves them all served as before | **duplicate**: Measured redundant: the same move path runs in the single-head prompt test, and the two-head identical-prompt case fails in no branch that another test does not also reach. | ConfigFixSessionTest.kt > ConfigFixSessionTest > a head's standing prompt alone moves as it always did |
| a fix session over disagreeing heads writes nothing for them unless the person chooses to | **duplicate**: Measured redundant: its nothing-written-over-disagreeing-heads assertion is the same behaviour the end-of-input test checks with the same disagreeing-heads fixture. | ConfigFixSessionTest.kt > ConfigFixSessionTest > end of input over a warning with no move quits and writes nothing |

### app/src/test/kotlin/splice/app/cli/FeedCommandTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| with follow, only bad lines leave the old value, and the feed never holds text a card cannot parse | **duplicate**: Strict JSON refusal is the daemon's, and the single-value test shows refused hello and +1 keep the old value. | FeedCommandTest > a single value that is not strict JSON is refused in words, exits 1, and the feed keeps what it had |
| with no daemon listening it says so, that nothing was written, and fails | **duplicate**: Same closed-port path as 1215, asserting the same 'No connection' and 'No feed value was sent' words; the follow-less run adds no new branch. | FeedCommandTest > with follow, a daemon that is not there is said once, whatever the lines after it |

### app/src/test/kotlin/splice/app/cli/status/GatewayStatusTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the lineup the CLI reads names every provider of the daemon's answer | **duplicate**: Checks the parsed served keys of the same answer whose rendered rows 1291 already asserts codex and deepseek are listed as ready. | GatewayStatusTest > a gateway-only install with no heads lists every provider it serves, each ready |

### app/src/test/kotlin/splice/app/control/AuthAndAccountsRoutesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| startLogin answers the started status, and login beats the action catch-all | **duplicate**: The daemon test posts login through the real routes, asserts 200 and follows the returned id to signed_in. | ProviderActsDaemonTest > Add preserves the first login while explicit sign-in still replaces it |
| switchAccount pins a known label and answers ok true | **duplicate**: The model-hold test asserts 200, ok true and the pinned label through the same SwitchRoute. | UseNowModelHoldTest > Use now on a login held only for Fable's week pins it, names the Fable hold, and Opus takes it |
| unpinAccount drops the pin and answers ok true, and again when nothing is pinned | **duplicate**: DELETE succeeding and the pin going away is asserted with a real pool; the route has no nothing-pinned branch. | UseNowPinRestartTest > Unpin outlives a daemon restart |
| GET api-accounts joins the wired heads' accounts into one payload | **cannot-fail**: Asserts only a 200 status and that the word accounts appears in the body, so a payload that joins no wired head passes. |  |

### app/src/test/kotlin/splice/app/control/CompactionInstructionsRouteTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the route needs the bearer | **duplicate**: The route-table walk asserts 401 without a key on every route, including this one. | ControlServerAccessTest > across every route the router serves, the turn key opens only the session rows |

### app/src/test/kotlin/splice/app/control/ConfigLiveKnobsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a limit raised over the control route admits the turn already waiting, with no restart | **duplicate**: The gate is built by the test itself; raising the limit is covered at the gate, and live disposition by the knobs test. | InflightGateTest > raising the limit admits the parked waiter, not the newcomer |
| the usage warning thresholds are live, so no restart is named and a head reads them | **duplicate**: Repeats the same patch-then-read-config-value check as the kept live-knob tests on the same config-to-head path, and is measured redundant. | ConfigLiveKnobsTest > the request read ceiling is live, so no restart is named and a head reads it |
| the request body cap is live, so no restart is named and a head reads it | **duplicate**: Repeats the same patch-then-read-config-value check on the same config-to-head path as kept test 1354, and is measured redundant. | ConfigLiveKnobsTest > the request read ceiling is live, so no restart is named and a head reads it |
| the MCP request budget is live, so no restart is named and the host reads it | **duplicate**: Single MCP budget knob repeats the same patch-then-read check already proven by kept live-knob tests, and is measured redundant. | ConfigLiveKnobsTest > the request read ceiling is live, so no restart is named and a head reads it |
| the MCP host's lifecycle knobs are live, so no restart is named and the host reads them | **duplicate**: Three MCP lifecycle knobs repeat the same patch-then-read check on the same unkeyed config path, and are measured redundant. | ConfigLiveKnobsTest > the request read ceiling is live, so no restart is named and a head reads it |

### app/src/test/kotlin/splice/app/control/ConfigPersistRouteTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| config patch flags a restart-only knob as restart_required and not a live knob | **duplicate**: Asserts the same restart_required list for effort and the same effective live values as 1352, adding only a maxQueued read. | ConfigLiveKnobsTest > each knob answers its effective value, the layer it came from and live or restart |

### app/src/test/kotlin/splice/app/control/ConsoleMovedPagesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the bare address still opens Accounts | **duplicate**: The root test follows the redirect and asserts the Accounts page loads. | ControlServerTest > the bare address opens the console on Accounts, with no key |

### app/src/test/kotlin/splice/app/control/ConsoleRoutesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| every console route needs the bearer | **duplicate**: The route walk asserts 401 for all four of these routes without a key. | ControlServerAccessTest > across every route the router serves, the turn key opens only the session rows |
| a wired head reports the non-numeric facts and what the window did NOT show | **duplicate**: Newest-row clamp is asserted by the order test, and truncated true by PerfPeakTest, on the same PerfRoutes handler. | PerfTurnsOrderTest > price keeps the dearest of the window, unpriced last, and the default keeps the newest |

### app/src/test/kotlin/splice/app/control/ControlHealthTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| zero configured heads is healthy | **duplicate**: A headless served-provider daemon boots with zero configured heads and asserts health ok true. | ServedProviderBootIsolationDaemonTest > a local vLLM runtime serving a smaller max_model_len boots the whole daemon and caps the window |
| ok stays a plain true when every turn path is live | **duplicate**: The stopped-head neighbour asserts ok true and no stall array with a live head. | ControlHealthTest > a stalled STOPPED head does NOT page - deliberate stop is not an outage |
| heads that FAILED to start flip ok false even though none is running | **duplicate**: With nothing running, ok is false regardless of failed, so this asserts the same outcome as the neighbour. | ControlHealthTest > a configured daemon with nothing running cannot claim ok |

### app/src/test/kotlin/splice/app/control/ControlServerAccessTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the turn key opens a session's own hook routes | **duplicate**: The route walk asserts the turn key is admitted on every session row, including these. | ControlServerAccessTest > across every route the router serves, the turn key opens only the session rows |

### app/src/test/kotlin/splice/app/control/ControlServerTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| degraded health denominator counts configured heads so ready plus failed equals heads | **duplicate**: A real degraded boot asserts configured total and ready plus failed equals heads. | DaemonTest > degraded boot - an unknown-provider head is failed while the valid head serves |
| bearer guard - 401 without the key, 200 with | **duplicate**: The walk asserts 401 without a key on /api/status, and keyed status reads are tested elsewhere. | ControlServerAccessTest > across every route the router serves, the turn key opens only the session rows |
| status lists the registry | **duplicate**: Asserts only that /api/status lists a registry whose first key is codex; ConsoleRoutesTest reads the same registry array from /api/status, so no failure is left uncaught. | ConsoleRoutesTest.kt |
| head lifecycle - stop then start flips running | **duplicate**: Stop-then-start flipping running false then true is asserted again, through the same routes, by the gate test that also checks the unauthorized start. | ControlServerGateTest.kt > an unauthorized start never reaches the extracted feature |
| config exposes effective plus five layers plus restart keys | **duplicate**: Checks effective, layers and the port restart disposition in /api/config; ConfigLiveKnobsTest asserts the effective values, the runtime layer and restart dispositions on the same route. | ConfigLiveKnobsTest.kt > each knob answers its effective value, the layer it came from and live or restart |
| unknown head 404s | **duplicate**: The daemon test asserts 404 for an unknown name on the logs route. | ProviderActsDaemonTest > a provider's trace, capture setting and logs are read by its key, and a name nothing serves is unknown |
| statusline renders the model from stdin json | **duplicate**: The statusline route test posts the same display_name and asserts it renders. | StatuslineRouteBodyTest.kt (the test asserting "Codex 5.6 Sol" in the response) |

### app/src/test/kotlin/splice/app/control/DoctorFixRouteTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| install all relinks free names without replacing a foreign file | **duplicate**: The installer test links the other commands beside a foreign file; the neighbouring route test checks foreign preservation through the fix route. | SideBySideCliLinkTest > install --all links the other commands beside a foreign splice |

### app/src/test/kotlin/splice/app/control/KeysRouteTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the key routes are the management key's | **duplicate**: The route walk asserts 401 without a key on every key route. | ControlServerAccessTest > across every route the router serves, the turn key opens only the session rows |

### app/src/test/kotlin/splice/app/control/NativeUsageTruthTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| native attribution changes only the unproved name and preserves all window evidence | **duplicate**: Asserts the same claude-code-to-null normalization and window-evidence equality over the same PerfRowsWindow as 1488, plus an assertSame identity check that is internal. | NativeUsageTruthTest > native projected reads normalize attribution without full-window fallback or losing original references |

### app/src/test/kotlin/splice/app/control/SessionRelaunchRouteTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| splice sessions relaunch names a session holding a feedback draft and goes on with the others | **duplicate**: Idle-holder variant of relaunchAll; the same name-the-holder-then-relaunch-neighbour assertions run in 1517 over busy, shell and waiting holders, so this adds no failing case. | SessionRelaunchRouteTest > splice sessions relaunch names each holder's draft whatever else holds it, and goes on with the others |

### app/src/test/kotlin/splice/app/control/SessionWakeResetTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a restarted transient hold wakes at its probe time without announcing a quota reset | **duplicate**: Asserts the same restart-hold note text 'test can be tried again. Continue where you left off.' that SessionWakeStandingTest checks for the held-at-restart case; the probe-time check adds no separately failing mistake. | SessionWakeStandingTest > as installed a new login, a stated reset and the end of a restart's hold still wake a session |

### app/src/test/kotlin/splice/app/control/SessionWakeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a new login releases the door session its provider stopped, and not one another provider stopped | **duplicate**: The first test's claudex session fails the same ending-head filters, and its door session on claude is released. | SessionWakeTest > adding an account releases the sessions the limit stopped, once, and no other |

### app/src/test/kotlin/splice/app/control/SessionsRoutesWiringTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| without stores the sessions rows still serve, with no edges summary | **duplicate**: Its only new assertion is that the body lacks the substring 'edges'; the same serve(null) route is already asserted to return 200 with sessions rows in 1529, so this checks nothing new. | SessionsRoutesWiringTest > GET api sessions lists each registered session with its head, availability and client version |

### app/src/test/kotlin/splice/app/control/TopologyRoutesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the setup vocabulary offers the sampling strip to chat and passthrough providers | **restates-source**: Compares the strip_sampling_params dialect list to a literal copied from the source, so it only goes red when that line is edited on purpose. |  |

### app/src/test/kotlin/splice/app/control/WebuiContractTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| auth payload matches AuthPayload plus ProviderAuth | **duplicate**: Repeats the same assertFields field-name check the heads payload test already runs, and the packet measured it redundant. | WebuiContractTest.kt > heads payload matches HeadsPayload plus HeadStatus |
| logs payload matches LogsPayload | **duplicate**: Checks three field names with the same assertFields mechanism already used by the heads test; measured redundant with no distinct behaviour. | WebuiContractTest.kt > heads payload matches HeadsPayload plus HeadStatus |

### app/src/test/kotlin/splice/app/control/api/ControlAuditTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an argv with no prompt is logged unchanged | **tests-its-own-stand-in**: Its expected string is built by LogSafe.list, the same function the audit code uses on the same argv, so it only restates the implementation's formatting. |  |

### app/src/test/kotlin/splice/app/control/api/diagnostics/McpServerRowsRouteTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| sse and websocket servers pass through untouched, each as one server for every agent | **duplicate**: Web transports take the same type refusal and untouched entry that the remote http server asserts. | McpServerRowsRouteTest > a shared server names the commands whose sessions use it, a server that is not shared says why |

### app/src/test/kotlin/splice/app/control/api/fleet/AddBackendRouteTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a file changed under an open add refuses the save and keeps the edit | **duplicate**: The second-form test hits the same reread refusal, same sentence, and asserts the other edit survives. | AddBackendRouteTest > a second form saved after the first refuses instead of dropping the first's provider |

### app/src/test/kotlin/splice/app/control/api/fleet/ClaudeHeadRoutesWiringTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an authorized GET answers 200 with a mode field | **duplicate**: The contract test reads the authorized route and asserts mode and shim_path. | WebuiContractTest > claude-head payload matches ClaudeHeadPayload |

### app/src/test/kotlin/splice/app/control/api/fleet/DrainingRestartTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the route needs the bearer | **duplicate**: The route walk asserts 401 without a key on POST /api/daemon/restart. | ControlServerAccessTest > across every route the router serves, the turn key opens only the session rows |

### app/src/test/kotlin/splice/app/control/api/turns/ConsoleVerbReadsRoutesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| perf ownership survives streaming through the console route | **duplicate**: Runs the same perfOwnership fixture and identical ownership assertions as the tree-fallback test; the only difference is an extra JSON field the ownership reader does not use. | ConsoleVerbReadsRoutesTest.kt > perf ownership survives tree fallback through the console route |
| a wrong provider, an unknown head and a tap that is off each answer in words, never 404 | **duplicate**: Unknown head is asserted in TraceRouteTest, and the tap-off 409 sentence in WireRoutesTest, on the same handlers. | WireRoutesTest > a head with no tap answers the head's own sentence, never an empty list; TraceRouteTest > a missing turn, no turn, an unknown head and an unwired dir each answer in words |

### app/src/test/kotlin/splice/app/control/api/usage/LiveWindowsControlTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a write that moves anything else still needs a restart | **duplicate**: A port change forcing restart is already asserted; adding a window edit reaches the same whole-topology comparison. | TopologyRoutesTest > a write with the mask kept lands the stored secret |
| health reads the running digest per request | **duplicate**: The daemon test reads /health after a live edit and requires the new digest. | LiveWindowsDaemonTest > a context_window edit reaches health, the models page and the head's next launch |

### app/src/test/kotlin/splice/app/control/peer/TailnetPeersTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a plain name nothing here answers to goes to the one machine that has it | **duplicate**: Its route-to-the-one-machine check is repeated by the sendTo test, which fails with a non-202 status if a plain name stops reaching the other machine. | TailnetPeersTest > a sendTo naming the plain name reaches it on another machine, and one naming others does not |
| a sender from another machine is shown by its plain name, as if it ran here | **duplicate**: MEASURED-REDUNDANT; the plain-session sender test already asserts fromName equals the session name, the same mechanism that shows a remote sender by its plain name. | TailnetPeersTest > a plain session's message is shown by its name, and a reply by that name goes to its id |
| a reply by the plain name it was shown goes back to the sender's machine | **duplicate**: MEASURED-REDUNDANT; that test already asserts a reply by the shown name is posted to the sender's machine with the peer as from. | TailnetPeersTest > a plain session's message is shown by its name, and a reply by that name goes to its id |

### app/src/test/kotlin/splice/app/control/wake/LimitTailTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a limit right after a tool ran cut the turn in the middle of work | **duplicate**: MEASURED-REDUNDANT; the transcript test asserts the same midWork result after a real tool result, through the real reader, so this fake-message copy adds nothing. | LimitTailTranscriptTest > a limit after a tool's result cut the turn in the middle of work |

### app/src/test/kotlin/splice/app/control/wake/LimitTailTranscriptTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a job's notice after a finished answer does not make the limit cut its work | **duplicate**: MEASURED-REDUNDANT; the covering test asserts midWork is false after a job notice meets the limit, the same mistake this checks. | LimitTailTranscriptTest > a question still waits for its person after a job's notice met the limit |

### app/src/test/kotlin/splice/app/control/wake/SessionWakeClockTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an answer from before the clock was set back is none to the wake, however long others write | **duplicate**: MEASURED-REDUNDANT; the once-test asserts the same clock set-back rule with one stop, and its extra hour-long loop repeats it. | SessionWakeOnceTest > a clock set back to before a session's last answer does not make that an answer to its wake |

### app/src/test/kotlin/splice/app/control/wake/SessionWakeOnceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a session on a spent login is woken once while others answer on another, and once more at its own reset | **duplicate**: MEASURED-REDUNDANT; the day-long test asserts the stated-reset session is woken exactly 10 times, which fails on the same repeat-wake mistake. | SessionWakeOnceTest > over a day of several sessions and logins no stop is woken twice for the same reason |

### app/src/test/kotlin/splice/app/control/wake/SessionWakeQueueTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a wake that met the limit again is one stop until the session answered | **duplicate**: Same two outcomes, one wake while refused and a second after an answer, are asserted elsewhere. | SessionWakeClockTest > an answer to the wake makes the next stop a new one, also after the clock was set back |

### app/src/test/kotlin/splice/app/control/wake/SessionWakeRepeatTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a session is woken once for each restart that cut its wait, however soon the next one comes | **duplicate**: Measured redundant; the restart-wake mechanism it checks is already failed by the Queue restart test. | SessionWakeQueueTest > a daemon restart does not wake a session twice for one stop |
| a rate limit with a stated quota reset is woken at that reset, and again only at another one's | **duplicate**: Rate-limit waking and the later-reset second wake use shared, outcome-independent code; reset margin is pinned elsewhere. | SessionWakeProofTest > a wake that met the limit again is not repeated because its head serves, only at a later reset |
| a rate limit is held to the same checks as a plan limit | **duplicate**: Measured redundant; rate limits getting the same skip checks as plan limits is failed by the Queue exclusion test. | SessionWakeQueueTest > a session that ended by itself, asks its person, or whose helper met the limit is left alone |
| a session on a head of its own is woken for that head when only its conversation shows the limit | **duplicate**: Measured redundant; the head-specific send through seatd is already failed by the Wiring send test. | SessionWakeWiringTest > a session on disk whose stated reset has passed is written down and sent its message through seatd |

### app/src/test/kotlin/splice/app/control/wake/SessionWakeStandingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| as installed a limit that only the conversation tells of, or that ends before its reset, is listed | **duplicate**: Measured redundant; listing-only behaviour as installed is asserted by the Queue as-installed test. | SessionWakeQueueTest > as installed it only lists whom it would wake, once, and turning it on wakes only later stops |
| a new login wakes a session that stood for days at a limit without a reset | **duplicate**: Measured redundant; a new login waking a session standing for days is asserted by the Once test. | SessionWakeOnceTest > a session that stood for days is woken when its plan serves again or its missing login joins |

### app/src/test/kotlin/splice/app/daemon/DaemonLockCrossProcessTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| close hands the same-process reservation back - DR-162 | **duplicate**: Measured redundant; close releasing the reservation is already checked by the next-holder acquire in the closing-twice test. | DaemonLockCrossProcessTest > closing twice reports no failure and leaves the next holder's lock alone |

### app/src/test/kotlin/splice/app/daemon/TopologyWindowsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a window-only edit is live and leaves nothing stale | **duplicate**: The daemon test asserts live window, not stale and moved digest for a window-only edit. | LiveWindowsDaemonTest > a context_window edit reaches health, the models page and the head's next launch |

### app/src/test/kotlin/splice/app/desktop/CatalogBuildTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a model its provider lists carries that list's name, description and reasoning levels | **duplicate**: Measured redundant; listed label and description carried through are asserted by the provider-details test, which fails for the same mistake. | CatalogBuildTest > provider and configured details are read from each listing |
| explicit reasoning_effort true or endpoint reasons flag publishes default effort levels | **duplicate**: Measured redundant; default reasoning levels for reasons-flagged models are asserted by the no-list test. | CatalogBuildTest > a model no list names carries splice toml's label and low, medium and high as its reasoning levels |
| a model with no published or configured label gets one readable name in the catalog | **duplicate**: Measured redundant; readable label derivation for an unlabeled model is asserted by the custom file name test. | CatalogBuildTest > custom model file names become readable while a configured name is preserved |

### app/src/test/kotlin/splice/app/desktop/ClaudeNativeGatewayDaemonTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a signed-in Claude Code login serves the gateway and Desktop without a second sign-in | **duplicate**: Measured redundant and flaky; it runs the same verifyLayout as the surviving anthropic test on the same state path, which fails in its place. | ClaudeNativeGatewayDaemonTest > a provider named anthropic owns the native login for both discovery and turns |

### app/src/test/kotlin/splice/app/desktop/DesktopKeyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a dangling key symlink is said in the log, not taken for a first run | **duplicate**: Same FileHeldKey dangling-symlink path and 'dangling symlink' log line as MgmtKeyTest's identical test, which fails for the same mistake; the desktop copy adds no separate assertion. | MgmtKeyTest.kt > MgmtKeyTest > a dangling key symlink rotates LOUDLY, not a silent first run - SH-12 DR-56 |

### app/src/test/kotlin/splice/app/desktop/DesktopSetupDaemonTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| POST api desktop publish populates inferenceModels into a newly created beside library | **duplicate**: It POSTs /api/desktop/publish and checks inferenceModels; the side-by-side launch test calls that same publish route and asserts the same field, so any mistake that leaves the field unpopulated reddens both and this adds nothing. | DesktopSetupDaemonTest.kt > side-by-side launch populates inferenceModels via daemon publish |

### app/src/test/kotlin/splice/app/desktop/DoorCatalogDriftTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a login that comes back on a door nothing reads joins Desktop's list at the next credential beat | **duplicate**: MEASURED-REDUNDANT: its only check, that a returning sign-in rejoins Desktop's list, is also asserted at the end of the overlapping-read test, which fails for the same mistake. | DoorCatalogDriftTest.kt > a catalog read overlapping an in-flight publication does not trigger an extra identical republish |

### app/src/test/kotlin/splice/app/desktop/catalog/DesktopLineupCommandCredentialTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| cold-start DesktopLineup includes CommandCredential provider before turn 1 | **duplicate**: Marked MEASURED-REDUNDANT; its cold-start assertions (provider present, leftOut empty, key acme) are repeated by the cold-start find check at the top of the sibling test, which fails for the same mistake. | DesktopLineupCommandCredentialTest.kt > DesktopLineup drops CommandCredential provider after command fails and restores it on renewal |

### app/src/test/kotlin/splice/app/desktop/catalog/GatewayModelPolicyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| latest mode preserves configured tier slots, explicit pins, and declared static models on door and desktop | **duplicate**: Declared static models surviving latest mode, and slot preservation, are asserted by neighbouring tests. | GatewayModelPolicyTest > latest mode collapses auto-discovered non-login provider models unless explicitly declared |

### app/src/test/kotlin/splice/app/e2e/ClaudeHeadDaemonE2ETest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a tool_use turn then a tool_result follow-up keeps the same caller Authorization | **duplicate**: Caller Authorization forwarding is per request and asserted on the text turn; tool blocks add no auth path. | ClaudeHeadDaemonE2ETest > a text turn emits the Anthropic SSE contract and forwards the caller headers |

### app/src/test/kotlin/splice/app/failure/AccountBlockThroughHeadsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a later turn with no other login asks the blocked one once and is told the step while its owner waits | **duplicate**: MEASURED-REDUNDANT: a second single-login turn only repeats the step text and retry flag that the covered test already asserts for the first turn. | AccountBlockThroughHeadsTest > with no other login the turn ends naming the login and the terms its owner accepts in claude_ai |
| the turn after its owner accepted the terms is served on the only login | **duplicate**: Asking the only blocked login again, and serving after it succeeds, are both asserted elsewhere. | SingleLoginPlanBlockDaemonTest > a single login its provider refused until the owner changes the plan reads blocked until a turn is served |
| a login whose organization refuses it hands the turn to the next login, and later turns skip it | **duplicate**: Same block-and-skip path as the terms case; organization refusal classification is asserted by its sole-login test. | AccountBlockThroughHeadsTest > a login whose account must accept new terms hands the turn to the next login, and later turns skip it |

### app/src/test/kotlin/splice/app/failure/ClaudeCodeOnlyThroughHeadsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a limit that names itself is still read as a limit | **duplicate**: MEASURED-REDUNDANT: a 429 whose message names a rate limit is classified by the same path as the covered bare-wait limit, asserting the same re-ask and not-refused outcome. | ClaudeCodeOnlyThroughHeadsTest > a bare answer that names a wait is a limit, asked again |

### app/src/test/kotlin/splice/app/failure/HoldsThroughHeadsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| Kimi's 5-hour limit without a stated reset ends once without an automatic probe | **duplicate**: Same Kimi unstated-limit scenario with one request, no notices and no probe; the later test also checks the 400 status, so this one adds nothing. | app/src/test/kotlin/splice/app/failure/HoldBoundsThroughHeadsTest > an unstated Kimi limit ends promptly without an automatic probe |

### app/src/test/kotlin/splice/app/failure/LinesThroughHeadsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a stopped turn's re-send shows the console line | **duplicate**: The head-server test asserts the refused re-send carries the console stop line. | HeadServerTurnStopTest > a stopped stream ends saying the operator stopped it, and its re-send is refused here once |
| a 401 naming a key this login never sent shows no fragment of it | **duplicate**: Same masked-key 401 with the same no-fragment and provider-fault assertions. | ReadOnceStandardThroughHeadsTest > a 401 naming a masked key this login never sent is the provider's own fault, re-sent, with no fragment |

### app/src/test/kotlin/splice/app/failure/NewLeavesTodayTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a codex tool choice that names no declared tool is refused before any provider request | **duplicate**: Refusing a named tool_choice that the request never declared is asserted at the core shaper, which refuses an undeclared Write; the route test repeats it and is MEASURED-REDUNDANT. | ToolSurfaceRequestShaperTest.kt |
| a 401 naming a masked key the login did not send is the provider's own failure | **duplicate**: A foreign-key ServerError's resend wire, including rejecting a 502, is checked against the client record. | ClientWireRecordTest > R, P and T answers are rows of the 2_1_310 record that keep their family's promise |

### app/src/test/kotlin/splice/app/failure/PersistedNamesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a rate limit writes VENDOR_RATE_LIMITED | **duplicate**: Asserts VENDOR_RATE_LIMITED for a 429 with the same status and cause mapping that the monthly-exhaustion test already pins in the same file, so one mistake turns both red. | TerminalLimitsThroughHeadsTest > monthly exhaustion ends first and cached turns then permits a new turn after the bounded cooldown |
| an overloaded provider writes UPSTREAM_STATUS_5XX | **duplicate**: A 503 and a 500 both go through statusEnding to the same UPSTREAM_STATUS_5XX row, so the server-error test already fails for any change to that mapping. | PersistedNamesTest > a server error writes UPSTREAM_STATUS_5XX |
| a context overflow on a request that does not stream writes REQUEST_TOO_LARGE | **duplicate**: Same overflow classifier arm and same persisted REQUEST_TOO_LARGE name as the streamed-overflow test; only the stream flag differs, which the streamed test already covers. | PersistedNamesTest > a context overflow on a streamed request writes REQUEST_TOO_LARGE |
| a model that stops on refusal writes MODEL_REFUSED | **duplicate**: Writes the same MODEL_REFUSED name from a refusal stop; the chat-stream refusal test fails for any change to that persisted name mapping. | PersistedNamesTest > a model's refusal in a chat stream writes MODEL_REFUSED |
| a content-policy refusal writes CONTENT_FILTERED | **duplicate**: Asserts the same CONTENT_FILTERED persisted name the filtered chat answer test already pins; the 400 content-policy path adds no distinct row. | PersistedNamesTest > a filtered chat answer writes CONTENT_FILTERED |
| a provider whose address refuses the connection writes CONNECT_REFUSED | **duplicate**: The refused local connect asserts the same CONNECT_REFUSED cause. | TurnConnEndTest > a refused local connect retains its cause and runtime port instead of a generic reset |

### app/src/test/kotlin/splice/app/failure/ReadOnceStandardThroughHeadsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| xAI's spending-limit 402 ends exactly as a sibling head's does, with the credit line and today's retry | **duplicate**: Checks the same credit line and re-send behaviour for a spent account that the lines test already asserts; the xAI-versus-sibling equality adds nothing new. | LinesThroughHeadsTest > a spent account ends with the credit line naming the provider, and the client's re-send reaches it |
| Muse's 403 shows Muse's own sentence | **duplicate**: Muse's plan-limit 403 classification with its own words is asserted at the reader. | MuseRepliesPropertyTest > a body naming the account's plan limit is Muse's verdict on the plan, in Muse's words |
| a Responses output format the head cannot carry is refused before any provider request | **duplicate**: Refuses an unsupported Responses output format before any provider request, the same behaviour the NewLeavesToday test already asserts with the same sentence. | NewLeavesTodayTest > a Responses request with an output format the head cannot carry is refused before any provider request |

### app/src/test/kotlin/splice/app/failure/ReadOnceThroughHeadsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| Muse's 429 is a soft limit until the reset its body names, where a sibling head reads its Retry-After | **duplicate**: Muse 429 soft-limit handling is exercised end to end by the holds test, which probes the same Muse limit and streams once it is served. | HoldsThroughHeadsTest > Muse's soft limit is probed at 15 s and the answer streams as soon as Muse serves |
| a local runtime tells the client its input size and leaves room for a summary | **duplicate**: Window-minus-output arithmetic is asserted through heads; local prompt and window parsing by the property test. | LinesThroughHeadsTest > a provider refusal tells the client how much of an oversized compaction to drop |

### app/src/test/kotlin/splice/app/head/BooksKeysTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| another head on a provider keeps its own books and the provider keeps its own | **duplicate**: Asserts only that a provider keeps its own name when another head serves it; the same name rule is asserted by the two named tests. | BooksKeysTest > a provider keeps its books under its own name, which a head of that name serving it shares |
| with no heads at all every provider has a key | **duplicate**: Its all() set for providers with no heads is already asserted by the headless-provider test, which builds the same no-head topology. | BooksKeysTest > a headless provider's kept state is deleted at start as a removed head's unless the daemon names its key |

### app/src/test/kotlin/splice/app/head/HeadAccountPoolsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| each head gets isolated pool state for the same accounts and session | **duplicate**: A cached or shared pool would also ignore the rebuilt pool's new holds, which the restart test asserts. | HeadAccountPoolsTest > a restart keeps the operator's order and the login the provider holds |
| persisted order reaches the same selector now and after head reconstruction | **duplicate**: Saved order surviving reconstruction is asserted by the restart test; cross-head key mix-up is implausible. | HeadAccountPoolsTest > a restart keeps the operator's order and the login the provider holds |

### app/src/test/kotlin/splice/app/head/HeadBootUnlistedModelTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a mapped tier missing from the endpoint is logged without failing the head | **duplicate**: Asserts the same unmapped model_slots log line for a missing mapped tier that the suffixed-id test already asserts for its missing mapped id. | HeadBootUnlistedModelTest > a mapped suffixed id absent from the offered rows is logged even when admission recognizes its base |

### app/src/test/kotlin/splice/app/head/HeadProbesStartGateTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a head start after the stop boundary is refused, and an operator restart still works | **duplicate**: The closed gate refusing starts is asserted elsewhere; the restart half only calls the fake head directly. | HeadProbesStartGateTest > a stop cut short while a start holds the gate still keeps every later head from starting |
| before the boundary the heads start as they always did | **duplicate**: Its before-boundary normal start is already asserted by the cut-short test, which starts a head and checks blocked.starts equals 1. | HeadProbesStartGateTest > a stop cut short while a start holds the gate still keeps every later head from starting |

### app/src/test/kotlin/splice/app/head/HeadTraceDefaultOnTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| default head writes a private trace day and explicit false head constructs none | **duplicate**: Default recording, readable bodies and opt-out recording nothing are asserted through the daemon. | GatewayTraceOwnershipTest > a shared opt-out still protects both routes after a restart |

### app/src/test/kotlin/splice/app/head/LaunchEffortTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a head starts Claude Code at the effort its own overrides set | **duplicate**: Ignoring per-head overrides would also break the none/minimal test, which sets effort the same way. | LaunchEffortTest > a head set to none or minimal starts Claude Code sending no effort of its own |

### app/src/test/kotlin/splice/app/head/LaunchSpecClientAuthTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| CLIENT_AUTH_KIND stays equal to AuthKind Client wire | **restates-source**: Asserts CLIENT_AUTH_KIND equals AuthKind.Client.wire, two source constants, so it goes red only when someone edits one of those lines. |  |
| launch spec carries the pinned row's window as a Long | **duplicate**: The launched pinned window is asserted through the daemon; the Long width is enforced by the type. | LiveWindowsDaemonTest > a context_window edit reaches health, the models page and the head's next launch |

### app/src/test/kotlin/splice/app/head/ManagedHeadFactoryAccountsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a second labeled account makes a pool | **duplicate**: Checking that a primary and backup form a pool is already required by the Astra test, which destructures pool.members into exactly those two accounts. | ManagedHeadFactoryAccountsTest > Astra availability follows the gateway credential from open through refusal and acceptance |

### app/src/test/kotlin/splice/app/head/ManagedHeadFactoryBooksTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| two keys keep two sets of books | **duplicate**: Its assertNotSame on two usage stores is weak; the shared-pool test already asserts the head's usage stays at zero while the route's usage is 123. | ManagedHeadFactoryBooksTest > a legacy head and the gateway runtime over the same accounts share pool, quotas, holds and pollers |

### app/src/test/kotlin/splice/app/head/SharedPoolSyncTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| claude head and gateway route share one pool from zero accounts and propagate live add to Ready | **duplicate**: Its zero-to-one Ready and live add checks, and the route-to-head owner block check, are repeated in the two-heads test, which also asserts the head-side block. | SharedPoolSyncTest > two declared claude heads route gateway dynamically on add to second head and removal from first |
| a claude login added under a removed login's label starts with no pin and no place in the order | **duplicate**: Its re-added login has no pin or order check uses the same assertAccount2Unset helper as the gateway-pool test that flags the same mistake, and it is measured redundant. | SharedPoolSyncTest > a gateway pool two heads feed forgets the login that left it and keeps its own when another head's goes |

### app/src/test/kotlin/splice/app/head/UseNowModelHoldTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| Use now on a login the provider holds for every model pins nothing and says why | **duplicate**: It exercises the same Conflict branch of the switch route with a different limit name, and the sibling test asserts the same no-pin and when-it-serves text. | UseNowModelHoldTest > Use now on a login whose OAuth-app week an Opus turn met pins nothing and says why |

### app/src/test/kotlin/splice/app/head/UseNowPinLetsGoTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a pin lets go at its login's first Fable-week refusal and the next turn follows the policy | **duplicate**: Its Fable-week let-go and restart checks are generated by the property's refuseFableWeek and Daemon-restart events, which check the console and saved pin after each step. | UseNowPinLetsGoTest > over any run of events, a pin lets go exactly when its login reads a new limit |
| a pin lets go at its login's first full usage reading | **duplicate**: The full-usage let-go it asserts is the property's full-reading event, which checks the console and saved pin after every step, and it is measured redundant. | UseNowPinLetsGoTest > over any run of events, a pin lets go exactly when its login reads a new limit |
| a pin lets go when its login's provider holds the account or names its five hours spent | **duplicate**: The provider-hold and spent-five-hours let-go it asserts are the property's provider-holds-the-account and whole-login-spent events, both checked against the console and saved pin. | UseNowPinLetsGoTest > over any run of events, a pin lets go exactly when its login reads a new limit |
| a pin set over a Fable-week refusal stays, and lets go at the login's next limit reading | **duplicate**: Pin kept over an earlier Fable refusal and let go at a later reading is the property's ordering of Fable-week, press and full-reading events, all checked step by step, and it is measured redundant. | UseNowPinLetsGoTest > over any run of events, a pin lets go exactly when its login reads a new limit |
| a full usage reading just before a restart lets the pin go after it | **duplicate**: A full reading followed by a restart is the property's combined full-reading-then-restart event, and the property checks the pin after it, so this test adds nothing. | UseNowPinLetsGoTest > over any run of events, a pin lets go exactly when its login reads a new limit |
| a Fable-week refusal just before a restart lets the pin go after it | **duplicate**: A Fable-week refusal followed by a restart is the property's Fable-week-then-restart event, checked against the console and saved pin, so this test repeats it. | UseNowPinLetsGoTest > over any run of events, a pin lets go exactly when its login reads a new limit |
| a limit that cleared and came back before a restart lets the pin go after it | **duplicate**: A limit that clears and returns before a restart is the property's reading-with-room and full-reading events followed by restart, all checked each step, and it is measured redundant. | UseNowPinLetsGoTest > over any run of events, a pin lets go exactly when its login reads a new limit |

### app/src/test/kotlin/splice/app/modes/GenericModeApisTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a raw call builds context from store and host | **types-prove-it**: Builds a ModeRawRequest and asserts its store and host equal the constructor arguments; the raw-route test at 2408 already checks store and host reach the handler. | GenericModeApisTest.kt > a raw route sees path and query parameters, safe headers, exact body bytes, store and host |

### app/src/test/kotlin/splice/app/modes/McpModeDoorLaunchTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| claude on the door is handed the server of an mcp mode splice toml turned on | **duplicate**: With splice.toml turning visual on, it asserts ownServers equals visual; the launch test at 2422 asserts the same server under the same config and also checks the words. | McpModeDoorLaunchTest.kt > a launch's own words follow the mode's file exactly as given, a -- among them included |
| claude on the door is handed the server of an mcp mode switched on while the daemon runs | **duplicate**: The relaunch test toggles the mode on a running daemon and sees launches follow the live switch. | McpModeDoorLaunchTest > a relaunch names the mode's file once while it is on, and none once it is turned off |
| with no mode on, a launch hands the person's words on exactly as given | **duplicate**: With no mode on, it checks the person's words pass unchanged; the hostable launch at 2425 checks the same personsWords equality under the same empty config. | McpModeDoorLaunchTest.kt > claude on the door reaches the person's own servers at splice's address, not as a copy of its own |
| a relaunch keeps every file of the person's own, under its flag, beside the mode's once | **duplicate**: Keeping the person's --mcp-config files and flag while dropping splice's is asserted on the argument reader. | LaunchRecipeArgsTest > a file or an inline config of the person's own is never dropped, and keeps its flag |

### app/src/test/kotlin/splice/app/modes/VisualModeServedTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a feed a tool call wrote is read through its route, from another session, and the route says the same | **duplicate**: Tool write, route read with identical bytes, and found-false are asserted in the mode's own test. | VisualModeTest > the feeds route gives the bytes the tool reads, and found false the way the tool does for a feed not there |
| over HTTP, a strict value is read back as the same JSON by the route and the tool alike | **duplicate**: PUT over HTTP then reading Unicode and nested values through route and MCP is asserted by the daemon test. | DesktopMcpModeDaemonTest > feed PUT and MCP agree on deep values and on Unicode in keys and values |

### app/src/test/kotlin/splice/app/mods/ModGuardianLossTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an idle host stops its helpers when its guardian is killed but the daemon lives | **duplicate**: Flagged MEASURED-REDUNDANT; the blocked-host test already checks that host and helper die after a guardian kill, and no other branch is unique to the idle case. | ModGuardianLossTest > a guardian killed above a blocked host names the group and enable does not signal it |

### app/src/test/kotlin/splice/app/mods/ModHandoverTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the old recorder process is gone when the old daemon stops | **duplicate**: Its only assertion, that the old recorder is dead after retire and finish, is also asserted by the successor-start test, so the same regression fails both. | ModHandoverTest > the successor recorder starts only after the old process is gone |

### app/src/test/kotlin/splice/app/peer/PeerHostProcessTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a host left with no peer exits | **duplicate**: Its only distinct claim, that the host exits with status 0 once its last peer ends, is asserted again by the dead-harness test, which checks the helper's exit value after its only peer dies. | PeerOwnerLifecycleProcessTest.kt > PeerOwnerLifecycleProcessTest > a dead harness loses its actual helper and registration without resurrection |

### app/src/test/kotlin/splice/app/probe/LocalRuntimeWatchTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| nothing is claimed before the first probe has answered | **duplicate**: Asserts the empty claim before any probe lands; the in-flight read test already asserts that same empty state while the probe is still running. | LocalRuntimeWatchTest.kt > a read never waits on a probe that is still running |
| a probe's answer is held, naming the silent runtime and not the one that answers | **duplicate**: Checks the silent runtime is named and the answering one is not; the real-probe heads-route test asserts that same marking end to end. | RuntimeNotAnsweringHealthTest.kt > a refused runtime and one that answers, probed for real, read back through the heads route |

### app/src/test/kotlin/splice/app/probe/PlaygroundProviderAnswerTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a Playground acceptance is retained on its assembled head | **duplicate**: Acceptance retention with status 200 is asserted after a real send in the quota-reset test, and the wire field is covered by HeadStatusTest. | PlaygroundProviderAnswerTest.kt > a Playground quota reset reaches the head and a later real acceptance clears it |
| a Playground permission refusal is retained rather than reported as no observation | **duplicate**: A Playground 403 is retained as status 403 and reaches the roster in the single-login test, which asserts the same refusal path. | PlaygroundProviderAnswerTest.kt > a single-login roster reports its real 403 and clears it after a newer acceptance |

### app/src/test/kotlin/splice/app/probe/PlaygroundTurnParityTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| every head is sent the same one system line, so no model answers under an instruction another did not get | **duplicate**: The system line is part of the production-built body that the parity test already compares byte for byte for every head. | PlaygroundTurnParityTest.kt > the probe posts the body the head's own provider builds, at its URL, under its headers |
| a Responses send carries its input as a list of items, never a plain string | **duplicate**: The parity test requires the posted body to equal the provider's built body; a string input from the probe would fail it. | PlaygroundTurnParityTest > the probe posts the body the head's own provider builds, at its URL, under its headers |

### app/src/test/kotlin/splice/app/probe/RuntimeNotAnsweringHealthTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the heads route marks the silent runtime's head and no other | **duplicate**: Its only-the-silent-head check is a stub of what the real-probe heads-route test asserts, including the marked list being exactly the silent head. | RuntimeNotAnsweringHealthTest.kt > a refused runtime and one that answers, probed for real, read back through the heads route |

### app/src/test/kotlin/splice/app/probe/TurnPathProbeLoopTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an error response is proof of life - never stalls | **duplicate**: Recovery test fails if an error response counted as failure, since the stalled flag would stay true after the answering tick. | TurnPathProbeLoopTest.kt > recovery flips back and logs the transition |

### app/src/test/kotlin/splice/app/probe/UpstreamPlaygroundProbeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a model the caller names is sent in place of the head's pinned one | **duplicate**: A daemon test sends an explicit model and asserts it reaches the upstream body. | LiveResumeDaemonTest > playground without an explicit model calls the current launch model and refuses when none is published |

### app/src/test/kotlin/splice/app/provider/ChatEffortWiringTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| client max effort survives the configured production chat provider | **duplicate**: Configured-provider max-to-max passthrough is asserted on both wire fields by the vocabulary mapping test, which covers the same path. | ChatEffortWiringTest.kt > the vocabulary maps every requested level and thinking off keeps the default, never the none level |
| mixed case configured levels and client levels resolve to the configured value not default | **duplicate**: Case-insensitive configured key resolution is already asserted by the quoted-name test using an XHigh key with the same mapping. | ChatEffortWiringTest.kt > quoted TOML effort names resolve none and nondefault explicit levels |

### app/src/test/kotlin/splice/app/provider/CodeModeBridgeRuntimeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| escaped frame validation excludes results from already advanced batches | **duplicate**: The sequential test also resends results from advanced batches and requires all three to complete. | CodeModeBridgeRuntimeTest > escaped sequential results are partitioned into bounded frames |

### app/src/test/kotlin/splice/app/provider/CodeModeCallPairingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an overload mid-stream that the head re-anchors leaves every call of a code-mode turn answered once | **duplicate**: Measured redundant: the same overload re-anchor shape is generated with random interrupts in the property test, which asserts the same pairing over HTTP and the socket. | CodeModeCallPairingTest > every request a code-mode head sends pairs each call with one result and each reasoning id once |
| a compaction in the middle of a code-mode tool loop sends every call with its result over HTTP | **duplicate**: Measured redundant: the compaction-mid-loop HTTP case is generated as a compaction round in the pairing property test, which checks the same call-result pairing. | CodeModeCallPairingTest > every request a code-mode head sends pairs each call with one result and each reasoning id once |
| a compaction in the middle of a code-mode tool loop sends every call with its result over the websocket | **duplicate**: Measured redundant: the websocket compaction-mid-loop case repeats the HTTP one through the same helper, and the generated pairing property test covers compaction over the socket too. | CodeModeCallPairingTest > every request a code-mode head sends pairs each call with one result and each reasoning id once |

### app/src/test/kotlin/splice/app/provider/CodeModeHistoryInPlaceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an overload mid-stream that the head re-anchors keeps GPT's earlier scripts in place over HTTP | **duplicate**: Measured redundant: an overload re-anchor keeping earlier scripts in place over HTTP is one of the interrupts the generated in-place conversation test replays and asserts on. | CodeModeHistoryInPlaceTest > generated conversations keep every script GPT wrote in place unless Claude Code changed its part |
| an overload mid-stream on the websocket keeps GPT's earlier scripts in place | **duplicate**: Measured redundant: the websocket overload re-anchor asserts the same keep-in-place check that the generated in-place conversation test asserts across random overloads. | CodeModeHistoryInPlaceTest > generated conversations keep every script GPT wrote in place unless Claude Code changed its part |
| an overload after GPT's reasoning, past scripts that asked the client at once, keeps them in place | **duplicate**: Measured redundant: the after-reasoning overload variant with yields off repeats the keep-in-place assertion that the generated in-place conversation test makes for overloads. | CodeModeHistoryInPlaceTest > generated conversations keep every script GPT wrote in place unless Claude Code changed its part |
| an overload before any output, which the head sends again whole, keeps GPT's scripts in place on the socket | **duplicate**: Measured redundant: the socket variant runs the same restartKeepsScripts helper as the HTTP sibling 2663, which stays, so the only difference is the transport it is sent over. | CodeModeHistoryInPlaceTest > an overload before any output, which the head sends again whole, keeps GPT's scripts in place over HTTP |
| a compaction whose stream drops keeps GPT's earlier scripts in place on the websocket | **duplicate**: Measured redundant and flaky: the websocket dropped-compaction case runs the same droppedCompactionKeepsScripts helper as the HTTP sibling, which stays and is the one not flagged redundant. | CodeModeHistoryInPlaceTest > a compaction whose stream drops keeps GPT's earlier scripts in place over HTTP |
| a script waiting on the client's tool result finishes on it, and GPT reads that it finished | **duplicate**: Measured redundant: a waiting script finishing on the client's result with no change is a basic path that the generated in-place conversation test replays with parked scripts and asserts on. | CodeModeHistoryInPlaceTest > generated conversations keep every script GPT wrote in place unless Claude Code changed its part |
| a tool result Claude Code changed before a new prompt falls back, and the other scripts keep their records | **duplicate**: Measured redundant: a changed result before a new prompt followed by an overload is one shape the generated in-place conversation test produces and asserts with the same fallback and keep-in-place checks. | CodeModeHistoryInPlaceTest > generated conversations keep every script GPT wrote in place unless Claude Code changed its part |
| a result Claude Code edits as a waiting script's result arrives falls back, and the script finishes | **duplicate**: Measured redundant: it calls the same changedWithWaitingScript helper as the kept clears sibling, differing only in the replacement text, so the same fallback path is exercised. | CodeModeHistoryInPlaceTest > a result Claude Code clears as a waiting script's result arrives falls back, and the script finishes |

### app/src/test/kotlin/splice/app/provider/CodeModeToolResultImageTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| two read images reach the provider whole in the script's output and again on the next turn | **duplicate**: Measured redundant: two read images in the script output and again on the next turn is one case of the seeded property test, which asserts the same whole-image check on both turns. | CodeModeToolResultImageTest > every image any tool-result shape carries reaches the provider byte for byte |

### app/src/test/kotlin/splice/app/provider/HeadBuildInputsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an inferred local window is not refused as a declaration | **duplicate**: Its metadata[2] route is one of the loop's runtimes, which already asserts refused is empty and the served 8192 window for it. | HeadBuildInputsTest.kt > local boot and live catalog reads use the served window for every runtime |

### app/src/test/kotlin/splice/app/provider/LiveWatchdogKnobsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| none of the live knobs is listed as restart only | **duplicate**: A knob listed as restart-only makes the patch report restartRequired, which the sibling test already asserts is empty for the same three knobs. | LiveWatchdogKnobsTest.kt > a patched first-byte, idle and re-anchor tier govern the next turn of the head that is already built |

### app/src/test/kotlin/splice/app/provider/LocalReasoningReplayTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a hosted vendor's request is unchanged | **duplicate**: Replaying by default on non-local providers also fails the local=false assertion. | LocalReasoningReplayTest > the provider's own local flag decides, not the shape of its base_url |

### app/src/test/kotlin/splice/app/provider/ModelRostersTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an endpoint that did not answer is asked again a beat later, then less often, until it answers | **duplicate**: Its 10s then 20s retry doubling is the first two entries of the sibling's asserted wait sequence, which also covers the answer and refresh cadence. | ModelRostersTest.kt > an endpoint that stays down is asked a handful of times, then once per refresh |

### app/src/test/kotlin/splice/app/provider/MuseGatewayRouteTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| after a gateway timeout the retry rides a new route and the client gets the answer | **duplicate**: The retry-on-new-route and answered assertions are repeated by the sibling timeout tests, which also check the re-send's route and key differ from the stalled one. | MuseGatewayRouteTest.kt > after a gateway timeout the conversation carries a new cache key from the re-send on, across a restart |
| every later turn of that conversation keeps the new route | **duplicate**: Its later-turns-keep-the-moved-route check is repeated by the sibling test, which asserts turn 4 rides the moved route and is answered. | MuseGatewayRouteTest.kt > a turn the client abandons while Meta is still generating moves its conversation to a new route |
| a conversation that meets no timeout keeps one route across its turns and a restart | **duplicate**: Unmoved route derivation is SHA-pinned elsewhere, and the key test proves a calm conversation keeps its key through another's timeout and a restart. | MuseGatewayRouteTest > after a gateway timeout the conversation carries a new cache key from the re-send on, across a restart |
| a conversation that left a timed-out route keeps its new route after a restart | **duplicate**: Its only extra claim, the moved route surviving a restart, is asserted by the sibling that checks the moved key after the same restart. | MuseGatewayRouteTest.kt > after a gateway timeout the conversation carries a new cache key from the re-send on, across a restart |

### app/src/test/kotlin/splice/app/provider/MuseStructuredOutputTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the schema of the Oct 27 refusal reaches Muse as written | **duplicate**: The Oct 27 schema has no additionalProperties, so the sibling's random run already asserts it reaches Muse unchanged and not strict outside the strict subset. | MuseStructuredOutputTest.kt > muse takes every requested schema as it was written and is never asked to check it as strict |

### app/src/test/kotlin/splice/app/provider/PassthroughQuirksOverlayTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| compact_effort is retired - any value fails at config construction | **duplicate**: It repeats the same QuirksConfig(compactEffort) throw-and-message check that the topology test already makes, with no added branch. | TopologyConfigOverridesTest.kt > compact_effort fails loudly at config load, naming the fix |

### app/src/test/kotlin/splice/app/provider/ProviderAssemblyCompatibilityTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| ChatGPT assembly reads each resolved provider auth file | **duplicate**: Reads each provider's auth file and checks the Bearer it yields, which the legacy primary and labeled-account test already asserts for the same ChatGPT credentials. | ProviderAssemblyCompatibilityTest > ChatGPT assembly discovers legacy primary and labeled accounts |
| Muse gateway session header follows the same stable conversation key as prompt caching | **duplicate**: Checks the gateway session header is stable per conversation, which MuseGatewayRouteTest exercises on the same x-meta-ai-gateway-session-id and MuseAgentRoutingTest asserts for sessionless agents. | MuseGatewayRouteTest > a warm turn whose request took past a minute to write and was answered at once keeps its route |
| code mode defaults on for ChatGPT responses only and explicit false still wins | **duplicate**: The registry walk asserts default, explicit on and explicit off for every known auth kind and dialect. | AuthKindDefaultsTest > code mode is a registry capability walked against every kind and dialect |

### app/src/test/kotlin/splice/app/provider/ProviderLoginsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a provider holding its login is ready, and one signed out says how to sign in | **duplicate**: Its signed-out message assertion repeats the string the refused-refresh test asserts, and its Ready check is already implied by the API-key Ready assertion. | ProviderLoginsTest > a login whose refresh was refused for good reads as signed out though a token is there |

### app/src/test/kotlin/splice/app/provider/ResponsesVerbositySettingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the API-key OpenAI Responses head sends the verbosity splice toml's defaults set | **duplicate**: The [defaults] verbosity reaches the head through the same TopologyKnobLayer path the effort test already proves for [defaults] effort and summary. | ResponsesEffortSettingTest > a Responses head sends the effort and summary splice toml's defaults set when Claude Code picked none |

### app/src/test/kotlin/splice/app/provider/SharedResponsesContractTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| source document citations are refused instead of silently promising unsupported annotations | **duplicate**: Asserts a document-citation request is refused, which ResponsesDocumentAdmissionTest states as its goal for the same Responses refusal. | ResponsesDocumentAdmissionTest.kt |
| a non-Codex head withdraws a tool by dropping it from its tool list | **duplicate**: Checks a dropped tool leaves the tool list and no tool-change item, which the every-head current-tools test covers across random removals for the same heads. | ToolChangeEveryHeadTest > every head gives its model the conversation's current tools and sends nothing its backend refuses |
| a non-Codex head lists a tool the conversation adds, with the schema the addition gave it | **duplicate**: Checks an added tool appears in the tool list with its schema, which the every-head current-tools test asserts on the same non-Codex heads for random additions. | ToolChangeEveryHeadTest > on a head that lists the conversation's current tools, a tool change moves only the tool list |

### app/src/test/kotlin/splice/app/provider/StructuredOutputEveryHeadTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| claudex answers the schema of the 14_01 refusal under strict, closed, and the client gets it as asked | **duplicate**: Its optional-field-left-out check is one random case of the schema-validity assertion the every-head structured output test runs on the client's answer. | StructuredOutputEveryHeadTest > every head answers a requested schema, strict only inside its vendor's subset, in the schema asked for |

### app/src/test/kotlin/splice/app/provider/ToolChangeEveryHeadTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| muse writes the Claude Docs tools and the loaded one where they arrived, and tells the disconnect | **duplicate**: Removal told in words, unchanged tool list and unchanged history are asserted at the builder; the random every-head test covers Muse refusals and known schemas. | ResponsesCallerChangeTest > an added tool taken away again is told gone, and the one that stayed is still called through the caller |
| kimi's tool list carries the Claude Docs tools until the server disconnects | **duplicate**: Its connected, loaded and disconnected Kimi tool-list checks are the same current-tools assertion the every-head test makes for Kimi over random docs-server states. | ToolChangeEveryHeadTest > every head gives its model the conversation's current tools and sends nothing its backend refuses |

### app/src/test/kotlin/splice/app/roster/ListedLiteShapeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a model the list marks not lite gets the full shape, even when its name matches the pattern | **duplicate**: The verbosity test lists the same pattern-matching model as not lite and asserts the full body. | ListedLiteShapeTest > a codex head's verbosity setting rides each of its turns, lite or not |

### app/src/test/kotlin/splice/app/roster/RosterWindowJoinTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a head allowlist admits a missing listed model only when discovery publishes it | **duplicate**: Allowlist filtering goes through the same catalogFor on live refresh; admission and exclusion of discovered ids, and roster removal, are asserted elsewhere. | DiscoveredCatalogTest > the pinned model is served whatever the endpoint lists |

### app/src/test/kotlin/splice/app/roster/SignInCodeModeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a head signed in after the daemon started runs code mode on the first turn after sign-in | **duplicate**: It asserts the same first-turn code-mode offer after sign-in as the no-beat test, which also covers the path with the credential beat missing. | SignInCodeModeTest.kt > a turn sent the moment a sign-in lands runs code mode, with no recheck beat in between |

### app/src/test/kotlin/splice/app/server/ServerOpenAiDaemonTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a completion goes to the provider's server as it was sent, under the provider's key and headers | **duplicate**: Verbatim body, path and provider bearer are asserted by the route test; the daemon's neighbouring header test asserts provider key and extra headers. | ServerOpenAiRouteTest > a completion that asks for no stream reaches the server as it was sent and is answered as the server did |

### app/src/test/kotlin/splice/app/server/UpstreamCompletionProbeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a completion that does not come back within timeout_seconds keeps a server out | **duplicate**: Held and StalledBody both end in the same read-timeout path with the same 'no answer within 1 s' log and pool-out; the stalled-body test asserts that same outcome for a ready server. | UpstreamCompletionProbeTest.kt > a stalled completion body takes a previously ready server out and does not stop its next probe |
