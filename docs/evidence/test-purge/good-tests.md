# Good tests (262)

Each one failed on a real mistake between Nov 28 and Dec 28, 2026, in CI or in a local agent run, and the code was then fixed. None was deleted. Each has a `GOOD TEST` comment in the source.

### .campaign/checks/catalog/claude.test.ts

- a turn's counts are the same share of the window the session holds that they are of the model's own: Turn counts were not the same share of the session window as of the model; product gateway code was fixed and the check then passed.

### .campaign/checks/catalog/heads.test.ts

- a session a head's command starts is still that head's: Session started by a head was not kept as that head's; launchedOn and door routing code were corrected.
- claude on its own head, on the person's own Claude login, carries no list of splice's: Head launch leaked a model list into the person's own Claude setup; launch and head config code was fixed, check passes.

### .campaign/checks/catalog/retire.test.ts

- a head a live session runs on is refused, the session named, and nothing changes: Retirement of a head with a live session was not refused; HeadRetirementAssembly and door code were fixed, check passes.

### app/src/test/kotlin/splice/app/ExampleConfigTest.kt

- every knob the example uses or names is a real Knob key: Example config named a seam not a real Knob key; agent fixed the example config and re-verified.

### app/src/test/kotlin/splice/app/ShimHeadersTest.kt

- an outer session's planted headers give way, in any case and indent, and a wrapper's identity stays: Wrapper identity header missing from output; concrete header-propagation defect, edited shim code caught it.

### app/src/test/kotlin/splice/app/TeamWiringTest.kt

- a session's address comes from the client home even when state is on another volume: Session address resolves to null when state is on another volume; a real address-resolution defect.

### app/src/test/kotlin/splice/app/auth/LoginSessionsTest.kt

- an invalid OAuth label fails as configuration before prompting: Module split left Console sign-in on a placeholder that failed; both sign-in paths were given one implementation.

### app/src/test/kotlin/splice/app/auth/claude/ClaudeCarryingPoolUsageTest.kt

- Sessions names this session's actual added-account send and never another session's choice: Native added-account send not wired into the pool; product sign-in and wiring changed, assertions unchanged.
- Sessions keeps the same proved login label before and after a daemon restart: Native login labels not wired into the pool topology and sign-in path; product wiring fixed, assertions unchanged.
- an added pool account clears the old carrying place without replacing its own Usage quota: Carrying-place clear on added pool account; ClaudeCliSignIn and LocalClaudeSignIn product code fixed.

### app/src/test/kotlin/splice/app/auth/claude/ClaudeConsoleSignInAddsTest.kt

- on a provider with no head, Sign in on claude adds an account, and Sign out with no target removes it: Claude provider routed to anthropic instead of claude; ClaudeLoginRoutes key resolution fixed in product code.

### app/src/test/kotlin/splice/app/auth/claude/ClaudeLastLoginNoticeTest.kt

- a command on its last login near a limit says so once through the operator's own command: Last-login limit notice never reached the operator command; product wiring fixed, assertion unchanged.

### app/src/test/kotlin/splice/app/auth/claude/ClaudeNativePoolIdentityTest.kt

- a credential change while wiring cannot relabel the captured login's full reading: Captured native login was not found during wiring; product sign-in and wiring fixed, assertion unchanged.

### app/src/test/kotlin/splice/app/auth/claude/ClaudeNativePoolWiringTest.kt

- the native place becomes an active pool and is the one sent: Native place never published as an active pool; product wiring fixed, assertion unchanged.
- a weekly limit preserves the credential and the true reset: Weekly-limit refusal not preserved on the native pool; product pool wiring fixed, assertion unchanged.
- status counts the login out of a model its provider just refused there while its reading has room: Provider-refused login still counted as available; product status wiring fixed, assertion unchanged.
- native expiry is read on the next selection without waiting for the cached evidence TTL: Native expiry not read on next selection; product wiring fixed, assertion unchanged.
- removing the native credential restores forwarding and readding one restores selection: Native credential removal and re-add did not restore forwarding and selection; product fixed, assertion unchanged.
- a captured native refusal cannot hold a replacement credential at the same physical place: Captured native refusal could not hold a replacement credential; product wiring fixed, assertion unchanged.
- native pollers use live access tokens and never change credentials: Native pollers did not use live tokens and changed credentials; product wiring fixed, assertion unchanged.
- usage reads the login that carried the request: Usage read the wrong login that carried the request; product sign-in code fixed in same change set.
- an expired native place is read as expired and its credential is never refreshed or written: Expired native place not read as expired; product wiring fixed, assertion unchanged.

### app/src/test/kotlin/splice/app/cli/CliExitCodeTest.kt

- a decode failure renders one safe line - no secret, no stack trace: Refactor attached control routes to an unstarted Ktor application, breaking CLI; product wiring moved and fixed.
- a missing config file renders its path and exits nonzero: Agent's change hit a Ktor unattached-routing crash in UsageReadRoutes; router was fixed afterwards.
- runCli routes a real verb's config failure through the boundary: Usage read routes registered on an unattached routing entry, crashing CLI boundary; route mount adjusted.

### app/src/test/kotlin/splice/app/control/ControlIngressTest.kt

- control routes refuse shared pressure before rendering and recover after release: Control routes stopped refusing shared pressure; ControlServer and ControlGuard changed, test unchanged.

### app/src/test/kotlin/splice/app/control/ControlServerAccessTest.kt

- across every route the router serves, the turn key opens only the session rows: Agent's change exposed turn-key route mismatch on a hook route; mount preflight was then fixed.

### app/src/test/kotlin/splice/app/control/ControlServerTest.kt

- config head param folds that head's override layer into effective - JW-06: ?head/provider config ignored the override layer (8 vs 100); per-provider config fix landed.

### app/src/test/kotlin/splice/app/control/DoorSessionRelaunchRouteTest.kt

- splice sessions relaunch names a door session by its door and resumes it by its command: Agent fixed a real Splice regression: relaunch reported a busy session differently.

### app/src/test/kotlin/splice/app/control/NativeUsageTruthTest.kt

- every registered subscription kind and the late-bound local family classify rows without plan metadata: Api-key rows dropped (0 vs 3) when declared-head lookup was not read late; adapter changed to call-time lookup.

### app/src/test/kotlin/splice/app/control/api/fleet/CompactionRestartTest.kt

- a console restart with a compaction in flight drains only once the compaction is gone: Control mount needed an application object before binding; agent fixed the wiring defect.
- now drains at once with a compaction in flight: Unclassified 500 from the restart path; agent's change broke it, then fixed the wiring.
- a compaction past the daemon's default turn cap is not waited for: Same compaction-restart 500 failure from the agent's change; fixed by repairing the mount.

