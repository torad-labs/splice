# Deleted tests: features-launch (43)

### features/launch/src/test/kotlin/splice/launch/install/InstallCommandTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| install a single head only | **duplicate**: If installing one head linked all, its later grok real-file assertions would fail. | InstallCommandTest > install keeps a real file unless its name is given to replace |
| installedShimVersion extracts the SPLICE_SHIM_VERSION marker | **duplicate**: Parses a JavaScript const-form marker that no shipped splice-launch uses; the shipped POSIX sh shim is covered by the sh-form test. | InstallCommandTest > installedShimVersion extracts the marker of the POSIX sh shim |
| shimStalenessWarning is null when no shim file exists at all | **duplicate**: Identical assertion on an absent shim. | DoctorShimAbsenceTest > a genuinely absent shim is null marker and no warning |
| a genuinely missing shim keeps the install-sh remedy | **duplicate**: Missing shim refusal asserted to end with (run install.sh). | CliExitCodeTest > an install refusal prints its sentence on one line, no stack trace, and exits 1 |
| absent topology removes every owned link | **duplicate**: uninstall --all never reads topology; it lists owned links in both cases. | InstallCommandTest > uninstall finds owned links with corrupt topology |
| a relative escape in a wrapper command is refused, creating nothing | **duplicate**: Same wrapperLinkOrNull check; the relative ../escaped form is asserted by the uninstall test. | InstallContainmentTest > an absolute wrapper command is refused, creating nothing; uninstall refuses an escaping arg and leaves the outside link alone |

### features/launch/src/test/kotlin/splice/launch/install/SideBySideCliLinkTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| install --all leaves a foreign claude-splice regular file untouched and still links splice | **duplicate**: Checks a foreign regular claude-splice survives install --all, which the covering test asserts for a foreign regular grok file under the same --all call. | InstallCommandTest > install links free names before asking about a real file |
| uninstall --all removes splice-managed claude-splice cleanly | **duplicate**: Its only new assertion, that claude-splice is removed after uninstall --all, is repeated by the covering test's final assertFalse on the same link. | SideBySideCliLinkTest > uninstall --all leaves a replaced splice admin symlink alone |

### features/launch/src/test/kotlin/splice/launch/recipe/DoorLaunchEnvTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| the session starts on the door's model, in the environment and in the overlay | **duplicate**: Asserts the door model in env and overlay, the exact pair of assertions the covering test makes on its default-model path. | DoorLaunchEnvTest > a --model that is another option's value or a positional word does not stand for the caller's model |

### features/launch/src/test/kotlin/splice/launch/recipe/LaunchKeyHelperTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a gateway head's session reads its turn key through the key helper and holds none planted | **duplicate**: Together they assert no planted token, the token unset, and the helper written. | LaunchServiceTest > a foreign-vendor head reads its turn key from the key helper, session stripped, login disabled; LaunchKeyHelperTest > a launch on the gateway leaves the head's helper for the sessions launched before it |
| a native-auth head gets no key helper | **duplicate**: Asserts no apiKeyHelper for a client-auth head through the same keyHelper getter. | LaunchServiceWrapTest > a launch through the wrapped claude reads the operator's own state and writes none |

### features/launch/src/test/kotlin/splice/launch/recipe/LaunchKeyWarningTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a head with its key launches without a warning | **duplicate**: Asserts no warning when credentials are valid, the same withAuthWarning no-false-alarm check the covering test makes for accepted logins. | LaunchClientVerdictTest > an unverified or accepted forwarded login launches without a warning |

### features/launch/src/test/kotlin/splice/launch/recipe/LaunchRecipeArgsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a wrapped launch gives back what followed its overlay and its hub file | **duplicate**: Its wrapped hub-file and plugin-folder case is one row of the 2,000-run property test, which already asserts the same return value. | LaunchRecipeArgsTest.kt > whatever a launch put in front, the person's words come back as he gave them |
| a launch gives back what followed the hub's file and the file of splice's own servers | **duplicate**: Its own-servers-file drop and person's-file keep are generated cases of the property test, which draws the same splice-owned and person-owned mcp-config slots. | LaunchRecipeArgsTest.kt > whatever a launch put in front, the person's words come back as he gave them |
| a head's launch keeps settings the person named, and splice's mark goes | **duplicate**: The unwrapped case asserting the splice settings mark is dropped is drawn by the property test, which includes MARK in unwrapped launches and expects only the person's words back. | LaunchRecipeArgsTest.kt > whatever a launch put in front, the person's words come back as he gave them |

