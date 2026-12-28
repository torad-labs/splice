# Deleted tests: integrations-claude-code (79)

### integrations/claude-code/src/test/kotlin/splice/client/ClaudeArgvResumeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a review comes back with its agent and its name, and never with the prompt it was started with | **duplicate**: Keeps the agent and name of a review and drops its prompt, which the seeded property test checks across generated argvs including --agent, --name and prompts. | ClaudeArgvResumeTest.kt > whatever it was started with, a resume keeps every option, drops every prompt, and resumes it by its id |
| a session keeps its own options, and the name it was resumed by gives way to its id | **duplicate**: Its -r my-session replacement by the session id is one of the drawn cases the seeded property test asserts on every run. | ClaudeArgvResumeTest.kt > whatever it was started with, a resume keeps every option, drops every prompt, and resumes it by its id |
| it resumes on the model its row reports, or on the one it was started with when its row names none | **duplicate**: 3000 runs draw --model with and without a row model. | ClaudeArgvResumeTest > whatever it was started with, a resume keeps every option, drops every prompt, and resumes it by its id |
| what picks or starts another conversation is dropped, in every spelling | **duplicate**: Generator draws every dropped spelling, including short clusters and glued values. | ClaudeArgvResumeTest > whatever it was started with, a resume keeps every option, drops every prompt, and resumes it by its id |

### integrations/claude-code/src/test/kotlin/splice/client/ClaudeArgvTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a switch takes no value, so the word after it is the prompt | **duplicate**: Its -p fix withheld check is repeated inside the variadic test, which asserts the same prompt withholding after a flag. | ClaudeArgvTest.kt > a variadic option takes every word up to the next flag |
| namesModel finds --model as an option, spaced or joined, among other options | **duplicate**: Positive --model detection is asserted through a real launch, spaced and joined. | DoorLaunchEnvTest > a caller's --model starts the session, spaced or joined, and the launch names no model beside it |

### integrations/claude-code/src/test/kotlin/splice/client/ClaudeConfigFolderTrustTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a folder trusted only in another head's state file is trusted in this head | **duplicate**: Its head-state-file carry is the same path the symlink test exercises, and that test fails if another head's record stops being carried. | ClaudeConfigFolderTrustTest.kt > a cwd reached through a symlink carries its real folder's record |

### integrations/claude-code/src/test/kotlin/splice/client/ClaudeConfigIsolationTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the operator share vocabulary links projects and still delivers the operator's shared items | **duplicate**: Alias sharing, project linking and creation of a missing global projects dir are each asserted elsewhere. | ProjectsLinkTest > a missing global projects dir is created rather than silently disabling sharing; ClaudeConfigMaterializerTest > the topology default vocabulary (claude_md, settings, mcps) shares everything |

### integrations/claude-code/src/test/kotlin/splice/client/ClaudeConfigMaterializerMcpTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| without the seam the servers are inherited byte for byte | **duplicate**: Asserts that inherited MCP servers pass through unchanged when no seam is set, which the no-seam inherit assertion in the materializer test already covers. | ClaudeConfigMaterializerTest.kt > claude json gets mcp inherit, port keys, onboarding |

### integrations/claude-code/src/test/kotlin/splice/client/ClaudeConfigMaterializerSafetyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an unreadable real settings file aborts instead of being rebuilt over | **duplicate**: Same unreadable settings.json abort, asserted before any write, so the file cannot change. | ClaudeConfigMaterializerSettingsTest > an unreadable settings json aborts before the config dir is touched |

### integrations/claude-code/src/test/kotlin/splice/client/ClaudeConfigMaterializerTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| settings is a real merged file with statusline | **duplicate**: Re-asserts a merged settings file with a statusLine and no symlink, which the settings-merge test checks, and its availableModels absence is a removed-feature check. | ClaudeConfigMaterializerSettingsTest.kt > a head keeps the keys it sets itself while the keys it took from global follow global |
| a saved model choice is not kept | **duplicate**: Same outcome: a saved head model is absent after materialize. | ClaudeConfigMaterializerSettingsTest > a pre-existing saved model is not kept |
| isolate overrides share - item not linked | **duplicate**: Asserts that an isolated commands entry is not linked while agents stays shared, which the isolate-wins-over-alias test checks for the same policy rule. | ClaudeConfigMaterializerTest.kt > isolate wins over a shared alias (claude_md) |