### app/src/test/kotlin/splice/app/control/api/fleet/DrainingRestartTest.kt

- a supervised daemon takes the drain and answers 202 draining: Route registration threw unattached-routing-entry error from the agent's own control wiring; product code fixed.
- a daemon with no successor wired refuses and takes no drain: Unwired supervision probe returned 500 instead of 503; router error mapping was defective and adjusted.
- an unwired supervision probe is refused by NAME, differently from no successor: Unwired probe answered 500, not the named 503 refusal; router mapping defect was adjusted.

### app/src/test/kotlin/splice/app/control/peer/PeerRegistrationRoutesTest.kt

- no thread attaches where no app-server listens, even one its Codex process hosts: Agent's change violated an architecture law and a misplaced edit broke DoorRecipe; both repaired.

### app/src/test/kotlin/splice/app/control/wake/SessionWakeRepeatTest.kt

- an ending that comes back after every wake is woken at most once: Restart-cut session woken 171 times instead of once; real bug in the agent's change.

### app/src/test/kotlin/splice/app/desktop/DesktopDoorAntigravityTest.kt

- oversize Gemini messages and replays reach the same process in full before the client sees a reply: Oversize Gemini messages reached agy in full; AntigravityDoorAdapter and engine product code fixed.
- a chat turn of a signed-out agy says the command that signs it in: Signed-out agy auth failure surfaced as generic server error; Antigravity product code changed to fix it.

### app/src/test/kotlin/splice/app/desktop/DesktopGeminiTransportTest.kt

- a reply that stays broken ends with agy's words, and a blocked one is not asked for again: Broken agy reply ended without server-error words; ProviderWords and sentence fixes made Desktop report them.

### app/src/test/kotlin/splice/app/desktop/DesktopMcpModeDaemonTest.kt

- feed PUT and MCP agree on deep values and on Unicode in keys and values: Deep feed values hit the JSON nesting limit; the test exposed a parser crash on nested payloads.

### app/src/test/kotlin/splice/app/desktop/GatewayNoHeadsDaemonTest.kt

- a headless provider's trace opt-out leaves only the other provider's turns on disk: Shared-key trace reads missed provider companion stores; TraceMount/TraceFiles product fix followed.
- a same-key listener cannot turn capture back on for the gateway: Main reproduced the ownership and headless trace failures; the patch fixed them, a real trace-capture defect.

### app/src/test/kotlin/splice/app/desktop/GatewayTraceOwnershipTest.kt

- a gateway and same-key listener keep their own days and body caps and can still read each turn: Same-key listener trace reads failed on the missing companion-store lookup; product fix followed.
- repeating a provider purge never switches to the detached listener: Provider purge trace lookup defect; the TraceMount companion-store product change resolved it.
- activity finds a direct turn by the shared key: Direct turn by shared key not found; product TraceFiles.keysFor fix made the CI run green.
- activity reports a deleted gateway turn without losing the listener: Deleted gateway turn read failed on the same shared-key trace lookup defect; product fix followed.
- wire taps stay with their route even when trace stores are shared: Sibling route policy leaked into the gateway opt-out; CaptureRoutes product code was fixed, turning the test green.

### app/src/test/kotlin/splice/app/desktop/ProviderActsDaemonTest.kt

- a provider's key is reached ahead of a head's command of the same name: Provider key resolved ahead of a head command of the same name; routing fixed in the same session.
- a Claude provider with no head answers to claude, and Sign out with no target removes its account: Claude provider with no head answered unknown provider; per-provider config fix 1b6192e5da followed.

### app/src/test/kotlin/splice/app/desktop/ProviderLoginEditsDaemonTest.kt

- a sign-in, remove and rename leave a streaming turn to finish and change the running provider at once: Provider sign-in, remove and rename edits broke the running-provider change; account row and roster code were fixed.

### app/src/test/kotlin/splice/app/desktop/UpgradeFrom064MultiHeadDaemonTest.kt

- every head serves its own port, both doors route every provider, and each command starts on its own pin: Multi-head upgrade test exposed sibling-head regressions (--fix leakage, launch model), fixed in the same PR.

### app/src/test/kotlin/splice/app/desktop/catalog/GatewayModelPolicyTest.kt

- latest mode lists the version the provider dates newest, not the one with the larger number: Latest-mode model selection used the numerically larger version, not the newest-dated one; product catalog logic fixed.

### app/src/test/kotlin/splice/app/failure/ClaudeCodeOnlyThroughHeadsTest.kt

- a bare answer that carries a spent plan window is that limit, not a refused client: Spent plan-window 429 was misread as a refused client; ClaudeReplies classification fixed.

### app/src/test/kotlin/splice/app/failure/HeldResetRestartTest.kt

- a restarted follower wakes at the shared probe after the failed one: Follower woke at the wrong time after a failed reset; SessionWakePolicy wake condition was changed in product code.

### app/src/test/kotlin/splice/app/failure/TerminalLimitsThroughHeadsTest.kt

- monthly wording with a finite Retry-After refuses a held pooled credential without waiting: Mac run caught a pooled-login regression: signed-in cooldown login reported as signed out; fixed.

### app/src/test/kotlin/splice/app/modes/ExternalModesTest.kt

- a pinned jar can serve alongside the shipped catalog with custom Desktop windows: Pinned jar alongside the shipped catalog broke under the new control-route wiring; product code fixed, test passed on rerun.
- a mod bundling JsonObject can answer a real tool call with daemon JSON: Mod JsonObject tool-call check broke on the same unattached-route regression; product wiring fixed.
- an invalid URL port a missing jar and a wrong pin are all reported: Invalid port, missing jar and wrong pin were not all reported; the product fix passed on the later full run.
- archives cannot write into the core or modes API namespace even in versioned entries: Mod namespace refusal broke as UnsupportedOperationException from unattached route wiring; product route setup fixed.
- matching a pin is not enough for a truncated jar or a missing file: Pinned-jar and route-claim checks were missing; product code fixed in the ControlRouteClaims/preflight change, and the test then passed.
- a world writable mods directory refuses a matching file: Mods-directory and namespace refusal broke on the new control-route wiring; product code fixed, and the test passed on rerun.
- a symlink cannot point the mod directory or jar outside its directory: Symlink mod containment check broke on the same unattached-route regression; product wiring fixed.
- malformed and missing pins duplicate names and ambiguous sources are listed together: Duplicate pin names and ambiguous sources were not reported together; product code fixed the restart and check-config path, test passed.
- a cold URL is checked without writes then boot caches only the pinned archive: Cold URL mod check broke on the same unattached-route regression; product route wiring fixed.