### features/launch/src/test/kotlin/splice/launch/recipe/LaunchResumeByNameTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a name of a session on a model this command does not serve goes on as its copy, and the session stays | **duplicate**: Name resumes as a single copy, and the copy warning is asserted; same adoption path. | LaunchResumeByNameTest > every spelling of the name goes on with the same copy, whatever the letter case; an id resumes the session as a copy on this command's model |

### features/launch/src/test/kotlin/splice/launch/recipe/LaunchResumeSpellingsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a bare -c resumes this head's own newest session in the cwd, by name | **duplicate**: A bare -c that resumes the newest own session in the cwd is the same resolver path the wrapped -c test exercises end to end with a real transcript and hook. | LaunchServiceWrapTest.kt > a wrapped claude -c goes on with the session a wrapped claude started in that folder |
| -r with a space copies the transcript from the next argument | **duplicate**: The -r with a space form copies the sibling transcript into this head's tree, which the kept test asserts by reading the adopted file after the same -r id launch. | LaunchResumeSpellingsTest.kt > -r SESSION_ID keeps a row whose model this head serves |
| --resume with a space copies the transcript from the next argument | **duplicate**: Spaced --resume parsing by the same resumeValue branch is asserted. | LaunchResumeByNameTest > every spelling of the name goes on with the same copy, whatever the letter case |
| -r=id copies the transcript from after the equals | **duplicate**: Asserts -r=value parsed and rewritten. | LaunchResumeByNameTest > every spelling of the name goes on with the same copy, whatever the letter case |
| --resume=id copies the transcript from after the equals | **duplicate**: Asserts --resume=value parsed and rewritten. | LaunchResumeByNameTest > every spelling of the name goes on with the same copy, whatever the letter case |
| a named -r id no head holds is refused in words | **duplicate**: It refuses a missing -r id with the same is-in-no-transcript-tree wording and checks that no copy is made, which the app test already asserts. | SharedTranscriptsResumeTest.kt > a resume that names an id no head holds copies nothing |

### features/launch/src/test/kotlin/splice/launch/recipe/LaunchRetryEnvTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| CLAUDE_STREAM_IDLE_TIMEOUT_MS is the session's client timeout for a foreign and the native head | **duplicate**: Same LaunchClientTimers line; the surviving test asserts stream idle equals the wall through LaunchService. No realistic native-only change. | NoHoldLaunchTest > LaunchService with noHold disables retry watchdog, strips 7d hold wall, and plants header |
| CLAUDE_BYTE_STREAM_IDLE_TIMEOUT_MS keeps 300 s for a foreign and the native head | **duplicate**: The unconditional 300000 constant is asserted by the surviving timer test. | DoorLaunchEnvTest > the client's timers come from the wall, in the environment and in the overlay |

### features/launch/src/test/kotlin/splice/launch/recipe/LaunchServiceTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| API_TIMEOUT_MS is planted from the head's whole-turn budget | **duplicate**: API_TIMEOUT_MS derived from the head's budget is asserted with exact values on the same LaunchService path. | NoHoldLaunchTest > LaunchService with noHold disables retry watchdog, strips 7d hold wall, and plants header |
| CLAUDE_CODE_RETRY_WATCHDOG is planted for a foreign head | **duplicate**: The watchdog value comes from one line with no head branch, so the foreign-head assertion repeats the native-head test's identical literal check on the same code path. | LaunchServiceTest.kt > CLAUDE_CODE_RETRY_WATCHDOG is planted for the native head too |
| an absent key arms token capture at launch time | **duplicate**: The daemon test re-arms after key removal. The advertiser needs tokenCapture, so dropping capture arming fails it too. | MultiProviderDaemonTest > launch rereads api-key presence from the live credential on every request |
| gateway model discovery stays off | **duplicate**: The exact unset list includes the discovery variable, and another route test asserts it is absent from env. | LaunchServiceTest > a foreign-vendor head reads its turn key from the key helper, session stripped, login disabled |
| default recipe is safe - no skip-permissions flag, and only the heads notice | **duplicate**: Exact heads-notice-only warning is asserted elsewhere; an accidental default skip flag would add a warning there. | LaunchServiceTest > a bare -r is the picker and never adopts a sibling head's session |
| launch preserves ambient no-proxy entries and adds loopback | **duplicate**: It checks that an ambient NO_PROXY keeps its entries and gains loopback, which the door test asserts for the same merge with the same outcome. | DoorLaunchEnvTest.kt > NO_PROXY keeps the caller's entries and the daemon's and adds loopback, in both spellings and both places |
| catalogs without sol-terra-luna keep positional mini fallback | **duplicate**: Positional at(1) fallback for mid and haiku is asserted by the two-model roster test. | LaunchServiceTest > a two-model roster fills undeclared tiers from supported fallbacks |