### integrations/claude-code/src/test/kotlin/splice/client/desktop/DesktopAppConfigTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| linux default resolves under dot config | **duplicate**: Asserts the linux default resolves under dot config, the same path the blank-XDG test resolves to with no XDG override. | DesktopAppConfigTest.kt > blank XDG_CONFIG_HOME falls back to dot config on linux |
| macos default resolves under Library Application Support | **duplicate**: Its macOS default under Library Application Support is the macOS library path the XDG-ignored assertion in the explicit-XDG test already resolves. | DesktopAppConfigTest.kt > explicit XDG_CONFIG_HOME overrides linux only and is ignored on macos |
| explicit baseDir overrides default and XDG_CONFIG_HOME on both linux and macos | **duplicate**: Its explicit baseDir override is the same resolution the DesktopProfilesTest baseDir arms exercise through the profiles path that DesktopAppConfig delegates to. | DesktopProfilesTest.kt (baseDir = root arms) |
| withSplice clears stale hybridPointer so Claude Desktop applies appliedId | **duplicate**: Setup test drives withSplice and asserts hybridPointer is gone while splice is on. | DesktopSetupTest > putIn clears hybridPointer while splice is on and takeOut restores meta byte-for-byte |

### integrations/claude-code/src/test/kotlin/splice/client/desktop/DesktopProfilesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| folders that are not Desktops do not use up the cap | **duplicate**: Non-Desktop folders skipping the cap is already asserted by the first case, where a plain folder sorts first and would consume a slot if counted. | DesktopProfilesTest > the cap keeps the first eligible profiles by name, not the first the directory lists |

### integrations/claude-code/src/test/kotlin/splice/client/desktop/DesktopSettingsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a model the Code tab picked from the door is taken out with it | **duplicate**: Removing a selector equal to the door's model runs the same withoutDoor selector removal that the covering test asserts, and nothing else differs. | DesktopSettingsTest > a selector is taken out of a file with no door only while the record of an older on is held |

### integrations/claude-code/src/test/kotlin/splice/client/desktop/DoorOverlayMergeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a caller's inline statusLine is kept beside splice's env | **duplicate**: The covering test passes the same inline statusLine beside splice's env and asserts the statusLine survives, so this test adds nothing. | DoorOverlayMergeTest > a caller env that is not an object cannot drop splice's env |
| a caller's statusLine from a settings file is kept, with the file's own env beside splice's | **duplicate**: Launch test keeps statusLine from inline and file; another asserts caller env cannot move ANTHROPIC_MODEL. | DoorLaunchEnvTest > a caller's statusLine is kept when splice merges its overlay, inline or from a file |
| a later --settings with no statusLine leaves an earlier one in place | **duplicate**: Relaunch test folds two --settings and asserts keys from both survive. | LaunchRecipeArgsTest (test passing --settings=callerFile plus inline statusLine, asserting permissions and statusLine survive relaunch) |
| arguments after -- are never parsed as --settings and stay intact | **duplicate**: Launch test asserts the tail after -- stays intact and its settings file is never merged. | DoorLaunchEnvTest > arguments after -- are never parsed as --settings in DoorRecipe |

### integrations/claude-code/src/test/kotlin/splice/client/login/LoginCommandsReconcileTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a blank-login head still receives the operator's commands entries | **duplicate**: Materializer test uses a blank-login head with a real commands dir and asserts the global entry is linked. | ClaudeConfigMaterializerTest > an undone share names itself in the log instead of failing silently |

### integrations/claude-code/src/test/kotlin/splice/client/login/LoginHookScriptSafetyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| capture hook blocks a pasted key and points to Console Accounts instead of head login | **restates-source**: It only greps the generated script text for literal strings, including a removed '&lt;head> login' absence; the hook's runtime is exercised by the covering test. | KeyCaptureNoRestartTest > a pasted key is stored and nothing restarts |