### app/src/test/kotlin/splice/app/mods/ModFolderWatchTest.kt

- a new global folder serves without an install and disappears when moved away: Same Mac run as 2461; the agent traced the failing folder tests to the same real path-alias defect.
- only direct real folders enter the catalog and a disabled install reserves its name: Mac run exposed a real path-alias defect: a pinned JAR rediscovered under another spelling.
- a writable package directory or hook stays out until its permissions are repaired: Mac run exposed a real path-alias defect: a pinned JAR was rediscovered under a different path spelling.

### app/src/test/kotlin/splice/app/mods/ModGuardianLossTest.kt

- a guardian killed above a blocked host names the group and enable does not signal it: Agent's own wait change altered guardian state timing; the assertion caught it, and the agent confirmed it was not flakiness.

### app/src/test/kotlin/splice/app/mods/ModSessionHandoverTest.kt

- mods keep running while a hand-over waits for an MCP server that is slow to stop: Old code stopped the mod early during hand-over; the test caught it and the new code keeps it running.

### app/src/test/kotlin/splice/app/mods/ProjectToolCallTest.kt

- a call made in an answer splice finishes after a restart runs once, on the next daemon: Restart made the new daemon refuse a tool call with HTTP 401, red on main and PR; a real defect.

### app/src/test/kotlin/splice/app/peer/PeerMcpSessionE2ETest.kt

- each session's splice-peers server speaks as the peer its own process owns, with no JVM of its own: Peer server started a JVM, contrary to the no-JVM contract; the failure shows a real defect.

### app/src/test/kotlin/splice/app/probe/TurnPathProbeLoopTest.kt

- a probe loop that dies abnormally marks the head stalled: Probe-loop death was not logged loudly, violating the stated contract; a real product defect on the PR.

### app/src/test/kotlin/splice/app/provider/CodeModeHistoryInPlaceTest.kt

- a result Claude Code clears as a waiting script's result arrives falls back, and the script finishes: Real race: ActiveCallFence.cancelAndAwait iterated a live ConcurrentHashMap; fixed with a snapshot.

### app/src/test/kotlin/splice/app/provider/CodeModeToolLoadTest.kt

- a widget found in a script gets its own Desktop call with the drawing intact: Widget argument schema was lost on the path from a ToolSearch-found tool back to GPT; the agent fixed the filter.

### app/src/test/kotlin/splice/app/server/ServerPoolModelsDaemonTest.kt

- head free model list and lookup use ordered live rows including an authoritative empty roster: Model-list route returned 503 for an authoritative empty roster; ProviderModelListing.kt was fixed to return 404.

### app/src/test/kotlin/splice/app/server/ServerReadinessDaemonTest.kt

- readiness waits for usable model evidence when the same member name gets a new address: Agent confirmed a ready member with null models returned 200, and the new readiness test catches it.

### features/desktop/src/test/kotlin/splice/desktop/DoorPickerRowsTest.kt

- the Claude model picked after a provider switch runs as named with the selected effort: Claude model after provider switch ran wrong or lost effort; DesktopLineup and DoorRouting routing were fixed.

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/DoctorCommandTest.kt

- a foreign non-symlink wrapper file gets a move-aside fix: Doctor move-aside fix on foreign wrapper was wrong; fixes and regressions committed as 33e57cb514.
- a provider the gateway could not start is a warning, never everything-checks-out: Doctor reported everything checks out for a provider the gateway could not start; doctor now reads gateway state.

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/DoctorOrphanWrapperTest.kt

- a retired command is neither failed as unlinked nor shown: A retired command was failed as unlinked; the orphan-wrapper claimed set in DoctorInstallProbes was corrected.

### features/diagnostics/src/test/kotlin/splice/diagnostics/doctor/DoctorReportTest.kt

- the --json text carries no em dash, and a check's fix is a key of its own: Doctor detail containing the fix: prefix broke the --json fix-key contract; agent fixed the product output.

### features/harness/src/test/kotlin/splice/harness/AgentCallTest.kt

- a call answered alone goes back to a client that left the thinking out, unless two messages could be it: Agent reports these tests fail on old code and pass on new, exposing a misrouted-result defect.
- a result already under way arrives on a request that is offered no tool: Agent reports this test fails on old code and passes on new, exposing a result-routing defect.

### features/launch/src/test/kotlin/splice/launch/recipe/LaunchServiceWrapTest.kt

- a launch through the wrapped claude reads the operator's own state and writes none: Wrapped claude launch resolved to bare claude, not the wrapper path; fixed in 33e57cb514.

### features/lifecycle/src/test/kotlin/splice/lifecycle/upgrade/UpgradeAftercareTest.kt

- a release that passed runs its own aftercare, on the new jar: Upgrade check opened non-jar release fixtures as JARs; the upgrade code was fixed and reran green.
- the daemon's auto upgrade asks its aftercare for maintenance only: Same upgrade-path defect as the session's aftercare fix in UpgradeDaemon; product code changed and reran.

### features/lifecycle/src/test/kotlin/splice/lifecycle/upgrade/UpgradeCommandTest.kt

- a verified release lands in its own directory, the live jar repoints, a pristine wrapper is refreshed: Upgrade refused to inspect release jar ('cannot inspect runtime requirements'); UpgradeDaemon.kt fixed.
- with no override every download of an upgrade comes from splice torad ai: Same upgrade package fix as the session; default download source was corrected in product code.
- a remote upgrade verifies sha256sums alone and never calls gh whether absent signed out or signed in: Remote upgrade aborted on the jar inspection defect; product fix in UpgradeDaemon.kt, test assertions untouched.
- a flat install's shim is recorded, refreshed, and restored by rollback - review 2026-09-14: Same suite run: jar inspection refused the upgrade; UpgradeDaemon.kt fixed, assertions unchanged.
- an inactive unit takes the verb path, and a daemon still serving the old version is reported: Inactive unit and old-version daemon handling fixed in product upgrade code; the suite reran green.
- at a terminal, a candidate that refuses the config runs its fix session and upgrades once it accepts: Same upgrade preflight defect blocked the fix-session path; UpgradeDaemon.kt legacy-jar handling fixed.
- a rollback to a release that refuses the config changes nothing and restarts nothing: Rollback path to a config-refusing release was fixed in product upgrade code with the suite rerun.
- a pre-0-4-0 candidate skips the JSON doctor preflight, and --to accepts a bare version: Upgrade preflight could not read legacy jars for require-seatd; UpgradeDaemon.kt fixed, assertions unchanged.
- default upgrade activates at once with turns in flight: Same upgrade preflight defect: unreadable jar blocked activation; UpgradeDaemon.kt fixed, assertions unchanged.
- --now activates at once with turns in flight and never reads the count: --now activation with turns in flight was fixed in product upgrade code; test reran after the change.