### features/launch/src/test/kotlin/splice/launch/recipe/LaunchServiceWrapTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| argv plants bare claude when no wrap state is wired - byte-identical default | **duplicate**: Another unwrapped launch asserts the full argv starting with bare claude. | LaunchServiceTest > -r SESSION_ID adopts across heads, announces it, and leaves argv untouched |

### features/launch/src/test/kotlin/splice/launch/recipe/LaunchTeamServerTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a command on no team server sends no version and no telemetry | **duplicate**: Exact custom-header list without a team server catches a stray client header; no relay means no telemetry, covered by LaunchTeamServerTest. | LaunchSpecClientAuthTest > every launch plants a client timeout longer than the longest hold, and the wall |

### features/launch/src/test/kotlin/splice/launch/recipe/LaunchTierCandidatesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a discovered tier name outside the pinned model's family takes no tier | **duplicate**: Its out-of-family discovered names take no tier by the same family rule that the kept backend-names test asserts, with the same pinned-family check. | LaunchTierCandidatesTest.kt > a provider with no rows takes its tiers from the backend's names, in the pinned model's family |
| an explicit tier missing from the roster uses a supported positional fallback | **duplicate**: A declared tier whose model is missing from the roster takes the same supported positional fallback as a stale declaration, asserted by the kept stale-model test. | LaunchServiceTest.kt > stale-model declarations use fallback and unknown slots are ignored |

### features/launch/src/test/kotlin/splice/launch/recipe/OneMillionSpellingLaunchTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a head under the floor is launched exactly as before | **duplicate**: Its only new check is that a 272k row is not spelled 1M, which the sibling test already asserts for the sonnet tier at line 99. | OneMillionSpellingLaunchTest.kt > an 872k head is launched on an id Claude Code counts as 1M-context |
| settings json and the claude json carry no list of the head's own | **duplicate**: It asserts that settings.json and .claude.json carry no availableModels, enforceAvailableModels or picker cache, which ClaudeConfigMaterializerTest already checks at lines 160-199. | ClaudeConfigMaterializerTest.kt |
| a spec that was never given a catalog is launched as it always was | **duplicate**: Plain unspelled model ids without a catalog are asserted exactly by other launch tests. | LaunchServiceTest > declared slots map each tier to its own model, whatever the catalog order |

### features/launch/src/test/kotlin/splice/launch/recipe/PresentedRowLaunchTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a legacy client_model runtime over 200k keeps its declared ceiling without hardcoded 200k scaling | **duplicate**: The under-200k sibling asserts the same ceiling formula, and hardcoded scaling would break it. | PresentedRowLaunchTest > a legacy client_model runtime under 200k keeps its declared ceiling without hardcoded 200k scaling |
| the head's settings json carries no mapping of the presented Claude model | **duplicate**: It asserts modelOverrides is absent from settings.json for a presented row, and ClientPickedLaunchTest already asserts the same absence in the client-owned model launch. | ClientPickedLaunchTest.kt |
| an unpresented row's repeated tiers keep the wrapped spelling | **duplicate**: Unpresented repeated tiers getting the wrapped spelling is asserted exactly by the kimi test. | LaunchServiceTest > a tier that repeats an earlier tier's model is planted under the wrapped id |
| a launch through the wrapped claude leaves the operator's own overrides exactly as written | **duplicate**: The wrap test asserts ~/.claude/settings.json is byte-unchanged after a wrapped launch; nothing writes modelOverrides now. | LaunchServiceWrapTest > a launch through the wrapped claude reads the operator's own state and writes none |

### features/launch/src/test/kotlin/splice/launch/recipe/RemoteLaunchProxyTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a command another machine serves reaches that machine around any proxy | **duplicate**: It checks the same devbox.lan entry in NO_PROXY, and the sibling test checks it in both no_proxy and NO_PROXY under a proxy environment as well. | RemoteLaunchProxyTest.kt > a shell's lowercase no_proxy, which curl reads first, carries that machine too |