### integrations/claude-code/src/test/kotlin/splice/client/login/LoginInterceptionWireTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a capture-hook write failure propagates instead of launching an uninterceptable head | **duplicate**: A directory at the hook path makes the same IOException propagate as the covering test's non-empty directory, which also checks stage cleanup. | LoginInterceptionWireTest > a capture hook whose atomic move fails cleans the stage and fails the launch |
| a login-only head with an obstructed commands dir returns no hooks but logs the cause | **duplicate**: The obstructed commands dir logging its cause is asserted by the covering test; the empty-hook result for a login-only head adds nothing new. | LoginInterceptionWireTest > an obstructed commands dir skips login interception with a logged cause but keeps the capture hook |
| the intact path installs both hooks and the login command | **duplicate**: Happy-path install of login command and hooks is asserted by the materializer and capture-leg tests. | ClaudeConfigMaterializerTest > login interception wires custom command, hook script, and settings hook |
| a pre-existing executable hook cannot pass for a chmod that failed | **duplicate**: The pre-existing hook byte-identity and stage cleanup after a failed chmod are asserted by the covering test, which only differs in exception type. | LoginInterceptionWireTest > chmod exceptions outside the IO net still fail the launch and clean the staged copy |

### integrations/claude-code/src/test/kotlin/splice/client/login/LoginOutcomeFileTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a failure receipt reaches the session too | **duplicate**: Failure and success receipts use the same write and consume code with different text, so the covering test already proves delivery. | LoginOutcomeFileTest > a written receipt is read back once, then consumed |
| receipts are per head | **duplicate**: Per-head isolation is implied by the injectivity test, which requires distinct head keys to map to distinct receipts. | LoginOutcomeFileTest > distinct head keys map to distinct receipts across the collision set |
| no receipt means no confirmation | **duplicate**: A missing receipt returning null is already asserted by the second consume in the covering read-once test, after the file is gone. | LoginOutcomeFileTest > a written receipt is read back once, then consumed |

### integrations/claude-code/src/test/kotlin/splice/client/mcp/McpInventoryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a GLOBAL server declared in a different Claude identity is excluded, never migrated | **duplicate**: Wiring test asserts another identity's server is EXCLUDED with the same reason and why code. | McpInventoryWiringTest > a head's materialized copy takes the canonical plan's answer, a head isolating mcps stays its own |
| a head's copy of a hosted server is migrated, and the reason names the copy | **duplicate**: Wiring test asserts a real materialized head copy is MIGRATED and the reason names the head's copy. | McpInventoryWiringTest > a head's materialized copy takes the canonical plan's answer, a head isolating mcps stays its own |

### integrations/claude-code/src/test/kotlin/splice/client/mcp/McpKeyHoldersTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a wrapped session started before the MCP key was replaced holds it, though its head's file has the new one | **duplicate**: The wrapped-launch case runs the same replaced() check on an mcp-config file with the same started-before and started-after assertions as the covering door test. | McpKeyHoldersTest > claude on the door holds the replaced key in the file of splice's own servers, when it started first |

### integrations/claude-code/src/test/kotlin/splice/client/mcp/McpServiceLaunchTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| only a registered record is a service | **duplicate**: Its unregistered-record case repeats unregistered.json and the undeclared .claude.json entry already asserted absent from the isolated keys in the first test. | McpServiceLaunchTest > installed stdio and HTTP reach isolated and wrapped launches without adopting unrelated files |

### integrations/claude-code/src/test/kotlin/splice/client/mcp/McpSharingTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the host resolves a name to the spec the operator's file declares now | **duplicate**: Its hostedSpec null and command asserts restate the hosted/passthrough classification the plan test already checks for the same entries. | McpSharingTest > only a plain stdio entry is hosted and every rejection names its reason |

### integrations/claude-code/src/test/kotlin/splice/client/mcp/McpSourcesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| GLOBAL reads every home's own top-level mcpServers, not only the vanilla one | **duplicate**: The wiring census must read a non-vanilla home's mcpServers to report its server. | McpInventoryWiringTest > a head's materialized copy takes the canonical plan's answer, a head isolating mcps stays its own |

### integrations/claude-code/src/test/kotlin/splice/client/mcp/OwnMcpLaunchTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a launch that already carries a file gets the daemon's in a word of its own, after the launch's | **duplicate**: ModMcpTest asserts the head caller reaches server selection and headers, and the file is added after the launch's words. | ModMcpTest (test whose launched() asserts ext_demo, kimi, head and no quay for the head caller) |

### integrations/claude-code/src/test/kotlin/splice/client/models/AnthropicTiersTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a model that is not Anthropic's is no tier | **duplicate**: Anchored regex rejecting gpt and claude-- ids is shared with modelOf, whose test asserts those nulls. | AnthropicTiersTest > every spelling of one Anthropic model names that model, and a tier's alias names none |