### features/lifecycle/src/test/kotlin/splice/lifecycle/upgrade/UpgradePreflightTest.kt

- a failed wrapper refresh activates nothing and restores every pointer: Preflight refused release jar before activation; UpgradeDaemon.kt fix, assertions unchanged.

### features/lifecycle/src/test/kotlin/splice/lifecycle/upgrade/UpgradeRollbackBuildTest.kt

- a failed upgrade out of a saved slot restarts its jar by reported version: Saved-slot upgrade failed on jar inspection defect; UpgradeDaemon.kt legacy-jar fix applied.

### features/lifecycle/src/test/kotlin/splice/lifecycle/upgrade/UpgradeSlotsTest.kt

- an upgrade that activates replaces the folder previous named and keeps no copy of it: Activation blocked by jar inspection refusal; product fix in UpgradeDaemon.kt, assertions unchanged.

### features/lifecycle/src/test/kotlin/splice/lifecycle/upgrade/UpgradeSocketRollbackTest.kt

- a refused candidate restores the original listeners before Java takes their ports: Refused-candidate restore blocked by jar inspection defect; UpgradeDaemon.kt fixed.
- a failed explicit rollback restores only previously active owned TCP sockets: Explicit rollback blocked by jar inspection defect; UpgradeDaemon.kt legacy handling fixed.
- an override appearing during a failure is not started or reported as restored on green health: Failure-path upgrade stopped by jar inspection refusal; UpgradeDaemon.kt fixed, assertions unchanged.
- a service switched to a similarly named launcher during failure is left alone: Launcher-switch case blocked by same jar inspection defect; UpgradeDaemon.kt fix applied.
- the managed service restores a lost head alongside the listeners that survived: Lost-head restore blocked by jar inspection refusal; product fix in UpgradeDaemon.kt.
- a working upgrade leaves the sockets available to the new daemon: Working upgrade refused by jar inspection defect; product fix in UpgradeDaemon.kt.
- a failed non-socket systemd service clears start-limit and recovers under systemd: Systemd recovery path blocked by jar inspection refusal; UpgradeDaemon.kt fixed, assertions unchanged.
- a failed service with surviving sockets clears start-limit and re-inherits them: Rollback path refused on jar inspection; UpgradeDaemon.kt fixed, test expectations unchanged.

### features/lifecycle/src/test/kotlin/splice/lifecycle/upgrade/UpgradeSteadyStateTest.kt

- the previous release survives the prune and debris does, until the next upgrade replaces it: Prune path blocked by jar inspection refusal; UpgradeDaemon.kt fix, assertions unchanged.

### features/onboarding/src/test/kotlin/splice/onboarding/AddCommandTest.kt

- an add on an empty file writes only its provider and checks it through the gateway: Catalog load rejected local and api-key rows with empty head_key after the package move; product fix made the class green.
- an add after the starter appends to it: Catalog load rejected empty head_key rows after the package move; product fix accepted them, and the class passed.
- the live check turn is not sent unless asked for: Moving the add console to onboarding made the catalog reject empty head_key rows; fixed to accept them, tests then passed.
- an unreachable endpoint or an unlisted model writes nothing: Catalog load rejected empty head_key rows after the package move; product fix accepted them, and the class passed.
- a taken key, a missing base url and an unknown profile are refused before anything is asked: Catalog load rejected empty head_key rows after the package move; product fix accepted them, and the class passed.
- a mistyped flag, a flag without its value or a second word is refused, not swallowed: Catalog load rejected empty head_key rows after the package move; product fix accepted them, and the class passed.
- a model id may carry colons and the window is the last segment, a non-positive window is refused: Catalog load rejected empty head_key rows after the package move; product fix accepted them, and the class passed.
- a config without a trailing newline, or empty, is still added to: Catalog load rejected empty head_key rows after the package move; product fix accepted them, and the class passed.
- a server with no model list lets the add go on with the models the person typed: Catalog load rejected empty head_key rows after the package move; product fix accepted them, and the class passed.
- a chatgpt file with token fields under a decoy object and an empty tokens object requires a sign-in: Catalog load rejected empty head_key rows after the package move; product fix accepted them, and the class passed.
- the claude profile lands with no credential of its own: Catalog load rejected empty head_key rows after the package move; product fix accepted them, and the class passed.

### features/onboarding/src/test/kotlin/splice/onboarding/AddLocalDiscoveryTest.kt

- a local add with no address uses the one runtime that answers: Onboarding split made AddProfileCatalog reject the empty head_key of the local row; catalog fixed, module passes.
- a local add with several runtimes answering names them and asks for the address: Onboarding split made AddProfileCatalog reject the empty head_key of the local row; catalog fixed, module passes.
- a local add with nothing answering still asks for the address: Onboarding split made AddProfileCatalog reject the empty head_key of the local row; catalog fixed, module passes.
- local profile adds without a key, plants placeholder, and checks name before prompting models: Local profile without a key was rejected by the empty head_key catalog load; product fix made it pass.

### features/onboarding/src/test/kotlin/splice/onboarding/AddModelWindowChecksTest.kt

- every declared row is capped by the provider list, not just the pinned model: Same shared onboarding catalog regression from the split; fixed in product code, module rerun green.

### features/onboarding/src/test/kotlin/splice/onboarding/AddModelsNullIdTest.kt

- a models row whose id is JSON null is absent, not a model called null: Same shared onboarding catalog regression from the split; fixed in product code, module rerun green.

### features/onboarding/src/test/kotlin/splice/onboarding/AddModelsTest.kt

- console profile views ask for manual models only on local and custom endpoints: Same shared onboarding catalog regression from the split; fixed in product code, module rerun green.

### features/onboarding/src/test/kotlin/splice/onboarding/AddRequestReaderTest.kt

- a row with a window keeps a tagged id whole: Same shared onboarding catalog regression from the split; fixed in product code, module rerun green.

### features/onboarding/src/test/kotlin/splice/onboarding/ApiRateCardsTest.kt

- discovered codex models price from published rates without hardcoded profile rows: Same shared onboarding catalog regression from the split; fixed in product code, module rerun green.
- every model the claude profile lists is priced: Same shared onboarding catalog regression from the split; fixed in product code, module rerun green.
- the turns Claude Code sends on the claude profile are priced: Same shared onboarding catalog regression from the split; fixed in product code, module rerun green.