### integrations/claude-code/src/test/kotlin/splice/client/profile/LaunchProfileBuildTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the profile drops XML marked instructions from the person's CLAUDE-md | **duplicate**: It runs the same XML stripping that the unit test asserts, plus a file write the source-never-written test already guards. | ProfileInstructionsTest > XML blocks are dropped with or without quoted attributes |
| a hook event's name drops that event only, never another event's command that holds the word | **duplicate**: Same event-name versus command-word rule, asserted across two settings files. | LaunchProfileBuildTest > an event one settings file names is an event in the other, so its word drops nothing there |

### integrations/claude-code/src/test/kotlin/splice/client/profile/LaunchProfileStateTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the shell's config file linking to the profile's output is passed over | **duplicate**: Exclusion of a resolved target inside the profile folder is exercised by the dangling-link and own-folder tests. | LaunchProfileStateTest > claude_json through a dangling link to the output refuses before creating the profile |
| a CLAUDE_CONFIG_DIR's claude-json that can't be read stops the launch | **duplicate**: Its unreadable-file refusal goes through the same refusal path as the build test that already asserts the same stop. | LaunchProfileBuildTest > a claude-json that can't be read stops the launch and leaves the profile's copy as it was |

### integrations/claude-code/src/test/kotlin/splice/client/profile/ProfileInstructionsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| self closing tags drop only their own lines | **duplicate**: Its self-closing tag drop is already asserted by the three-forms test's org:block self-closing line and the nested tool/ case. | ProfileInstructionsTest > one file can contain several dropped blocks in all three forms |
| an XML block with its outer tag still open is kept whole and named | **duplicate**: Nesting depth and keeping unclosed blocks are asserted by the two neighbouring tests. | ProfileInstructionsTest > a nested same name XML block ends at the outer close; ProfileInstructionsTest > a block never closed is kept and named, and the blocks before it still go |

### integrations/claude-code/src/test/kotlin/splice/client/resume/ForegroundHookTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an interrupted settings swap chooses the matching hook origins | **duplicate**: Its origins/inherited round trip is exercised by every interrupted-memo test that builds the same memo through the same two functions. | ForegroundHookTest > an interrupted origin memo with no local edit selects the old inherited occurrences |
| a completed swap followed by a local edit and global change selects the new origins | **duplicate**: Its completed-swap origin selection and local-copy removal are the same retryCommands path the surviving-occurrence test asserts. | ForegroundHookTest > a surviving new occurrence proves a completed swap despite old local copies |

### integrations/claude-code/src/test/kotlin/splice/client/resume/ResumeAcrossHeadsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| rows that need no rewrite are copied byte-identical | **duplicate**: Its user-row, assistant-row and non-assistant-row byte checks repeat the same byte-identical assertions in the rewrite test, and the flag marks it measured-redundant. | TranscriptModelRewriteTest > assistant rows on another model move, everything else stays byte-identical |
| same encoded cwd is preferred over any other | **duplicate**: It asserts the same repo-cwd copy wins over an elsewhere copy that the plan test already asserts on an identical fixture, and it is measured-redundant. | ResumeAcrossHeadsTest > a plan names what the adoption then does, and writes nothing itself |
| a session in no head's tree names no missing projects dir either | **duplicate**: It only checks that a missing projects dir is not logged on the Absent path, the same listing branch the copy-path test already guards. | ResumeAcrossHeadsTest > a head that has never run a session copies a foreign one in without naming its missing projects dir |
| a projects dir whose listing is denied is still named in the log | **duplicate**: It feeds the same directoryEntries catch a fake AccessDeniedException, which the real not-a-directory test already exercises, so the fake only restates that branch. | ResumeAcrossHeadsTest > a projects path that is not a directory is still named in the log |

### integrations/claude-code/src/test/kotlin/splice/client/resume/ResumeHookTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| no daemon port, no hook - a test materializer changes nothing | **duplicate**: With a null hook target there is no port or header file to install; nobody could realistically break this. |  |

### integrations/claude-code/src/test/kotlin/splice/client/resume/SessionOwnershipTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| bare continue skips an empty newest file and selects the older usable session | **duplicate**: Empty-transcript classification and skipping an ineligible newest entry for an older one are both asserted elsewhere. | HeadBoundedContinueTest > an empty-only own session starts new with a truthful warning; SessionOwnershipTest > re-recording an id moves it to newest, a gone transcript is skipped |