### features/onboarding/src/test/kotlin/splice/onboarding/DeepSeekProfileTest.kt

- the emitted topology actually loads: Same shared onboarding catalog regression from the split; fixed in product code, module rerun green.
- the deepseek and muse profiles write the auth kind and dialect the spec names: Same shared onboarding catalog regression from the split; fixed in product code, module rerun green.
- a second deepseek provider under another name loads with its own quirks: Same shared onboarding catalog regression from the split; fixed in product code, module rerun green.
- the allowlist drops every block DeepSeek reject, redacted_thinking above all: Same shared onboarding catalog regression from the split; fixed in product code, module rerun green.

### features/onboarding/src/test/kotlin/splice/onboarding/OpenRouterProfileTest.kt

- the emitted topology actually loads: Same shared onboarding catalog regression from the split; fixed in product code, module rerun green.
- adding OpenRouter writes no hardcoded models and discovers models live from its API: Same shared onboarding catalog regression from the split; fixed in product code, module rerun green.
- openrouter profile excludes batch and free noise without hardcoding models: Same shared onboarding catalog regression from the split; fixed in product code, module rerun green.

### features/server/src/test/kotlin/splice/server/ServerAliasClientTest.kt

- a notice in Portuguese is the answer to an older laptop's Messages turn at the alias and at its own path: Older laptop got the head's answer instead of the Portuguese upgrade notice; routing defect caught after edit.

### features/server/src/test/kotlin/splice/server/ServerOpenAiAdmissionTest.kt

- the total cap refuses a new body while an admitted native stream finishes whole: Real defect: server 429 after a refusal; CI fix changed AnswersInFlight, OccupiedPlaces, PersonLimits, TurnAdmission; test untouched.

### features/server/src/test/kotlin/splice/server/ServerOpenAiRouteTest.kt

- an event the stream's reader leaves out never reaches the client, and DONE is not said twice: Refactor's shadowed PERSON import and moved PendingSse live param broke server stream tests; product and test code fixed.

### features/server/src/test/kotlin/splice/server/ServerOpenAiStreamIdleTest.kt

- a first chunk that only names the role is no word, so the prefill behind it is never timed: Same refactor regression in server tests: shadowed PERSON import and PendingSse param change; fixed in session.

### features/server/src/test/kotlin/splice/server/ServerOwnerIdTest.kt

- a plain imported owner uses their own budget and keeps usage through offboarding and restart: Same server-test regression from refactor's shadowed PERSON import; fixed in the same gate-fix pass.
- only configured admins can map an imported owner to a configured person: Same server-test regression from refactor's shadowed PERSON import; fixed in the same gate-fix pass.
- plain admins require an explicit configured owner and the same address policy as email admins: Same server-test regression from refactor's shadowed PERSON import; fixed in the same gate-fix pass.
- import refuses unsafe plain owner IDs without admitting the key: Same server-test regression from refactor's shadowed PERSON import; fixed in the same gate-fix pass.

### features/server/src/test/kotlin/splice/server/ServerP3AuthDistAuditTest.kt

- forward_auth admits admins and allowlisted users via key or cookie and refuses others: Forward-auth 403 traced to refactor's bogus PERSON import, which the agent removed; product wiring checked.
- a plaintext mirror cannot provide the executable installer: Same server-test regression from refactor's shadowed PERSON import; fixed in the same gate-fix pass.
- client distribution advertises download_url in profile and serves one-command install script: Same server-test regression from refactor's shadowed PERSON import; fixed in the same gate-fix pass.

### features/server/src/test/kotlin/splice/server/mod/ServerModRouteTest.kt

- credentials in allowed headers and decoded query parameters stay at the server: Credentials leaked from server routes in headers and query params; agent confirmed the leak and fixed the route registration.

### features/setup/src/test/kotlin/splice/setup/beside/LegacyBesideRepairTest.kt

- repeated desktop enable after user switches from A to B restores B on off: Desktop resources left in :app were unreachable from features-desktop; DesktopShell.script got null. Moved resources.
- primary legacy retirement preserves hybridPointer on off without restoring deleted legacy id: Desktop resources left in :app were unreachable from features-desktop; DesktopShell.script got null. Moved resources.
- repeated desktop enable after user clears applied config restores no applied config on off: Desktop resources left in :app were unreachable from features-desktop; DesktopShell.script got null. Moved resources.
- recovery record write failure on enable leaves live Desktop _meta json untouched: Desktop resources left in :app were unreachable from features-desktop; DesktopShell.script got null. Moved resources.
- refreshed migrating legacy splice-side-by-side appId preserves recorded prior selection: Desktop resources left in :app were unreachable from features-desktop; DesktopShell.script got null. Moved resources.

### features/setup/src/test/kotlin/splice/setup/beside/SideBySideLaunchersTest.kt

- prepareProfile applies a configuration Desktop reads, also over the one 0_7_0 left that it never read: Desktop policy resource left in :app after the module split; moved and build path fixed, tests then pass.

### features/setup/src/test/kotlin/splice/setup/capability/DesktopFactsReadTest.kt

- splice's laid desktop-launch is the one program that is right, and nothing says what starts the Code tab: Desktop launch resource left in :app after the split; moved to features/desktop, test then passes.

### features/setup/src/test/kotlin/splice/setup/desktop/DesktopLaunchTest.kt

- a session on an Antigravity model runs on splice desktop acp in place of Claude Code, with no key: Actual argv carried an sk- API key where the no-key contract expects UNSET; points to a real leak.

### features/setup/src/test/kotlin/splice/setup/desktop/DesktopOnManagedInstallTest.kt

- SideBySideDesktop installs Code-tab wrapper automatically without a separate menu: Desktop resources left in :app after the module split; moved and build path updated.

### features/setup/src/test/kotlin/splice/setup/desktop/DesktopSetupTest.kt

- on in a Desktop that never had a library makes one, and off leaves no trace of it: Desktop resources left in :app after the module split; moved and build path updated.
- putIn clears hybridPointer while splice is on and takeOut restores meta byte-for-byte: Desktop resources left in :app after the module split; moved and build path updated.
- malformed persisted app_id never deletes files outside or inside library and allocates a fresh UUID: Desktop resources left in :app after the module split; moved and build path updated.
- unwritable sibling repair during putIn never orphans primary restore record from desktop off: Desktop resources left in :app after the module split; moved and build path updated.
- publishing catalog models keeps discovery and only updates the applied gateway configuration: Desktop resources left in :app after the module split; moved and build path updated.
- a configuration the person made on the door is filled where it says nothing and kept where it speaks: Desktop resources left in :app after the module split; moved and build path updated.
- the default policy ships no address, credential, model list, managed server or sign-in organization: Desktop policy file left in :app after the split; moved and build path updated.
- the default policy asks Desktop to offer the Claude Code sessions on this computer: Desktop policy file left in :app after the split; moved and build path updated.
- splice uninstall takes splice's configuration out of Desktop with no daemon: Desktop resources left in :app after the module split; moved and build path updated.

### features/setup/src/test/kotlin/splice/setup/status/StatusCommandTest.kt

- a head splice toml still declares is not shown: Status showed a head's splice toml as its own; CI red on the fix PR, fixed there.

### features/setup/src/test/kotlin/splice/setup/wizard/SeatdTouchpointsTest.kt

- fresh setup only installs or records consent after the plan is confirmed: Setup recorded install consent before the plan was confirmed; wizard fixed to match.
- only a consented existing installation is refreshed by the new release and auto is quiet: Upgrade refused legacy runtimes lacking the seatd verb; UpgradeDaemon fixed to accept them.

### features/setup/src/test/kotlin/splice/setup/wizard/SetupUpdateFooterTest.kt

- an unattended update that lays a missing antigravity shim ends on green Up to date: Installer reported success after a failed seatd download; product paths closed, test now enforces it.
- a failed desktop activation leaves an open item instead of green Up to date: Failed Desktop activation showed green 'Up to date'; the agent fixed SetupUpdate to report failed installs as open.
- declining desktop on confirmation leaves nothing open and ends on green Up to date: Same SetupUpdate defect: a declined or failed desktop activation ended green; product code was fixed.
- activating desktop exposes a managed-settings gap and reports it as open: Same SetupUpdate defect: failed seatd-pipe install reported as green; product fix shipped and test re-run.

### features/turns/src/test/kotlin/splice/head/HeadEconomicsSeamTest.kt

- a real turn lands in the economics rollup carrying the perf row's own token counts: Main CI showed metered tokens missing from the economics rollup (zero tokens, unreported usage), a real accounting defect.

### features/turns/src/test/kotlin/splice/head/HeadServerLoadTest.kt

- client disconnects mid-stream free every gate slot and abort upstream: Cancelled turn left its upstream connection open 30 seconds later; a real defect, even though the agent's fix was not pushed.

### features/turns/src/test/kotlin/splice/head/HeadServerStopDrainTest.kt

- a stop waits for a response still being written after its turn released the gate: Main CI showed a truncated chunked response at shutdown, a real stop-drain defect, though later confirmation is unclear.

### features/turns/src/test/kotlin/splice/head/trace/JsonLineShapeFuzzTest.kt

- a line the shape counts is a line kotlinx parses whole, with the same stamp: kotlinx.serialization 1.13 bump broke JSON-line parsing; the dependency was rolled back to 1.11.0.

### features/usage/src/test/kotlin/splice/usage/observability/PerfConfigurationAssemblyTest.kt

- per head gate and timing changes persist while next boot export settings do not relabel running owners: Per-head perf gate/timing revision not persisted correctly; PerfConfigRevision product code was fixed.

### features/usage/src/test/kotlin/splice/usage/observability/PerfExportHistoryTest.kt

- with Prometheus on, a busy daemon keeps every minute in history and its scrape counts every request: Test failed on main and passed on the branch, confirming a shared work-budget defect in the exporter.

### features/usage/src/test/kotlin/splice/usage/sources/observability/PerfEvidenceCoverageTest.kt

- an old segment neither slows a later window nor refuses an earlier one once it expires: Old evidence segment wrongly refused an earlier window after expiry; the audit fix changed product code, confirming the defect.

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeCanonicalOrderTest.kt

- late parent callbacks cannot move an anchored callback-free record behind its descendants: Agent restored CodeModeNativeChain.snapshot clearing nativeBaseId when promoting an orphan, a real contract defect.
- a callback-free child still follows the newer stable user anchor it answered: Same shared fix: snapshot nativeBaseId clearing on orphan promotion was a real product defect.
- owned callbacks cannot place a descendant before its hidden callback-free parent: Same shared fix: snapshot nativeBaseId clearing on orphan promotion was a real product defect.
- appending a completion never changes the captured prefix: Same shared fix: snapshot nativeBaseId clearing on orphan promotion was a real product defect.
- reversed completion enumeration cannot reverse an already posted prefix: Agent confirmed the failures caught a real snapshot contract and restored the behavior.
- already posted and raw callback-free no-capture histories are idempotent: Agent confirmed the failures caught a real snapshot contract and restored the behavior.
- request-local emission evidence cannot cross trees or record owners: Agent confirmed the failures caught a real snapshot contract and restored the behavior.
- repeated default emissions retain bytes and cache keys across callback widths and stable anchors: Agent confirmed the failures caught a real snapshot contract and restored the behavior.
- retained duplicate-owner history has identical bytes and omissions on every pass: Agent confirmed the failures caught a real snapshot contract and restored the behavior.
- a completed continuation appends its tail without changing the posted prefix: Agent confirmed the failures caught a real snapshot contract and restored the behavior.

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeContinuityRetentionTest.kt

- an omitted carrier outside selected ancestry keeps its own native response: Carrier kept its native response; the same nativeBaseId contract defect was then restored.

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeEmptyOpeningTest.kt

- a forced schema is text only even when any would normally enable the runner: Forced text-only schema still enabled the runner; red on PR CI twice and locally before the fix.

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeLoadedToolSurfaceTest.kt

- the client's skill tool keeps its own declaration beside exec and wait: Skill tool declaration dropped by historicalDeclaration; GPT lost skill instructions. Fixed in the skill-text PR (#1268).

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeNotifyWaitReplayTest.kt

- prior exec progress belongs to the wait callback replay and preserves native suffix media: Port to Codex 0.179 found inline audio wrongly charged as file audio; product truncation logic fixed.
- coalesced exec progress and wait preface preserve callback ownership and native suffix media: Same port defect: inline audio charged as file audio in native truncation; product fixed, replay tests pass.

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodeModeRoundAllocationTest.kt

- a whole round whose history is unchanged: PR's C1-only JVM flag broke round allocation accounting; the flag was removed in the fix.

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodexCodeModeBridgeTest.kt

- turn builder names a PDF a provider takes no files for as left out: PDF was replaced by an omission note; agent confirmed unfixed code fails and then fixed the PDF path.

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodexCodeModeCapacityTest.kt

- a full native pool reclaims the oldest unknown session cell idle past the bound: Pool-full refusal on unfixed code; the test passes with the fix, showing a real reclaim defect.

### integrations/codemode-bridge/src/test/kotlin/splice/codemode/bridge/CodexCodeModeMediaTest.kt