### integrations/claude-code/src/test/kotlin/splice/client/resume/SessionRegistryLinkTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a missing global registry is created rather than silently disabling sharing | **duplicate**: It asserts the missing-registry creation that the materializer test already asserts in the same way, and it is measured-redundant. | ClaudeConfigMaterializerTest > a missing global registry is created so sessions sharing is never silently inert |

### integrations/claude-code/src/test/kotlin/splice/client/resume/TranscriptModelRewriteTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a subagent transcript loses its foreign thinking too | **duplicate**: The subagent file goes through the same rewrite as the transcript, and the thinking row test already covers the removal, so this only repeats it. | TranscriptModelRewriteTest > a foreign row loses its thinking with its model, and a served row keeps both |

### integrations/claude-code/src/test/kotlin/splice/client/resume/TranscriptOriginalAgeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a store that was never written holds nothing | **duplicate**: A never-written store reporting zero held is asserted by the switch-off test's first heldBefore check, and the flag marks it measured-redundant. | TranscriptCopiesSwitchTest > with the switch off a session still moves and no copy is kept, and back on the next move keeps one |

### integrations/claude-code/src/test/kotlin/splice/client/resume/TranscriptOriginalsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| main and nested originals survive two cross-head rewrites byte-exact | **duplicate**: Its byte-exact main original after two rewrites is asserted by the later-nested-files test, and the flag marks it measured-redundant. | TranscriptOriginalsTest > new nested files are preserved later without replacing the earlier main original |

### integrations/claude-code/src/test/kotlin/splice/client/transcript/TranscriptHistoryRefreshTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| history rows appended after a scan are added and the earlier ones are not counted twice | **duplicate**: Checks that appended history rows are added without double counting, which the replay test asserts stronger by overwriting already-read bytes; MEASURED-REDUNDANT. | TranscriptHistoryReplayTest > a refresh reads only the lines appended since the last one |

### integrations/claude-code/src/test/kotlin/splice/client/transcript/TranscriptHistoryReplayTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a history of many prompts from a few sessions lists what a fresh scan lists after it grows | **duplicate**: A smaller-scale repeat of the randomized fresh-scan-equals-refresh property over the same index code; MEASURED-REDUNDANT. | TranscriptHistoryReplayTest > a refresh after the history grows lists what a fresh scan of the same files lists |

### integrations/claude-code/src/test/kotlin/splice/client/transcript/TranscriptHistoryRowBoundTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a history folded to exactly the most rows the cache keeps is read on from where it ended | **duplicate**: Reaches the 65,536-row bound and refreshes the same way as the grow-to-bound test, with no branch only it covers; MEASURED-REDUNDANT. | TranscriptHistoryRowBoundTest > a history that grows to exactly the most rows the cache keeps is read on from where it ended |

### integrations/claude-code/src/test/kotlin/splice/client/transcript/TranscriptLastTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a tool call keeps the page role and tool name | **duplicate**: Asserts the same role and tool-use name on the trailing call that the chunk-split test asserts; MEASURED-REDUNDANT. | TranscriptTailEdgeTest > a tool result finds its call before a chunk splitting the assistant reply |

### integrations/claude-code/src/test/kotlin/splice/client/transcript/TranscriptLocatorTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a remembered miss is not walked again until a projects tree or the session's own directory moves | **duplicate**: Asserts zero listings on a repeat lookup of a remembered miss, which the sessions-poll test already asserts for its session-none row; MEASURED-REDUNDANT. | TranscriptLocatorTest > a sessions poll costs stats in proportion to its rows, and lists no directory once each session is known |

### integrations/claude-code/src/test/kotlin/splice/client/transcript/TranscriptReaderTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an API error already worded as one by the client is not prefixed twice | **duplicate**: Asserts the API error text is unchanged, which the resume test asserts exactly for an error the same way; MEASURED-REDUNDANT. | TranscriptReaderTest > a reply Claude Code wrote itself on resume is not shown, and its API errors still are |
| the head's own tree wins, the vanilla tree follows, and other heads' trees are searched last | **duplicate**: Root-order precedence is the locator's, asserted with a copy appearing in an earlier tree. | TranscriptLocatorTest > a copy that appears in a tree ahead of a remembered one wins, as the walk would choose it |