- a PDF a parked script reads rides once after the custom output and stays on later requests: Parked script's PDF was dropped on unfixed code; agent confirmed four daemon tests fail before the fix.

### integrations/codemode/src/test/kotlin/splice/codemode/NativeCodeModeRuntimeTest.kt

- a stale yield while a client tool runs is absorbed and preserves prefix output: CI ClassCastException shows yield handling returned the wrong step type; the codemode fix addressed that defect.
- an explicit yield after the callback is not mistaken for an expired observation: Completed returned where Yielded expected after callback; a real yield-handling defect the fix corrected.

### integrations/mcp/src/test/kotlin/splice/control/mcp/inprocess/InProcessMcpServedTest.kt

- a request to an unrelated in-process tool can carry deeply nested valid arguments: Deeply nested valid JSON-RPC arguments returned 400 after the serialization bump; fixed by rolling the library back.

### integrations/mcp/src/test/kotlin/splice/mcp/sources/ProcTableTest.kt

- a server subtree includes the wrapper child but not an unreadable parent: Same defect: MCP server subtree lost wrapper child after stricter process parsing; product fixed.
- a child whose command name is not UTF-8 text stays in its server subtree: Strict stat parse dropped the wrapper child from MCP subtree; LinuxProc parent lookup fixed, assertions unchanged.

### integrations/observability/src/test/kotlin/splice/observability/export/ExportCheckpointAdmissionTest.kt

- a sample that meets a checkpoint waits for it and the scrape becomes ready: Red on main; the export fix turned it green, exposing a real checkpoint readiness race.

### integrations/observability/src/test/kotlin/splice/observability/export/ExportScrapeFailureTest.kt

- snapshot cancellation interruption and fatal failure propagate after invalidating the scrape: Agent's flush-catch change swallowed the expected ExecutionException; reverted product code, test stayed.

### integrations/observability/src/test/kotlin/splice/observability/export/ExportScrapeTest.kt

- a busy daemon's scrape answers within the cap and says how many series it left out: Reproduces red on main; exporter held 4.5 MB shared budget, confirming a real scrape-cap defect.

### integrations/providers/antigravity/src/test/kotlin/splice/provider/antigravity/door/AntigravityDoorTransitionTest.kt

- tool result survives engine restart and preserves error status and accompanying user text: CI red on branch fixing tool-receipt handover; provider change followed, exposing a lost-receipt defect.

### integrations/topology/src/test/kotlin/splice/topology/FeaturesDocumentLawTest.kt

- wiki TOML snippets parse in their documented format: Documented TOML config example lacked required dialect field; the CI failure led to fixing the docs.

### integrations/topology/src/test/kotlin/splice/topology/StartConfigTest.kt

- a project loses only its own instructions, by its line, whatever dots its folder has: Start reader lost a project's own instructions for dotted folder names; ConfigParts.kt fixed.

### integrations/upstream/src/test/kotlin/splice/upstream/transport/PooledLimitRecoveryTest.kt

- a bare 429 the next login does not repeat marks the login it came from: Bare 429 left the login pinned after the next login; CI red on consolidated branch.

### integrations/upstream/src/test/kotlin/splice/upstream/transport/UpstreamResendTest.kt

- a stream closed after its headers and before any byte is sent fresh: Stream closed before any byte was resent wrongly; second stream answered 0 turns, a real retry defect.
- a stream that closes empty every time is sent fresh twice, then ends as the tear it is: Empty-stream retry threw ClosedByteChannelException instead of EndedWith; audit fix repaired it.
- a refusal whose body breaks off is the refusal its status says, never sent again: Refused request was resent 9 times (expected 1) on fix branch; real retry defect, fixed.

### quality/architecture/src/test/kotlin/splice/quality/AutoCloseableClosedLawTest.kt

- every concrete AutoCloseable in main sources is closed from a main source - V4-95: Cell implements AutoCloseable and is never closed from main; a real resource-leak defect, red on CI.

### quality/architecture/src/test/kotlin/splice/quality/ConstSingleSourceLawTest.kt

- every duplicated const name is strict-free and at or under its recorded ratchet - V4-88: Const-law caught real STARTING name collision with two meanings; product code renamed, test unchanged.

### quality/architecture/src/test/kotlin/splice/quality/ConstructorWidthLawTest.kt

- every domain constructor's subsystem width is at or under its recorded ratchet - V4-93: Width ratchet caught real DaemonDesktop subsystem growth; product file was reshaped between red and green.

### quality/architecture/src/test/kotlin/splice/quality/CredentialWriteMergesLawTest.kt

- every provider credential write merges onto the file on disk - SH-10: Credential write from scratch over provider file would drop vendor-stored fields; real data-loss defect flagged on red PR.

### quality/architecture/src/test/kotlin/splice/quality/EnvVarsDocumentedLawTest.kt

- every env var read through the EnvReader seam is documented in the example config's block - V4-87: Env vars CLAUDE_CODE_PROCESS_WRAPPER and SPLICE_COWORK_BIN were read but undocumented; the example config got their entries.

### quality/architecture/src/test/kotlin/splice/quality/KnobLivenessDocumentedLawTest.kt

- every knob's liveness is marked in the example config exactly as its flag says: Knob without restart flag answered as live by /api/config; a misleading runtime-status defect, fixed in example config.

### quality/architecture/src/test/kotlin/splice/quality/LayerMapLawTest.kt

- the composition root is one file, and it is the only process entry in app: Agent's own ProjectJar.kt added a second process entry; the law test caught it and main was moved to Main.kt.

### quality/architecture/src/test/kotlin/splice/quality/ModuleLawsTest.kt

- module dependency direction - main plane from the build, test plane from this file: Module law caught a real dependency-direction violation between turns and sessions; the agent restructured the code.
- no main-plane allowance is stale - V4-91: Law test caught a stale module-law allowance for an edge no build file declares; the stale allowance was removed.

### quality/architecture/src/test/kotlin/splice/quality/NoSwallowedExceptionLawTest.kt

- no Kotlin file in the repository swallows an exception or calls Cancellables discard: Swallowed-exception law caught a real silent catch in DesktopPeerQueue; agent recorded it via HandledFailures and fixed product code.

### quality/architecture/src/test/kotlin/splice/quality/PublicSurfaceLawTest.kt

- the unjustified public surface is exactly the recorded baseline - V4-92: New public declarations such as ClaudeRemovedOwnLogins and purge leaked surface; product code made them internal.

### quality/architecture/src/test/kotlin/splice/quality/QuirksKeysDocumentedLawTest.kt

- every quirk key in QuirksConfig has a disposition in the example config or the profile emitter - V4-44: A quirk key lacked a disposition in the example config; agent documented it, fixing the gap.

### quality/architecture/src/test/kotlin/splice/quality/RoleRegistryLawTest.kt

- every shared signature is accounted for in writing - V4-89: DesktopSeatdPresence shared ()->Boolean signature with no written disposition; registry and product code updated.
- the law can actually fail - against the shipped tree and dispositions - V4-89: Undispositioned shared signatures and stale registry entries (WorkerExited, CodeModeCleanup); product and registry corrected, law assertions unchanged.

### quality/architecture/src/test/kotlin/splice/quality/UnpackedParameterLawTest.kt

- no class copies two or more of its constructor parameters into fields of its own: Class copied constructor params into fields (DesktopPolicyRouteOps/ControlMcpWiring); product wiring changed to pass inProcess via constructor.

### quality/architecture/src/test/kotlin/splice/quality/UsageSingleAliasReaderLawTest.kt

- JsonScalars firstLong is the one multi-key usage alias reader - CX-18: Duplicate multi-key usage reader in DoorPromptReply.kt bypassed firstLong; the fix unified it on the shared reader, test unchanged.

### tools/codemode-parity/current-client-profile.test.ts

- a closure in a function's attribute is audited under that function and credits nothing: Attribute audit missed closures in attributes; agent then found more unmapped entries the test exposed.

### tools/codemode-parity/current-compiler-integration.test.ts

- a sealed current receipt cannot substitute or omit its inventory compiler proof: Stale resource paths after the module split and a receipt missing probeRunner; tooling path fixed in product code.

### tools/codemode-parity/current-qualification.test.ts

- remote-endpoint context depends on the exact core host selection and cannot exclude the transport Splice's host uses: Codemode-parity core selection code changed between red and green; the remote-endpoint defect was addressed in tooling.

### tools/console/deck-raw.test.ts

- every page's own stylesheet and script in the console holds no raw value: Caught raw 180deg in deck-settings.css; agent replaced it with a token, fixing a real style-rule violation.

### tools/console/sessions-mods.test.ts

- Sessions keeps its teams, nests Mod work and offers only running Console surfaces: Folded Mods panel kept cards visible from a new layout rule; the defect was fixed on the Rig rerun.

### tools/console/sessions-open.test.ts

- scrolling up during streaming reveals the New messages below pill and clicking it returns to the bottom: Jump-to-new pill stayed hidden on scroll-up during streaming; a real UI defect fixed after red CI.
- a team message one member refuses says which, and is not put back to be sent twice to the others: Team message a member refused was re-queued and would send twice to others; real delivery bug fixed.

### tools/e2e/test/convention-matrix.test.ts

- executes all 2-way covering cells with bounded concurrency and zero cross-cell interference: Packaged install lacked seatd archive; ci.yml and launcher/product fixes made the matrix pass.

### tools/e2e/test/env-e2e.test.ts

- a reinstall recognizes a home-relative SPLICE_CONFIG before offering a restart: agent_env treated TERM=dumb as an agent session; install.sh fixed, test assertions untouched.
- 2. splice desktop on installs missing seatd from loopback R2, enables Desktop, and merges managed policy via sudo: CI assertion expected desktop default on and got off; the PR fixed that default, so the test caught a real defect.
- 3. upgrading a 0.6.4 multi-head install preserves splice.toml byte-for-byte, keeps rollback copy, directs to setup --update: Upgrade path failed the pre-push gate; installer fixed so splice.toml is preserved.

### tools/gate/test/ci-coverage.test.ts

- each shard requests only its own instrumented binary reports without the build cache: Core split broke compiles and moved modules; coverage plan and workflow were fixed, test assertions unchanged.

### tools/gate/test/ci-selection.test.ts

- reply-view.js selects Chromium and its JVM resource consumers, not the unrelated app suite: Gate scope pulled in unrelated modules through project deps; codemode-probes build wiring was corrected.

### tools/gate/test/no-dead-ends.test.ts

- whole repository passes with zero dead-end violations: Repo-wide dead-end wall flagged a real busy refusal; agent's check also had a bug the new test exposed and fixed.

### tools/gate/test/packaged-worker.test.ts

- each path that cannot change the worker skips the test: Failure shows settings.gradle.kts maps no directory for a module the code-mode worker runs, a real wiring gap.

### tools/gate/test/prepush-scope.test.ts

- prose a law reads still runs the law suites and checks no module: Prose docs expected to run law suites got none; seen-then-fixed, so the scope logic had a real skip gap.
- an app change checks :app, and the scope names the check, never a test task of its own: Gate scope pulled in unrelated modules through project deps; codemode-probes build wiring was corrected.

### tools/gate/test/test-impact.test.ts

- a top-level operator selects the files of its package and the files that import its package whole, which use it unnamed: Operator selection marked whole packages wrongly (core all, turns selected), a real selector defect, seen then fixed.
- only a law task's direct doc inputs are exempt from build reach, not other uses of the same path: New AST scanner over-widened build reach for doc inputs; scanner fixed to match the test.
- declarations: the top-level names other files can name, never a member or a file-private function: Scanner exposed members and file-private functions as declarations; scanner corrected.
- tokens: names in code and in strings, through templates and raw strings, and none from comments: Token extraction counted names from comments and missed template/raw strings; scanner fixed.
- a test whose body is kotlinx's runTest returns nothing, so JUnit runs it; a runTest from elsewhere may return a value: Scanner mis-detected runTest bodies returning values; scanner corrected to JUnit semantics.
- loading a class by a computed name, a service loader or a classpath scan is discovery; a literal class name is not: New scanner flagged a literal Charset.forName as class loading by name; scanner fixed.
- every declared name is declared, every referenced name is a token, and a name only a comment mentions is not: New scanner mis-handled declared/referenced names and comment-only mentions; scanner corrected.
- a path the scope file marks full runs the full suite, and a module build file or a fixture does not widen past the scope: Scope-file full-run marking was wrong in the new scanner; scanner fixed to match the test.

### tools/release/test/install-publication.test.ts

- a fresh install makes one whole folder current and leaves nothing else: Fresh install failed a CI folder-currency check; LoginCommand and install code changed, test assertions barely touched.

### tools/release/test/launcher.test.ts

- the shell no longer owns supervisor mutations or service-wide replacement: Agent's own launcher change broke the shell-ownership guard; the static check caught it and the code was fixed.

### tools/release/test/workflow.test.ts

- transferring less than the whole accepted dist/ fails: Release workflow upload-artifact option order and gate tooling were fixed while the test assertions stayed; CI-side defect.