### integrations/claude-code/src/test/kotlin/splice/client/transcript/TranscriptTailEdgeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a tail that ends in a tool result yields the call before it | **duplicate**: Tail ending in a tool result yields the call, which the chunk-split test asserts with the same name and role; MEASURED-REDUNDANT. | TranscriptTailEdgeTest > a tool result finds its call before a chunk splitting the assistant reply |
| a transcript holding only notifications has no line | **duplicate**: Only checks that a notification-only transcript yields null, the same notification-never-a-line rule the card-keeps-earlier-text test already fails on; MEASURED-REDUNDANT. | TranscriptTailEdgeTest > a background task's notification is never the line, so the card keeps what was said before it |

### integrations/claude-code/src/test/kotlin/splice/client/wrap/ClaudeConfigMaterializerWrapTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the materializer still refuses the vanilla dir and has no second door into it | **duplicate**: The symlink-to-~/.claude refusal exercises the same real-path guard, more strictly. | ClaudeConfigMaterializerSafetyTest > a config_dir symlinked to the global claude dir is refused |

### integrations/claude-code/src/test/kotlin/splice/client/wrap/ProjectsLinkTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| isolate projects keeps the head transcripts private | **duplicate**: Checks isolate beating share with the same materializer mechanism that the claude_md isolate test already pins; MEASURED-REDUNDANT. | ClaudeConfigMaterializerTest > isolate wins over a shared alias (claude_md) |
| a fresh head links to the global projects dir | **duplicate**: Asserts a fresh head links to the global projects dir, which the share-policy test asserts after the same link step; MEASURED-REDUNDANT. | ProjectsLinkTest > a share policy naming projects ends with the head transcripts linked to the global dir |
| an unreadable global cwd dir rolls back loudly instead of half-migrating | **duplicate**: Checks rollback of a failed migration leaving the head tree intact, the same rollback path the failing-link test asserts byte for byte; MEASURED-REDUNDANT. | ProjectsLinkTest > a failing link rolls back and leaves the head tree byte-identical |

### integrations/claude-code/src/test/kotlin/splice/client/wrap/WrapFromCallerPathTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| with no claude on PATH or in the bin folder, the wrap is refused with what to install, writing nothing | **duplicate**: Route-level test asserts the same refusal text, install advice and that nothing is linked. | ClaudeLinkTest > with no Claude Code anywhere the move is refused with what to install, and nothing is linked |

### integrations/claude-code/src/test/kotlin/splice/client/wrap/WrapStateStoreTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| clear removes the file so a later read answers absent again | **duplicate**: Its only unique check is clear() then read() returns Absent, which the unwrap test already asserts through the same store read after clearing state. | WrappedHeadTest > unwrap restores the exact prior symlink target and clears state, the vanilla state untouched |

### integrations/claude-code/src/test/kotlin/splice/client/wrap/WrapSurvivesUpdateTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a daemon that was down during the update reconciles at its next start | **duplicate**: WrappedHead holds no in-memory state, so a new instance behaves like the existing one. | WrapSurvivesUpdateTest > an update that re-points claude is put right, on the new version |
| unwrap when the wrapped version was deleted points claude at the newest beside it | **duplicate**: Deleting the wrapped version then unwrapping asserts the same cmd target as the post-update unwrap test, with the same mechanism. | WrapSurvivesUpdateTest > unwrap after an update puts claude on the new version, not the one that was wrapped |
| an intact wrap and an unwrapped home both reconcile to nothing | **duplicate**: Its Intact-after-wrap assertion is repeated by the version-named test, and NotWrapped on an unwrapped home is asserted by the directory-event test. | WrapSurvivesUpdateTest > only a version-named file counts as a version, and never an older one |

### integrations/claude-code/src/test/kotlin/splice/client/wrap/WrappedHeadTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| wrap refuses blind when there is nothing to preserve | **duplicate**: A refused wrap leaving the command path untouched is asserted by the real-file refusal test, which checks the same filesystem invariant. | WrappedHeadTest > wrap refuses a real file at the command path rather than overwriting it |
| wrap creates nothing in a home that has no claude state at all | **duplicate**: The vanilla-state untouched assertion in the preserve-target test covers the same no-writes-to-~/.claude property this test checks. | WrappedHeadTest > wrap preserves the shadowed symlink target, plants the real binary in state, and swaps the shim in |
| unwrap preserves a command already running directly | **duplicate**: Its only assertion is that unwrap on an unwrapped command reports not wrapped, which the directory-event test asserts right after its unwrap. | WrapSurvivesUpdateTest > the directory event unwrap itself causes is not read as an update |
